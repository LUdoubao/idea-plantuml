package com.github.ideaplantuml;

import com.intellij.openapi.fileEditor.FileEditor;
import com.intellij.openapi.fileEditor.FileEditorPolicy;
import com.intellij.openapi.fileEditor.FileEditorProvider;
import com.intellij.openapi.fileEditor.TextEditor;
import com.intellij.openapi.fileEditor.TextEditorWithPreview;
import com.intellij.openapi.fileEditor.TextEditorWithPreviewProvider;
import com.intellij.openapi.fileEditor.impl.text.TextEditorProvider;
import com.intellij.openapi.project.DumbAware;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.vfs.VirtualFile;
import org.jetbrains.annotations.NotNull;

/** 复用平台分栏编辑器，仅将有效的 puml 文本文件委托给实时预览。 */
public final class PumlEditorProvider extends TextEditorWithPreviewProvider implements DumbAware {
    public PumlEditorProvider() {
        super(new PreviewProvider());
    }

    /** 扩展名不区分大小写，文本能力仍由原生提供器判定。 */
    @Override
    public boolean accept(@NotNull Project project, @NotNull VirtualFile file) {
        return file.isValid() && "puml".equalsIgnoreCase(file.getExtension())
                && TextEditorProvider.getInstance().accept(project, file);
    }

    /** 默认显示源码和预览，保留平台提供的布局切换动作。 */
    @Override
    protected FileEditor createSplitEditor(@NotNull TextEditor editor, @NotNull FileEditor preview) {
        ((PumlPreviewEditor) preview).bindSource(editor.getComponent());
        return new TextEditorWithPreview(editor, preview, "PlantUML",
                TextEditorWithPreview.Layout.SHOW_EDITOR_AND_PREVIEW);
    }

    @Override
    public @NotNull String getEditorTypeId() {
        return "plantuml-live-split";
    }

    /** 预览提供器仅负责创建，文档监听和生命周期由预览实例持有。 */
    private static final class PreviewProvider implements FileEditorProvider, DumbAware {
        @Override
        public boolean accept(@NotNull Project project, @NotNull VirtualFile file) {
            return file.isValid() && "puml".equalsIgnoreCase(file.getExtension());
        }

        @Override
        public @NotNull FileEditor createEditor(@NotNull Project project, @NotNull VirtualFile file) {
            return new PumlPreviewEditor(project, file);
        }

        @Override
        public @NotNull String getEditorTypeId() {
            return "plantuml-live-preview";
        }

        @Override
        public @NotNull FileEditorPolicy getPolicy() {
            return FileEditorPolicy.HIDE_DEFAULT_EDITOR;
        }
    }
}
