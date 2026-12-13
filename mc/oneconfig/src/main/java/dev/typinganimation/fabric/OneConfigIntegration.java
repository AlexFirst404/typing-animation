package dev.typinganimation.fabric;

import dev.typinganimation.core.ConfigManager;
import dev.typinganimation.core.TypingAnimationMod;
import dev.typinganimation.mc.ConfigScreen;
import org.polyfrost.oneconfig.api.config.v1.Config;
import org.polyfrost.oneconfig.api.config.v1.ConfigEntrypoint;
import org.polyfrost.oneconfig.api.config.v1.Properties;
import org.polyfrost.oneconfig.api.config.v1.Property;
import org.polyfrost.oneconfig.api.config.v1.Tree;
import org.polyfrost.oneconfig.api.config.v1.Visualizer;
import org.polyfrost.oneconfig.api.config.v1.backend.Backend;
import org.polyfrost.oneconfig.api.platform.v1.Platform;
import org.polyfrost.oneconfig.api.platform.v1.ScreenPlatform;

import java.util.function.Consumer;
import java.util.function.Supplier;

/** Optional OneConfig entrypoint. Both screens edit the mod's existing config. */
public final class OneConfigIntegration implements ConfigEntrypoint {
    @Override
    public void registerConfigs(Context context) {
        context.originalScreen(OneConfigIntegration::openSettings);
        new QuickSettings();
    }

    private static void openSettings() {
        ScreenPlatform screens = Platform.screen();
        screens.runOnUiThread(() -> screens.display(new ConfigScreen(screens.current())));
    }

    private static final class QuickSettings extends Config {
        private QuickSettings() {
            super(TypingAnimationMod.MOD_ID, "/assets/typinganimation/icon.png", "Typing Animation", Category.VISUALS);
        }

        @Override
        protected Tree makeTree() {
            Tree settings = Tree.tree(TypingAnimationMod.MOD_ID);
            settings.addMetadata(Backend.UI_ONLY_METADATA, true);
            settings.put(toggle("enabled", () -> ConfigManager.get().enabled,
                    value -> ConfigManager.get().enabled = value));
            settings.put(toggle("typingSounds", () -> ConfigManager.get().typingSounds,
                    value -> ConfigManager.get().typingSounds = value));

            Property<Void> fullSettings = Properties.dummy("fullSettings", "typinganimation.oneconfig.full_settings",
                    "typinganimation.oneconfig.full_settings.tooltip");
            fullSettings.addMetadata("visualizer", Visualizer.ButtonVisualizer.class);
            fullSettings.addMetadata("text", "typinganimation.oneconfig.open");
            fullSettings.addMetadata("runnable", (Runnable) OneConfigIntegration::openSettings);
            return settings.put(fullSettings);
        }

        private static Property<Boolean> toggle(String id, Supplier<Boolean> read, Consumer<Boolean> write) {
            String title = "typinganimation.config." + id;
            Property<Boolean> setting = Properties.functional(read, value -> {
                if (value != null && !value.equals(read.get())) {
                    write.accept(value);
                    ConfigManager.save();
                }
            }, id, title, title + ".tooltip", Boolean.class);
            setting.addMetadata("visualizer", Visualizer.SwitchVisualizer.class);
            return setting;
        }
    }
}
