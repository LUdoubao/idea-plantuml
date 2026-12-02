package com.github.ideaplantuml;

import com.intellij.openapi.Disposable;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.application.ModalityState;
import com.intellij.openapi.application.ReadAction;
import com.intellij.openapi.components.Service;
import com.intellij.openapi.project.Project;
import com.intellij.util.concurrency.AppExecutorUtil;

import java.awt.image.BufferedImage;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/** 每项目串行渲染服务；锁内只修改调度状态，文档快照和进程通信均在后台完成。 */
@Service(Service.Level.PROJECT)
public final class PreviewRenderService implements Disposable {
    /** 300 毫秒尾部防抖，持续编辑的同一批请求最多等待 1 秒。 */
    private static final long QUIET_NANOS = TimeUnit.MILLISECONDS.toNanos(300);
    private static final long MAX_WAIT_NANOS = TimeUnit.SECONDS.toNanos(1);
    private final Project project;
    private final Object lock = new Object();
    private final ScheduledExecutorService timer = AppExecutorUtil.createBoundedScheduledExecutorService("PlantUML debounce", 1);
    private final RendererClient client = new RendererClient();
    /** 仅保留一个可见编辑器及其最新修订，不积压中间文档。 */
    private PumlPreviewEditor current;
    private long revision;
    private long batchStarted;
    private long lastChanged;
    private boolean pending;
    private boolean immediate;
    private boolean running;
    private boolean disposed;
    /** 取消已经进入线程池的定时器也必须失效，避免旧回调提前消费最新请求。 */
    private long scheduleGeneration;
    private ScheduledFuture<?> scheduled;
    private RendererClient.Cancellation cancellation;

    public PreviewRenderService(Project project) {
        this.project = project;
    }

    /** 在 EDT 接收变更，焦点切换会取消旧进程，同一文件编辑只替换待处理版本。 */
    void request(PumlPreviewEditor editor, long version, boolean initial) {
        if (!editor.accepts(version)) {
            return;
        }
        synchronized (lock) {
            if (disposed) {
                return;
            }
            long now = System.nanoTime();
            if (current != editor) {
                cancelRunning();
                pending = false;
                current = editor;
            }
            if (!pending) {
                batchStarted = now;
            }
            revision = version;
            lastChanged = now;
            immediate |= initial;
            pending = true;
            schedule();
        }
    }

    /** 渲染期间不另起工作任务，结束后按最新请求重新计算剩余防抖时间。 */
    private void schedule() {
        long generation = ++scheduleGeneration;
        if (scheduled != null) {
            scheduled.cancel(false);
            scheduled = null;
        }
        if (disposed || running || !pending) {
            return;
        }
        long deadline = immediate ? 0 : Math.min(lastChanged + QUIET_NANOS, batchStarted + MAX_WAIT_NANOS);
        scheduled = timer.schedule(() -> start(generation), Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
    }

    /** 锁外执行短读锁快照和同步渲染，保证项目任一时刻最多有一个渲染进程。 */
    private void start(long generation) {
        PumlPreviewEditor editor;
        long version;
        RendererClient.Cancellation token;
        synchronized (lock) {
            if (generation != scheduleGeneration) {
                return;
            }
            scheduled = null;
            if (disposed || running || !pending) {
                return;
            }
            editor = current;
            version = revision;
            pending = false;
            immediate = false;
            running = true;
            token = new RendererClient.Cancellation();
            cancellation = token;
        }
        ApplicationManager.getApplication().executeOnPooledThread(() -> render(editor, version, token));
    }

    /** 读锁只复制限额内的文本，耗时工作和图像解码不会占用 EDT 或读锁。 */
    private void render(PumlPreviewEditor editor, long version, RendererClient.Cancellation token) {
        BufferedImage image = null;
        String error = null;
        try {
            String text = ReadAction.compute(() -> {
                if (!editor.accepts(version) || token.isCancelled()) {
                    return null;
                }
                if (editor.document().getTextLength() > RendererClient.MAX_INPUT_BYTES) {
                    return "";
                }
                return editor.document().getText();
            });
            if (text == null) {
                return;
            }
            if (text.isEmpty()) {
                error = "文档为空或超过 256 KiB 输入上限";
            } else {
                image = client.render(text, token);
            }
        } catch (RendererClient.RenderException exception) {
            error = exception.getMessage();
        } catch (RuntimeException exception) {
            // 仅发布固定诊断，防止异常消息携带文档、路径或环境信息。
            error = "预览生成失败，请编辑文档后重试";
        } finally {
            BufferedImage result = image;
            String message = error;
            synchronized (lock) {
                running = false;
                cancellation = null;
                schedule();
            }
            if (!token.isCancelled() && (result != null || message != null)) {
                ApplicationManager.getApplication().invokeLater(() -> {
                    synchronized (lock) {
                        if (disposed || project.isDisposed() || current != editor || revision != version) {
                            return;
                        }
                    }
                    editor.publish(version, result, message);
                }, ModalityState.any());
            }
        }
    }

    /** 隐藏或关闭仅取消所属编辑器，不影响刚切换到的新预览。 */
    void hide(PumlPreviewEditor editor) {
        synchronized (lock) {
            if (current != editor) {
                return;
            }
            current = null;
            pending = false;
            immediate = false;
            cancelRunning();
            if (scheduled != null) {
                scheduled.cancel(false);
                scheduled = null;
            }
        }
    }

    private void cancelRunning() {
        if (cancellation != null) {
            cancellation.cancel();
        }
    }

    /** 项目释放后拒绝新任务并终止本服务持有的子进程。 */
    @Override
    public void dispose() {
        synchronized (lock) {
            disposed = true;
            pending = false;
            current = null;
            cancelRunning();
            if (scheduled != null) {
                scheduled.cancel(false);
            }
        }
        timer.shutdownNow();
    }
}
