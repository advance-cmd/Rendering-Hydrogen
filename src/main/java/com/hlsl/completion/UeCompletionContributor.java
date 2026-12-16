package com.hlsl.completion;

import com.hlsl.completion.HlslCompletionAnalysis.*;
import com.hlsl.lexer.HlslLexer;
import com.hlsl.unreal.UeContext;
import com.hlsl.unreal.UeWorkspace;
import com.intellij.codeInsight.completion.*;
import com.intellij.codeInsight.lookup.AutoCompletionPolicy;
import com.intellij.codeInsight.lookup.LookupElementBuilder;
import com.intellij.icons.AllIcons;
import com.intellij.openapi.project.DumbAware;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiFile;
import org.jetbrains.annotations.NotNull;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/** Add results before Rider's protocol contributor without stopping the native providers. */
public final class UeCompletionContributor extends CompletionContributor implements DumbAware {
    private static final Pattern CONDITION = Pattern.compile("\\h*#\\h*(?:if|ifdef|ifndef|elif|undef)\\b[^/\"\\n]*");

    @Override public boolean invokeAutoPopup(@NotNull PsiElement position, char c) {
        return (c == '.' || c == '_' || Character.isLetter(c)) && UeWorkspace.accepts(position.getContainingFile());
    }

    @Override public void fillCompletionVariants(@NotNull CompletionParameters parameters,
                                                  @NotNull CompletionResultSet result) {
        PsiFile file = parameters.getOriginalFile();
        if (!UeWorkspace.accepts(file) || parameters.getCompletionType() != CompletionType.BASIC) return;
        CharSequence source = parameters.getEditor().getDocument().getImmutableCharSequence();
        int offset = parameters.getOffset();
        if (offset > source.length()) return;
        String prefix = source.subSequence(UeContext.wordStart(source, offset), offset).toString();
        var matcher = new HlslCompletionContributor.CaseInsensitivePrefixMatcher(prefix);
        var lookup = result.withPrefixMatcher(matcher);
        UeContext context = UeWorkspace.context(file, offset);
        if (context.indexing()) lookup.addLookupAdvertisement("Rendering - Hydrogen is indexing UE shaders…");
        int line = offset;
        while (line > 0 && source.charAt(line - 1) != '\n') line--;
        if (CONDITION.matcher(source.subSequence(line, offset)).matches()) {
            for (String name : context.macroNames()) {
                if (matcher.prefixMatches(name)) lookup.addElement(macro(name, context));
            }
            return;
        }

        Result analysis = HlslCompletionAnalysis.analyze(source, offset, List.of(), context.library);
        if (analysis.context() == Context.SUPPRESSED) return;
        if (analysis.context() == Context.SEMANTIC) {
            for (String name : HlslLexer.getSemantics()) lookup.addElement(LookupElementBuilder.create(name));
            return;
        }
        Set<String> offered = new HashSet<>();
        Set<String> shaderConstants = new HashSet<>();
        for (Candidate candidate : analysis.candidates()) {
            String name = candidate.name();
            if (!matcher.prefixMatches(name)) continue;
            offered.add(name);
            var constant = context.visibleConstant(name);
            if (constant != null && candidate.kind() == Kind.VARIABLE && candidate.type().equals(constant.constant().type())) {
                shaderConstants.add(name);
                lookup.addElement(constantItem(constant));
                continue;
            }
            if (candidate.kind() == Kind.MACRO) {
                lookup.addElement(macro(name, context));
                continue;
            }
            Set<Signature> signatures = analysis.functions().getOrDefault(name, Set.of());
            if (candidate.kind() == Kind.FUNCTION && !signatures.isEmpty()) {
                for (Signature signature : signatures) {
                    var item = LookupElementBuilder.create(signature, name).withIcon(AllIcons.Nodes.Method)
                            .withTypeText(signature.returnType(), true)
                            .withTailText(signature.label().substring(name.length()), false)
                            .withInsertHandler(HlslCompletionContributor.PAREN_INSERT);
                    String hint = context.hint(name);
                    if (!hint.isBlank()) item = item.appendTailText("  " + hint, true);
                    lookup.addElement(item);
                }
                continue;
            }
            var item = LookupElementBuilder.create(name).withTypeText(candidate.type(), true);
            switch (candidate.kind()) {
                case TYPE -> item = item.withIcon(AllIcons.Nodes.Class);
                case FIELD -> item = item.withIcon(AllIcons.Nodes.Field);
                case FUNCTION -> item = item.withIcon(AllIcons.Nodes.Method).withTailText("()", true)
                        .withInsertHandler(HlslCompletionContributor.PAREN_INSERT);
                default -> item = item.withIcon(AllIcons.Nodes.Variable);
            }
            lookup.addElement(item);
        }
        if (analysis.context() == Context.CODE && !prefix.isEmpty()) {
            for (var group : context.suggestedConstants()) {
                String name = group.get(0).constant().name();
                if (!offered.contains(name) && matcher.prefixMatches(name)) {
                    shaderConstants.add(name);
                    for (var suggestion : group) lookup.addElement(constantItem(suggestion));
                }
            }
        }
        // Another provider may attach a C++ auto-import handler to the same spelling. Keep unrelated
        // native candidates, but let only the HLSL item handle insertion of a known shader constant.
        if (!shaderConstants.isEmpty() && !prefix.isEmpty() && file.getLanguage().getID().equals("C++")) {
            result.runRemainingContributors(parameters, next -> {
                if (!shaderConstants.contains(next.getLookupElement().getLookupString())) result.passResult(next);
            });
        }
    }

    private static com.intellij.codeInsight.lookup.LookupElement constantItem(UeContext.ConstantInfo info) {
        var constant = info.constant();
        var item = LookupElementBuilder.create(info, constant.name()).withIcon(AllIcons.Nodes.Constant)
                .withTypeText(constant.type(), true)
                .withTailText("  " + info.source(), info.unconfirmed())
                .appendTailText("  " + constant.declaration(), true);
        // Tab/Enter only inserts the bare name. Never auto-import a header or silently choose a candidate.
        return AutoCompletionPolicy.NEVER_AUTOCOMPLETE.applyPolicy(item);
    }

    private static LookupElementBuilder macro(String name, UeContext context) {
        return LookupElementBuilder.create(name).withIcon(AllIcons.Nodes.Constant)
                .withTypeText("macro", true).withTailText("  " + context.hint(name), true);
    }
}
