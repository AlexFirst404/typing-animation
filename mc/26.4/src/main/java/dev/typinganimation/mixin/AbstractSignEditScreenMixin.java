package dev.typinganimation.mixin;

import dev.typinganimation.core.FieldKind;
import dev.typinganimation.mc.SignAnimation;
import dev.typinganimation.mc.SignStateHolder;
import dev.typinganimation.mc.TypingStateHolder;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.AbstractSignEditScreen;
import net.minecraft.network.chat.Component;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Reuses the standard EditBox hooks for both editors and shares their caret across sign rows. */
@Mixin(AbstractSignEditScreen.class)
public abstract class AbstractSignEditScreenMixin extends Screen implements SignStateHolder {
    @Shadow @Final private String[] messages;
    @Unique private SignAnimation typinganimation$sign;

    protected AbstractSignEditScreenMixin(Component title) {
        super(title);
    }

    @Inject(method = "init", at = @At("TAIL"))
    private void typinganimation$attachSignLines(CallbackInfo ci) {
        SignAnimation animation = typinganimation$signAnimation();
        animation.resetCaret();
        for (GuiEventListener widget : children()) {
            if (widget instanceof EditBox && widget.getClass().getNestHost() == AbstractSignEditScreen.class
                    && widget instanceof TypingStateHolder holder) {
                animation.attachLine(holder);
            }
        }
    }

    @Inject(method = "removed", at = @At("HEAD"))
    private void typinganimation$resetSignCaret(CallbackInfo ci) {
        if (typinganimation$sign != null) {
            typinganimation$sign.resetCaret();
        }
    }

    @Override
    public SignAnimation typinganimation$signAnimation() {
        if (typinganimation$sign == null) {
            typinganimation$sign = new SignAnimation();
        }
        return typinganimation$sign;
    }

    @Override
    public String typinganimation$signMessage(int line) {
        return messages[line];
    }

    @Override
    public int typinganimation$signLine() {
        int line = 0;
        for (GuiEventListener widget : children()) {
            if (widget instanceof TypingStateHolder holder && holder.typinganimation$getFieldKind() == FieldKind.SIGN) {
                if (widget.isFocused()) return line;
                line++;
            }
        }
        return -1;
    }
}
