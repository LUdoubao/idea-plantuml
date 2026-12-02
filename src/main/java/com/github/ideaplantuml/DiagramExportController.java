package com.github.ideaplantuml;

import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.application.ReadAction;
import com.intellij.openapi.editor.Document;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.Messages;
import com.intellij.openapi.vfs.VirtualFile;

import javax.swing.JComboBox;
import javax.swing.JFileChooser;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.filechooser.FileNameExtensionFilter;
import java.awt.FlowLayout;
import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Locale;

/**
 * 图形导出控制器：点击时冻结未保存文档快照，选择目标、处理覆盖确认，并在后台完成渲染与原子写入。
 * 导出只由用户取消、项目释放或渲染超时终止，与预览隐藏、焦点切换、标签关闭无关。
 */
final class DiagramExportController {
    private final Project project;
    private final PumlPreviewEditor editor;
    private final VirtualFile file;
    private final PreviewRenderService service;
    /** 当前导出存续期间的取消令牌；为 null 表示空闲。 */
    private RendererClient.Cancellation token;
    private boolean active;

    DiagramExportController(Project project, PumlPreviewEditor editor, VirtualFile file,
                            PreviewRenderService service) {
        this.project = project;
        this.editor = editor;
        this.file = file;
        this.service = service;
    }

    /** 是否存在进行中的导出；工具栏据此禁用重复导出。 */
    boolean isActive() {
        return active;
    }

    /**
     * 发起一次导出；在 EDT 调用。
     * 先冻结未保存文本与修改标记，再选择目标；取消保存框不会启动渲染或写入任何文件。
     */
    void export(RendererClient.Format format) {
        ApplicationManager.getApplication().assertIsDispatchThread();
        if (active || editor.isDisposedForExport()) {
            return;
        }
        Document document = editor.document();
        if (document == null) {
            editor.setStatus("无法读取文档，导出已取消");
            return;
        }
        if (document.getTextLength() > RendererClient.MAX_INPUT_BYTES) {
            editor.setStatus("文档超过 256 KiB 输入上限，无法导出");
            return;
        }
        String snapshot = ReadAction.compute(() -> document.getText());
        if (snapshot.isBlank()) {
            editor.setStatus("文档为空，无法导出");
            return;
        }
        Path source = file.getPath() == null ? null : Path.of(file.getPath()).toAbsolutePath().normalize();
        Path directory = source != null && source.getParent() != null ? source.getParent()
                : Path.of(System.getProperty("user.home"));
        String base = file.getNameWithoutExtension();
        String extension = format == RendererClient.Format.PNG ? ".png" : ".svg";

        Selection selection = chooseTarget(directory, base, extension, format);
        if (selection == null) {
            // 用户取消保存框，不启动任何后台工作。
            return;
        }
        Path target = selection.path;
        if (!validateTarget(target, source, format)) {
            return;
        }
        FileAttributes attributes = null;
        if (Files.exists(target)) {
            if (!confirm("目标文件已存在，是否覆盖？\n" + target)) {
                return;
            }
            attributes = readAttributes(target);
            if (attributes == null) {
                editor.setStatus("无法读取目标文件状态，导出已取消");
                return;
            }
        }

        active = true;
        token = new RendererClient.Cancellation();
        editor.setExportState(true);
        RendererClient.Cancellation currentToken = token;
        FileAttributes expected = attributes;
        ApplicationManager.getApplication().executeOnPooledThread(() -> {
            try {
                service.export(snapshot, format, selection.scale, currentToken,
                        (result, error) -> finish(format, result, error, target, expected));
            } catch (IllegalStateException exception) {
                ApplicationManager.getApplication().invokeLater(() -> complete(false, exception.getMessage()));
            }
        });
    }

    /** 用户主动取消导出；只终止本次导出令牌，随后恢复最新预览。 */
    void cancel() {
        ApplicationManager.getApplication().assertIsDispatchThread();
        if (!active || token == null) {
            return;
        }
        token.cancel();
        editor.setStatus("正在取消导出…");
    }

    /** 后台写盘完成后的统一出口；失败保留原目标并给出固定提示。 */
    private void finish(RendererClient.Format format, RendererClient.Result result, String error, Path target,
                        FileAttributes attributes) {
        String message = error;
        if (message == null && result != null) {
            byte[] bytes = result.payload();
            if (format == RendererClient.Format.SVG) {
                // SVG 导出必须与预览共用同一安全规范化结果，不写出原始渲染字节。
                try {
                    bytes = SafeSvgDocument.sanitize(bytes);
                } catch (SafeSvgDocument.SvgException exception) {
                    message = exception.getMessage();
                }
            }
            if (message == null) {
                message = writeAtomically(bytes, target, attributes);
            }
        } else if (message == null) {
            message = "导出失败，请稍后重试";
        }
        String finalMessage = message;
        ApplicationManager.getApplication().invokeLater(() -> complete(finalMessage == null,
                finalMessage == null ? "导出完成：" + target.getFileName() : finalMessage));
    }

    /** 同目录暂存写完后再原子提交；不支持原子替换时失败并保留旧目标。 */
    private String writeAtomically(byte[] bytes, Path target, FileAttributes attributes) {
        Path temp = null;
        try {
            if (Files.exists(target)) {
                FileAttributes now = readAttributes(target);
                if (attributes == null || now == null || now.size != attributes.size || now.time != attributes.time) {
                    // 目标在确认后被其他进程改动，提交前再次征得用户同意。
                    if (!confirm("目标文件在导出期间发生变化，是否仍然覆盖？\n" + target)) {
                        return "导出已取消";
                    }
                }
            }
            temp = Files.createTempFile(target.getParent(), "." + target.getFileName(), ".tmp");
            Files.write(temp, bytes, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING);
            try {
                Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                temp = null;
            } catch (AtomicMoveNotSupportedException exception) {
                return "文件系统不支持原子替换，已保留原文件";
            }
            return null;
        } catch (IOException exception) {
            return "导出失败：无法写入目标文件";
        } finally {
            if (temp != null) {
                try {
                    Files.deleteIfExists(temp);
                } catch (IOException ignored) {
                    // 暂存清理失败不改变导出结论，最终由系统临时目录回收。
                }
            }
        }
    }

    /** 恢复工具栏并发布结果；标签已释放时不再触碰界面。 */
    private void complete(boolean success, String message) {
        active = false;
        token = null;
        editor.exportFinished(success, message);
    }

    /** 扩展名缺失时补齐，类型不匹配时要求用户修正而不是静默改写。 */
    private Selection chooseTarget(Path directory, String base, String extension, RendererClient.Format format) {
        JFileChooser chooser = new JFileChooser(directory.toFile());
        chooser.setDialogTitle(format == RendererClient.Format.PNG ? "导出 PNG" : "导出 SVG");
        chooser.setAcceptAllFileFilterUsed(false);
        chooser.setFileFilter(new FileNameExtensionFilter(
                format == RendererClient.Format.PNG ? "PNG 图片 (*.png)" : "SVG 矢量图 (*.svg)", extension.substring(1)));
        chooser.setSelectedFile(new java.io.File(directory.toFile(), base + extension));
        JComboBox<String> scaleBox = null;
        if (format == RendererClient.Format.PNG) {
            // PNG 倍率独立于预览：1× 为源码缩放与 DPI 生效后的像素，默认 2×。
            scaleBox = new JComboBox<>(new String[]{"1×", "2×", "3×"});
            scaleBox.setSelectedIndex(1);
            JPanel accessory = new JPanel(new FlowLayout(FlowLayout.LEFT));
            accessory.add(new JLabel("导出倍率："));
            accessory.add(scaleBox);
            chooser.setAccessory(accessory);
        }
        if (chooser.showSaveDialog(editor.getComponent()) != JFileChooser.APPROVE_OPTION) {
            return null;
        }
        Path chosen = chooser.getSelectedFile().toPath().toAbsolutePath().normalize();
        String name = chosen.getFileName().toString();
        String lower = name.toLowerCase(Locale.ROOT);
        boolean correct = lower.endsWith(extension);
        if (!correct) {
            int dot = name.lastIndexOf('.');
            if (dot < 0) {
                chosen = chosen.resolveSibling(name + extension);
                correct = true;
            }
        }
        if (!correct) {
            showError("请使用 " + extension + " 作为文件扩展名");
            return null;
        }
        int scale = format == RendererClient.Format.PNG && scaleBox != null
                ? scaleBox.getSelectedIndex() + 1 : 1;
        return new Selection(chosen, scale);
    }

    /** 禁止写入源文档、目录和符号链接目标；目标父目录必须可写。 */
    private boolean validateTarget(Path target, Path source, RendererClient.Format format) {
        if (source != null && source.equals(target)) {
            showError("不能覆盖源 .puml 文件");
            return false;
        }
        if (Files.isDirectory(target) || Files.isSymbolicLink(target)) {
            showError("目标不能是目录或符号链接");
            return false;
        }
        Path parent = target.getParent();
        if (parent == null || !Files.isDirectory(parent) || !Files.isWritable(parent)) {
            showError("目标目录不存在或不可写");
            return false;
        }
        return true;
    }

    /** 失败或需要修正时使用固定提示，不写入任何目标文件。 */
    private void showError(String message) {
        editor.setStatus(message);
        Messages.showErrorDialog(project, message, "导出图形");
    }

    /** 覆盖确认可能在后台线程触发，统一回到 EDT 显示模态对话框。 */
    private boolean confirm(String message) {
        if (ApplicationManager.getApplication().isDispatchThread()) {
            return ask(message);
        }
        boolean[] answer = {false};
        try {
            ApplicationManager.getApplication().invokeAndWait(() -> answer[0] = ask(message));
        } catch (RuntimeException exception) {
            return false;
        }
        return answer[0];
    }

    private boolean ask(String message) {
        return Messages.showYesNoDialog(project, message, "导出图形", Messages.getQuestionIcon())
                == Messages.YES;
    }

    /** 记录覆盖前的身份；提交前据此判断目标是否被外部修改。 */
    private static FileAttributes readAttributes(Path path) {
        try {
            return new FileAttributes(Files.size(path), Files.getLastModifiedTime(path).toMillis());
        } catch (IOException exception) {
            return null;
        }
    }

    /** 保存框结果；scale 仅对 PNG 有效。 */
    private record Selection(Path path, int scale) {
    }

    /** 覆盖前目标的大小与修改时间。 */
    private static final class FileAttributes {
        private final long size;
        private final long time;

        private FileAttributes(long size, long time) {
            this.size = size;
            this.time = time;
        }
    }
}
