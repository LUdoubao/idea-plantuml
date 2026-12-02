package com.github.ideaplantuml;

import com.intellij.openapi.Disposable;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.application.ModalityState;
import com.intellij.openapi.application.ReadAction;
import com.intellij.openapi.components.Service;
import com.intellij.openapi.project.Project;
import com.intellij.util.concurrency.AppExecutorUtil;

import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * 每项目串行渲染服务：预览与导出共用一个子进程槽，预览可被取消，导出优先且独立取消。
 * 锁内只修改调度状态，文档快照、XML 规范化和进程通信均在后台完成。
 */
@Service(Service.Level.PROJECT)
public final class PreviewRenderService implements Disposable {
    /** 300 毫秒尾部防抖，持续编辑的同一批请求最多等待 1 秒。 */
    private static final long QUIET_NANOS = TimeUnit.MILLISECONDS.toNanos(300);
    private static final long MAX_WAIT_NANOS = TimeUnit.SECONDS.toNanos(1);
    /** 导出开始前等待正在退出的预览子进程，超时即拒绝而不是并发启动第二个进程。 */
    private static final long PREVIEW_EXIT_TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(15);
    private final Project project;
    private final Object lock = new Object();
    private final ScheduledExecutorService timer = AppExecutorUtil.createBoundedScheduledExecutorService(
            "PlantUML debounce", 1);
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
    /** 导出存续期间暂停预览调度，保证项目内实际执行的子进程最多一个。 */
    private boolean exporting;
    private RendererClient.Cancellation exportCancellation;
    /** 取消已经进入线程池的定时器也必须失效，避免旧回调提前消费最新请求。 */
    private long scheduleGeneration;
    private ScheduledFuture<?> scheduled;
    private RendererClient.Cancellation cancellation;

    public PreviewRenderService(Project project) {
        this.project = project;
    }

    /** 导出结果回调；在后台线程调用，文件写入可继续在后台完成。 */
    interface ExportSink {
        void accept(RendererClient.Result result, String error);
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
        // 导出优先：导出存续期间不启动预览，导出结束后由同一次 schedule 恢复。
        if (disposed || running || exporting || !pending) {
            return;
        }
        long deadline = immediate ? 0 : Math.min(lastChanged + QUIET_NANOS, batchStarted + MAX_WAIT_NANOS);
        scheduled = timer.schedule(() -> start(generation), Math.max(0, deadline - System.nanoTime()),
                TimeUnit.NANOSECONDS);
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
            if (disposed || running || exporting || !pending) {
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

    /** 读锁只复制限额内的文本；规范化、进程通信和图像绘制都不占用 EDT。 */
    private void render(PumlPreviewEditor editor, long version, RendererClient.Cancellation token) {
        byte[] svg = null;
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
                RendererClient.Result result = client.render(text, false, RendererClient.Format.SVG, 1, token);
                // 预览只接受经过安全规范化的矢量源，原始 SVG 不直接进入 JSVG。
                svg = SafeSvgDocument.sanitize(result.payload());
            }
        } catch (RendererClient.RenderException exception) {
            error = exception.getMessage();
        } catch (SafeSvgDocument.SvgException exception) {
            error = exception.getMessage();
        } catch (RuntimeException | OutOfMemoryError exception) {
            // 仅发布固定诊断，防止异常消息携带文档、路径或环境信息。
            error = "预览生成失败，请编辑文档后重试";
        } finally {
            byte[] result = svg;
            String message = error;
            synchronized (lock) {
                running = false;
                cancellation = null;
                // 唤醒等待预览退出的导出线程，避免其误判仍有子进程在运行。
                lock.notifyAll();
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

    /**
     * 执行一次导出渲染；调用方在后台线程发起。
     * 先取消并等待预览进程退出，再占用唯一的执行槽，导出结束后恢复最新预览。
     */
    void export(String source, RendererClient.Format format, int pngScale, RendererClient.Cancellation token,
                ExportSink sink) {
        synchronized (lock) {
            if (disposed) {
                throw new IllegalStateException("项目已关闭");
            }
            if (exporting) {
                throw new IllegalStateException("已有导出正在进行");
            }
            exporting = true;
            exportCancellation = token;
            pending = false;
            immediate = false;
            if (scheduled != null) {
                scheduled.cancel(false);
                scheduled = null;
            }
            cancelRunning();
            long deadline = System.nanoTime() + PREVIEW_EXIT_TIMEOUT_NANOS;
            while (running && !disposed) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) {
                    break;
                }
                try {
                    lock.wait(Math.max(1, TimeUnit.NANOSECONDS.toMillis(remaining)));
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            if (running || disposed) {
                // 预览进程未能按期退出时不并发启动导出，保持单子进程不变量。
                exporting = false;
                exportCancellation = null;
                schedule();
                throw new IllegalStateException(disposed ? "项目已关闭" : "预览尚未结束，请稍后重试");
            }
        }
        RendererClient.Result result = null;
        String error = null;
        try {
            result = client.render(source, true, format, pngScale, token);
        } catch (RendererClient.RenderException exception) {
            // 用户主动取消导出时使用导出语义的固定提示，避免误报为预览取消。
            error = token.isCancelled() ? "导出已取消" : exception.getMessage();
        } catch (RuntimeException exception) {
            error = "导出失败，请稍后重试";
        } finally {
            synchronized (lock) {
                exporting = false;
                exportCancellation = null;
                // 导出结束时恢复最新预览；编辑期间已排队的请求优先于这里补发的一次。
                if (current != null && !disposed) {
                    pending = true;
                    immediate = true;
                }
                schedule();
            }
        }
        sink.accept(result, error);
    }

    /** 用户取消导出；只影响导出令牌，不触碰下一次预览。 */
    void cancelExport() {
        synchronized (lock) {
            if (exportCancellation != null) {
                exportCancellation.cancel();
            }
        }
    }

    boolean isExporting() {
        synchronized (lock) {
            return exporting;
        }
    }

    /** 隐藏或关闭仅取消所属编辑器，不影响导出或刚切换到的新预览。 */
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

    /** 项目释放后拒绝新任务并终止本服务持有的全部子进程。 */
    @Override
    public void dispose() {
        synchronized (lock) {
            disposed = true;
            pending = false;
            current = null;
            cancelRunning();
            if (exportCancellation != null) {
                exportCancellation.cancel();
            }
            if (scheduled != null) {
                scheduled.cancel(false);
            }
            lock.notifyAll();
        }
        timer.shutdownNow();
    }
}
