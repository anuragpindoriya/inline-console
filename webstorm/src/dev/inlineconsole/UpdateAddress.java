package dev.inlineconsole;

import com.intellij.openapi.updateSettings.impl.UpdateSettingsProvider;
import org.jetbrains.annotations.NotNull;

import java.util.List;

/**
 * Has WebStorm check this project's GitHub releases for new versions, like it checks JetBrains Marketplace.
 * build.yml attaches updatePlugins.xml to every release; this address always leads to the newest one.
 */
public final class UpdateAddress implements UpdateSettingsProvider {
    @Override
    public @NotNull List<String> getPluginRepositories() {
        return List.of("https://github.com/anuragpindoriya/inline-console/releases/latest/download/updatePlugins.xml");
    }
}
