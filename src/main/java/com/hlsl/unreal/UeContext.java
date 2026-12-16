package com.hlsl.unreal;

import com.hlsl.completion.HlslCompletionAnalysis;
import com.hlsl.completion.HlslCompletionAnalysis.Library;
import com.hlsl.completion.HlslIncludeIndex;
import com.hlsl.unreal.UeMetadata.*;
import com.intellij.openapi.util.TextRange;

import java.nio.file.Path;
import java.util.*;
import java.util.stream.Collectors;

/** Published as one snapshot after indexing. The current editor text is always parsed live. */
public final class UeContext {
    public final Library library = new Library();
    int low, high = Integer.MAX_VALUE;
    record Entry(String path, List<String> functions, boolean selected) {
        @Override public String toString() {
            return (selected ? "• " : "  ") + path
                    + (functions.isEmpty() ? " (inferred)" : " → " + String.join(", ", functions));
        }
    }
    final List<Entry> entries;
    final List<String> warnings;
    final List<Path> captures = new ArrayList<>();
    final Map<String, List<Path>> includes = new HashMap<>();
    public boolean indexing() { return warnings.contains(INDEXING); }
    static final String INDEXING = "Indexing shaders… Try again shortly.";
    public record ConstantInfo(HlslCompletionAnalysis.Constant constant, Path file, String path, boolean unconfirmed) {
        public String source() {
            return unconfirmed ? Origin.UNCONFIRMED.label + " · " + path : path;
        }
    }

    private final Map<String, ConstantInfo> visibleConstants = new LinkedHashMap<>();
    private final Map<String, List<ConstantInfo>> suggestions = new LinkedHashMap<>();
    private final Map<String, List<Target>> symbols = new LinkedHashMap<>();
    private final Map<String, List<Target>> macros = new LinkedHashMap<>();
    private final Map<String, List<Target>> cpp;

    UeContext(List<Entry> entries, List<String> warnings, Map<String, List<Target>> cpp) {
        this.entries = entries;
        this.warnings = warnings;
        this.cpp = cpp;
    }

    static UeContext empty(String warning) {
        return new UeContext(List.of(), List.of(warning), Map.of());
    }

    void add(Path path, Library exports, Origin origin) {
        library.merge(exports);
        for (var site : exports.sites()) {
            var sites = symbols.computeIfAbsent(site.key(), k -> new ArrayList<>());
            Target target = new Target(path, site.offset(), origin, "");
            if (origin == Origin.CAPTURE) sites.add(0, target);
            else sites.add(target);
        }
    }

    void constants(Path file, String path, List<HlslCompletionAnalysis.Constant> constants, boolean unconfirmed) {
        for (var constant : constants) {
            var info = new ConstantInfo(constant, file, path, unconfirmed);
            if (!unconfirmed) visibleConstants.put(constant.name(), info);
            else if (!symbols.containsKey(constant.name()) && !macros.containsKey(constant.name())) {
                suggestions.computeIfAbsent(constant.name(), key -> new ArrayList<>()).add(info);
            }
        }
    }

    public ConstantInfo visibleConstant(String name) { return visibleConstants.get(name); }

    public Collection<List<ConstantInfo>> suggestedConstants() { return suggestions.values(); }

    public boolean unconfirmed(String name) { return suggestions.containsKey(name); }

    void macro(Macro macro) {
        library.addMacro(macro.name());
        macros.computeIfAbsent(macro.name(), k -> new ArrayList<>()).add(macro.target());
    }

    public Set<String> macroNames() {
        Set<String> names = new LinkedHashSet<>(macros.keySet());
        names.addAll(cpp.keySet());
        return names;
    }
    public List<Path> include(String path) { return includes.getOrDefault(path, List.of()); }

    public HlslCompletionAnalysis.Declaration documentation(String name) {
        if (macros.containsKey(name) || cpp.containsKey(name)) {
            return new HlslCompletionAnalysis.Declaration(name, HlslCompletionAnalysis.Kind.MACRO, hint(name), name);
        }
        ConstantInfo constant = visibleConstants.get(name);
        if (constant == null && unconfirmed(name)) constant = suggestions.get(name).get(0);
        if (constant != null) {
            return new HlslCompletionAnalysis.Declaration(name, HlslCompletionAnalysis.Kind.VARIABLE,
                    constant.source(), constant.constant().declaration());
        }
        var signatures = library.signatures(name);
        if (signatures.isEmpty()) return null;
        String label = signatures.stream().map(s -> s.returnType() + " " + s.label()).collect(Collectors.joining("\n"));
        return new HlslCompletionAnalysis.Declaration(name, HlslCompletionAnalysis.Kind.FUNCTION, hint(name), label);
    }

    public String hint(String name) {
        if (macros.containsKey(name) || cpp.containsKey(name)) {
            return macroTargets(name).stream().map(Target::label).distinct().limit(4).collect(Collectors.joining(" · "));
        }
        if (visibleConstants.containsKey(name)) return visibleConstants.get(name).source();
        if (unconfirmed(name)) return suggestions.get(name).get(0).source();
        List<Target> sites = symbols.get(name);
        if (sites == null || sites.isEmpty()) return "";
        Target first = sites.get(0);
        return first.path().getFileName() + (first.origin() == Origin.SOURCE ? "" : " · " + first.origin().label);
    }

    List<Target> defaultsAt(Path file, String name, int start) {
        // Only the string argument of an indexed call owns this reverse link.
        boolean registered = cpp.getOrDefault(name, List.of()).stream()
                .anyMatch(site -> site.offset() == start && file.equals(site.path()));
        if (!registered) return List.of();
        return macros.getOrDefault(name, List.of()).stream().filter(t -> t.origin() == Origin.DEFAULT).toList();
    }

    private List<Target> macroTargets(String name) {
        List<Target> result = new ArrayList<>(macros.getOrDefault(name, List.of()));
        result.addAll(cpp.getOrDefault(name, List.of()));
        result.sort(Comparator.comparingInt(t -> switch (t.origin()) {
            case CAPTURE -> 0;
            case DEFAULT, DEFINE -> 1;
            case CPP -> 2;
            default -> 3;
        }));
        return result;
    }

    public static int wordStart(CharSequence text, int offset) {
        int start = Math.min(offset, text.length());
        while (start > 0 && Character.isJavaIdentifierPart(text.charAt(start - 1))) start--;
        return start;
    }

    static String word(CharSequence text, int offset) {
        int start = wordStart(text, offset);
        int end = start;
        while (end < text.length() && Character.isJavaIdentifierPart(text.charAt(end))) end++;
        return text.subSequence(start, end).toString();
    }

    static String includeAt(String text, int offset) {
        int start = text.lastIndexOf('\n', offset - 1) + 1;
        int end = text.indexOf('\n', offset);
        String line = text.substring(start, end == -1 ? text.length() : end);
        String directive = line.stripLeading();
        TextRange range = HlslIncludeIndex.includePathRange(directive);
        return range != null && range.containsOffset(offset - start - line.length() + directive.length())
                ? range.substring(directive) : null;
    }

    List<Target> targets(Path file, String text, int offset) {
        if (offset < 0 || offset > text.length()) return List.of();
        String path = includeAt(text, offset);
        if (path != null) return include(path).stream().map(p -> new Target(p, 0, Origin.SOURCE, "")).toList();
        String name = word(text, offset);
        if (name.isBlank()) return List.of();
        int start = wordStart(text, offset);
        String key = HlslCompletionAnalysis.referenceKey(text, start, name, library);
        if (key == null) return List.of();
        List<Target> result = new ArrayList<>();
        if (key.equals(name)) result.addAll(macroTargets(name));
        if (result.isEmpty()) {
            for (var site : Library.read(text).sites()) {
                if (site.key().equals(key) && site.offset() != start) {
                    result.add(new Target(file, site.offset(), Origin.SOURCE, ""));
                }
            }
            if (result.isEmpty()) result.addAll(symbols.getOrDefault(key, List.of()));
            if (result.isEmpty() && key.equals(name)) {
                for (var candidate : suggestions.getOrDefault(name, List.of())) {
                    result.add(new Target(candidate.file(), candidate.constant().offset(), Origin.UNCONFIRMED, ""));
                }
            }
        }
        return result.stream().filter(t -> !t.path().equals(file) || t.offset() != start).distinct().toList();
    }
}
