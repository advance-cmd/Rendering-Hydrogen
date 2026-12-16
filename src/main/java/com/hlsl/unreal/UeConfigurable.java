package com.hlsl.unreal;

import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory;
import com.intellij.openapi.options.Configurable;
import com.intellij.openapi.options.ConfigurationException;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.TextBrowseFolderListener;
import com.intellij.openapi.ui.TextFieldWithBrowseButton;
import com.intellij.ui.components.JBTextArea;
import com.intellij.util.ui.FormBuilder;
import org.jetbrains.annotations.NotNull;

import javax.swing.*;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;

public final class UeConfigurable implements Configurable {
    private final Project project;
    private TextFieldWithBrowseButton engine, game, material, capture;
    private JTextField platform, entry;
    private JBTextArea mappings;

    public UeConfigurable(Project project) { this.project = project; }
    @Override public @NotNull String getDisplayName() { return "Rendering - Hydrogen / Unreal Engine"; }

    private TextFieldWithBrowseButton browse(boolean folder) {
        var field = new TextFieldWithBrowseButton();
        var descriptor = folder ? FileChooserDescriptorFactory.createSingleFolderDescriptor()
                : FileChooserDescriptorFactory.createSingleFileDescriptor();
        field.addBrowseFolderListener(new TextBrowseFolderListener(descriptor, project));
        return field;
    }

    @Override public JComponent createComponent() {
        engine = browse(true);
        game = browse(true);
        material = browse(false);
        capture = browse(false);
        entry = new JTextField(42);
        platform = new JTextField(42);
        mappings = new JBTextArea(4, 42);
        var form = FormBuilder.createFormBuilder()
                .addComponent(new JLabel("Leave overrides blank for automatic discovery. Paths are local to this workspace."))
                .addLabeledComponent("Engine folder or UE root:", engine)
                .addLabeledComponent("Project folder (.uproject):", game)
                .addLabeledComponent("Shader entry (.usf):", entry)
                .addComponent(new JLabel("Use a filename or virtual path such as /Engine/Private/BasePassPixelShader.usf."))
                .addLabeledComponent("Platform (e.g. PCD3D_SM6):", platform)
                .addLabeledComponent("Generated Material.ush:", material)
                .addLabeledComponent("ShaderDebugInfo .usf capture:", capture)
                .addComponent(new JLabel("Only the selected capture supplies recorded values. Other variants are candidates."))
                .addLabeledComponent("Virtual directories (one /Prefix=absolute-folder per line):", new JScrollPane(mappings), true)
                .addComponentFillVertically(new JPanel(), 0).getPanel();
        reset();
        return form;
    }

    private UeSettings settings() { return project.getService(UeSettings.class); }

    @Override public void reset() {
        var s = settings().getState();
        engine.setText(s.engine);
        game.setText(s.project);
        material.setText(s.material);
        capture.setText(s.capture);
        entry.setText(s.entry);
        platform.setText(s.platform);
        mappings.setText(s.mappings);
    }

    @Override public boolean isModified() {
        var s = settings().getState();
        return !engine.getText().equals(s.engine) || !game.getText().equals(s.project)
                || !material.getText().equals(s.material) || !capture.getText().equals(s.capture)
                || !platform.getText().equals(s.platform) || !entry.getText().equals(s.entry)
                || !mappings.getText().equals(s.mappings);
    }

    @Override public void apply() throws ConfigurationException {
        var s = new UeSettings.Options();
        s.engine = engine.getText().strip();
        s.project = game.getText().strip();
        s.material = material.getText().strip();
        s.capture = capture.getText().strip();
        s.entry = entry.getText().strip();
        s.platform = platform.getText().strip();
        s.mappings = mappings.getText().strip();
        try {
            for (String path : new String[]{s.engine, s.project, s.material, s.capture}) {
                if (!path.isBlank() && !Path.of(path).isAbsolute()) throw new ConfigurationException("Use an absolute path: " + path);
            }
            for (String line : s.mappings.lines().toList()) {
                if (line.isBlank()) continue;
                var pair = line.split("=", 2);
                if (pair.length != 2 || !pair[0].strip().startsWith("/") || !Path.of(pair[1].strip()).isAbsolute())
                    throw new ConfigurationException("Expected /Prefix=absolute-folder: " + line);
            }
        } catch (InvalidPathException ex) {
            throw new ConfigurationException(ex.getMessage());
        }
        settings().loadState(s);
        project.getService(UeWorkspace.class).refresh(true);
    }

    @Override public void disposeUIResources() {
        engine = game = material = capture = null;
        platform = entry = null;
        mappings = null;
    }
}
