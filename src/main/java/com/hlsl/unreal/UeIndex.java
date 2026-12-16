package com.hlsl.unreal;

import com.hlsl.completion.HlslCompletionAnalysis.Constant;
import com.hlsl.completion.HlslCompletionAnalysis.Library;
import com.hlsl.completion.HlslIncludeIndex.Include;
import com.hlsl.unreal.UeMetadata.*;
import com.intellij.openapi.progress.ProgressManager;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;

/**
 * Single-worker, per-project include graph. Scan directives once, then parse exports only in the
 * prefix of a compilation that actually reaches the editor. Never index engine Content or Binaries.
 */
final class UeIndex {
    private static final int MAX_SHADERS = 6000;
    private static final int MAX_CPP = 2500;
    private static final int MAX_CAPTURES = 64;
    private static final int MAX_FILE_SIZE = 4 * 1024 * 1024;
    private static final int MAX_TOTAL_BYTES = 192 * 1024 * 1024;
    private static final int MAX_ENTRIES = 32;
    private final UePaths paths;
    private final UeSettings.Options options;
    private final Map<Path, String> overlays;
    private final BooleanSupplier cancelled;
    private final Set<Path> watched = new HashSet<>();
    private final Map<Path, Source> sources = new LinkedHashMap<>();
    private final Map<Path, List<Path>> parents = new HashMap<>();
    private final Map<Path, List<Registration>> registrations = new HashMap<>();
    private final Map<String, List<Target>> cpp = new LinkedHashMap<>();
    private final List<Capture> captures = new ArrayList<>();
    private long bytes;
    private int skipped;

    private record Edge(Path target, int offset) { }

    private static final class Source {
        final String text;
        final Shader metadata;
        final List<Edge> edges = new ArrayList<>();
        Library exports;
        List<Constant> constants;

        List<Constant> constants() {
            if (constants == null) {
                if (!text.contains("const")) constants = List.of();
                else constants = (exports == null ? Library.read(text) : exports).constants();
            }
            return constants;
        }

        Source(Path path, String text) {
            this.text = text;
            metadata = UeMetadata.shader(path, text);
        }

        Library exports(int limit) {
            if (limit < text.length()) return Library.read(text.substring(0, limit));
            if (exports == null) exports = Library.read(text);
            return exports;
        }
    }

    UeIndex(Path file, Path base, UeSettings.Options options, Map<Path, String> overlays,
            BooleanSupplier cancelled) {
        this.options = options;
        this.overlays = new HashMap<>(overlays);
        this.cancelled = cancelled;
        paths = new UePaths(file, base, options);
        watched.add(file);
        if (paths.project != null) {
            watched.add(paths.project.resolve("Intermediate/ProjectFiles/UE5.vcxproj"));
            watched.add(paths.project.resolve("Intermediate/ShaderAutogen"));
        }
        addShader(file);
        if (paths.material != null) {
            watched.add(paths.material);
            addShader(paths.material);
            if (!sources.containsKey(paths.material)) paths.warnings.add("Generated material missing. Using template if present.");
        }
        for (Path dir : paths.autogen) scanShaders(dir);
        for (Path dir : paths.roots.values()) scanShaders(dir);
        rebuildEdges();
        if (paths.project != null) scanCpp(paths.project.resolve("Source"));
        if (paths.engine != null) {
            Path runtime = paths.engine.resolve("Source/Runtime");
            scanCpp(runtime.resolve("Engine/Private/Materials"));
            scanCpp(runtime.resolve("Renderer/Private"));
            scanCpp(runtime.resolve("RenderCore/Private"));
        }
        for (var root : paths.roots.entrySet()) {
            Path parent = root.getValue().getParent();
            if (parent != null && root.getKey().startsWith("/Plugin/")) scanCpp(parent.resolve("Source"));
        }
        if (!options.capture.isBlank()) {
            Path path = UePaths.path(options.capture);
            watched.add(path);
            String text = read(path);
            if (text != null) captures.add(UeMetadata.capture(path, text, true));
            if (text == null || captures.get(0).macros().isEmpty()) paths.warnings.add("No readable UE define header in selected capture.");
        } else if (paths.project != null) {
            Path dir = paths.project.resolve("Saved/ShaderDebugInfo");
            for (Path path : files(dir, Set.of("usf"), MAX_CAPTURES)) {
                if (!options.platform.isBlank() && !dir.relativize(path).getName(0).toString().equalsIgnoreCase(options.platform)) continue;
                String text = read(path);
                if (text != null) captures.add(UeMetadata.capture(path, text, false));
            }
        }
        this.overlays.clear();
        if (skipped > 0) paths.warnings.add(skipped + " files skipped (missing, unreadable or size limit).");
    }

    private void rebuildEdges() {
        parents.clear();
        for (var entry : sources.entrySet()) {
            check();
            entry.getValue().edges.clear();
            for (Include directive : entry.getValue().metadata.includes()) {
                for (Path target : paths.resolve(entry.getKey(), directive.path(), sources.keySet())) {
                    entry.getValue().edges.add(new Edge(target, directive.offset()));
                    parents.computeIfAbsent(target, k -> new ArrayList<>()).add(entry.getKey());
                }
            }
        }
    }

    boolean update(Set<Path> dirty, Map<Path, String> documents) {
        if (!sources.keySet().containsAll(dirty)) return false;
        overlays.clear();
        overlays.putAll(documents);
        bytes = 0;
        boolean graphChanged = false;
        for (Path file : dirty) {
            String text = read(file);
            if (text == null) return false;
            var replacement = new Source(file, text);
            Source previous = sources.put(file, replacement);
            if (!previous.metadata.includes().equals(replacement.metadata.includes())) graphChanged = true;
            else replacement.edges.addAll(previous.edges);
        }
        overlays.clear();
        if (graphChanged) rebuildEdges();
        return true;
    }

    Set<Path> watched() { return Set.copyOf(watched); }

    boolean contains(Path path) { return sources.containsKey(path); }

    private void check() {
        ProgressManager.checkCanceled();
        if (cancelled.getAsBoolean()) throw new java.util.concurrent.CancellationException();
    }

    private List<Path> files(Path folder, Set<String> extensions, int limit) {
        watched.add(folder);
        if (!Files.isDirectory(folder)) return List.of();
        try (Stream<Path> stream = Files.walk(folder, 14)) {
            List<Path> files = stream.peek(p -> check()).limit(24000).filter(p -> {
                String name = p.getFileName().toString();
                return extensions.contains(name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT))
                        && Files.isRegularFile(p);
            }).sorted().limit(limit + 1L).toList();
            if (files.size() <= limit) return files;
            paths.warnings.add("File limit reached in " + folder);
            return files.subList(0, limit);
        } catch (IOException | UncheckedIOException ex) {
            paths.warnings.add("Cannot scan " + folder);
            return List.of();
        }
    }

    private String read(Path path) {
        check();
        try {
            String overlay = overlays.get(path);
            long size = overlay != null ? overlay.length() * 2L : Files.size(path);
            if (size <= MAX_FILE_SIZE && bytes + size <= MAX_TOTAL_BYTES) {
                bytes += size;
                if (overlay != null) return overlay;
                String text;
                try {
                    text = Files.readString(path, StandardCharsets.UTF_8);
                } catch (java.nio.charset.MalformedInputException ex) {
                    // Some historic shader comments contain single-byte code-page characters.
                    // Preserve the byte width of ASCII declaration positions.
                    text = Files.readString(path, StandardCharsets.ISO_8859_1);
                }
                if (text.startsWith("\uFEFF")) text = text.substring(1);
                return text.replace("\r\n", "\n").replace('\r', '\n');
            }
        } catch (IOException ignored) {
            // Files can be regenerated while scanning.
        }
        skipped++;
        return null;
    }

    private void scanShaders(Path dir) {
        for (Path path : files(dir, Set.of("ush", "usf", "hlsl", "hlsli"), MAX_SHADERS)) addShader(path);
    }

    private void addShader(Path path) {
        if (sources.containsKey(path)) return;
        String text = read(path);
        if (text != null) sources.put(path, new Source(path, text));
    }

    private void scanCpp(Path dir) {
        for (Path path : files(dir, Set.of("cpp", "h", "inl"), MAX_CPP)) {
            String text = read(path);
            if (text == null || (!text.contains("SetDefine") && !text.contains(".usf"))) continue;
            Cpp metadata = UeMetadata.cpp(path, text);
            for (Macro macro : metadata.macros()) {
                cpp.computeIfAbsent(macro.name(), k -> new ArrayList<>()).add(macro.target());
            }
            for (Registration entry : metadata.entries()) {
                for (Path shader : paths.resolve(path, entry.virtual(), sources.keySet())) {
                    registrations.computeIfAbsent(shader, k -> new ArrayList<>()).add(entry);
                }
            }
        }
    }

    /** Reverse BFS, including registered .usf entries that are themselves included elsewhere. */
    private List<Path> entries(Path file) {
        Set<Path> seen = new HashSet<>();
        Deque<Path> queue = new ArrayDeque<>();
        List<Path> result = new ArrayList<>();
        queue.add(file);
        while (!queue.isEmpty()) {
            Path current = queue.remove();
            if (!seen.add(current)) continue;
            List<Path> above = parents.getOrDefault(current, List.of());
            if (registrations.containsKey(current) || current.toString().toLowerCase(Locale.ROOT).endsWith(".usf")
                    && (above.isEmpty() || current.equals(file) || matches(current, options.entry))) result.add(current);
            queue.addAll(above);
        }
        result.sort(Comparator.comparing((Path p) -> !registrations.containsKey(p)).thenComparing(Path::toString));
        return result;
    }

    private boolean matches(Path path, String selected) {
        return paths.virtual(path).equalsIgnoreCase(selected) || path.getFileName().toString().equalsIgnoreCase(selected)
                || path.toString().equalsIgnoreCase(selected);
    }

    private boolean matchesCapture(Path entry, Capture capture) {
        if (!entry.getFileName().equals(capture.file().getFileName())) return false;
        if (!capture.entries().isEmpty() && !capture.entries().contains(paths.virtual(entry))) return false;
        if (!options.platform.isBlank() && paths.project != null) {
            Path base = paths.project.resolve("Saved/ShaderDebugInfo");
            if (capture.file().startsWith(base) && !base.relativize(capture.file()).getName(0)
                    .toString().equalsIgnoreCase(options.platform)) return false;
        }
        return true;
    }

    /** A translation unit contributes only text read before the first inclusion of the helper. */
    private boolean prefix(Path current, Path file, Set<Path> visited, Map<Path, Integer> visible, int depth) {
        if (current.equals(file)) return true;
        if (depth >= 96 || !visited.add(current)) return false;
        check();
        Source source = sources.get(current);
        for (Edge edge : source.edges) {
            if (prefix(edge.target(), file, visited, visible, depth + 1)) {
                visible.put(current, edge.offset());
                return true;
            }
        }
        visible.put(current, source.text.length());
        return false;
    }

    UeContext context(Path file, int offset) {
        check();
        List<String> warnings = new ArrayList<>(paths.warnings);
        List<Path> available = entries(file);
        List<Path> selected = available;
        if (!options.entry.isBlank()) {
            selected = available.stream().filter(p -> matches(p, options.entry)).toList();
            if (selected.isEmpty()) warnings.add("Selected entry does not include this file. Showing direct includes only.");
        }
        if (options.entry.isBlank() && !captures.isEmpty() && captures.get(0).selected()) {
            List<Path> pinned = available.stream().filter(p -> matchesCapture(p, captures.get(0))).toList();
            if (!pinned.isEmpty()) selected = pinned;
        }
        if (selected.size() > MAX_ENTRIES) {
            warnings.add("Showing the first " + MAX_ENTRIES + " entries. Pin a virtual path to narrow the context.");
            selected = selected.subList(0, MAX_ENTRIES);
        }
        Map<Path, Integer> visible = new LinkedHashMap<>();
        for (Path entry : selected) {
            Map<Path, Integer> unit = new LinkedHashMap<>();
            if (prefix(entry, file, new HashSet<>(), unit, 0)) {
                unit.forEach((path, end) -> visible.merge(path, end, Math::max));
            }
        }
        Source own = sources.get(file);
        if (own == null) return UeContext.empty("Could not index this shader.");
        Set<Path> visited = new HashSet<>(visible.keySet());
        visited.add(file);
        int low = 0, high = Integer.MAX_VALUE;
        for (Edge edge : own.edges) {
            if (edge.offset() < offset) low = edge.offset() + 1;
            else high = Math.min(high, edge.offset());
            if (edge.offset() < offset) prefix(edge.target(), file, visited, visible, 0);
        }
        List<UeContext.Entry> roots = new ArrayList<>();
        for (Path path : available) {
            var functions = registrations.getOrDefault(path, List.of()).stream().map(Registration::entry).distinct().toList();
            roots.add(new UeContext.Entry(paths.virtual(path), functions, selected.contains(path)));
        }
        UeContext result = new UeContext(roots, warnings, cpp);
        for (var entry : visible.entrySet()) {
            check();
            Path path = entry.getKey();
            Source src = sources.get(path);
            int end = entry.getValue();
            Origin origin = path.equals(paths.template) ? Origin.TEMPLATE :
                    path.equals(paths.material) || paths.autogen.stream().anyMatch(path::startsWith)
                    ? Origin.GENERATED : Origin.SOURCE;
            Library exports = src.exports(end);
            result.add(path, exports, origin);
            result.constants(path, paths.virtual(path), exports.constants(), false);
            for (Macro macro : src.metadata.macros()) if (macro.target().offset() < end) result.macro(macro);
        }
        for (Macro macro : own.metadata.macros()) {
            int position = macro.target().offset();
            if (position < offset) {
                result.macro(macro);
                low = Math.max(low, position + 1);
            } else high = Math.min(high, position);
        }
        result.low = low;
        result.high = high;
        for (Include include : own.metadata.includes()) {
            result.includes.put(include.path(), paths.resolve(file, include.path(), sources.keySet()));
        }
        if (paths.template != null && visible.containsKey(paths.template)) {
            warnings.add("Material.ush → MaterialTemplate.ush (template fallback, conditional branches are candidates).");
        }
        if (paths.autogen.size() > 1) warnings.add("Multiple ShaderAutogen platforms. Pin a platform to narrow results.");
        for (Capture dump : captures) {
            if (selected.stream().noneMatch(p -> matchesCapture(p, dump))) {
                if (dump.selected()) warnings.add("Selected capture does not match an active entry or platform. Ignored.");
                continue;
            }
            result.captures.add(dump.file());
            for (Macro macro : dump.macros()) result.macro(macro);
            if (!dump.material().isBlank() && paths.template != null && visible.containsKey(paths.template)) {
                result.add(dump.file(), Library.read(dump.material()), Origin.CAPTURE);
            }
        }
        // Detached headers can discover shader constants without claiming that a compile would see
        // them. Do not put these in the visible library, member inference or PSI reference resolution.
        if (available.isEmpty() && file.toString().toLowerCase(Locale.ROOT).endsWith(".ush")) {
            warnings.add("No shader entry reaches this header. Indexed constants may be unavailable at compile time.");
            for (var item : sources.entrySet()) {
                check();
                Path path = item.getKey();
                if (path.equals(file) || visible.containsKey(path)) continue;
                var constants = item.getValue().constants();
                if (!constants.isEmpty()) result.constants(path, paths.virtual(path), constants, true);
            }
        }
        return result;
    }
}
