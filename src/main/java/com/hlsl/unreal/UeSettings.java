package com.hlsl.unreal;

import com.intellij.openapi.components.PersistentStateComponent;
import com.intellij.openapi.components.Service;
import com.intellij.openapi.components.State;
import com.intellij.openapi.components.Storage;
import com.intellij.openapi.components.StoragePathMacros;
import org.jetbrains.annotations.NotNull;

/** Machine-specific shader overrides must not travel with the project. */
@Service(Service.Level.PROJECT)
@State(name = "HydrogenUnrealShaders", storages = @Storage(StoragePathMacros.WORKSPACE_FILE))
public final class UeSettings implements PersistentStateComponent<UeSettings.Options> {
    public static final class Options {
        public String engine = "";
        public String project = "";
        public String entry = "";
        public String platform = "";
        public String material = "";
        public String capture = "";
        public String mappings = "";
    }

    private volatile Options options = new Options();

    Options copy() {
        Options result = new Options();
        com.intellij.util.xmlb.XmlSerializerUtil.copyBean(options, result);
        return result;
    }

    @Override public @NotNull Options getState() { return options; }
    @Override public void loadState(@NotNull Options value) { options = value; }
}
