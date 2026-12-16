package com.hlsl.unreal;

import com.hlsl.HlslFileType;
import com.hlsl.completion.HlslCompletionAnalysis.Signature;
import com.hlsl.completion.UeCompletionContributor;
import com.hlsl.parameterinfo.HlslParameterInfoHandler;
import com.intellij.codeInsight.completion.*;
import com.intellij.openapi.editor.EditorFactory;
import com.intellij.openapi.fileEditor.FileDocumentManager;
import com.intellij.openapi.vfs.LocalFileSystem;
import com.intellij.psi.PsiManager;
import java.nio.file.Path;
import java.util.ArrayList;
import com.intellij.codeInsight.lookup.LookupElementPresentation;
import com.intellij.codeInsight.hint.EditorHintListener;
import com.intellij.codeInsight.hint.HintUtil;
import com.intellij.ui.LightweightHint;
import com.intellij.ui.HintHint;
import com.intellij.codeInsight.navigation.actions.GotoDeclarationAction;
import com.intellij.lang.parameterInfo.LanguageParameterInfo;
import com.intellij.openapi.application.WriteAction;
import com.intellij.openapi.fileTypes.*;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.testFramework.PlatformTestUtil;
import com.intellij.testFramework.fixtures.BasePlatformTestCase;
import com.intellij.testFramework.fixtures.TempDirTestFixture;
import com.intellij.testFramework.fixtures.impl.TempDirTestFixtureImpl;
import com.intellij.testFramework.utils.parameterInfo.MockCreateParameterInfoContext;

import java.util.Arrays;
import java.util.List;

public class UeEditorTest extends BasePlatformTestCase {
    @Override protected TempDirTestFixture createTempDirTestFixture() {
        return new TempDirTestFixtureImpl();
    }

    public void testShaderPopupBeforeDefaultHandlerAndLatestRequestWins() {
        var registered = com.intellij.codeInsight.editorActions.TypedHandlerDelegate.EP_NAME.getExtensionList()
                .stream().map(e -> e.getClass().getSimpleName()).toList();
        int shader = registered.indexOf("UeAutoPopup");
        assertTrue(registered.toString(), shader >= 0 && shader < registered.indexOf("CompletionAutoPopupHandler"));
        var path = myFixture.addFileToProject("Engine/Shaders/Private/Delayed.ush", "float sample;")
                .getVirtualFile().toNioPath();
        var service = getProject().getService(UeWorkspace.class);
        var state = new java.util.concurrent.atomic.AtomicInteger();
        synchronized (service) {
            service.afterIndex(path, 2, () -> state.addAndGet(10));
            service.afterIndex(path, 3, state::incrementAndGet);
        }
        PlatformTestUtil.waitWithEventsDispatching("delayed popup", () -> state.get() > 0, 15);
        assertEquals(1, state.get());
        service.closed(path);
    }

    public void testHydrogenAssociation() {
        verifyWith(HlslFileType.INSTANCE);
    }

    public void testPlainTextAssociation() {
        verifyWith(PlainTextFileType.INSTANCE);
    }

    public void testRiderFileTypesWhenInstalled() throws Exception {
        if (System.getenv("HYDROGEN_RIDER_HOME") == null) return;
        for (String type : List.of("HlslHeaderFileType", "shaders.USHFileType", "shaders.USFFileType")) {
            var fileType = (LanguageFileType) Class.forName("com.jetbrains.rider.cpp.fileType." + type)
                    .getField("INSTANCE").get(null);
            var language = fileType.getLanguage();
            System.out.println(fileType.getName() + " maps to " + language.getID());
            assertEquals("C++", language.getID());
            assertTrue(CompletionContributor.forLanguage(language).stream().anyMatch(UeCompletionContributor.class::isInstance));
            assertTrue(LanguageParameterInfo.INSTANCE.allForLanguage(language).stream().anyMatch(HlslParameterInfoHandler.class::isInstance));
        }
    }

    public void testRiderHeaderEditor() throws Exception {
        if (System.getenv("HYDROGEN_RIDER_HOME") == null) return;
        var header = (LanguageFileType) Class.forName("com.jetbrains.rider.cpp.fileType.HlslHeaderFileType")
                .getField("INSTANCE").get(null);
        var parser = (com.intellij.lang.ParserDefinition) Class.forName("com.jetbrains.rider.cpp.fileType.CppParserDefinition")
                .getConstructor().newInstance();
        var settings = getProject().getService(UeSettings.class);
        var previous = settings.getState();
        var definitions = com.intellij.lang.LanguageParserDefinitions.INSTANCE;
        definitions.addExplicitExtension(header.getLanguage(), parser);
        try {
            verifyWith(header);
        } finally {
            settings.loadState(previous);
            definitions.removeExplicitExtension(header.getLanguage(), parser);
        }
    }

    private void verifyWith(FileType type) {
        var manager = FileTypeManager.getInstance();
        var matcher = new ExtensionFileNameMatcher("ush");
        var previous = manager.getFileTypeByExtension("ush");
        try {
            WriteAction.run(() -> manager.associate(type, matcher));
            String folder = "Engine/Shaders/Private/";
            myFixture.addFileToProject(folder + "Common.ush", "const static MaterialFloat PI = 3.14f;\n");
            myFixture.addFileToProject(folder + "Pass.usf", "#include \"Common.ush\"\n#include \"Outer.ush\"");
            myFixture.addFileToProject(folder + "Outer.ush", "#include \"Connected.ush\"");
            String leaf = "float Arc(float x) { return (P - x); }";
            var isolated = myFixture.addFileToProject(folder + "Loose.ush", leaf).getVirtualFile();
            var connected = myFixture.addFileToProject(folder + "Connected.ush", leaf).getVirtualFile();
            var material = myFixture.addFileToProject(folder + "MaterialTemplate.ush", """
                    float ReadSample(float f) { return f; }
                    float ReadSurface(float f, int channel) { return f; }
                    """);
            myFixture.addFileToProject(folder + "Data.ush", """
                    struct Payload { float4 CustomData; float Weight; };
                    #ifndef SURFACE_MODE
                    #define SURFACE_MODE 0
                    #endif
                    #define SURFACE_ALT 1
                    """);
            var cpp = myFixture.addFileToProject("Engine/Source/Runtime/Engine/Private/Materials/Example.cpp",
                    "void setup() { env.SetDefine(TEXT(\"SURFACE_MODE\"), 1); }");
            myFixture.addFileToProject(folder + "Entry.usf", """
                    #include "/Engine/Generated/Material.ush"
                    #include "Data.ush"
                    #include "Helper.ush"
                    """);
            String text = """
                    #if SURFACE_MODE
                    float Shade(in out Payload payload) {
                      return ReadSurface(payload.CustomData.x, 1);
                    }
                    #endif
                    """;
            VirtualFile helper = myFixture.addFileToProject(folder + "Helper.ush", text).getVirtualFile();
            assertTrue(helper.isInLocalFileSystem());
            myFixture.configureFromExistingVirtualFile(helper);
            System.out.println("Fixture " + type.getName() + " PSI=" + myFixture.getFile().getLanguage());
            assertSame(type, myFixture.getFile().getFileType());
            int start = text.indexOf("ReadSurface");
            var workspace = getProject().getService(UeWorkspace.class);
            workspace.refresh(true);
            PlatformTestUtil.waitWithEventsDispatching("shader warm-up",
                    () -> !workspace.get(helper.toNioPath(), start).hint("ReadSurface").isBlank(), 15);
            move(start + 5);
            var lookup = myFixture.completeBasic();
            assertNotNull("Expected multiple functions", lookup);
            var item = Arrays.stream(lookup).filter(i -> i.getLookupString().equals("ReadSurface")).findFirst().orElseThrow();
            var label = new LookupElementPresentation();
            item.renderElement(label);
            assertTrue(label.getTailText(), label.getTailText().contains("(float f, int channel)"));
            assertTrue(label.getTailText(), label.getTailText().contains("template fallback"));
            com.intellij.codeInsight.lookup.LookupManager.getInstance(getProject()).hideActiveLookup();
            move(text.indexOf(", 1") + 2);
            var parameters = new MockCreateParameterInfoContext(myFixture.getEditor(), myFixture.getFile());
            assertNotNull(new HlslParameterInfoHandler().findElementForParameterInfo(parameters));
            assertEquals("ReadSurface(float f, int channel)", ((Signature) parameters.getItemsToShow()[0]).label());
            move(text.indexOf("CustomData"));
            myFixture.completeBasic();
            assertContainsElements(myFixture.getLookupElementStrings(), "CustomData", "Weight");
            com.intellij.codeInsight.lookup.LookupManager.getInstance(getProject()).hideActiveLookup();
            move(text.indexOf("SURFACE_MODE") + 7);
            myFixture.completeBasic();
            assertContainsElements(myFixture.getLookupElementStrings(), "SURFACE_MODE", "SURFACE_ALT");
            com.intellij.codeInsight.lookup.LookupManager.getInstance(getProject()).hideActiveLookup();
            assertTargets(start + 2, "ReadSurface", "MaterialTemplate.ush");
            assertTargets(text.indexOf("CustomData") + 2, "CustomData", "Data.ush");
            assertTargets(text.indexOf("SURFACE_MODE") + 2, "SURFACE_MODE", "Data.ush", "Example.cpp");
            int literal = cpp.getText().indexOf("SURFACE_MODE") + 2;
            var reverse = new UeNavigation().getGotoDeclarationTargets(cpp.findElementAt(literal), literal, myFixture.getEditor());
            assertNotNull(reverse);
            assertEquals(1, reverse.length);
            assertEquals("Data.ush", reverse[0].getContainingFile().getName());

            // Start with an incomplete call and accept an actual lookup item in the editor.
            var editor = myFixture.getEditor();
            var doc = editor.getDocument();
            com.intellij.openapi.command.WriteCommandAction.runWriteCommandAction(getProject(), () ->
                    doc.replaceString(start, text.indexOf(';', start), "Read"));
            move(start + 4);
            var choices = myFixture.completeBasic();
            assertNotNull(choices);
            var selected = Arrays.stream(choices).filter(i -> i.getLookupString().equals("ReadSurface")).findFirst().orElseThrow();
            myFixture.getLookup().setCurrentItem(selected);
            myFixture.finishLookup(com.intellij.codeInsight.lookup.Lookup.NORMAL_SELECT_CHAR);
            assertTrue(doc.getText(), doc.getText().contains("return ReadSurface();"));
            assertEquals(start + "ReadSurface(".length(), myFixture.getCaretOffset());

            // The input changes only in an unsaved, non-active document.
            var header = FileDocumentManager.getInstance().getDocument(material.getVirtualFile());
            assertNotNull(header);
            com.intellij.openapi.command.WriteCommandAction.runWriteCommandAction(getProject(), () ->
                    header.insertString(0, "float UpdatedLayer(float x) {return x;}\n"));
            PlatformTestUtil.waitWithEventsDispatching("unsaved header refresh",
                    () -> !workspace.get(helper.toNioPath(), start).hint("UpdatedLayer").isBlank(), 10);
            assertTrue(FileDocumentManager.getInstance().isDocumentUnsaved(header));

            checkNameInsertion(isolated, leaf, true);
            checkNameInsertion(connected, leaf, false);
            workspace.closed(isolated.toNioPath());
            workspace.closed(connected.toNioPath());
            workspace.closed(helper.toNioPath());
            if ("C++".equals(myFixture.getFile().getLanguage().getID()) && System.getenv("HYDROGEN_UE_ROOT") != null) {
                verifyLocalHelper();
                String localHeader = System.getenv("HYDROGEN_TEST_HEADER");
                if (localHeader != null) verifyLocalConstant(Path.of(localHeader));
            }
        } finally {
            WriteAction.run(() -> {
                manager.removeAssociation(type, matcher);
                if (previous != UnknownFileType.INSTANCE) manager.associate(previous, matcher);
            });
        }
    }

    private void checkNameInsertion(VirtualFile file, String text, boolean detached) {
        myFixture.configureFromExistingVirtualFile(file);
        int start = text.indexOf("(P") + 1;
        var workspace = getProject().getService(UeWorkspace.class);
        PlatformTestUtil.waitWithEventsDispatching("constant index", () ->
                !workspace.get(file.toNioPath(), start).hint("PI").isEmpty(), 15);
        move(start + 1);
        var items = myFixture.completeBasic();
        assertNotNull(items);
        var pi = Arrays.stream(items).filter(item -> item.getLookupString().equals("PI")).findFirst().orElseThrow();
        var label = new LookupElementPresentation();
        pi.renderElement(label);
        assertEquals("MaterialFloat", label.getTypeText());
        assertTrue(label.getTailText(), label.getTailText().contains("/Engine/Private/Common.ush"));
        assertEquals(detached, label.getTailText().contains("visibility unconfirmed"));
        myFixture.getLookup().setCurrentItem(pi);
        myFixture.finishLookup(com.intellij.codeInsight.lookup.Lookup.NORMAL_SELECT_CHAR);
        assertEquals(text.replace("(P ", "(PI "), myFixture.getEditor().getDocument().getText());
        assertTargets(start + 1, "PI", "Common.ush");
        assertFalse("A C++ auto-import prompt should be dismissed",
                keepsQuestion("使用宏 'PI' (#include \"Math/Example.h\")? (Alt+Enter应用或Esc取消)"));
        assertFalse(keepsQuestion("使用宏 'PI' (#include 'Math/Example.h')? (Alt+Enter应用或Esc取消)"));
        assertFalse(keepsQuestion("使用宏 ‘PI’ (#include\u00a0“Math/Example.h”)？"));
        assertTrue(keepsQuestion("Import 'PI' (#include \"Common.ush\")?"));
        assertTrue(keepsQuestion("Import 'PITCH' (#include \"Example.h\")?"));
        assertTrue(keepsQuestion("Error in #include \"Example.h\""));
        move(1); // Rider can offer the nearest visible import even when the caret is on another line.
        assertFalse("Use the name in the question", keepsQuestion("使用宏 'PI' (#include 'Math/Example.h')?"));
        if (detached) {
            workspace.closed(file.toNioPath());
            var pending = showQuestion("Import 'PI' (#include \"Math/Example.h\")?");
            PlatformTestUtil.waitWithEventsDispatching("revisit cold hint", () -> !pending.isVisible(), 10);
        }
        if (detached) {
            var ref = new com.hlsl.navigation.HlslSymbolReference(myFixture.getFile().findElementAt(start));
            assertNull("Discovery should not resolve a PSI reference", ref.resolve());
        }
    }

    private boolean keepsQuestion(String label) {
        var hint = showQuestion(label);
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue();
        return hint.isVisible();
    }

    private LightweightHint showQuestion(String label) {
        var hint = new LightweightHint(HintUtil.createQuestionLabel(label)) {
            boolean shown = true;
            @Override public boolean isVisible() { return shown; }
            @Override public void hide() { shown = false; }
        };
        com.intellij.openapi.application.ApplicationManager.getApplication().getMessageBus()
                .syncPublisher(EditorHintListener.TOPIC).hintShown(myFixture.getEditor(), hint, 0, new HintHint());
        return hint;
    }

    public void testNativeCppAndOtherHintsRemainAvailable() {
        myFixture.configureByText("normal.cpp", "int value = P<caret>I;");
        assertTrue(keepsQuestion("Import 'PI' (#include \"Example.h\")?"));
        assertTrue(UeImportHints.isHeaderQuestion("Use 'PI' (#include &lt;Math/Example.hpp&gt;)?", "PI"));
        assertFalse(UeImportHints.isHeaderQuestion("Use 'PI' (#include \"Data.hlsli\")?", "PI"));
        assertFalse(UeImportHints.isHeaderQuestion("PI (#include \"Data.h\")", "PI"));
        assertTrue(UeImportHints.isHeaderQuestion("使用宏 'PI' (#include\n\"Math/Example.h\")? (Alt+Enter)", "PI"));
        assertTrue(UeImportHints.isHeaderQuestion("Use 'PI' (＃include \"Math/Example.\u200bh\")?", "PI"));
        assertFalse(UeImportHints.isHeaderQuestion("Use 'PI' (#include\n\"Common.ush\")?", "PI"));
        assertFalse(UeImportHints.isHeaderQuestion("Use 'PI' (#include \"Data.hlsl\")?", "PI"));
    }

    private void verifyLocalConstant(Path path) {
        com.intellij.openapi.vfs.newvfs.impl.VfsRootAccess.allowRootAccess(getTestRootDisposable(),
                path.getParent().getParent().toString());
        var vf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path);
        assertNotNull(vf);
        var psi = PsiManager.getInstance(getProject()).findFile(vf);
        assertNotNull(psi);
        assertEquals("C++", psi.getLanguage().getID());
        var doc = FileDocumentManager.getInstance().getDocument(vf);
        assertNotNull(doc);
        var viewer = EditorFactory.getInstance().createViewer(doc, getProject());
        try {
            var service = getProject().getService(UeWorkspace.class);
            int start = doc.getText().indexOf("(PI") + 1;
            assertTrue(start > 0);
            PlatformTestUtil.waitWithEventsDispatching("constant context", () ->
                    !service.get(path, start).hint("PI").isEmpty(), 30);
            var view = service.get(path, start);
            for (String prefix : List.of("P", "PI")) {
                int offset = start + prefix.length();
                assertTrue(new UeCompletionContributor().invokeAutoPopup(psi.findElementAt(start), prefix.charAt(prefix.length() - 1)));
                viewer.getCaretModel().moveToOffset(offset);
                for (boolean auto : List.of(false, true)) {
                    var params = new CompletionParameters(psi.findElementAt(start), psi, CompletionType.BASIC,
                            offset, auto ? 0 : 1, viewer, () -> auto);
                    var results = new ArrayList<String>();
                    CompletionService.getCompletionService().performCompletion(params, result -> {
                        var item = result.getLookupElement();
                        if (!item.getLookupString().equals("PI")) return;
                        if (auto) assertTrue(item.isWorthShowingInAutoPopup());
                        var label = new LookupElementPresentation();
                        item.renderElement(label);
                        results.add(label.getTypeText() + " " + label.getTailText());
                    });
                    assertTrue(results.toString(), results.stream().anyMatch(s -> s.contains("MaterialFloat")
                            && s.contains("/Engine/Private/Common.ush")
                            && s.contains("visibility unconfirmed") == view.entries.isEmpty()));
                    System.out.println("Rider constant prefix=" + prefix + " auto=" + auto
                            + " unconfirmed=" + view.unconfirmed("PI"));
                }
            }
            var targets = GotoDeclarationAction.findAllTargetElements(getProject(), viewer, start + 1);
            assertEquals(1, targets.length);
            assertEquals("Common.ush", targets[0].getContainingFile().getName());
            assertTrue(targets[0].getContainingFile().getText().startsWith("PI", targets[0].getTextOffset()));
        } finally {
            getProject().getService(UeWorkspace.class).closed(vf.toNioPath());
            EditorFactory.getInstance().releaseEditor(viewer);
        }
    }

    /** Never configure the fixture with engine files: use a read-only viewer over the real document. */
    private void verifyLocalHelper() {
        var options = new UeSettings.Options();
        options.project = System.getenv().getOrDefault("HYDROGEN_UE_PROJECT", "");
        getProject().getService(UeSettings.class).loadState(options);
        var path = Path.of(System.getenv("HYDROGEN_UE_ROOT"), "Engine/Shaders/Private/ShadingModelsMaterial.ush");
        com.intellij.openapi.vfs.newvfs.impl.VfsRootAccess.allowRootAccess(getTestRootDisposable(),
                path.getParent().toString(), path.getParent().getParent().getParent()
                        .resolve("Source/Runtime/Engine/Private/Materials").toString());
        var vf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path);
        assertNotNull(vf);
        var psi = PsiManager.getInstance(getProject()).findFile(vf);
        assertNotNull(psi);
        assertEquals("C++", psi.getLanguage().getID());
        var document = FileDocumentManager.getInstance().getDocument(vf);
        assertNotNull(document);
        var editor = EditorFactory.getInstance().createViewer(document, getProject());
        try {
            var service = getProject().getService(UeWorkspace.class);
            String text = document.getText();
            int use = text.indexOf("GBuffer.CustomData");
            assertTrue(use > 0);
            PlatformTestUtil.waitWithEventsDispatching("UE context", () ->
                    !service.get(path, use).hint("GetMaterialCustomData0").isBlank(), 30);
            List<String> names = new ArrayList<>(List.of("GetMaterialSubsurfaceDataRaw", "GetMaterialCustomData0",
                    "CustomData", "MATERIAL_SHADINGMODEL_SUBSURFACE"));
            String custom = System.getenv("HYDROGEN_TEST_MACRO");
            if (custom != null && !custom.isBlank()) names.add(custom);
            for (String name : names) {
                int start = name.equals("CustomData") ? use + 8 : text.indexOf(name);
                if (start < 0 && name.equals("GetMaterialSubsurfaceDataRaw") && custom == null) continue;
                assertTrue(name, start >= 0);
                int offset = start + Math.min(name.length() - 1, 12);
                editor.getCaretModel().moveToOffset(offset);
                var params = new CompletionParameters(psi.findElementAt(offset), psi, CompletionType.BASIC,
                        offset, 1, editor, () -> false);
                var labels = new ArrayList<String>();
                CompletionService.getCompletionService().performCompletion(params, result -> {
                    var item = result.getLookupElement();
                    if (item.getLookupString().equals(name)) {
                        var label = new LookupElementPresentation();
                        item.renderElement(label);
                        labels.add(label.getItemText() + " " + label.getTailText() + " " + label.getTypeText());
                    }
                });
                System.out.println("Rider PSI lookup " + labels);
                assertFalse(name, labels.isEmpty());
                var targets = GotoDeclarationAction.findAllTargetElements(getProject(), editor, offset);
                var files = Arrays.stream(targets).map(t -> t.getContainingFile().getName()).toList();
                System.out.println("Rider PSI navigation " + files);
                for (var t : targets) assertTrue(t.getContainingFile().getText().startsWith(name, t.getTextOffset()));
                if (name.startsWith("Get")) {
                    assertContainsElements(files, "MaterialTemplate.ush");
                    editor.getCaretModel().moveToOffset(start + name.length() + 1);
                    var parameters = new MockCreateParameterInfoContext(editor, psi);
                    assertNotNull(new HlslParameterInfoHandler().findElementForParameterInfo(parameters));
                    assertEquals(name + "(FPixelMaterialInputs PixelMaterialInputs)",
                            ((Signature) parameters.getItemsToShow()[0]).label());
                } else if (name.equals("CustomData")) assertContainsElements(files, "DeferredShadingCommon.ush");
                else assertContainsElements(files, "Definitions.usf", "HLSLMaterialTranslator.cpp");
            }
        } finally {
            getProject().getService(UeWorkspace.class).closed(vf.toNioPath());
            EditorFactory.getInstance().releaseEditor(editor);
        }
    }

    private void move(int offset) { myFixture.getEditor().getCaretModel().moveToOffset(offset); }

    private void assertTargets(int offset, String name, String... files) {
        move(offset);
        var targets = GotoDeclarationAction.findAllTargetElements(getProject(), myFixture.getEditor(), offset);
        var names = Arrays.stream(targets).map(t -> t.getContainingFile().getName()).toList();
        assertContainsElements(names, files);
        for (var target : targets) {
            assertTrue(target.getContainingFile().getText().startsWith(name, target.getTextOffset()));
        }
    }
}
