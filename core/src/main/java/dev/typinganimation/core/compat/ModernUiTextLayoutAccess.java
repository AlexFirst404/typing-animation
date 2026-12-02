package dev.typinganimation.core.compat;

import java.lang.reflect.Method;

/** Optional access to Modern UI's published text metrics without loading it on the vanilla path. */
public final class ModernUiTextLayoutAccess {
    private static final String ENGINE = "icyllis.modernui.mc.text.TextLayoutEngine";
    private static final float POSITION_TOLERANCE = 0.125f;

    private final Object engine;
    private final int advancesFlag;
    private final Method lookup;
    private final Method advances;
    private final Method positions;
    private final Method glyphs;
    private final Method totalAdvance;
    private final Method colorEmoji;

    private ModernUiTextLayoutAccess(Class<?> sequenceType) throws ReflectiveOperationException {
        Class<?> engineType = Class.forName(ENGINE, false, sequenceType.getClassLoader());
        engine = engineType.getMethod("getInstance").invoke(null);
        advancesFlag = engineType.getField("COMPUTE_ADVANCES").getInt(null);
        lookup = engineType.getMethod("lookupFormattedLayout", sequenceType, int.class);
        Class<?> layoutType = lookup.getReturnType();
        advances = layoutType.getMethod("getAdvances");
        positions = layoutType.getMethod("getPositions");
        glyphs = layoutType.getMethod("getGlyphs");
        totalAdvance = layoutType.getMethod("getTotalAdvance");
        colorEmoji = layoutType.getMethod("hasColorEmoji");
    }

    public static ModernUiTextLayoutAccess open(Class<?> sequenceType) throws ReflectiveOperationException {
        return new ModernUiTextLayoutAccess(sequenceType);
    }

    public Layout layout(Object sequence) throws ReflectiveOperationException {
        Object layout = lookup.invoke(engine, sequence, advancesFlag);
        return new Layout((float[]) advances.invoke(layout), (float[]) positions.invoke(layout),
                ((int[]) glyphs.invoke(layout)).length, (float) totalAdvance.invoke(layout),
                (boolean) colorEmoji.invoke(layout));
    }

    /** Arrays are borrowed from Modern UI's layout cache and must never be modified. */
    public record Layout(float[] advances, float[] positions, int glyphCount, float totalAdvance, boolean colorEmoji) {
        /** Reject ligatures, clusters, reorderings and positioning that separate draws cannot reproduce. */
        public boolean separable(String value, int start, int charCount) {
            if (colorEmoji || advances == null || positions == null || glyphCount > charCount
                    || advances.length != charCount || positions.length != 2 * glyphCount
                    || !Float.isFinite(totalAdvance)) {
                return false;
            }
            float x = 0f;
            int glyph = 0;
            for (int i = 0; i < charCount; i++) {
                float advance = advances[i];
                if (!Float.isFinite(advance) || advance <= 0f) {
                    return false;
                }
                boolean positioned = glyph < glyphCount
                        && Math.abs(positions[2 * glyph] - x) <= POSITION_TOLERANCE
                        && Math.abs(positions[2 * glyph + 1]) <= POSITION_TOLERANCE;
                if (positioned) {
                    glyph++;
                } else if (value.charAt(start + i) != ' ') {
                    return false;
                }
                x += advance;
            }
            return glyph == glyphCount && Math.abs(totalAdvance - x) <= POSITION_TOLERANCE;
        }
    }

    /** Simple left-to-right text only. Complex scripts and composition retain Modern UI's native rendering. */
    public static boolean simpleText(String value) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if ((c >= ' ' && c <= '~') || (c >= '\u0410' && c <= '\u044f') || c == '\u0401' || c == '\u0451') {
                continue;
            }
            return false;
        }
        return true;
    }
}
