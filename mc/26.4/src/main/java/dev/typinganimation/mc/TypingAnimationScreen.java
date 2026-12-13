package dev.typinganimation.mc;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

/** Adapts the native extraction entry points for the shared settings and test screens. */
abstract class TypingAnimationScreen extends Screen {
    TypingAnimationScreen(Component title) {
        super(title);
    }

    @Override
    public final void extractRenderState(GuiGraphicsExtractor graphics) {
        extractTypingState(graphics, graphics.mouseX(), graphics.mouseY(), graphics.partialTicks());
    }

    protected void extractTypingState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
        super.extractRenderState(graphics);
    }

    @Override
    public final void extractBackground(GuiGraphicsExtractor graphics) {
        extractTypingBackground(graphics, graphics.mouseX(), graphics.mouseY(), graphics.partialTicks());
    }

    protected void extractTypingBackground(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
        super.extractBackground(graphics);
    }
}
