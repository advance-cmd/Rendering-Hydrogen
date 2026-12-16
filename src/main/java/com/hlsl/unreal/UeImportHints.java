package com.hlsl.unreal;

import com.intellij.codeInsight.hint.EditorHintListener;
import com.intellij.codeInsight.hint.HintUtil;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.application.ModalityState;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.fileEditor.FileDocumentManager;
import com.intellij.openapi.util.text.StringUtil;
import com.intellij.ui.HintHint;
import com.intellij.ui.LightweightHint;
import org.jetbrains.annotations.NotNull;

import java.util.regex.Pattern;

/**
 * Rider can treat a shader as C++ and offer a C++ header for an unrelated macro. Its auto-import
 * policy is per language, so replacing it would disable C++ assistance in regular source files.
 * Dismiss only the matching question hint, without editing the file or changing IDE settings.
 */
public final class UeImportHints implements EditorHintListener {
    private static final Pattern HEADER = Pattern.compile(
            "#\\s*include\\s*[\"<][^\"<>\\r\\n]{1,512}\\.(?:h|hh|hpp|hxx)[\">]", Pattern.CASE_INSENSITIVE);

    @Override public void hintShown(@NotNull Editor editor, @NotNull LightweightHint hint, int flags,
                                    @NotNull HintHint info) {
        var project = editor.getProject();
        if (project == null || project.isDisposed() || editor.isDisposed()) return;
        var file = FileDocumentManager.getInstance().getFile(editor.getDocument());
        if (!UeWorkspace.isShader(file) || !file.isInLocalFileSystem()) return;
        String label = HintUtil.getHintLabel(hint.getComponent());
        if (label == null || !label.contains("include")) return;
        int offset = editor.getCaretModel().getOffset();
        String name = UeContext.word(editor.getDocument().getImmutableCharSequence(), offset);
        if (!isHeaderQuestion(label, name)) return;
        var service = project.getServiceIfCreated(UeWorkspace.class);
        if (service == null) return;
        var view = service.get(file.toNioPath(), offset);
        if (!view.unconfirmed(name) && view.visibleConstant(name) == null) return;
        // The platform publishes hintShown immediately before the actual show() call.
        ApplicationManager.getApplication().invokeLater(() -> {
            if (!editor.isDisposed() && hint.isVisible()) hint.hide();
        }, ModalityState.current());
    }

    static boolean isHeaderQuestion(String label, String name) {
        if (name.isBlank() || name.length() > 256 || label.length() > 8192) return false;
        String plain = StringUtil.unescapeXmlEntities(label);
        if (!plain.contains("?") && !plain.contains("？") && !plain.contains("Alt+Enter")) return false;
        var header = HEADER.matcher(plain);
        return header.find() && Pattern.compile("(?<!\\w)" + Pattern.quote(name) + "(?!\\w)")
                .matcher(plain).region(0, header.start()).find();
    }
}
