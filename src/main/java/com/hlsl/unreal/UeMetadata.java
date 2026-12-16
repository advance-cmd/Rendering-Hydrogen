package com.hlsl.unreal;

import com.hlsl.completion.HlslIncludeIndex;
import com.intellij.openapi.progress.ProgressManager;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Offsets refer to the original LF-normalized file, including for the commented UE dump header. */
final class UeMetadata {
    enum Origin {
        UNCONFIRMED("visibility unconfirmed"), SOURCE("source"), TEMPLATE("template fallback"), GENERATED("generated"), DEFAULT("HLSL default"),
        DEFINE("HLSL define"), CPP("SetDefine candidate"), CAPTURE("selected capture"), SAMPLE("capture candidate");
        final String label;
        Origin(String label) { this.label = label; }
    }
    record Target(Path path, int offset, Origin origin, String value) {
        String label() { return origin.label + (value.isEmpty() ? "" : " = " + value); }
    }
    record Macro(String name, Target target) { }
    record Shader(List<HlslIncludeIndex.Include> includes, List<Macro> macros) { }
    record Registration(String virtual, String entry, Path file, int offset) { }
    record Cpp(List<Registration> entries, List<Macro> macros) { }
    record Capture(Path file, List<Macro> macros, String material, Set<String> entries, boolean selected) { }

    private static final Pattern DIRECTIVE = Pattern.compile("#\\s*(ifndef|define)\\s+([a-zA-Z_]\\w*)\\b(.*)", Pattern.DOTALL);
    private static final Pattern CPP = Pattern.compile(
            "//[^\\n]*|/\\*(?s:.*?)\\*/|\"(?:[^\"\\\\\\n]++|\\\\.)*+\""
            + "|\\bSetDefine\\s*\\(\\s*(?:TEXT\\s*\\(\\s*)?\"(\\w+)\"\\s*\\)?\\s*,\\s*([^;\\n]{1,300})"
            + "|\\bIMPLEMENT_\\w*SHADER\\w*\\s*\\([^;]{0,500}?\"(/[^\"\\n]+\\.usf)\"\\s*\\)?\\s*,\\s*(?:TEXT\\s*\\(\\s*)?\"(\\w+)\"");
    private static final Pattern LINE = Pattern.compile("(?m)^\\h*#line\\h+\\d+\\h+\"([^\"]+)\".*$");
    private static final Pattern DUMP_DEFINE = Pattern.compile("(?m)^\\h*//\\h*#define\\h+(\\w+)\\h*(.*)$");

    static Shader shader(Path file, String text) {
        List<Macro> macros = new ArrayList<>();
        String[] guard = {null};
        var includes = HlslIncludeIndex.scanDirectives(text, (offset, directive) -> {
            Matcher m = DIRECTIVE.matcher(directive);
            if (m.matches()) {
                String name = m.group(2);
                if (m.group(1).equals("ifndef")) {
                    guard[0] = name;
                    return;
                }
                String value = m.group(3).split("//", 2)[0].strip();
                Origin origin = name.equals(guard[0]) ? Origin.DEFAULT : Origin.DEFINE;
                macros.add(new Macro(name, new Target(file, offset + m.start(2), origin, shortValue(value))));
            }
            guard[0] = null;
        });
        return new Shader(includes, macros);
    }

    private static String shortValue(String value) {
        return value.length() <= 96 ? value : value.substring(0, 95) + "…";
    }

    static Cpp cpp(Path file, String text) {
        List<Registration> entries = new ArrayList<>();
        List<Macro> macros = new ArrayList<>();
        Matcher m = CPP.matcher(text);
        while (m.find()) {
            ProgressManager.checkCanceled();
            if (m.group(1) != null) {
                String value = m.group(2).strip().replaceFirst("\\)\\s*$", "")
                        .replaceFirst("^TEXT\\s*\\(\\s*\"([^\"]*)\"\\s*\\)$", "$1");
                macros.add(new Macro(m.group(1), new Target(file, m.start(1), Origin.CPP, shortValue(value))));
            } else if (m.group(3) != null) {
                entries.add(new Registration(m.group(3), m.group(4), file, m.start(3)));
            }
        }
        return new Cpp(entries, macros);
    }

    static Capture capture(Path file, String text, boolean selected) {
        Matcher line = LINE.matcher(text);
        List<Macro> macros = new ArrayList<>();
        Set<String> entries = new HashSet<>();
        String section = "";
        int start = 0;
        // Preserve offsets for jumps into material code not present in the generic template.
        StringBuilder material = new StringBuilder();
        do {
            boolean found = line.find();
            int end = found ? line.start() : text.length();
            if (section.equals("DumpShaderDefinesAsCommentedCode")) {
                Matcher m = DUMP_DEFINE.matcher(text).region(start, end);
                while (m.find()) {
                    Target target = new Target(file, m.start(1), selected ? Origin.CAPTURE : Origin.SAMPLE,
                            shortValue(m.group(2).strip()));
                    macros.add(new Macro(m.group(1), target));
                }
            } else if (selected && section.equals(UePaths.MATERIAL)) {
                material.append(" ".repeat(start - material.length())).append(text, start, end);
            }
            if (!found) break;
            section = line.group(1);
            if (section.startsWith("/") && section.endsWith("/" + file.getFileName())) entries.add(section);
            start = line.end();
        } while (true);
        return new Capture(file, macros, material.toString(), entries, selected);
    }
}
