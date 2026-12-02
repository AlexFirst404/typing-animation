package dev.typinganimation.mixin;

import net.minecraft.Util;

import dev.typinganimation.core.TypingConfig;

import dev.typinganimation.core.ConfigManager;

import dev.typinganimation.core.FieldKind;
import dev.typinganimation.mc.EditBoxHooks;
import dev.typinganimation.mc.ModernUiEditBoxAnimation;
import dev.typinganimation.mc.TypingStateHolder;
import dev.typinganimation.mc.WidgetAnimator;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.util.FormattedCharSequence;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Group;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Animated text for {@link EditBox}. In 1.20 / 1.20.1 vanilla, Fabric and Forge 46/47 (no EditBox patch) draw the two
 * text segments and the append caret with the 5-arg {@code GuiGraphics#drawString}. The 6-arg ({@code boolean
 * dropShadow}) overloads are redirected too, with {@code require = 0}, in case a loader build (NeoForge 47.1, which
 * the Forge jar also runs on) or another mod rewrites the calls the way NeoForge 21.x does; each {@link Group} needs
 * at least one injection, so a total miss fails loudly. {@code isBordered()} is private in 1.20.x, hence the
 * {@code bordered} shadow.
 */
@Mixin(EditBox.class)
public abstract class EditBoxMixin implements TypingStateHolder {
    @Shadow private int frame;

    @Shadow @Final private Font font;
    @Shadow private String value;
    @Shadow private int displayPos;
    @Shadow private int cursorPos;
    @Shadow private int highlightPos;
    @Shadow private int maxLength;
    @Shadow private boolean bordered;

    @Unique
    private WidgetAnimator typinganimation$animatorField;

    @Unique
    private ModernUiEditBoxAnimation typinganimation$modernUiAnimation;

    // The mixin plugin enables this only after wiring the recognised Modern UI render method.
    @Unique
    private static boolean typinganimation$modernUiHooked() { return false; }

    @Unique
    private void typinganimation$modernUiBegin(GuiGraphics gg) {
        if (typinganimation$modernUiAnimation == null) {
            typinganimation$modernUiAnimation = new ModernUiEditBoxAnimation();
        }
        typinganimation$modernUiAnimation.begin((EditBox) (Object) this, typinganimation$animator(), gg, font,
                value, displayPos, cursorPos, highlightPos, bordered);
    }

    @Unique
    private void typinganimation$modernUiEnd() {
        if (typinganimation$modernUiAnimation != null) {
            typinganimation$modernUiAnimation.end((EditBox) (Object) this, typinganimation$animator());
        }
    }

    @Unique
    private static float typinganimation$modernUiLegacyText(Object renderer, FormattedCharSequence text,
            float x, float y, int color, boolean shadow, Matrix4f matrix, MultiBufferSource source,
            Font.DisplayMode mode, int background, int light, EditBox owner) {
        EditBoxMixin mixin = (EditBoxMixin) (Object) owner;
        ModernUiEditBoxAnimation animation = mixin.typinganimation$modernUiAnimation;
        float end = animation == null ? Float.NaN : animation.drawFormatted(owner, mixin.typinganimation$animator(),
                text, x, y, color, shadow, matrix, source, mode, background, light);
        return Float.isNaN(end) ? ModernUiEditBoxAnimation.nativeFormatted(renderer, text, x, y, color, shadow,
                matrix, source, mode, background, light) : end;
    }

    @Unique
    private static float typinganimation$modernUiLegacyPlainText(Object renderer, String text,
            float x, float y, int color, boolean shadow, Matrix4f matrix, MultiBufferSource source,
            Font.DisplayMode mode, int background, int light, EditBox owner) {
        EditBoxMixin mixin = (EditBoxMixin) (Object) owner;
        ModernUiEditBoxAnimation animation = mixin.typinganimation$modernUiAnimation;
        float end = animation == null ? Float.NaN : animation.drawPlain(owner, mixin.typinganimation$animator(),
                text, x, y, color, shadow, matrix, source, mode, background, light);
        return Float.isNaN(end) ? ModernUiEditBoxAnimation.nativePlain(renderer, text, x, y, color, shadow,
                matrix, source, mode, background, light) : end;
    }

    @Override
    public WidgetAnimator typinganimation$animator() {
        WidgetAnimator a = typinganimation$animatorField;
        if (a == null) {
            a = new WidgetAnimator(FieldKind.OTHER);
            typinganimation$animatorField = a;
        }
        return a;
    }

    @Inject(method = "renderWidget", at = @At("HEAD"))
    private void typinganimation$begin(GuiGraphics gg, int mouseX, int mouseY, float partialTick, CallbackInfo ci) {
        if (typinganimation$modernUiHooked()) return;
        EditBoxHooks.begin((EditBox) (Object) this, typinganimation$animator(), font, value, displayPos, cursorPos,
                highlightPos, bordered);
    }

    /** The visible substring (one call per frame): lets the hooks split the segments without recomputing it. */
    @Redirect(method = "renderWidget", require = 0, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/gui/Font;plainSubstrByWidth(Ljava/lang/String;I)Ljava/lang/String;"))
    private String typinganimation$visible(Font f, String text, int maxWidth) {
        String s = f.plainSubstrByWidth(text, maxWidth);
        EditBoxHooks.visible(typinganimation$animator(), s);
        return s;
    }

    // ---------------------------------------------------------------- text segments (before / after the cursor)

    @Group(name = "typinganimation_editbox_text", min = 1)
    @Redirect(method = "renderWidget", require = 0, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/gui/GuiGraphics;drawString(Lnet/minecraft/client/gui/Font;Lnet/minecraft/util/FormattedCharSequence;III)I"))
    private int typinganimation$text(GuiGraphics gg, Font f, FormattedCharSequence text, int x, int y, int color) {
        return EditBoxHooks.drawText((EditBox) (Object) this, typinganimation$animator(), gg, f, text, x, y, color,
                true, false);
    }

    @Group(name = "typinganimation_editbox_text", min = 1)
    @Redirect(method = "renderWidget", require = 0, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/gui/GuiGraphics;drawString(Lnet/minecraft/client/gui/Font;Lnet/minecraft/util/FormattedCharSequence;IIIZ)I"))
    private int typinganimation$textShadowArg(GuiGraphics gg, Font f, FormattedCharSequence text, int x, int y,
                                              int color, boolean shadow) {
        return EditBoxHooks.drawText((EditBox) (Object) this, typinganimation$animator(), gg, f, text, x, y, color,
                shadow, true);
    }

    // ------------------------------- caret (String draws: 0 = suggestion, 1 = "_"; insert-mode bar = RenderType fill)

    @Group(name = "typinganimation_editbox_caret", min = 1)
    @Redirect(method = "renderWidget", require = 0, at = @At(value = "INVOKE", ordinal = 1,
            target = "Lnet/minecraft/client/gui/GuiGraphics;drawString(Lnet/minecraft/client/gui/Font;Ljava/lang/String;III)I"))
    private int typinganimation$caret(GuiGraphics gg, Font f, String text, int x, int y, int color) {
        return EditBoxHooks.drawCaretString((EditBox) (Object) this, typinganimation$animator(), gg, f, text, x, y,
                color, true, false);
    }

    @Group(name = "typinganimation_editbox_caret", min = 1)
    @Redirect(method = "renderWidget", require = 0, at = @At(value = "INVOKE", ordinal = 1,
            target = "Lnet/minecraft/client/gui/GuiGraphics;drawString(Lnet/minecraft/client/gui/Font;Ljava/lang/String;IIIZ)I"))
    private int typinganimation$caretShadowArg(GuiGraphics gg, Font f, String text, int x, int y, int color,
                                               boolean shadow) {
        return EditBoxHooks.drawCaretString((EditBox) (Object) this, typinganimation$animator(), gg, f, text, x, y,
                color, shadow, true);
    }

    /** Insert-mode caret bar ({@code RenderType.guiOverlay()}); the 1.20.x border uses the plain 5-int fill. */
    @Group(name = "typinganimation_editbox_caret", min = 1)
    @Redirect(method = "renderWidget", require = 0, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/gui/GuiGraphics;fill(Lnet/minecraft/client/renderer/RenderType;IIIII)V"))
    private void typinganimation$caretBar(GuiGraphics gg, RenderType type, int x1, int y1, int x2, int y2, int color) {
        EditBoxHooks.fillCaret((EditBox) (Object) this, typinganimation$animator(), gg, type, x1, y1, x2, y2, color);
    }

    @Inject(method = "renderWidget", at = @At("RETURN"))
    private void typinganimation$end(GuiGraphics gg, int mouseX, int mouseY, float partialTick, CallbackInfo ci) {
        EditBoxHooks.end((EditBox) (Object) this, typinganimation$animator(), gg, value, cursorPos, maxLength);
    }

    /** Changes only blink timing; vanilla retains focus, selection and viewport checks. */
    @Redirect(method = "renderWidget", at = @At(value = "FIELD", target = "Lnet/minecraft/client/gui/components/EditBox;frame:I", opcode = 180))
    private int typinganimation$customBlink(EditBox widget) {
        TypingConfig cfg = ConfigManager.get();
        long now = Util.getMillis();
        typinganimation$animator().cursorBlink.observe(value, now);
        boolean visible = typinganimation$animator().cursorBlink.visible(frame / 6 % 2 == 0, (long) frame * 50L, now, cfg,
                cfg.enabled && (typinganimation$animator().preview || dev.typinganimation.core.FieldKind.isAnimated(typinganimation$animator().kind, cfg)));
        return visible ? 0 : 6;
    }
}
