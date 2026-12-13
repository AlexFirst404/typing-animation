package dev.typinganimation.mixin;

import dev.typinganimation.core.FieldKind;
import dev.typinganimation.core.TypingSoundAction;
import dev.typinganimation.mc.TypingSounds;
import net.minecraft.client.gui.screens.inventory.AbstractSignEditScreen;
import net.minecraft.client.input.KeyEvent;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** The sign editor consumes Enter before dispatching ordinary input to the EditBox. */
@Mixin(AbstractSignEditScreen.class)
public abstract class SignSoundMixin {
    @Inject(method = "keyPressed", at = @At(value = "INVOKE", shift = At.Shift.AFTER,
            target = "Lnet/minecraft/client/gui/screens/inventory/AbstractSignEditScreen$SignLineEditBox;moveCursorToEnd(Z)V"))
    private void typinganimation$lineConfirmed(KeyEvent event, CallbackInfoReturnable<Boolean> ci) {
        TypingSounds.action(TypingSoundAction.ENTER, FieldKind.SIGN, false);
    }
}
