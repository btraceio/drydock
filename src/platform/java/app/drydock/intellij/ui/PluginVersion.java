package app.drydock.intellij.ui;

import com.intellij.ide.plugins.IdeaPluginDescriptor;
import com.intellij.ide.plugins.PluginManagerCore;
import com.intellij.openapi.extensions.PluginId;

/**
 * The installed plugin's own version string, the one build.gradle.kts stamps
 * into the plugin descriptor. Dev builds append git provenance
 * (0.1.0+&lt;short-hash&gt;[.dirty]); release builds carry the exact tag
 * version. The single source for every view that shows it.
 */
public final class PluginVersion {

    /** The plugin id in plugin.xml; a compile-time constant, readable without the IDE. */
    public static final String PLUGIN_ID = "io.btrace.drydock";

    private PluginVersion() {
    }

    /**
     * The version of the installed Drydock plugin, or {@code ""} when the
     * descriptor cannot be resolved (never the case once the plugin loaded).
     */
    public static String current() {
        IdeaPluginDescriptor descriptor = PluginManagerCore.getPlugin(PluginId.getId(PLUGIN_ID));
        if (descriptor == null) {
            return "";
        }
        String version = descriptor.getVersion();
        return version == null ? "" : version;
    }
}
