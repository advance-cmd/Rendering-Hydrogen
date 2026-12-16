package com.hlsl.unreal;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** UE virtual paths are resolved only against known roots. Never interpret /Engine as a host path. */
final class UePaths {
    static final String MATERIAL = "/Engine/Generated/Material.ush";
    static final String AUTOGEN = "/Engine/Generated/ShaderAutogen/";
    private static final Pattern ENGINE_SOURCE = Pattern.compile("(?i)(?:^|;|>)([^;<>\\r\\n]+[/\\\\]Engine)[/\\\\]Source(?:;|<)");
    final Path engine;
    final Path project;
    final Path template;
    final Path material;
    final Map<String, Path> roots = new LinkedHashMap<>();
    final List<String> warnings = new ArrayList<>();
    final List<Path> autogen = new ArrayList<>();

    UePaths(Path file, Path base, UeSettings.Options options) {
        project = options.project.isBlank() ? findProject(base) : path(options.project);
        engine = options.engine.isBlank() ? findEngine(file, project) : engineFolder(path(options.engine));
        template = engine == null ? null : engine.resolve("Shaders/Private/MaterialTemplate.ush");
        Path generated = engine == null ? null : engine.resolve("Shaders/Generated/Material.ush");
        material = !options.material.isBlank() ? path(options.material)
                : generated != null && Files.isRegularFile(generated) ? generated : null;
        if (engine != null) roots.put("/Engine/", engine.resolve("Shaders"));
        else warnings.add("Engine not found. Set the UE installation or Engine folder.");
        if (project != null) {
            roots.put("/Project/", project.resolve("Shaders"));
            Path parent = project.resolve("Intermediate/ShaderAutogen");
            if (Files.isDirectory(parent)) {
                try (var children = Files.list(parent)) {
                    children.filter(Files::isDirectory).filter(p -> options.platform.isBlank()
                            || p.getFileName().toString().equalsIgnoreCase(options.platform))
                            .sorted().limit(16).forEach(autogen::add);
                } catch (IOException ignored) {
                    warnings.add("Cannot read ShaderAutogen");
                }
            }
        }
        // A plugin can be nested under several category folders. Identify it by its descriptor.
        for (Path dir = file.getParent(); dir != null; dir = dir.getParent()) {
            if (named(dir, "Shaders") && dir.getParent() != null && hasDescriptor(dir.getParent(), ".uplugin")) {
                roots.put("/Plugin/" + dir.getParent().getFileName() + "/", dir);
                break;
            }
        }
        for (String line : options.mappings.lines().toList()) {
            if (line.isBlank()) continue;
            String[] parts = line.split("=", 2);
            if (parts.length != 2 || !parts[0].strip().startsWith("/") || parts[1].isBlank()) {
                warnings.add("Invalid mapping: " + line);
                continue;
            }
            roots.put(parts[0].strip().replaceFirst("/+$", "") + "/", path(parts[1]));
        }
        if (file.getParent() != null && file.getParent().getParent() != null
                && roots.values().stream().noneMatch(file::startsWith)
                && autogen.stream().noneMatch(file::startsWith)) {
            roots.put("/Local/", file.getParent());
        }
    }

    static Path path(String value) { return Path.of(value.strip()).toAbsolutePath().normalize(); }

    private static Path engineFolder(Path root) {
        return Files.isDirectory(root.resolve("Engine/Shaders")) ? root.resolve("Engine") : root;
    }

    private static boolean named(Path p, String name) {
        return p.getFileName() != null && p.getFileName().toString().equalsIgnoreCase(name);
    }

    private static boolean hasDescriptor(Path dir, String suffix) {
        try (var files = Files.list(dir)) {
            return files.anyMatch(p -> p.getFileName().toString().endsWith(suffix));
        } catch (IOException ignored) {
            return false;
        }
    }

    private static Path findProject(Path base) {
        for (Path dir = base; dir != null && dir.getParent() != null; dir = dir.getParent()) {
            if (hasDescriptor(dir, ".uproject") || Files.isDirectory(dir.resolve("Intermediate/ShaderAutogen"))) return dir;
        }
        return null;
    }

    private static Path findEngine(Path file, Path project) {
        for (Path dir = file.getParent(); dir != null; dir = dir.getParent()) {
            if (named(dir, "Engine") && Files.isDirectory(dir.resolve("Shaders"))) return dir;
        }
        if (project == null) return null;
        for (Path dir = project; dir != null; dir = dir.getParent()) {
            if (Files.isDirectory(dir.resolve("Engine/Shaders"))) return dir.resolve("Engine");
        }
        // A source installation may have only a GUID in .uproject. UBT writes a concrete include path.
        Path vcx = project.resolve("Intermediate/ProjectFiles/UE5.vcxproj");
        if (Files.isRegularFile(vcx)) {
            try (var reader = Files.newBufferedReader(vcx)) {
                char[] buffer = new char[262144];
                int n = reader.read(buffer);
                Matcher m = ENGINE_SOURCE.matcher(new String(buffer, 0, Math.max(n, 0)));
                while (m.find()) {
                    Path candidate = Path.of(m.group(1));
                    if (candidate.isAbsolute() && Files.isDirectory(candidate.resolve("Shaders"))) return candidate.normalize();
                }
            } catch (IOException | IllegalArgumentException ignored) {
                // Manual setting remains available.
            }
        }
        return null;
    }

    List<Path> resolve(Path from, String include, Set<Path> known) {
        try {
            return resolveKnown(from, include, known);
        } catch (java.nio.file.InvalidPathException ignored) {
            // A partially typed include must not invalidate the entire graph.
            return List.of();
        }
    }

    private List<Path> resolveKnown(Path from, String include, Set<Path> known) {
        String name = include.replace('\\', '/');
        if (name.equals(MATERIAL)) {
            if (material != null && known.contains(material)) return List.of(material);
            if (template != null && known.contains(template)) return List.of(template);
        }
        if (name.startsWith(AUTOGEN)) {
            return autogen.stream().map(dir -> dir.resolve(name.substring(AUTOGEN.length())).normalize())
                    .filter(known::contains).toList();
        }
        if (name.startsWith("/")) {
            String root = roots.keySet().stream().filter(name::startsWith)
                    .max(Comparator.comparingInt(String::length)).orElse(null);
            if (root == null) return List.of();
            Path dir = roots.get(root);
            Path target = dir.resolve(name.substring(root.length())).normalize();
            return target.startsWith(dir) && known.contains(target) ? List.of(target) : List.of();
        }
        Path target = from.resolveSibling(name).normalize();
        return known.contains(target) ? List.of(target) : List.of();
    }

    String virtual(Path file) {
        for (var root : roots.entrySet()) {
            if (file.startsWith(root.getValue())) {
                return root.getKey() + root.getValue().relativize(file).toString().replace('\\', '/');
            }
        }
        return file.toString();
    }
}
