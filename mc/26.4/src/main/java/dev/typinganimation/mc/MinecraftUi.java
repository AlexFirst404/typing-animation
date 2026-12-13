package dev.typinganimation.mc;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.MouseHandler;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.core.Holder;
import net.minecraft.sounds.SoundEvent;

import com.mojang.blaze3d.platform.Window;

/** Small Minecraft API differences used by the shared 26.x client screens and probes. */
public final class MinecraftUi {
    private MinecraftUi() {
    }

    public static boolean isVisible(AbstractWidget widget) {
        return widget.isVisible();
    }

    public static void setVisible(AbstractWidget widget, boolean visible) {
        widget.setVisible(visible);
    }

    static KeyEvent keyEvent(int key, int keycode, int modifiers) {
        return new KeyEvent(key, keycode, modifiers, false);
    }

    static boolean mouseAt(Minecraft client, double x, double y) {
        Window window = client.getWindow();
        return client.mouseHandler.getScaledXPos(window) == MouseHandler.getScaledXPos(window, x)
                && client.mouseHandler.getScaledYPos(window) == MouseHandler.getScaledYPos(window, y);
    }

    static SimpleSoundInstance uiSound(SoundEvent event, float pitch, float volume) {
        return SimpleSoundInstance.forUI(Holder.direct(event), pitch, volume);
    }
}
