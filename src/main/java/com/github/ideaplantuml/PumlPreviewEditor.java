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
import com.intellij.ui.components.JBLabel;
import com.intellij.ui.components.JBScrollPane;
import org.jetbrains.annotations.NotNull;

import javax.swing.ImageIcon;
import javax.swing.JComponent;
import javax.swing.JPanel;
import javax.swing.SwingUtilities;
import java.awt.BorderLayout;
import java.awt.Component;
import java.awt.KeyboardFocusManager;
import java.awt.event.HierarchyEvent;
import java.awt.event.HierarchyListener;
import java.awt.image.BufferedImage;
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
    private final JBLabel image = new JBLabel();
    private final JBLabel status = new JBLabel("等待预览");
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
        image.setVerticalAlignment(JBLabel.TOP);
        image.setHorizontalAlignment(JBLabel.LEFT);
        image.getAccessibleContext().setAccessibleName("PlantUML 图像预览");
        status.getAccessibleContext().setAccessibleName("PlantUML 预览状态");
        panel.add(status, BorderLayout.NORTH);
        panel.add(new JBScrollPane(image), BorderLayout.CENTER);
        panel.addHierarchyListener(hierarchy);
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

    /** 仅可见期间监听文档；重新显示时立即读取当前未保存内容。 */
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
            KeyboardFocusManager.getCurrentKeyboardFocusManager().addPropertyChangeListener("focusOwner", focusListener);
            service.request(this, revision, true);
        } else {
            document.removeDocumentListener(listener);
            KeyboardFocusManager.getCurrentKeyboardFocusManager().removePropertyChangeListener("focusOwner", focusListener);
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
    void publish(long expected, BufferedImage result, String error) {
        ApplicationManager.getApplication().assertIsDispatchThread();
        if (!accepts(expected)) {
            return;
        }
        if (result != null) {
            image.setIcon(new ImageIcon(result));
            hasImage = true;
            status.setText("预览已更新");
        } else {
            status.setText((hasImage ? "上次结果 · " : "") + error);
        }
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
        KeyboardFocusManager.getCurrentKeyboardFocusManager().removePropertyChangeListener("focusOwner", focusListener);
        sourceComponent = null;
        panel.removeHierarchyListener(hierarchy);
        service.hide(this);
        image.setIcon(null);
    }

    @Override
    public @NotNull JComponent getComponent() { return panel; }
    @Override
    public JComponent getPreferredFocusedComponent() { return panel; }
    @Override
    public @NotNull String getName() { return "PlantUML 预览"; }
    @Override
    public void setState(@NotNull FileEditorState state) { }
    @Override
    public boolean isModified() { return false; }
    @Override
    public boolean isValid() { return !disposed && file.isValid() && document != null; }
    @Override
    public VirtualFile getFile() { return file; }
    @Override
    public void addPropertyChangeListener(@NotNull PropertyChangeListener listener) {
        properties.addPropertyChangeListener(listener);
    }
    @Override
    public void removePropertyChangeListener(@NotNull PropertyChangeListener listener) {
        properties.removePropertyChangeListener(listener);
    }
}
