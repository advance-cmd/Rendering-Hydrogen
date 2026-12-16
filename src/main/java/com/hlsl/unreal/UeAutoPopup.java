package com.hlsl.unreal;

import com.intellij.codeInsight.AutoPopupController;
import com.intellij.codeInsight.CodeInsightSettings;
import com.intellij.codeInsight.editorActions.TypedHandlerDelegate;
import com.intellij.codeInsight.lookup.LookupManager;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.application.ModalityState;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.project.Project;
import com.intellij.psi.PsiFile;
import org.jetbrains.annotations.NotNull;

/**
 * Rider can stop the normal platform auto-popup chain in C++ editors when there are no backend
 * suggestions. Schedule a normal basic lookup for shader prefixes, including outside solution roots.
 */
public final class UeAutoPopup extends TypedHandlerDelegate {
    @Override public @NotNull Result checkAutoPopup(char c, @NotNull Project project, @NotNull Editor editor,
                                                    @NotNull PsiFile file) {
        if (!(c == '.' || c == '_' || Character.isLetter(c)) || !UeWorkspace.accepts(file)
                || !CodeInsightSettings.getInstance().AUTO_POPUP_COMPLETION_LOOKUP
                || editor.isViewer() || editor.isDisposed() || editor.getCaretModel().getCaretCount() != 1) {
            return Result.CONTINUE;
        }
        var vf = file.getOriginalFile().getVirtualFile();
        if (vf == null || !vf.isInLocalFileSystem()) return Result.CONTINUE;
        int offset = editor.getSelectionModel().getSelectionStart();
        var modality = ModalityState.current();
        var workspace = project.getService(UeWorkspace.class);
        workspace.afterIndex(vf.toNioPath(), offset, () ->
                ApplicationManager.getApplication().invokeLater(() -> {
                    if (project.isDisposed() || editor.isDisposed() || !editor.getContentComponent().isShowing()
                            || editor.getCaretModel().getOffset() != offset + 1
                            || editor.getDocument().getCharsSequence().charAt(offset) != c
                            || LookupManager.getActiveLookup(editor) != null) return;
                    AutoPopupController.getInstance(project).scheduleAutoPopup(editor);
                }, modality));
        // Let Rider continue its native typing and completion processing.
        return Result.CONTINUE;
    }
}
