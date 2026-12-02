package dev.typinganimation.mc;

import dev.typinganimation.core.ConfigManager;
import dev.typinganimation.core.FieldKind;
import dev.typinganimation.core.compat.ModernUiTextLayoutAccess;
import dev.typinganimation.mixin.GuiGraphicsAccessor;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.locale.Language;
import net.minecraft.network.chat.Style;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.util.StringDecomposer;
import org.joml.Matrix4f;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;

/** Supplies typing effects to Modern UI's direct single-line text draws. */
public final class ModernUiEditBoxAnimation {
    private GuiGraphics graphics;

    public void begin(EditBox box, WidgetAnimator animator, GuiGraphics gg, Font font, String value, int displayPos,
                      int cursorPos, int highlightPos) {
        graphics = null;
        if (cursorPos != highlightPos || Language.getInstance().isDefaultRightToLeft()
                || (!animator.preview && !FieldKind.isAnimated(animator.kind, ConfigManager.get()))) {
            animator.disable();
            return;
        }
        if (LayoutApi.INSTANCE == null || !ModernUiTextLayoutAccess.simpleText(value)) {
            animator.disable();
            return;
        }
        EditBoxHooks.begin(box, animator, font, value, displayPos, cursorPos, highlightPos);
        if (animator.active) graphics = gg;
    }

    public float drawFormatted(EditBox box, WidgetAnimator animator, FormattedCharSequence text, float x, float y,
                               int color, boolean shadow, Matrix4f matrix, MultiBufferSource source,
                               Font.DisplayMode mode, int background, int light) {
        if (!canDraw(animator, matrix, source, mode, background, light)) return Float.NaN;
        int start = animator.segment++ == 0 ? animator.displayPos : animator.cursorPos;
        return draw(box, animator, text, x, y, color, shadow, start);
    }

    public float drawPlain(EditBox box, WidgetAnimator animator, String text, float x, float y,
                           int color, boolean shadow, Matrix4f matrix, MultiBufferSource source,
                           Font.DisplayMode mode, int background, int light) {
        if (!canDraw(animator, matrix, source, mode, background, light)) return Float.NaN;
        int start = animator.segment++ == 0 ? animator.displayPos : animator.cursorPos;
        FormattedCharSequence sequence = sink -> StringDecomposer.iterateFormatted(text, Style.EMPTY, sink);
        return draw(box, animator, sequence, x, y, color, shadow, start);
    }

    private boolean canDraw(WidgetAnimator animator, Matrix4f matrix, MultiBufferSource source,
                            Font.DisplayMode mode, int background, int light) {
        return graphics != null && animator.active && graphics.pose().last().pose() == matrix
                && ((GuiGraphicsAccessor) graphics).typinganimation$bufferSource() == source && mode == Font.DisplayMode.NORMAL && background == 0
                && light == GlyphDrawer.FULL_BRIGHT;
    }

    private float draw(EditBox box, WidgetAnimator animator, FormattedCharSequence sequence, float x, float y,
                       int color, boolean shadow, int start) {
        if (!Float.isFinite(x) || !Float.isFinite(y) || y != (int) y) return Float.NaN;
        try {
            animator.shadow = shadow;
            return TypingRenderer.drawModernUiSequence(graphics, animator.font, sequence, x, (int) y, color,
                    shadow, animator, start, LayoutApi.INSTANCE);
        } catch (ReflectiveOperationException e) {
            LayoutApi.INSTANCE = null;
            animator.disable();
            return Float.NaN;
        } catch (RuntimeException e) {
            TypingRenderer.fail(animator, box, e);
            return Float.NaN;
        }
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

    public static float nativeFormatted(Object renderer, FormattedCharSequence text, float x, float y, int color,
                                        boolean shadow, Matrix4f matrix, MultiBufferSource source,
                                        Font.DisplayMode mode, int background, int light) {
        try {
            return (float) NativeDraw.FORMATTED.invokeExact(renderer, text, x, y, color, shadow,
                    matrix, source, mode, background, light);
        } catch (Throwable t) {
            throw nativeFailure(t);
        }
    }

    public static float nativePlain(Object renderer, String text, float x, float y, int color, boolean shadow,
                                    Matrix4f matrix, MultiBufferSource source, Font.DisplayMode mode,
                                    int background, int light) {
        try {
            return (float) NativeDraw.PLAIN.invokeExact(renderer, text, x, y, color, shadow,
                    matrix, source, mode, background, light);
        } catch (Throwable t) {
            throw nativeFailure(t);
        }
    }

    private static RuntimeException nativeFailure(Throwable t) {
        if (t instanceof RuntimeException exception) return exception;
        if (t instanceof Error error) throw error;
        return new IllegalStateException("Modern UI text draw failed", t);
    }

    /** Initialized only if the optional bridge recognised Modern UI's two direct draw overloads. */
    private static final class NativeDraw {
        private static final MethodHandle FORMATTED = find(FormattedCharSequence.class);
        private static final MethodHandle PLAIN = find(String.class);

        private static MethodHandle find(Class<?> textType) {
            try {
                Class<?> rendererType = Class.forName("icyllis.modernui.mc.text.ModernTextRenderer", false,
                        ModernUiEditBoxAnimation.class.getClassLoader());
                MethodType method = MethodType.methodType(float.class, textType, float.class, float.class,
                        int.class, boolean.class, Matrix4f.class, MultiBufferSource.class, Font.DisplayMode.class,
                        int.class, int.class);
                return MethodHandles.publicLookup().findVirtual(rendererType, "drawText", method)
                        .asType(method.insertParameterTypes(0, Object.class));
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException("Modern UI direct text renderer is unavailable", e);
            }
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
    }
}
