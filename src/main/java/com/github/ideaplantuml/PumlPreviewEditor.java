package com.github.ideaplantuml;

import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.editor.Document;
import com.intellij.openapi.editor.event.DocumentEvent;
import com.intellij.openapi.editor.event.DocumentListener;
import com.intellij.openapi.fileEditor.FileDocumentManager;
import com.intellij.openapi.fileEditor.FileEditor;
import com.intellij.openapi.fileEditor.FileEditorState;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.UserDataHolderBase;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.ui.JBColor;
import com.intellij.ui.components.JBLabel;
import com.intellij.ui.components.JBScrollPane;
import com.intellij.util.ui.JBUI;
import org.jetbrains.annotations.NotNull;

import javax.swing.JButton;
import javax.swing.JComponent;
import javax.swing.JPanel;
import javax.swing.SwingUtilities;
import java.awt.BorderLayout;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.KeyboardFocusManager;
import java.awt.event.HierarchyEvent;
import java.awt.event.HierarchyListener;
import java.beans.PropertyChangeListener;
import java.beans.PropertyChangeSupport;

/** 持有单个文件的 Swing 预览；所有可见性、修订号和界面更新均在 EDT 发生。 */
public final class PumlPreviewEditor extends UserDataHolderBase implements FileEditor {
    /** 原生编辑器管理文档，预览仅保留只读引用。 */
    private final Document document;
    private final Project project;
    private final VirtualFile file;
    private final PreviewRenderService service;
    private final JPanel panel = new JPanel(new BorderLayout());
    private final PreviewCanvas canvas = new PreviewCanvas();
    private final JBLabel status = new JBLabel("等待预览");
    private final JButton zoomOut = toolButton("缩小", "缩小预览");
    private final JButton zoomIn = toolButton("放大", "放大预览");
    private final JButton actualSize = toolButton("100%", "恢复预览到 100%");
    private final JButton fitWidth = toolButton("适应宽度", "按窗口宽度适应图形");
    private final JButton exportPng = toolButton("导出 PNG", "导出当前图形为 PNG");
    private final JButton exportSvg = toolButton("导出 SVG", "导出当前图形为 SVG");
    private final JBLabel zoomLabel = new JBLabel("100%");
    private final JButton cancelExport = toolButton("取消导出", "取消正在进行的导出");
    private final DiagramExportController exporter;
    private final PropertyChangeSupport properties = new PropertyChangeSupport(this);
    /** 跨线程读取，用于拒绝编辑、隐藏和释放后的旧结果。 */
    private volatile long revision;
    private volatile boolean visible;
    private volatile boolean disposed;
    private boolean selected;
    private boolean hasImage;
    private JComponent sourceComponent;
    /** 分屏中多个标签可同时可见，实际焦点变化时将调度权交给当前编辑器。 */
    private final PropertyChangeListener focusListener = this::focusChanged;
    private final HierarchyListener hierarchy = event -> {
        if ((event.getChangeFlags() & HierarchyEvent.SHOWING_CHANGED) != 0) {
            updateVisibility();
        }
    };
    private final DocumentListener listener = new DocumentListener() {
        @Override
        public void documentChanged(@NotNull DocumentEvent event) {
            revision++;
            service.request(PumlPreviewEditor.this, revision, false);
        }
    };

    /** 与原生编辑器共享文档；层级监听同时覆盖标签切换和仅源码布局。 */
    public PumlPreviewEditor(Project project, VirtualFile file) {
        this.project = project;
        this.file = file;
        this.document = FileDocumentManager.getInstance().getDocument(file);
        this.service = project.getService(PreviewRenderService.class);
        this.exporter = new DiagramExportController(project, this, file, service);
        status.getAccessibleContext().setAccessibleName("PlantUML 预览状态");
        canvas.getAccessibleContext().setAccessibleName("PlantUML 图像预览");
        // 画布只回报固定文案和倍率，不把图形或文档内容带回工具栏。
        canvas.setStatusReporter(this::setStatus);
        canvas.setZoomReporter(percent -> {
            zoomLabel.setText(percent + "%");
            updateZoomButtons();
        });
        panel.add(createToolbar(), BorderLayout.NORTH);
        panel.add(createScrollPane(), BorderLayout.CENTER);
        panel.add(status, BorderLayout.SOUTH);
        panel.addHierarchyListener(hierarchy);
        updateZoomButtons();
    }

    /** 工具栏顺序固定：缩小、倍率、放大、100%、适应宽度、导出 PNG、导出 SVG；导出中显示取消。 */
    private JComponent createToolbar() {
        JPanel toolbar = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 2));
        toolbar.setOpaque(false);
        toolbar.setBorder(JBUI.Borders.empty(2, 4));
        zoomLabel.setHorizontalAlignment(JBLabel.CENTER);
        zoomLabel.setPreferredSize(new Dimension(52, zoomLabel.getPreferredSize().height));
        zoomLabel.getAccessibleContext().setAccessibleName("PlantUML 预览倍率");
        zoomOut.addActionListener(event -> canvas.zoomOut());
        zoomIn.addActionListener(event -> canvas.zoomIn());
        actualSize.addActionListener(event -> canvas.actualSize());
        fitWidth.addActionListener(event -> {
            canvas.fitWidth();
            // 自动模式没有固定倍率，立即刷新百分比，避免工具栏停留在旧值。
            zoomLabel.setText(canvas.zoomPercent() + "%");
        });
        exportPng.addActionListener(event -> exporter.export(RendererClient.Format.PNG));
        exportSvg.addActionListener(event -> exporter.export(RendererClient.Format.SVG));
        cancelExport.addActionListener(event -> exporter.cancel());
        cancelExport.setVisible(false);
        toolbar.add(zoomOut);
        toolbar.add(zoomLabel);
        toolbar.add(zoomIn);
        toolbar.add(actualSize);
        toolbar.add(fitWidth);
        toolbar.add(exportPng);
        toolbar.add(exportSvg);
        toolbar.add(cancelExport);
        return toolbar;
    }

    /** 预览视口统一白底，长图纵向滚动，横向仅在手动放大超出时出现。 */
    private JBScrollPane createScrollPane() {
        JBScrollPane scroll = new JBScrollPane(canvas);
        scroll.setBorder(JBUI.Borders.empty());
        scroll.setViewportBorder(null);
        scroll.getViewport().setBackground(JBColor.WHITE);
        scroll.getVerticalScrollBar().setUnitIncrement(16);
        scroll.getViewport().addChangeListener(event -> canvas.viewportChanged());
        return scroll;
    }

    /** 创建平台风格工具栏按钮，并带中文无障碍名称。 */
    private static JButton toolButton(String text, String accessibleName) {
        JButton button = new JButton(text);
        button.putClientProperty("JButton.buttonType", "toolbar");
        button.setFocusable(false);
        button.getAccessibleContext().setAccessibleName(accessibleName);
        return button;
    }

    /** 工厂只传入原生组件，焦点监听仍由预览生命周期统一释放。 */
    void bindSource(JComponent component) {
        sourceComponent = component;
    }

    /** 多分屏保持项目单任务，点击源码或预览时重新提交当前文档。 */
    private void focusChanged(java.beans.PropertyChangeEvent event) {
        if (event.getNewValue() instanceof Component focused && visible
                && (SwingUtilities.isDescendingFrom(focused, panel)
                || sourceComponent != null && SwingUtilities.isDescendingFrom(focused, sourceComponent))) {
            service.request(this, revision, true);
        }
    }

    /** 仅可见期间监听文档；重新显示时恢复缓存并立即读取当前未保存内容。 */
    private void updateVisibility() {
        ApplicationManager.getApplication().assertIsDispatchThread();
        boolean now = !disposed && selected && panel.isShowing() && isValid();
        if (visible == now) {
            return;
        }
        visible = now;
        revision++;
        if (now) {
            document.addDocumentListener(listener);
            KeyboardFocusManager.getCurrentKeyboardFocusManager()
                    .addPropertyChangeListener("focusOwner", focusListener);
            canvas.restoreView();
            service.request(this, revision, true);
        } else {
            document.removeDocumentListener(listener);
            KeyboardFocusManager.getCurrentKeyboardFocusManager()
                    .removePropertyChangeListener("focusOwner", focusListener);
            // 隐藏只释放像素缓存，图形源与最后成功文档保留供重新显示。
            canvas.releaseCache();
            service.hide(this);
        }
    }

    /** 发布前再次核对文件身份、修订和生命周期，防止已排入 EDT 的旧回调覆盖新状态。 */
    boolean accepts(long expected) {
        return !disposed && visible && revision == expected && isValid() && !project.isDisposed();
    }

    Document document() {
        return document;
    }

    /** 失败保留最后成功图，状态栏只展示固定错误文本而不回显源文档。 */
    void publish(long expected, byte[] svg, String error) {
        ApplicationManager.getApplication().assertIsDispatchThread();
        if (!accepts(expected)) {
            return;
        }
        if (svg != null) {
            hasImage = true;
            canvas.setSvg(svg);
            // 解析与高清绘制在后台完成，画布成功后会回报“预览已更新”。
            status.setText("正在生成高清预览…");
            updateZoomButtons();
        } else {
            status.setText((hasImage ? "上次结果 · " : "") + error);
        }
    }

    /** 更新工具栏状态提示；导出流程与画布共用该出口。 */
    void setStatus(String message) {
        status.setText(message);
    }

    /** 导出开始或结束时切换可见按钮；导出存续期间禁用重复导出。 */
    void setExportState(boolean active) {
        if (disposed) {
            return;
        }
        exportPng.setVisible(!active);
        exportSvg.setVisible(!active);
        cancelExport.setVisible(active);
        panel.revalidate();
    }

    /** 导出结束后恢复按钮并发布固定结果文案；标签已释放时不再触碰界面。 */
    void exportFinished(boolean success, String message) {
        if (disposed) {
            return;
        }
        setExportState(false);
        status.setText(message);
        if (success) {
            hasImage = hasImage || canvas.hasDocument();
        }
    }

    /** 导出流程判断标签是否已释放，避免继续操作失效组件。 */
    boolean isDisposedForExport() {
        return disposed || project.isDisposed();
    }

    /** 无成功图时禁用缩放，避免在空画布上产生无效倍率。 */
    private void updateZoomButtons() {
        boolean ready = canvas.hasDocument();
        zoomOut.setEnabled(ready);
        zoomIn.setEnabled(ready);
        actualSize.setEnabled(ready);
        fitWidth.setEnabled(ready);
    }

    @Override
    public void selectNotify() {
        selected = true;
        updateVisibility();
    }

    @Override
    public void deselectNotify() {
        selected = false;
        updateVisibility();
    }

    /** 先失效修订号再撤销任务，保证释放后的后台回调不再更新组件。 */
    @Override
    public void dispose() {
        disposed = true;
        revision++;
        if (visible && document != null) {
            document.removeDocumentListener(listener);
        }
        visible = false;
        KeyboardFocusManager.getCurrentKeyboardFocusManager()
                .removePropertyChangeListener("focusOwner", focusListener);
        sourceComponent = null;
        panel.removeHierarchyListener(hierarchy);
        // 释放只作用于预览；正在进行的导出继续写盘，由项目释放统一终止。
        service.hide(this);
        canvas.dispose();
    }

    @Override
    public @NotNull JComponent getComponent() {
        return panel;
    }

    @Override
    public JComponent getPreferredFocusedComponent() {
        return panel;
    }

    @Override
    public @NotNull String getName() {
        return "PlantUML 预览";
    }

    @Override
    public void setState(@NotNull FileEditorState state) {
    }

    @Override
    public boolean isModified() {
        return false;
    }

    @Override
    public boolean isValid() {
        return !disposed && file.isValid() && document != null;
    }

    @Override
    public VirtualFile getFile() {
        return file;
    }

    @Override
    public void addPropertyChangeListener(@NotNull PropertyChangeListener listener) {
        properties.addPropertyChangeListener(listener);
    }

    @Override
    public void removePropertyChangeListener(@NotNull PropertyChangeListener listener) {
        properties.removePropertyChangeListener(listener);
    }
}
