package com.hlsl.unreal;

import com.hlsl.unreal.UeMetadata.Target;
import com.intellij.codeInsight.navigation.actions.GotoDeclarationHandler;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.fileEditor.OpenFileDescriptor;
import com.intellij.openapi.project.DumbAware;
import com.intellij.openapi.util.TextRange;
import com.intellij.openapi.vfs.LocalFileSystem;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiFile;
import com.intellij.psi.PsiManager;
import com.intellij.psi.impl.FakePsiElement;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

public final class UeNavigation implements GotoDeclarationHandler, DumbAware {
    @Override public PsiElement @Nullable [] getGotoDeclarationTargets(@Nullable PsiElement element,
                                                                        int offset, Editor editor) {
        if (element == null) return null;
        PsiFile file = element.getContainingFile();
        if (UeWorkspace.accepts(file)) return resolve(file, offset);
        if (file == null || file.getVirtualFile() == null || !file.getVirtualFile().isInLocalFileSystem()) return null;
        String ext = file.getVirtualFile().getExtension();
        if (!"cpp".equalsIgnoreCase(ext) && !"h".equalsIgnoreCase(ext) && !"inl".equalsIgnoreCase(ext)) return null;
        var workspace = file.getProject().getServiceIfCreated(UeWorkspace.class);
        if (workspace == null) return null;
        CharSequence text = file.getViewProvider().getContents();
        if (offset < 0 || offset >= text.length()) return null;
        int start = UeContext.wordStart(text, offset);
        if (start == 0 || text.charAt(start - 1) != '"') return null;
        String name = UeContext.word(text, offset);
        var defaults = workspace.defaultsAt(file.getVirtualFile().toNioPath(), name, start);
        return locations(file, name, defaults);
    }

    public static PsiElement @Nullable [] resolve(PsiFile file, int offset) {
        VirtualFile from = file.getOriginalFile().getVirtualFile();
        if (from == null || !from.isInLocalFileSystem()) return null;
        String text = file.getViewProvider().getContents().toString();
        if (offset < 0 || offset > text.length()) return null;
        boolean include = UeContext.includeAt(text, offset) != null;
        var context = include ? UeWorkspace.forInclude(file) : UeWorkspace.context(file, offset);
        return locations(file, include ? null : UeContext.word(text, offset),
                context.targets(from.toNioPath(), text, offset));
    }

    private static PsiElement @Nullable [] locations(PsiFile file, @Nullable String name, List<Target> targets) {
        List<PsiElement> results = new ArrayList<>();
        var manager = PsiManager.getInstance(file.getProject());
        for (Target target : targets) {
            VirtualFile vf = LocalFileSystem.getInstance().findFileByNioFile(target.path());
            if (vf == null) continue;
            PsiFile psi = manager.findFile(vf);
            if (psi == null || target.offset() > psi.getTextLength()) continue;
            if (name == null) results.add(psi);
            else {
                // Regeneration may race a VFS notification. A stale line is worse than no jump.
                if (!psi.getViewProvider().getContents().toString().startsWith(name, target.offset())) continue;
                results.add(new Location(psi, name, target));
            }
        }
        return results.isEmpty() ? null : results.toArray(PsiElement[]::new);
    }

    /** Native Rider PSI can represent an entire file or #if directive with one leaf. */
    private static final class Location extends FakePsiElement {
        private final PsiFile file;
        private final String name;
        private final Target target;

        Location(PsiFile file, String name, Target target) {
            this.file = file;
            this.name = name;
            this.target = target;
        }

        @Override public @NotNull PsiElement getParent() { return file; }
        @Override public @NotNull String getName() { return name; }
        @Override public String getText() { return name; }
        @Override public int getTextLength() { return name.length(); }
        @Override public int getTextOffset() { return target.offset(); }
        @Override public TextRange getTextRange() { return TextRange.from(target.offset(), name.length()); }
        @Override public String getPresentableText() { return name + " — " + target.label(); }
        @Override public String getLocationString() { return file.getName(); }
        @Override public boolean canNavigate() { return file.isValid(); }
        @Override public boolean canNavigateToSource() { return canNavigate(); }
        @Override public void navigate(boolean requestFocus) {
            new OpenFileDescriptor(file.getProject(), file.getVirtualFile(), target.offset()).navigate(requestFocus);
        }
    }
}
