package com.hlsl.unreal;

import com.hlsl.completion.HlslCompletionAnalysis;
import com.hlsl.parameterinfo.HlslParameterInfoHandler;
import com.intellij.openapi.actionSystem.*;
import com.intellij.openapi.fileEditor.OpenFileDescriptor;
import com.intellij.openapi.options.ShowSettingsUtil;
import com.intellij.openapi.project.DumbAwareAction;
import com.intellij.openapi.ui.popup.JBPopupFactory;
import com.intellij.openapi.vfs.LocalFileSystem;
import org.jetbrains.annotations.NotNull;

import java.util.ArrayList;
import java.util.List;

/** Explicit alternative when the Rider backend owns the active keymap action. */
public final class UeContextAction extends DumbAwareAction {
    private record Item(String text, Runnable run) {
        @Override public String toString() { return text; }
    }

    @Override public @NotNull ActionUpdateThread getActionUpdateThread() { return ActionUpdateThread.BGT; }

    @Override public void update(@NotNull AnActionEvent e) {
        e.getPresentation().setEnabledAndVisible(e.getProject() != null && e.getData(CommonDataKeys.EDITOR) != null
                && UeWorkspace.isShader(e.getData(CommonDataKeys.VIRTUAL_FILE)));
    }

    @Override public void actionPerformed(@NotNull AnActionEvent e) {
        var project = e.getProject();
        var editor = e.getData(CommonDataKeys.EDITOR);
        var file = e.getData(CommonDataKeys.PSI_FILE);
        if (project == null || editor == null || file == null || !UeWorkspace.accepts(file)) return;
        var vf = file.getVirtualFile();
        if (vf == null || !vf.isInLocalFileSystem()) return;
        int offset = editor.getCaretModel().getOffset();
        var items = new ArrayList<Item>();
        String text = editor.getDocument().getText();
        var context = UeContext.includeAt(text, offset) != null
                ? UeWorkspace.forInclude(file) : UeWorkspace.context(file, offset);
        String name = UeContext.word(text, offset);
        var call = HlslCompletionAnalysis.callAt(text, offset, List.of(), context.library);
        if (call != null) {
            for (var signature : call.signatures()) {
                items.add(new Item(signature.returnType() + " " + signature.label(),
                        () -> HlslParameterInfoHandler.showAt(project, editor, file)));
            }
        }
        for (var target : context.targets(vf.toNioPath(), text, offset)) {
            items.add(new Item("Go to " + target.path().getFileName() + "   " + target.label(), () -> {
                var destination = LocalFileSystem.getInstance().findFileByNioFile(target.path());
                if (destination != null) new OpenFileDescriptor(project, destination, target.offset()).navigate(true);
            }));
        }
        Runnable configure = () -> ShowSettingsUtil.getInstance().showSettingsDialog(project, UeConfigurable.class);
        items.add(new Item("Configure Unreal Engine…", configure));
        items.add(new Item("Rebuild shader index", () -> project.getService(UeWorkspace.class).refresh(true)));
        var settings = project.getService(UeSettings.class);
        var current = settings.getState();
        java.util.function.BiConsumer<String, String> pin = (entry, capture) -> {
            var options = settings.copy();
            options.entry = entry;
            options.capture = capture;
            settings.loadState(options);
            project.getService(UeWorkspace.class).refresh(true);
        };
        if (!current.entry.isBlank() || !current.capture.isBlank()) {
            items.add(new Item("Clear pinned entry and capture", () -> pin.accept("", "")));
        }
        for (String warning : context.warnings) items.add(new Item(warning, configure));
        for (var entry : context.entries) {
            items.add(new Item("Pin entry  " + entry, () -> pin.accept(entry.path(), "")));
        }
        for (var capture : context.captures) {
            var path = capture.subpath(Math.max(0, capture.getNameCount() - 6), capture.getNameCount());
            String label = capture.toString().equals(current.capture) ? "Selected capture: " : "Pin capture: ";
            items.add(new Item(label + path, () -> pin.accept("", capture.toString())));
        }
        JBPopupFactory.getInstance().createPopupChooserBuilder(items)
                .setTitle("Rendering - Hydrogen   " + name)
                .setItemChosenCallback(item -> item.run().run())
                .createPopup().showInBestPositionFor(editor);
    }
}
