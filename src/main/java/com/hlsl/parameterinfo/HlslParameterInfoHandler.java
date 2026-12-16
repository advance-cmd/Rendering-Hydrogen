package com.hlsl.parameterinfo;

import com.hlsl.HlslLanguage;
import com.hlsl.unreal.UeWorkspace;
import com.hlsl.completion.HlslCompletionAnalysis;
import com.hlsl.completion.HlslIncludeIndex;
import com.intellij.codeInsight.hint.ShowParameterInfoHandler;
import com.intellij.lang.parameterInfo.CreateParameterInfoContext;
import com.intellij.lang.parameterInfo.ParameterInfoContext;
import com.intellij.lang.parameterInfo.ParameterInfoHandler;
import com.intellij.lang.parameterInfo.ParameterInfoUIContext;
import com.intellij.lang.parameterInfo.UpdateParameterInfoContext;
import com.intellij.openapi.editor.Document;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.TextRange;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.psi.PsiDocumentManager;
import com.intellij.psi.PsiFile;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.List;

/**
 * Shows the parameter list of the function being called and highlights the argument under the caret.
 *
 * <p>The file is read as text through {@link HlslCompletionAnalysis}, which already locates calls and
 * declarations, so this handler needs no PSI structure of its own.</p>
 */
public final class HlslParameterInfoHandler
        implements ParameterInfoHandler<PsiFile, HlslCompletionAnalysis.Signature> {

    @Override
    public @Nullable PsiFile findElementForParameterInfo(@NotNull CreateParameterInfoContext context) {
        HlslCompletionAnalysis.CallInfo call = callAt(context);
        if (call == null) return null;
        context.setItemsToShow(call.signatures().toArray());
        return context.getFile();
    }

    @Override
    public void showParameterInfo(@NotNull PsiFile element, @NotNull CreateParameterInfoContext context) {
        context.showHint(element, context.getOffset(), this);
    }

    @Override
    public @Nullable PsiFile findElementForUpdatingParameterInfo(@NotNull UpdateParameterInfoContext context) {
        return callAt(context) == null ? null : context.getFile();
    }

    @Override
    public void updateParameterInfo(@NotNull PsiFile file, @NotNull UpdateParameterInfoContext context) {
        HlslCompletionAnalysis.CallInfo call = callAt(context);
        if (call == null) {
            context.removeHint();
            return;
        }
        context.setParameterOwner(file);
        context.setCurrentParameter(call.parameterIndex());
    }

    @Override
    public void updateUI(@NotNull HlslCompletionAnalysis.Signature signature,
                         @NotNull ParameterInfoUIContext context) {
        String label = signature.label();
        int index = context.getCurrentParameterIndex();
        boolean noArguments = index == 0 && signature.parameters().isEmpty();
        if (noArguments) {
            context.setUIComponentEnabled(true);
            context.setupUIComponentPresentation(label, 0, 0, false, false, true,
                    context.getDefaultParameterColor());
            return;
        }
        if (index < 0 || index >= signature.parameters().size()) {
            // More arguments than this overload accepts: the signature is shown as unusable.
            context.setUIComponentEnabled(false);
            context.setupUIComponentPresentation(label, 0, 0, false, false, true,
                    context.getDefaultParameterColor());
            return;
        }
        TextRange range = signature.parameterRange(index);
        context.setUIComponentEnabled(true);
        context.setupUIComponentPresentation(label, range.getStartOffset(), range.getEndOffset(), false, false,
                false, context.getDefaultParameterColor());
    }

    /** Several overloads can match one name, so the popup lets the user step through them. */
    @Override
    public boolean supportsOverloadSwitching() {
        return true;
    }

    /**
     * Shows the parameter popup at the caret. Both entry points — typing an argument list and completing a
     * function name, which inserts the parentheses without typing a character — go through here, so the
     * language guard and the platform call live in one place.
     *
     * @return true when the popup was requested
     */
    public static boolean showAt(@Nullable Project project, @Nullable Editor editor, @Nullable PsiFile file) {
        if (project == null || editor == null || editor.isDisposed() || file == null) return false;
        if (file.getLanguage() != HlslLanguage.INSTANCE && !UeWorkspace.accepts(file)) return false;
        ShowParameterInfoHandler.invoke(project, editor, file, editor.getCaretModel().getOffset(), null, false);
        return true;
    }

    @Override
    public boolean tracksParameterIndex() {
        return true;
    }

    private static HlslCompletionAnalysis.CallInfo callAt(ParameterInfoContext context) {
        PsiFile file = context.getFile();
        if (file.getLanguage() != HlslLanguage.INSTANCE && !UeWorkspace.accepts(file)) return null;
        Document document = PsiDocumentManager.getInstance(file.getProject()).getDocument(file);
        if (document == null) return null;
        CharSequence text = document.getImmutableCharSequence();
        if (UeWorkspace.accepts(file)) {
            return HlslCompletionAnalysis.callAt(text, context.getOffset(), List.of(),
                    UeWorkspace.context(file, context.getOffset()).library);
        }
        return HlslCompletionAnalysis.callAt(text, context.getOffset(), includeSources(file, text));
    }

    private static List<CharSequence> includeSources(PsiFile file, CharSequence text) {
        VirtualFile virtualFile = file.getVirtualFile();
        if (virtualFile == null) return List.of();
        HlslIncludeIndex index = file.getProject().getService(HlslIncludeIndex.class);
        // A callee is often declared by an included helper, or by the shader that includes this one, exactly
        // as for completion.
        return index == null ? List.of() : index.collectVisibleSources(virtualFile, text);
    }
}
