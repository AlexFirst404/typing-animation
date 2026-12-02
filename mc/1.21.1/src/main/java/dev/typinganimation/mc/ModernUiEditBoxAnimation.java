package dev.typinganimation.mc;

import dev.typinganimation.core.ConfigManager;
import dev.typinganimation.core.FieldKind;
import dev.typinganimation.core.compat.ModernUiTextLayoutAccess;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.locale.Language;
import net.minecraft.network.chat.Style;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.util.StringDecomposer;
import org.joml.Matrix4f;

/** Supplies typing effects to Modern UI's own single-line text draws. */
public final class ModernUiEditBoxAnimation {
    private GuiGraphics graphics;
    private float baseX;
    private float baseY;

    public void begin(EditBox box, WidgetAnimator animator, GuiGraphics gg, Font font, String value, int displayPos,
                      int cursorPos, int highlightPos) {
        graphics = null;
        if (cursorPos != highlightPos || Language.getInstance().isDefaultRightToLeft()
                || (!animator.preview && !FieldKind.isAnimated(animator.kind, ConfigManager.get()))) {
            animator.disable();
            return;
        }
        Matrix4f pose = gg.pose().last().pose();
        if (!LayoutApi.available() || !ModernUiTextLayoutAccess.simpleText(value) || pose.m00() != 1f || pose.m11() != 1f
                || pose.m01() != 0f || pose.m10() != 0f) {
            animator.disable();
            return;
        }
        EditBoxHooks.begin(box, animator, font, value, displayPos, cursorPos, highlightPos);
        if (!animator.active) return;
        graphics = gg;
        baseX = pose.m30();
        baseY = pose.m31();
    }

    public int drawFormatted(EditBox box, WidgetAnimator animator, GuiGraphics gg, Font font,
                             FormattedCharSequence text, int x, int y, int color, boolean shadow) {
        if (graphics != gg || !animator.active) return gg.drawString(font, text, x, y, color, shadow);
        int start = animator.segment++ == 0 ? animator.displayPos : animator.cursorPos;
        return draw(box, animator, gg, font, text, text, x, y, color, shadow, start);
    }

    public int drawPlain(EditBox box, WidgetAnimator animator, GuiGraphics gg, Font font, String text,
                         int x, int y, int color, boolean shadow) {
        if (graphics != gg || !animator.active) return gg.drawString(font, text, x, y, color, shadow);
        FormattedCharSequence sequence = sink -> StringDecomposer.iterateFormatted(text, Style.EMPTY, sink);
        return draw(box, animator, gg, font, text, sequence, x, y, color, shadow, animator.displayPos);
    }

    private int draw(EditBox box, WidgetAnimator animator, GuiGraphics gg, Font font, Object original,
                     FormattedCharSequence sequence, int x, int y, int color, boolean shadow, int start) {
        try {
            Matrix4f pose = gg.pose().last().pose();
            float shift = pose.m30() - baseX;
            if (pose.m31() == baseY && Float.isFinite(shift)) {
                animator.shadow = shadow;
                return TypingRenderer.drawModernUiSequence(gg, font, original, sequence, x, y, color, shadow,
                        animator, start, shift, LayoutApi.INSTANCE);
            }
        } catch (ReflectiveOperationException e) {
            LayoutApi.disable();
            animator.disable();
        } catch (RuntimeException e) {
            TypingRenderer.fail(animator, box, e);
        }
        return original instanceof String plain
                ? gg.drawString(font, plain, x, y, color, shadow)
                : gg.drawString(font, sequence, x, y, color, shadow);
    }

    public void end(EditBox box, WidgetAnimator animator) {
        GuiGraphics gg = graphics;
        graphics = null;
        if (gg == null || !animator.active) return;
        try {
            if (animator.animate(ConfigManager.get(), box.isFocused())) {
                TypingRenderer.drawGhosts(gg, animator);
            }
        } catch (RuntimeException e) {
            TypingRenderer.fail(animator, box, e);
        } finally {
            TypingRenderer.endFrame(animator, box);
        }
    }

    private static final class LayoutApi {
        private static ModernUiTextLayoutAccess INSTANCE = open();

        private static ModernUiTextLayoutAccess open() {
            try {
                return ModernUiTextLayoutAccess.open(FormattedCharSequence.class);
            } catch (ReflectiveOperationException | LinkageError e) {
                return null;
            }
        }

        private static boolean available() { return INSTANCE != null; }
        private static void disable() { INSTANCE = null; }
    }
}
