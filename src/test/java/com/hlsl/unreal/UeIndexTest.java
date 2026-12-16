package com.hlsl.unreal;

import com.hlsl.completion.HlslCompletionAnalysis;
import com.hlsl.unreal.UeMetadata.Origin;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.Assert.*;

public class UeIndexTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();
    private final UeSettings.Options options = new UeSettings.Options();
    private Path game, helper, template, desktop;
    private static final String CALL = "float Use() { return SampleLayer(3); }";

    private Path write(String path, String text) throws IOException {
        Path file = temp.getRoot().toPath().resolve(path);
        Files.createDirectories(file.getParent());
        return Files.writeString(file, text);
    }

    @Before public void layout() throws IOException {
        game = write("Demo/Demo.uproject", "{}").getParent();
        helper = write("Engine/Shaders/Private/Helper.ush", CALL);
        template = write("Engine/Shaders/Private/MaterialTemplate.ush", """
                float SampleLayer(int i) { return i; }
                """);
        write("Engine/Shaders/Private/Before.ush", """
                #include "Loop.ush"
                #ifndef LAYER_COUNT
                #define LAYER_COUNT 0
                #endif
                float Before;
                """);
        write("Engine/Shaders/Private/Loop.ush", "#include \"Before.ush\"");
        write("Engine/Shaders/Private/Shared.ush", """
                #include "Before.ush"
                #include "/Engine/Private/Helper.ush"
                float HiddenInHeader;
                """);
        desktop = write("Engine/Shaders/Private/Desktop.usf", """
                // #include "Missing.ush"
                #include "/Engine/Generated/Material.ush"
                #include "/Engine/Generated/ShaderAutogen/Layout.ush"
                #include "/Project/Values.ush"
                float OnlyDesktop;
                #include "Shared.ush"
                #include "Late.ush"
                float Hidden;
                """);
        write("Engine/Shaders/Private/Late.ush", "float TooLate;");
        write("Engine/Shaders/Private/Mobile.usf", "float OnlyMobile;\n#include \"Shared.ush\"");
        write("Demo/Shaders/Values.ush", "float FromProject;");
        write("Demo/Intermediate/ShaderAutogen/A/Layout.ush", "float LayoutA;");
        write("Demo/Intermediate/ShaderAutogen/B/Layout.ush", "float LayoutB;");
        write("Demo/Source/Dispatch.cpp", """
                IMPLEMENT_GLOBAL_SHADER(FShader, "/Engine/Private/Desktop.usf", "Shade", SF_Pixel);
                // env.SetDefine("GHOST", 42);
                /* env.SetDefine(TEXT("ALSO_GHOST"), 5); */
                env.SetDefine(TEXT("LAYER_COUNT"), TEXT("2"));
                env.SetDefine("LAYER_COUNT", Permutation.GetValue());
                """);
    }

    private UeIndex index() {
        return new UeIndex(helper, game, options, Map.of(), () -> false);
    }

    private UeContext context() { return index().context(helper, CALL.length()); }

    private List<String> names(UeContext context) {
        return HlslCompletionAnalysis.analyze("", 0, List.of(), context.library)
                .candidates().stream().map(HlslCompletionAnalysis.Candidate::name).toList();
    }

    @Test public void detachedConstantsAreDiscoverableButNotVisible() throws IOException {
        Path common = write("Engine/Shaders/Private/Common.ush", """
                const static MaterialFloat PI = 3.14f;
                static const float PreviewGain = 2.0;
                struct Data { static const float PrivateField = 1; };
                void Body() { const float PrivateLocal = 5; }
                // const float Pretend = 0;
                """);
        write("Demo/Source/UnrealMathUtility.h", "static const float PI = 3;");
        helper = write("Engine/Shaders/Private/Isolated/Leaf.ush", "float Shade(float v) { return PI * v; }");
        write("Engine/Shaders/Private/Isolated/Parent.ush", "#include \"Leaf.ush\"");
        var loose = context();
        assertTrue(loose.entries.isEmpty());
        assertFalse(names(loose).contains("PI"));
        assertTrue(loose.unconfirmed("PI"));
        assertTrue(loose.unconfirmed("PreviewGain"));
        for (String name : List.of("PrivateLocal", "Pretend", "PrivateField")) assertFalse(loose.unconfirmed(name));
        assertEquals("const static MaterialFloat PI = 3.14f;", loose.documentation("PI").text());
        assertEquals("visibility unconfirmed · /Engine/Private/Common.ush", loose.hint("PI"));
        assertEquals(1, loose.targets(helper, "PI", 1).size());
        var target = loose.targets(helper, "PI", 1).get(0);
        assertEquals(Origin.UNCONFIRMED, target.origin());
        assertEquals(common, target.path());
        assertTrue(Files.readString(common).startsWith("PI", target.offset()));
    }

    @Test public void indirectConstantBeforeHeaderIsVisibleAndLateOneIsNot() throws IOException {
        Path common = write("Engine/Shaders/Private/Common.ush", """
                const static MaterialFloat PI = 3.14f;
                static const float Power = 2;
                """);
        write("Engine/Shaders/Private/Bridge.ush", "#include \"Common.ush\"");
        helper = write("Engine/Shaders/Private/Face.ush", "float Shade() { return PI; }");
        write("Engine/Shaders/Private/Lighting.ush", "#include \"Face.ush\"");
        write("Engine/Shaders/Private/Light.usf", """
                #include "Bridge.ush"
                #include "Lighting.ush"
                #include "LateConstant.ush"
                """);
        write("Engine/Shaders/Private/LateConstant.ush", "static const float Pending = 2;");
        var view = context();
        assertFalse(view.unconfirmed("PI"));
        assertTrue(names(view).containsAll(List.of("PI", "Power")));
        assertEquals("MaterialFloat", view.visibleConstant("PI").constant().type());
        assertEquals("/Engine/Private/Common.ush", view.hint("PI"));
        assertNull(view.documentation("Pending"));
        assertEquals(common, view.targets(helper, "PI", 1).get(0).path());
    }

    @Test public void readmeExampleResolvesWithoutAnEngineInstallation() throws IOException {
        Path file = Path.of("examples/ue/Engine/Shaders/Private/Layer.ush").toAbsolutePath();
        String text = Files.readString(file).replace("\r\n", "\n");
        int offset = text.indexOf("SampleLayer(");
        var example = new UeIndex(file, null, options, Map.of(), () -> false).context(file, offset);
        assertTrue(names(example).containsAll(List.of("SampleLayer", "SampleLayerPreview", "LayerInput")));
        assertEquals("HLSL default = 0 · SetDefine candidate = 1", example.hint("USE_LAYER_TINT"));
        assertTrue(example.targets(file, text, offset + 1).get(0).path().endsWith("MaterialTemplate.ush"));
    }

    @Test public void orderedPrefixCyclesAndEntrySelection() {
        var all = context();
        assertEquals(2, all.entries.size());
        assertEquals(List.of("Shade"), all.entries.get(0).functions());
        assertTrue(names(all).containsAll(List.of("SampleLayer", "FromProject", "Before", "OnlyDesktop",
                "OnlyMobile", "LayoutA", "LayoutB")));
        for (String name : List.of("Hidden", "TooLate", "HiddenInHeader")) assertFalse(names(all).contains(name));
        options.entry = "/Engine/Private/Mobile.usf";
        var mobile = names(context());
        assertTrue(mobile.contains("OnlyMobile"));
        assertFalse(mobile.contains("OnlyDesktop"));
        assertFalse(mobile.contains("SampleLayer"));
        options.entry = "NoSuchEntry.usf";
        assertTrue(names(context()).isEmpty());
        options.entry = "Desktop.usf";
        options.platform = "A";
        var pinned = names(context());
        assertTrue(pinned.contains("LayoutA"));
        assertFalse(pinned.contains("LayoutB"));
        assertFalse(pinned.contains("OnlyMobile"));
    }

    @Test public void includeAndMacroProvenance() throws IOException {
        var index = index();
        var entry = index.context(desktop, 0);
        assertFalse(names(entry).contains("SampleLayer"));
        assertEquals(List.of(template), entry.include(UePaths.MATERIAL));
        var source = Files.readString(desktop);
        assertEquals(template, entry.targets(desktop, source, source.indexOf("Material.ush")).get(0).path());
        var helperContext = index.context(helper, CALL.length());
        var targets = helperContext.targets(helper, "#if LAYER_COUNT", 8);
        assertEquals(List.of(Origin.DEFAULT, Origin.CPP, Origin.CPP), targets.stream().map(UeMetadata.Target::origin).toList());
        assertEquals(List.of("0", "2", "Permutation.GetValue()"), targets.stream().map(UeMetadata.Target::value).toList());
        assertFalse(helperContext.macroNames().contains("GHOST"));
        assertFalse(helperContext.macroNames().contains("ALSO_GHOST"));
        for (var target : targets) assertTrue(Files.readString(target.path()).startsWith("LAYER_COUNT", target.offset()));
    }

    private Path dump(String platform, String value, String entry) throws IOException {
        return write("Demo/Saved/ShaderDebugInfo/" + platform + "/Preview/Desktop.usf", """
                #line 1 "DumpShaderDefinesAsCommentedCode"
                // #define LAYER_COUNT %s
                #line 53 "/Engine/Generated/Material.ush"
                float RecordedOnly(int i) { return i; }
                #line 5 "%s"
                // #define IGNORE_THIS 1
                """.formatted(value, entry));
    }

    @Test public void capturesAreCandidatesUntilPinnedAndNeverCrossEntryOrPlatform() throws IOException {
        var a = dump("A", "3", "/Engine/Private/Desktop.usf");
        dump("B", "7", "/Engine/Private/Desktop.usf");
        dump("C", "8", "/Project/Desktop.usf");
        var all = context();
        assertEquals(2, all.captures.size());
        assertTrue(all.hint("LAYER_COUNT").contains("capture candidate"));
        assertFalse(all.macroNames().contains("IGNORE_THIS"));
        assertFalse(names(all).contains("RecordedOnly"));
        options.capture = a.toString();
        var pinned = context();
        assertTrue(pinned.hint("LAYER_COUNT").startsWith("selected capture = 3"));
        assertTrue(names(pinned).contains("RecordedOnly"));
        assertFalse(names(pinned).contains("OnlyMobile"));
        assertFalse(pinned.hint("LAYER_COUNT").contains("= 7"));
        var target = pinned.targets(helper, "RecordedOnly(0)", 1).get(0);
        assertEquals(a, target.path());
        assertTrue(Files.readString(a).startsWith("RecordedOnly", target.offset()));
        options.platform = "B";
        assertTrue(context().captures.isEmpty());
        options.platform = "";
        options.entry = "Mobile.usf";
        assertTrue(context().captures.isEmpty());
    }

    @Test public void suppliedMaterialWinsAndMissingMaterialHasAnExplicitFallback() throws IOException {
        options.material = write("Dump/Material.ush", "float GeneratedLayer(float f) { return f; }").toString();
        var generated = context();
        assertFalse(names(generated).contains("SampleLayer"));
        assertTrue(generated.hint("GeneratedLayer").contains("generated"));
        options.material = game.resolve("absent.ush").toString();
        assertTrue(context().hint("SampleLayer").contains("template fallback"));
    }

    @Test public void unsavedChangesInvalidateBothExportsAndEdges() {
        var index = index();
        assertTrue(names(index.context(helper, 0)).contains("SampleLayer"));
        assertTrue(index.update(Set.of(template), Map.of(template, "float NewLayer;")));
        assertTrue(names(index.context(helper, 0)).contains("NewLayer"));
        assertFalse(names(index.context(helper, 0)).contains("SampleLayer"));
        assertTrue(index.update(Set.of(desktop), Map.of(desktop, "#include \"Late.ush\"")));
        assertFalse(names(index.context(helper, 0)).contains("NewLayer"));
    }

    @Test public void customMappingsPreferLongestRootAndRejectEscapes() throws IOException {
        Path header = write("Extra/Public.ush", "float FromPlugin;");
        options.mappings = "/Plugin=" + game + "\n/Plugin/Example=" + header.getParent();
        Files.writeString(helper, "#include \"/Plugin/Example/Public.ush\"\n#include \"/Engine/../../Extra/Public.ush\"\n");
        var view = index().context(helper, Integer.MAX_VALUE);
        assertEquals(List.of(header), view.include("/Plugin/Example/Public.ush"));
        assertTrue(view.include("/Engine/../../Extra/Public.ush").isEmpty());
        assertTrue(names(view).contains("FromPlugin"));
    }
}
