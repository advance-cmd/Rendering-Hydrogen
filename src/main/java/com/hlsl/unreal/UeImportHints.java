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
import com.intellij.util.ui.UIUtil;
import com.intellij.util.ui.update.UiNotifyConnector;
import org.jetbrains.annotations.NotNull;

import javax.swing.JEditorPane;
import javax.swing.text.BadLocationException;

import java.util.regex.Pattern;

/**
 * Rider can treat a shader as C++ and offer a C++ header for an unrelated macro. Its auto-import
 * policy is per language, so replacing it would disable C++ assistance in regular source files.
 * Dismiss only the matching question hint, without editing the file or changing IDE settings.
 */
public final class UeImportHints implements EditorHintListener {
    private static final Pattern QUOTED_NAME = Pattern.compile("[\"'‘“]([A-Za-z_]\\w{0,255})[\"'’”]");
    // The IDE's HTML document can wrap the path onto another line, including inside a token.
    private static final Pattern FORMATTING = Pattern.compile("[\\p{Cf}\\p{Z}\\s]+");
    private static final Pattern HEADER = Pattern.compile("\\.(?:hpp|hxx|hh|h)(?![.\\w])", Pattern.CASE_INSENSITIVE);

    @Override public void hintShown(@NotNull Editor editor, @NotNull LightweightHint hint, int flags,
                                    @NotNull HintHint info) {
        var project = editor.getProject();
        if (project == null || project.isDisposed() || editor.isDisposed()) return;
        var file = FileDocumentManager.getInstance().getFile(editor.getDocument());
        if (!UeWorkspace.isShader(file) || !file.isInLocalFileSystem()) return;
        String label = HintUtil.getHintLabel(hint.getComponent());
        if (label == null || !label.contains("include")) return;
        // HintLabel.getText() serializes Swing HTML. The visible text can use localized quotes,
        // non-breaking spaces and inline styles that do not round-trip through that serialization.
        var pane = UIUtil.findComponentOfType(hint.getComponent(), JEditorPane.class);
        if (pane != null) {
            var document = pane.getDocument();
            if (document.getLength() > 8192) return;
            try {
                label = document.getText(0, document.getLength());
            } catch (BadLocationException ignored) {
                return;
            }
        }
        // The backend may ask about a nearby symbol, even on a different line from the caret.
        int offset = editor.getCaretModel().getOffset();
        CharSequence source = editor.getDocument().getImmutableCharSequence();
        String atCaret = UeContext.word(source, offset);
        var quoted = QUOTED_NAME.matcher(label);
        String name = quoted.find() ? quoted.group(1) : atCaret;
        if (!isHeaderQuestion(label, name)) return;
        if (!name.equals(atCaret)) {
            offset = com.intellij.util.text.CharArrayUtil.indexOf(source, name, 0);
            if (offset < 0) return;
        }
        var modality = ModalityState.current();
        project.getService(UeWorkspace.class).checkImport(file.toNioPath(), offset, view -> {
            if (view.unconfirmed(name) || view.visibleConstant(name) != null) dismiss(editor, hint, modality);
        });
    }

    private static void dismiss(Editor editor, LightweightHint hint, ModalityState modality) {
        // The platform publishes hintShown immediately before the actual show() call.
        Runnable dismiss = () -> {
            if (!editor.isDisposed() && hint.isVisible()) hint.hide();
        };
        ApplicationManager.getApplication().invokeLater(() -> {
            if (editor.isDisposed()) return;
            if (hint.isVisible()) dismiss.run();
            else UiNotifyConnector.doWhenFirstShown(hint.getComponent(),
                    () -> ApplicationManager.getApplication().invokeLater(dismiss, ModalityState.current()));
        }, modality);
    }

    static boolean isHeaderQuestion(String label, String name) {
        if (name.isBlank() || name.length() > 256 || label.length() > 8192) return false;
        String plain = StringUtil.unescapeXmlEntities(label).replace('\u00a0', ' ');
        if (!plain.contains("?") && !plain.contains("？") && !plain.contains("Alt+Enter")) return false;
        int include = plain.indexOf("include");
        if (include < 0) return false;
        String path = FORMATTING.matcher(plain.substring(include + "include".length())).replaceAll("");
        return HEADER.matcher(path).find() && Pattern.compile("(?<!\\w)" + Pattern.quote(name) + "(?!\\w)")
                .matcher(plain).region(0, include).find();
    }
}
