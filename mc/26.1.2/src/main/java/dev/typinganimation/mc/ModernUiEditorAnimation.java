package dev.typinganimation.mc;

import dev.typinganimation.core.CharTransform;
import dev.typinganimation.core.ConfigManager;
import dev.typinganimation.core.FieldAnimationState;
import dev.typinganimation.core.TypingConfig;
import dev.typinganimation.core.compat.ModernUiTextLayoutAccess;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.locale.Language;
import net.minecraft.network.chat.Style;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.util.FormattedCharSink;

import java.util.Arrays;

/** Animates separable Modern UI text runs while its editor retains all input, shaping and caret decisions. */
public final class ModernUiEditorAnimation implements FormattedCharSink {
    private static ModernUiTextLayoutAccess layoutAccess;

    private final CharTransform transform = new CharTransform();
    private Style[] styles = new Style[64];
    private String value;
    private int nextIndex, length, lastScroll = -1;
    private float baseX, baseY;
    private boolean matches, decorated, shadow;

    public void begin(WidgetAnimation anim, EditBox box, GuiGraphicsExtractor graphics,
                      int x, int y, int scroll, String value, boolean nativeOnly) {
        this.value = value;
        if (nativeOnly || Language.getInstance().isDefaultRightToLeft() || !ModernUiTextLayoutAccess.simpleText(value)
                || scroll < 0 || scroll > value.length()) {
            anim.resetAll();
            this.value = null;
            lastScroll = -1;
            return;
        }
        if (scroll != lastScroll) {
            // The upstream editor keeps its own scroll position. Reset rather than moving old glyphs in the wrong viewport.
            anim.resetAll();
            lastScroll = scroll;
        }
        TypingRenderer.beginMultiline(anim, box, graphics, x, y, scroll, value, box.isFocused());
        if (anim.frameActive) {
            anim.setClip(box.getX(), y - 1, box.getX() + box.getWidth(), y + 11);
            nextIndex = scroll;
            baseX = graphics.pose().m20();
            baseY = graphics.pose().m21();
            shadow = true;
        }
    }

    @Override
    public boolean accept(int index, Style style, int codePoint) {
        int sourceIndex = nextIndex + length;
        if (sourceIndex >= value.length() || codePoint != value.charAt(sourceIndex)) {
            matches = false;
            return false;
        }
        if (length == styles.length) {
            styles = Arrays.copyOf(styles, styles.length * 2);
        }
        styles[length++] = style;
        decorated |= style.isUnderlined() || style.isStrikethrough() || style.isObfuscated();
        return true;
    }

    public boolean text(WidgetAnimation anim, EditBox box, GuiGraphicsExtractor graphics, Font font,
                        FormattedCharSequence sequence, int x, int y, int color, boolean shadow) {
        if (!anim.frameActive || value == null) {
            return false;
        }
        length = 0;
        matches = true;
        decorated = false;
        boolean drew = false;
        try {
            sequence.accept(this);
            if (!matches) {
                anim.resetAll();
                value = null;
                return false;
            }
            if (length == 0) {
                return false;
            }
            int start = nextIndex;
            nextIndex += length;
            if (decorated) {
                return false;
            }
            if (layoutAccess == null) {
                layoutAccess = ModernUiTextLayoutAccess.open(FormattedCharSequence.class);
            }
            ModernUiTextLayoutAccess.Layout layout = layoutAccess.layout(sequence);
            if (!layout.separable(value, start, length)) {
                return false;
            }

            var pose = graphics.pose();
            float scaleSquared = pose.m00() * pose.m00() + pose.m01() * pose.m01();
            // Modern UI translates the pose for its second segment to retain its fractional text advance.
            float dx = ((pose.m20() - baseX) * pose.m00() + (pose.m21() - baseY) * pose.m01()) / scaleSquared;
            if (!Float.isFinite(dx)) {
                return false;
            }
            this.shadow = shadow;
            FieldAnimationState state = anim.state;
            TypingConfig config = ConfigManager.get();
            boolean animate = !anim.idle;
            if (animate) {
                pose.pushMatrix();
                pose.translate(-dx, 0f);
            }
            try {
                if (animate) {
                    graphics.enableScissor(anim.clipX0, anim.clipY0, anim.clipX1, anim.clipY1);
                }
                try {
                    float targetX = x + dx;
                    for (int i = 0; i < length; i++) {
                        int index = start + i;
                        int codePoint = value.charAt(index);
                        float advance = layout.advances()[i];
                        float glyphX = state.layoutChar(index, targetX, y,
                                advance, codePoint, styles[i], color);
                        targetX += advance;
                        if (animate && codePoint != ' ') {
                            drew = true;
                            state.appearTransform(index, config, transform);
                            TypingRenderer.drawGlyph(graphics, font, codePoint, styles[i], glyphX, y,
                                    advance, transform, color, shadow, i == 0);
                        }
                    }
                } finally {
                    if (animate) {
                        graphics.disableScissor();
                    }
                }
            } finally {
                if (animate) {
                    pose.popMatrix();
                }
            }
            return animate;
        } catch (ReflectiveOperationException | LinkageError | RuntimeException failure) {
            TypingRenderer.fail(anim, box, failure);
            return drew;
        } finally {
            Arrays.fill(styles, 0, length, null);
        }
    }

    public void end(WidgetAnimation anim, EditBox box, Font font) {
        value = null;
        TypingRenderer.end(anim, box, font, shadow);
    }
}
