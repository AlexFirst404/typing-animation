package dev.typinganimation.mc;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.sounds.SoundEvent;

/** Small Minecraft API differences used by the shared 26.x client screens and probes. */
public final class MinecraftUi {
    private MinecraftUi() {
    }

    public static boolean isVisible(AbstractWidget widget) {
        return widget.visible;
    }

    public static void setVisible(AbstractWidget widget, boolean visible) {
        widget.visible = visible;
    }

    static KeyEvent keyEvent(int key, int keycode, int modifiers) {
        return new KeyEvent(key, keycode, modifiers);
    }

    static boolean mouseAt(Minecraft client, double x, double y) {
        return client.mouseHandler.xpos() == x && client.mouseHandler.ypos() == y;
    }

    static SimpleSoundInstance uiSound(SoundEvent event, float pitch, float volume) {
        return SimpleSoundInstance.forUI(event, pitch, volume);
    }
}
