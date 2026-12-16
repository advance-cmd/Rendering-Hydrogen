package com.hlsl.unreal;

import com.hlsl.completion.HlslCompletionAnalysis;
import com.hlsl.unreal.UeMetadata.Origin;
import org.junit.Assume;
import org.junit.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

/** Optional read-only acceptance check. No engine source files are distributed with these tests. */
public class UeLocalSourceTest {
    @Test public void globalShaderConstant() throws Exception {
        String root = System.getenv("HYDROGEN_UE_ROOT");
        Assume.assumeTrue(root != null && !root.isBlank());
        Path folder = Path.of(root, "Engine/Shaders/Private");
        String override = System.getenv("HYDROGEN_TEST_HEADER");
        Path file = override == null ? folder.resolve("DeferredLightPixelShaders.usf") : Path.of(override);
        Path entry = folder.resolve("DeferredLightPixelShaders.usf");
        String project = System.getenv("HYDROGEN_UE_PROJECT");
        var index = new UeIndex(file, project == null ? null : Path.of(project),
                new UeSettings.Options(), Map.of(), () -> false);
        long start = System.nanoTime();
        var view = index.context(file, Integer.MAX_VALUE);
        boolean detached = view.entries.isEmpty() && file.toString().endsWith(".ush");
        System.out.println("PI " + view.hint("PI") + ", detached=" + detached + ", first query "
                + (System.nanoTime() - start) / 1000000 + " ms");
        assertNotNull(view.documentation("PI"));
        assertTrue(view.documentation("PI").text().startsWith("const static MaterialFloat PI"));
        assertEquals(detached, view.unconfirmed("PI"));
        var targets = view.targets(file, "PI", 1);
        assertEquals(1, targets.size());
        assertEquals(folder.resolve("Common.ush"), targets.get(0).path());
        assertTrue(Files.readString(targets.get(0).path()).replace("\r\n", "\n").startsWith("PI", targets.get(0).offset()));
        var connected = index.context(entry, Integer.MAX_VALUE);
        assertNotNull(connected.visibleConstant("PI"));
        assertFalse(connected.unconfirmed("PI"));
    }

    @Test public void materialHelper() throws Exception {
        String root = System.getenv("HYDROGEN_UE_ROOT");
        Assume.assumeTrue(root != null && !root.isBlank());
        String project = System.getenv("HYDROGEN_UE_PROJECT");
        Path base = project == null ? null : Path.of(project);
        Path folder = Path.of(root, "Engine/Shaders/Private");
        Path file = folder.resolve("ShadingModelsMaterial.ush");
        String source = Files.readString(file).replace("\r\n", "\n");
        long start = System.nanoTime();
        UeIndex index = new UeIndex(file, base, new UeSettings.Options(), Map.of(), () -> false);
        long built = System.nanoTime();
        UeContext ctx = index.context(file, source.indexOf("GBuffer."));
        System.out.printf("UE scan %d ms, cold context %d ms, captures %d, entries %s, warnings %s%n",
                (built - start) / 1000000, (System.nanoTime() - built) / 1000000, ctx.captures.size(),
                ctx.entries, ctx.warnings);
        assertTrue(ctx.entries.stream().anyMatch(s -> s.path().endsWith("/BasePassPixelShader.usf") && s.functions().contains("MainPS")));
        assertTrue(ctx.entries.stream().anyMatch(s -> s.path().endsWith("MobileBasePassPixelShader.usf")));
        int insert = source.indexOf("GBuffer.");
        for (String function : List.of("GetMaterialSubsurfaceDataRaw", "GetMaterialCustomData0")) {
            String typed = source.substring(0, insert) + function + "(x);\n" + source.substring(insert);
            var result = HlslCompletionAnalysis.analyze(typed, insert + 8, List.of(), ctx.library);
            assertTrue(function, result.candidates().stream().anyMatch(c -> c.name().equals(function)));
            var info = HlslCompletionAnalysis.callAt(typed, insert + function.length() + 1, List.of(), ctx.library);
            assertNotNull(info);
            System.out.println(info.signatures() + " " + ctx.hint(function));
            assertEquals(function + "(FPixelMaterialInputs PixelMaterialInputs)", info.signatures().get(0).label());
            var target = ctx.targets(file, typed, insert + 3).get(0);
            assertEquals(folder.resolve("MaterialTemplate.ush"), target.path());
            assertEquals(Origin.TEMPLATE, target.origin());
            assertTrue(Files.readString(target.path()).replace("\r\n", "\n").startsWith(function, target.offset()));
        }
        int field = source.indexOf("GBuffer.CustomData") + "GBuffer.".length();
        assertTrue(field > 8);
        var members = HlslCompletionAnalysis.analyze(source, field, List.of(), ctx.library);
        assertTrue(members.candidates().stream().anyMatch(c -> c.name().equals("CustomData") && c.type().equals("float4")));
        assertEquals(folder.resolve("DeferredShadingCommon.ush"), ctx.targets(file, source, field + 2).get(0).path());
        var macroNames = new java.util.ArrayList<>(List.of("MATERIAL_SHADINGMODEL_DEFAULT_LIT"));
        String custom = System.getenv("HYDROGEN_TEST_MACRO");
        if (custom != null && !custom.isBlank()) macroNames.add(custom);
        for (String name : macroNames) {
            var targets = ctx.targets(file, "#if " + name, 6);
            System.out.println(name + " " + ctx.hint(name));
            assertTrue(targets.stream().anyMatch(t -> t.origin() == Origin.DEFAULT && t.value().equals("0")
                    && t.path().endsWith("Definitions.usf")));
            assertTrue(targets.stream().anyMatch(t -> t.origin() == Origin.CPP && t.value().equals("1")
                    && t.path().endsWith("HLSLMaterialTranslator.cpp")));
        }
        if (!ctx.captures.isEmpty()) {
            var settings = new UeSettings.Options();
            settings.capture = ctx.captures.get(0).toString();
            var selected = new UeIndex(file, base, settings, Map.of(), () -> false).context(file, insert);
            assertEquals(List.of(ctx.captures.get(0)), selected.captures);
            var dump = UeMetadata.capture(ctx.captures.get(0), Files.readString(ctx.captures.get(0))
                    .replace("\r\n", "\n"), true);
            if (!dump.macros().isEmpty()) {
                String name = dump.macros().get(0).name();
                assertTrue(selected.hint(name), selected.hint(name).startsWith("selected capture"));
                assertFalse(ctx.hint(name).startsWith("selected capture"));
            }
            if (dump.material().contains("GetMaterialNormalRaw(")) {
                assertTrue(selected.hint("GetMaterialNormalRaw"), selected.hint("GetMaterialNormalRaw").contains("selected capture"));
            }
            System.out.println("Selected UE capture: " + dump.macros().size() + " defines, "
                    + selected.hint("GetMaterialNormalRaw"));
        }
        var entry = index.context(folder.resolve("BasePassPixelShader.usf"), Integer.MAX_VALUE);
        assertEquals(List.of(folder.resolve("MaterialTemplate.ush")), entry.include(UePaths.MATERIAL));
        if (base != null && Files.isDirectory(base.resolve("Intermediate/ShaderAutogen"))) {
            assertFalse(entry.include(UePaths.AUTOGEN + "AutogenShaderHeaders.ush").isEmpty());
        }
    }
}
