package dev.typinganimation.mc;

import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.blaze3d.platform.NativeImage;
import dev.typinganimation.core.AppearStyle;
import dev.typinganimation.core.SoundPreset;
import dev.typinganimation.core.TypingSoundAction;
import dev.typinganimation.core.CharTransform;
import dev.typinganimation.core.ConfigManager;
import dev.typinganimation.core.FieldAnimationState;
import dev.typinganimation.core.RemoveStyle;
import dev.typinganimation.core.TypingAnimationMod;
import dev.typinganimation.core.TypingConfig;
import dev.typinganimation.mixin.StringSplitterAccessor;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.StringSplitter;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.MultiLineEditBox;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.screens.AccessibilityOnboardingScreen;
import net.minecraft.client.gui.screens.ChatScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.gui.screens.OptionsScreen;
import net.minecraft.client.gui.screens.PauseScreen;
import net.minecraft.client.resources.language.LanguageManager;
import net.minecraft.locale.Language;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.TranslatableContents;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;

/**
 * Dev self-test (docs/SPEC.md section 9), enabled by {@code TYPINGANIMATION_SELFTEST=1} or
 * {@code -Dtypinganimation.selftest=true}; screenshots with {@code TYPINGANIMATION_SELFTEST_SCREENSHOTS=1}. Driven
 * by the client tick ({@code MinecraftMixin}); runs a script of steps, then logs exactly
 * {@code [typinganimation] SELFTEST PASS} or {@code [typinganimation] SELFTEST FAIL: <reason>} and stops the client.
 */
public final class SelfTest {
    public static final boolean ENABLED = flag("TYPINGANIMATION_SELFTEST", "typinganimation.selftest");
    static final boolean SCREENSHOTS = flag("TYPINGANIMATION_SELFTEST_SCREENSHOTS",
            "typinganimation.selftest.screenshots");
    private static final String TAG = "[typinganimation] ";
    private static final int TIMEOUT_TICKS = 20 * 300;
    private static SelfTest instance;
    private static int screenshotCounter;

    private final List<Step> steps = new ArrayList<>();
    private Minecraft mc;
    private boolean started, finished;
    private int ticks, stableTicks;
    private int stepIndex, stepTicks;
    private TypingConfig original;
    private SelfTestScreen screen;
    private Screen signScreen;
    private net.minecraft.client.gui.screens.inventory.BookEditScreen bookScreen;
    private TypingConfig beforeBookTest;
    private int[] bookVanillaPixels;
    private java.util.concurrent.CompletableFuture<int[]> bookPixels;
    private CursorPixelProbe cursorProbe;
    private TypingConfig beforeCursorTest;
    private TypingConfig beforeSignTest;
    private TypingConfig beforeSoundTest;
    private String asyncFailure;
    private boolean asyncDone;
    private Button optionsButton;
    private ConfigScreen configScreen;
    private String originalLanguage;
    private CompletableFuture<Void> reload;
    private long multiCaretGlidesMark;

    private SelfTest() {
    }

    private static boolean flag(String env, String property) {
        String v = System.getenv(env);
        if (v == null) {
            v = System.getProperty(property);
        }
        return v != null && (v.equals("1") || v.equalsIgnoreCase("true"));
    }

    public static void onClientTick(Minecraft mc) {
        if (instance == null) {
            instance = new SelfTest();
        }
        instance.tick(mc);
    }

    // ================================================================ driver

    private void tick(Minecraft mc) {
        if (finished) {
            return;
        }
        this.mc = mc;
        ticks++;
        try {
            if (ticks > TIMEOUT_TICKS) {
                throw new AssertionError("timed out (step " + currentStepName() + ", screen " + mc.screen + ")");
            }
            if (!started) {
                boolean ready = mc.getOverlay() == null
                        && (mc.screen instanceof TitleScreen || mc.screen instanceof AccessibilityOnboardingScreen);
                stableTicks = ready ? stableTicks + 1 : 0;
                if (stableTicks >= 20) {
                    started = true;
                    log("started on " + mc.screen.getClass().getSimpleName());
                    buildScript();
                }
                return;
            }
            stepTicks++;
            // Steps without a delay run in the same tick as the step before them (e.g. a screenshot request right
            // after a keystroke).
            while (stepIndex < steps.size() && !finished) {
                Step step = steps.get(stepIndex);
                if (stepTicks < step.delay) {
                    return; // stepTicks = ticks since the previous step completed
                }
                if (!step.action.getAsBoolean()) {
                    if (stepTicks - step.delay > step.timeout) {
                        throw new AssertionError("step '" + step.name + "' did not complete within "
                                + step.timeout + " ticks");
                    }
                    return;
                }
                stepIndex++;
                stepTicks = 0;
            }
        } catch (Throwable t) {
            fail(t.getMessage() == null ? t.toString() : t.getMessage(), t);
        }
    }

    private String currentStepName() {
        return stepIndex < steps.size() ? steps.get(stepIndex).name : "-";
    }

    private record Step(String name, int delay, int timeout, BooleanSupplier action) {
    }

    /** Runs {@code action} once after {@code delay} ticks. */
    private void run(int delay, String name, Runnable action) {
        steps.add(new Step(name, delay, 0, () -> {
            action.run();
            return true;
        }));
    }

    /** Polls {@code condition} every tick after {@code delay} ticks until true, failing after {@code timeout}. */
    private void waitFor(int delay, String name, int timeout, BooleanSupplier condition) {
        steps.add(new Step(name, delay, timeout, condition));
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    // ================================================================ script

    private void buildModernUiScript() {
        TypingConfig cfg = ConfigManager.get();
        TypingRenderer.Stats stats = TypingRenderer.STATS;
        long[] mark = new long[2];
        int[][] pixels = new int[2][];
        String complex = "e\u0301 العربية 👩‍💻";
        run(0, "require the Modern UI text engine", () -> {
            try {
                Class<?> modernUi = Class.forName("icyllis.modernui.mc.ModernUIMod");
                check(Boolean.TRUE.equals(modernUi.getMethod("isTextEngineEnabled").invoke(null)),
                        "Modern UI text engine is disabled");
            } catch (ReflectiveOperationException e) {
                throw new AssertionError("could not check Modern UI text engine", e);
            }
            forceLoadMixinTargets();
            original = cfg.copy();
            cfg.copyFrom(TypingConfig.defaults());
            style(AppearStyle.SLIDE_UP, RemoveStyle.FADE, 900, 900);
            cfg.staggerMs = 0;
            cleanScreenshotDir();
            screen = new SelfTestScreen();
            mc.setScreen(screen);
            screen.plain.setFocused(true);
        });
        run(4, "type in the Modern UI text field", () -> {
            mark[0] = stats.transformedGlyphs;
            screen.plain.insertText("Typing tes");
            screen.plain.charTyped('t', 0);
            check("Typing test".equals(screen.plain.getValue()), "Modern UI changed the accepted ASCII edit");
        });
        waitFor(1, "Modern UI appearance animation", 80, () -> stats.transformedGlyphs > mark[0]);
        run(0, "capture Modern UI appearance", () -> writeScreenshot("modern-ui-appearance"));
        run(0, "delete a character", () -> {
            mark[1] = stats.ghostGlyphs;
            backspace(screen.plain);
            check("Typing tes".equals(screen.plain.getValue()), "Modern UI backspace did not delete the character");
        });
        waitFor(1, "Modern UI removal animation", 80, () -> stats.ghostGlyphs > mark[1]);
        run(0, "capture Modern UI removal", () -> writeScreenshot("modern-ui-removal"));
        run(0, "exercise Modern UI cursor and selection", () -> {
            key(screen.plain, InputConstants.KEY_HOME);
            screen.plain.setHighlightPos(screen.plain.getValue().length());
            check(screen.plain.getCursorPosition() == 0 && "Typing tes".equals(screen.plain.getHighlighted()),
                    "Modern UI changed the native cursor or selection");
            screen.plain.setFocused(false);
            screen.plain.setVisible(false);
            screen.chat.setFocused(true);
        });
        run(4, "type a coloured command", () -> {
            mark[0] = stats.chatGlyphs;
            screen.chat.insertText("/say hello");
            check("/say hello".equals(screen.chat.getValue()), "Modern UI changed the command value");
        });
        waitFor(1, "Modern UI formatted command animation", 80, () -> stats.chatGlyphs > mark[0]);
        run(0, "capture Modern UI command", () -> writeScreenshot("modern-ui-command"));
        run(0, "disable the command field effects", () -> {
            cfg.animateChat = false;
            mark[0] = stats.transformedGlyphs;
            mark[1] = stats.ghostGlyphs;
            screen.chat.charTyped('!', 0);
            check("/say hello!".equals(screen.chat.getValue()), "the field toggle prevented native typing");
        });
        run(4, "check the field toggle", () -> {
            check(stats.transformedGlyphs == mark[0] && stats.ghostGlyphs == mark[1],
                    "the Modern UI field toggle allowed animated draws");
            cfg.enabled = false;
            cfg.animateChat = true;
            screen.chat.setFocused(false);
            screen.chat.setVisible(false);
            screen.plain.setVisible(true);
            screen.plain.setFocused(true);
            key(screen.plain, InputConstants.KEY_END);
            screen.plain.charTyped('!', 0);
            check("Typing tes!".equals(screen.plain.getValue()), "the master toggle prevented native typing");
        });
        run(4, "check the master toggle and seed complex text", () -> {
            check(stats.transformedGlyphs == mark[0] && stats.ghostGlyphs == mark[1],
                    "the master toggle allowed Modern UI animated draws");
            cfg.onlyWhenFocused = false;
            screen.plain.setFocused(false);
            screen.plain.setValue("");
        });
        run(4, "capture the blank field", () -> {
            pixels[0] = modernUiFieldPixels();
            cfg.enabled = true;
        });
        run(4, "insert shaping-sensitive text", () -> {
            screen.plain.insertText(complex);
            check(complex.equals(screen.plain.getValue()), "Modern UI changed a combining, RTL or emoji sequence");
        });
        run(4, "check whole-sequence native fallback", () -> {
            check(stats.transformedGlyphs == mark[0] && stats.ghostGlyphs == mark[1],
                    "complex Modern UI text was split into animated glyphs");
            pixels[1] = modernUiFieldPixels();
            check(!Arrays.equals(pixels[0], pixels[1]), "native Modern UI shaping did not draw visible text");
            writeScreenshot("modern-ui-complex-active");
            cfg.enabled = false;
        });
        run(4, "compare complex text with native Modern UI", () -> {
            check(Arrays.equals(pixels[1], modernUiFieldPixels()), "complex text differs from native Modern UI");
            writeScreenshot("modern-ui-complex-native");
            check(TypingRenderer.firstError == null, "Modern UI renderer error: " + TypingRenderer.firstError);
            cfg.copyFrom(original);
            ConfigManager.save();
            log("Modern UI SELFTEST: appearance, removal, command colors, selection, gates and native shaping passed");
            pass();
        });
    }

    private int[] modernUiFieldPixels() {
        EditBox field = screen.plain;
        int scale = (int) Math.round(mc.getWindow().getGuiScale());
        int left = field.getX() * scale;
        int top = field.getY() * scale;
        int width = field.getWidth() * scale;
        int height = field.getHeight() * scale;
        int[] pixels = new int[width * height];
        try (NativeImage image = Screenshot.takeScreenshot(mc.getMainRenderTarget())) {
            for (int y = 0; y < height; y++) {
                for (int x = 0; x < width; x++) {
                    pixels[y * width + x] = image.getPixelRGBA(left + x, top + y);
                }
            }
        }
        return pixels;
    }

    private void buildScript() {
        if (flag("TYPINGANIMATION_MODERN_UI_SELFTEST", "typinganimation.modernui.selftest")) {
            buildModernUiScript();
            return;
        }
        run(0, "force-load mixin targets", this::forceLoadMixinTargets);
        run(0, "open test screen", () -> {
            original = ConfigManager.get().copy();
            ConfigManager.get().copyFrom(TypingConfig.defaults());
            cleanScreenshotDir();
            screen = new SelfTestScreen();
            mc.setScreen(screen);
        });
        waitFor(0, "test screen shown", 40, () -> mc.screen == screen && screen.plain != null);
        run(2, "focus fields", () -> {
            screen.plain.setFocused(true);
            screen.chat.setFocused(true);
            style(AppearStyle.SLIDE_UP, RemoveStyle.FADE, 220, 160);
        });

        // 1. typing one char per tick (default style), chat-like command with coloured formatter
        String typed = "Typing test, hello!";
        String command = "/give @p minecraft:diamond 64";
        for (int i = 0; i < Math.max(typed.length(), command.length()); i++) {
            final int k = i;
            run(1, "type " + i, () -> {
                if (k < typed.length()) {
                    screen.plain.charTyped(typed.charAt(k), 0);
                }
                if (k < command.length()) {
                    screen.chat.charTyped(command.charAt(k), 0);
                }
            });
            if (i == 12) {
                capture("typing-slide_up", 25);
            }
        }
        // 2. paste a long string (stagger + scrolling)
        run(4, "paste", () -> screen.plain.insertText(" Pasted: the quick brown fox jumps over the lazy dog"));
        capture("paste-stagger-scroll", 240);
        // 3. delete chars one by one
        for (int i = 0; i < 8; i++) {
            run(i == 0 ? 12 : 1, "backspace " + i, () -> {
                backspace(screen.plain);
                backspace(screen.chat);
            });
            if (i == 5) {
                capture("delete-fade", 30);
            }
        }
        // 4. caret movement: Home on a long text is a big scroll jump (snaps), the caret then glides to the right
        run(8, "home", () -> key(screen.plain, 268));
        for (int i = 0; i < 4; i++) {
            run(2, "right " + i, () -> key(screen.plain, 262));
        }
        run(2, "insert mid", () -> screen.plain.insertText("[mid]"));
        capture("insert-mid-reflow", 30);
        run(6, "end", () -> key(screen.plain, 269));
        run(6, "left", () -> {
            key(screen.chat, 263);
            key(screen.chat, 263);
            key(screen.chat, 263);
        });
        run(2, "insert in chat", () -> screen.chat.insertText("0"));

        // 5. more styles, slower so the screenshots catch them mid-flight
        styleRound("pop-fall", AppearStyle.POP, RemoveStyle.FALL, " Pop!");
        styleRound("spin-scatter", AppearStyle.SPIN, RemoveStyle.SCATTER, " Spin!");
        styleRound("scramble-shrink", AppearStyle.SCRAMBLE, RemoveStyle.SHRINK, " Scramble");
        styleRound("drop-flyup", AppearStyle.DROP, RemoveStyle.FLY_UP, " Drop!");
        styleRound(null, AppearStyle.WAVE, RemoveStyle.FADE, " wave");
        styleRound(null, AppearStyle.GROW, RemoveStyle.FALL, " grow");
        styleRound(null, AppearStyle.STRETCH, RemoveStyle.SHRINK, " stretch");
        styleRound(null, AppearStyle.SLIDE_LEFT, RemoveStyle.SCATTER, " left");
        styleRound(null, AppearStyle.SLIDE_DOWN, RemoveStyle.FLY_UP, " down");
        styleRound(null, AppearStyle.FADE, RemoveStyle.FADE, " fade");

        // 5b. an edit made while a field is not rendered (hidden, like the creative search box across a tab switch)
        // must not animate when it shows again: no ghosts of the old text, no appear animation of the new one
        final String[] savedPlain = new String[1];
        run(16, "hide plain", () -> screen.plain.setVisible(false));
        run(3, "edit while hidden", () -> {
            savedPlain[0] = screen.plain.getValue();
            screen.plain.setValue("edited while hidden");
        });
        run(3, "show plain", () -> screen.plain.setVisible(true));
        run(2, "no animation after hidden edit", () -> checkSettled(screen.plain, "an edit while hidden"));
        run(1, "restore while hidden", () -> {
            screen.plain.setVisible(false);
            screen.plain.setValue(savedPlain[0]);
        });
        run(3, "show plain again", () -> screen.plain.setVisible(true));
        run(2, "no animation after hidden restore", () -> checkSettled(screen.plain, "a restore while hidden"));

        // 6. multi-line
        run(4, "multi-line focus", () -> {
            style(AppearStyle.SLIDE_UP, RemoveStyle.FADE, 300, 250);
            screen.plain.setFocused(false);
            screen.chat.setFocused(false);
            screen.multi.setFocused(true);
        });
        String lineOne = "Multi-line box";
        for (int i = 0; i < lineOne.length(); i++) {
            final char c = lineOne.charAt(i);
            run(1, "multi type " + i, () -> screen.multi.charTyped(c, 0));
        }
        run(1, "multi enter", () -> {
            key(screen.multi, 257);
            multiCaretGlidesMark = TypingRenderer.STATS.multilineCaretGlides;
        });
        // typing right after a line change (faster than the glide settles): the caret must glide on the new line
        String lineTwo = "Line two: ";
        for (int i = 0; i < lineTwo.length(); i++) {
            final char c = lineTwo.charAt(i);
            run(1, "multi type line two " + i, () -> screen.multi.charTyped(c, 0));
        }
        run(1, "multi caret glides on the new line", () -> check(
                TypingRenderer.STATS.multilineCaretGlides > multiCaretGlidesMark,
                "the multi-line caret did not glide after a line change"));
        run(1, "multi paste", () -> screen.multi.setValue(screen.multi.getValue()
                + "second line, long enough to wrap around the edge of the box"));
        capture("multiline-paste", 200);
        for (int i = 0; i < 5; i++) {
            run(i == 0 ? 10 : 1, "multi backspace " + i, () -> key(screen.multi, 259));
        }
        capture("multiline-delete", 40);

        // 7. at rest
        run(30, "at rest", () -> style(AppearStyle.SLIDE_UP, RemoveStyle.FADE, 220, 160));
        capture("at-rest", 0);
        waitFor(0, "at-rest screenshot", 40, () -> !screen.capturePending());

        // 8. at-rest fidelity: identical input into both columns, left drawn vanilla, right animated
        run(1, "fidelity focus", () -> {
            screen.multi.setFocused(false);
            screen.fidelityInput(b -> b.setFocused(true), b -> b.setFocused(true), b -> b.setFocused(true));
            screen.decoInput(b -> b.setFocused(true));
        });
        String fidPlain = "Fidelity: quick brown fox 0123 ÄÖÜß Привет, мир! {}[]";
        String fidChat = "/tp @a ~ ~10 ~ facing entity:minecraft @s";
        String fidMulti = "First line\nSecond line wraps around the box edge nicely\nÜmlaut ẞ ё";
        String fidDeco = SelfTestScreen.DECO_TEXT;
        int n = Math.max(Math.max(fidPlain.length(), fidDeco.length()), Math.max(fidChat.length(), fidMulti.length()));
        for (int i = 0; i < n; i++) {
            final int k = i;
            if (k < fidDeco.length()) {
                run(0, "fidelity type decorated " + i, () -> screen.decoInput(b -> b.charTyped(fidDeco.charAt(k), 0)));
            }
            run(1, "fidelity type " + i, () -> screen.fidelityInput(
                    k < fidPlain.length() ? b -> b.charTyped(fidPlain.charAt(k), 0) : null,
                    k < fidChat.length() ? b -> b.charTyped(fidChat.charAt(k), 0) : null,
                    k < fidMulti.length() ? b -> {
                        char c = fidMulti.charAt(k);
                        if (c == '\n') {
                            key(b, 257);
                        } else {
                            b.charTyped(c, 0);
                        }
                    } : null));
        }
        // Obfuscated (random glyph) chars through the animated path of the decorated pair: typed, animated in (the
        // right column draws them per char), then removed again (ghosts) before the pixel checks.
        final long[] transformedMark = new long[1];
        run(1, "fidelity obfuscated type", () -> {
            transformedMark[0] = TypingRenderer.STATS.transformedGlyphs;
            screen.decoInput(b -> b.insertText("###"));
        });
        capture("fidelity-obfuscated", 60);
        run(8, "fidelity obfuscated remove", () -> {
            check(TypingRenderer.STATS.transformedGlyphs > transformedMark[0],
                    "the obfuscated chars of the decorated pair were not drawn animated");
            screen.decoInput(b -> {
                backspace(b);
                backspace(b);
                backspace(b);
            });
        });
        run(1, "fidelity decorated caret", () -> screen.decoInput(b -> {
            check(b.getValue().equals(SelfTestScreen.DECO_TEXT), "decorated pair value: '" + b.getValue() + "'");
            while (b.getCursorPosition() > SelfTestScreen.DECO_CARET) {
                key(b, 263);
            }
        }));
        run(1, "fidelity caret + selection", () -> screen.fidelityInput(b -> {
            for (int i = 0; i < 6; i++) {
                key(b, 263);
            }
            b.setHighlightPos(b.getCursorPosition() - 4);
        }, b -> {
            key(b, 263);
            key(b, 263);
        }, null));
        run(30, "fidelity check (idle path)", () -> fidelity(1));
        waitFor(0, "fidelity result (idle path)", 60, () -> asyncDone);
        run(0, "fidelity verdict (idle path)", this::checkAsync);
        run(1, "fidelity check (per-char path)", () -> fidelity(2));
        waitFor(0, "fidelity result (per-char path)", 60, () -> asyncDone);
        run(0, "fidelity verdict (per-char path)", this::checkAsync);
        // Translucent chat and decorated text (alpha 0xE0) through the per-char path: overlapping quads blend twice
        // here, so this catches e.g. an underline/strikethrough drawn 1 px left of a mid-piece char, or a different
        // draw order of overlapping effects, that opaque text hides.
        run(1, "fidelity translucent text", () -> {
            screen.fidelityInput(null, b -> b.setTextColor(SelfTestScreen.FID_TRANSLUCENT_TEXT), null);
            screen.decoInput(b -> b.setTextColor(SelfTestScreen.FID_TRANSLUCENT_TEXT));
        });
        run(2, "fidelity check (per-char path, translucent)", () -> fidelity(3));
        waitFor(0, "fidelity result (per-char path, translucent)", 60, () -> asyncDone);
        run(0, "fidelity verdict (per-char path, translucent)", this::checkAsync);
        run(1, "fidelity opaque text", () -> {
            screen.fidelityInput(null, b -> b.setTextColor(SelfTestScreen.DEFAULT_TEXT), null);
            screen.decoInput(b -> b.setTextColor(SelfTestScreen.DEFAULT_TEXT));
        });
        run(1, "fidelity screenshot", () -> {
            screen.fidelityMode = 2;
            screen.requestCapture("fidelity-at-rest", 0, null);
        });
        waitFor(0, "fidelity screenshot", 40, () -> !screen.capturePending());

        run(1, "prepare cursor pixel probes", () -> {
            beforeCursorTest = ConfigManager.get().copy();
            ConfigManager.get().copyFrom(TypingConfig.defaults());
            ConfigManager.get().smoothCursor = false;
            ConfigManager.get().durationMs = 0;
            ConfigManager.get().removeDurationMs = 0;
            screen.plain.setValue("");
            screen.plain.setSuggestion(null);
            screen.plain.setFocused(true);
        });
        run(1, "probe BAR cursor width 1", () -> {
            ConfigManager.get().cursorStyle = dev.typinganimation.core.CursorStyle.BAR;
            ConfigManager.get().cursorColor = dev.typinganimation.core.CursorColor.RED;
            ConfigManager.get().cursorWidth = 1;
            cursorProbe = new CursorPixelProbe(mc, screen.plain, ConfigManager.get().cursorStyle, 1);
        });
        waitFor(3, "cursor geometry/color pixels", 200, () -> cursorProbe.poll());
        run(1, "probe BAR cursor width 3", () -> {
            ConfigManager.get().cursorStyle = dev.typinganimation.core.CursorStyle.BAR;
            ConfigManager.get().cursorColor = dev.typinganimation.core.CursorColor.RED;
            ConfigManager.get().cursorWidth = 3;
            cursorProbe = new CursorPixelProbe(mc, screen.plain, ConfigManager.get().cursorStyle, 3);
        });
        waitFor(3, "cursor geometry/color pixels", 200, () -> cursorProbe.poll());
        run(1, "probe UNDERLINE cursor width 3", () -> {
            ConfigManager.get().cursorStyle = dev.typinganimation.core.CursorStyle.UNDERLINE;
            ConfigManager.get().cursorColor = dev.typinganimation.core.CursorColor.RED;
            ConfigManager.get().cursorWidth = 3;
            cursorProbe = new CursorPixelProbe(mc, screen.plain, ConfigManager.get().cursorStyle, 3);
        });
        waitFor(3, "cursor geometry/color pixels", 200, () -> cursorProbe.poll());
        run(1, "probe BLOCK cursor width 3", () -> {
            ConfigManager.get().cursorStyle = dev.typinganimation.core.CursorStyle.BLOCK;
            ConfigManager.get().cursorColor = dev.typinganimation.core.CursorColor.RED;
            ConfigManager.get().cursorWidth = 3;
            cursorProbe = new CursorPixelProbe(mc, screen.plain, ConfigManager.get().cursorStyle, 3);
        });
        waitFor(3, "cursor geometry/color pixels", 200, () -> cursorProbe.poll());
        run(1, "restore settings after cursor probes", () -> {
            ConfigManager.get().copyFrom(beforeCursorTest);
        });

        run(1, "prepare sign editing tests", () -> {
            beforeSignTest = ConfigManager.get().copy();
            ConfigManager.get().copyFrom(TypingConfig.defaults());
            ConfigManager.get().durationMs = 500;
            ConfigManager.get().removeDurationMs = 500;
            ConfigManager.get().cursorGlideMs = 180;
        });
        run(1, "open normal sign editor", () -> {
            signScreen = SignSelfTest.create(false);
            mc.setScreen(signScreen);
        });
        waitFor(1, "sign editor rendered", 100, () -> ((SignStateHolder) signScreen).typinganimation$signAnimation().frames >= 3);
        run(1, "type sign S", () -> {
            SignSelfTest.type(signScreen, 'S');
        });
        run(1, "type sign I", () -> {
            SignSelfTest.type(signScreen, 'I');
        });
        run(1, "type sign G", () -> {
            SignSelfTest.type(signScreen, 'G');
        });
        run(1, "type sign N", () -> {
            SignSelfTest.type(signScreen, 'N');
        });
        run(3, "sign animation frames", () -> {});
        run(1, "move sign caret left", () -> {
            SignSelfTest.left(signScreen);
        });
        run(3, "sign animation frames", () -> {});
        run(1, "delete sign character", () -> {
            SignSelfTest.backspace(signScreen);
        });
        run(3, "sign animation frames", () -> {});
        run(1, "check sign deletion", () -> {
            check("SIN".equals(((SignStateHolder) signScreen).typinganimation$signMessage(0)), "sign deletion changed the wrong text");
        });
        run(1, "type sign line 1", () -> {
            SignSelfTest.down(signScreen);
            SignSelfTest.type(signScreen, 'B');
        });
        run(3, "sign animation frames", () -> {});
        run(1, "type sign line 2", () -> {
            SignSelfTest.down(signScreen);
            SignSelfTest.type(signScreen, 'C');
        });
        run(3, "sign animation frames", () -> {});
        run(1, "type sign line 3", () -> {
            SignSelfTest.down(signScreen);
            SignSelfTest.type(signScreen, 'D');
        });
        run(3, "sign animation frames", () -> {});
        run(1, "verify normal sign animation", () -> {
            SignStateHolder holder = (SignStateHolder) signScreen;
            SignAnimation animation = holder.typinganimation$signAnimation();
            check(holder.typinganimation$signLine() == 3, "sign caret did not reach the fourth line");
            check("B".equals(holder.typinganimation$signMessage(1)) && "C".equals(holder.typinganimation$signMessage(2))
                    && "D".equals(holder.typinganimation$signMessage(3)), "sign edits were applied to the wrong line");
            check(animation.animatedFrames > 0, "sign characters did not animate");
            check(animation.ghostFrames > 0, "sign deletion ghosts were never drawn");
            check(animation.caretGlides > 0 && animation.verticalCaretGlides > 0, "sign caret did not glide between lines");
            check(TypingRenderer.firstError == null, "sign animation render error");
        });
        run(1, "open hanging sign editor", () -> {
            signScreen = SignSelfTest.create(true);
            mc.setScreen(signScreen);
        });
        waitFor(1, "sign editor rendered", 100, () -> ((SignStateHolder) signScreen).typinganimation$signAnimation().frames >= 3);
        run(1, "type sign S", () -> {
            SignSelfTest.type(signScreen, 'S');
        });
        run(1, "type sign I", () -> {
            SignSelfTest.type(signScreen, 'I');
        });
        run(1, "type sign G", () -> {
            SignSelfTest.type(signScreen, 'G');
        });
        run(1, "type sign N", () -> {
            SignSelfTest.type(signScreen, 'N');
        });
        run(3, "sign animation frames", () -> {});
        run(1, "move sign caret left", () -> {
            SignSelfTest.left(signScreen);
        });
        run(3, "sign animation frames", () -> {});
        run(1, "delete sign character", () -> {
            SignSelfTest.backspace(signScreen);
        });
        run(3, "sign animation frames", () -> {});
        run(1, "check sign deletion", () -> {
            check("SIN".equals(((SignStateHolder) signScreen).typinganimation$signMessage(0)), "sign deletion changed the wrong text");
        });
        run(1, "type sign line 1", () -> {
            SignSelfTest.down(signScreen);
            SignSelfTest.type(signScreen, 'B');
        });
        run(3, "sign animation frames", () -> {});
        run(1, "type sign line 2", () -> {
            SignSelfTest.down(signScreen);
            SignSelfTest.type(signScreen, 'C');
        });
        run(3, "sign animation frames", () -> {});
        run(1, "type sign line 3", () -> {
            SignSelfTest.down(signScreen);
            SignSelfTest.type(signScreen, 'D');
        });
        run(3, "sign animation frames", () -> {});
        run(1, "verify hanging sign animation", () -> {
            SignStateHolder holder = (SignStateHolder) signScreen;
            SignAnimation animation = holder.typinganimation$signAnimation();
            check(holder.typinganimation$signLine() == 3, "sign caret did not reach the fourth line");
            check("B".equals(holder.typinganimation$signMessage(1)) && "C".equals(holder.typinganimation$signMessage(2))
                    && "D".equals(holder.typinganimation$signMessage(3)), "sign edits were applied to the wrong line");
            check(animation.animatedFrames > 0, "sign characters did not animate");
            check(animation.ghostFrames > 0, "sign deletion ghosts were never drawn");
            check(animation.caretGlides > 0 && animation.verticalCaretGlides > 0, "sign caret did not glide between lines");
            check(TypingRenderer.firstError == null, "sign animation render error");
        });
        run(1, "restore settings after sign tests", () -> {
            ConfigManager.get().copyFrom(beforeSignTest);
        });

        addBookTests();
        addScholarTests();
        addBetterCommandTests();
        addCommandBlockOverhaulTests();
        addTypingSoundTests();
        run(1, "import custom sound library", () -> {
            try { reload = CustomSoundPackProbe.prepare(); }
            catch (Exception e) { throw new IllegalStateException("Sound pack probe setup failed", e); }
        });
        waitFor(0, "custom sound resources loaded", 1200, () -> {
            if (!reload.isDone() || mc.getOverlay() != null) return false;
            reload.join();
            return true;
        });
        run(1, "custom sound resources and audition", CustomSoundPackProbe::verifyLoadedAndPlay);
        run(17, "custom audition completed", () -> {
            check(TypingSounds.firstError == null, "custom sound playback failed: " + TypingSounds.firstError);
            check(TypingSounds.playedCount == 7, "custom audition played " + TypingSounds.playedCount + " sounds");
            reload = CustomSoundPackProbe.cleanup();
        });
        waitFor(0, "custom sound probe restored", 1200, () -> {
            if (!reload.isDone() || mc.getOverlay() != null) return false;
            reload.join();
            return true;
        });

        run(1, "open named preset library", () -> {
            try { StyleLibraryUiProbe.prepare(); }
            catch (Exception e) { throw new IllegalStateException("Preset library UI setup", e); }
        });
        run(2, "exercise named preset menu actions", () -> {
            try { StyleLibraryUiProbe.verifyActions(); }
            catch (Exception e) { throw new IllegalStateException("Preset library UI actions", e); }
        });
        run(3, "screenshot named preset library", () -> grab("preset-library"));
        run(1, "restore after preset menu actions", () -> {
            try { StyleLibraryUiProbe.cleanup(); }
            catch (Exception e) { throw new IllegalStateException("Preset library UI cleanup", e); }
        });

        addPauseOptionsButtonTests();

        // 9. Options screen -> our button -> ConfigScreen -> interact -> Done
        run(1, "open options", () -> mc.setScreen(new OptionsScreen(new TitleScreen(), mc.options)));
        waitFor(0, "options screen shown", 40, () -> mc.screen instanceof OptionsScreen);
        run(4, "find options button", this::findOptionsButton);
        run(0, "screenshot options", () -> grab("options-screen"));
        run(0, "press options button", () -> optionsButton.onPress());
        waitFor(0, "config screen shown", 20, () -> mc.screen instanceof ConfigScreen);
        run(1, "first-open settings mode can be deferred", () -> {
            configScreen = (ConfigScreen) mc.screen;
            check(configScreen.choosingMode(), "new settings did not ask for a mode");
            configScreen.onClose();
            check(!ConfigManager.get().settingsModeChosen, "closing the choice committed a mode");
            mc.setScreen(new ConfigScreen(mc.screen));
            configScreen = (ConfigScreen) mc.screen;
            check(configScreen.choosingMode(), "deferred choice did not reappear");
        });
        run(1, "basic settings mode hides detailed controls and persists", () -> {
            configScreen.chooseSettingsMode(false);
            check(!configScreen.choosingMode(), "mode chooser stayed open after a choice");
            check(ConfigManager.get().settingsModeChosen && !ConfigManager.get().advancedSettings,
                    "basic mode was not committed");
            configScreen.showOption("durationMs");
            check(!configScreen.durationSlider.visible, "basic mode exposed a duration slider");
            configScreen.showOption("appearStyle");
            check(configScreen.appearButton.visible, "basic mode hid appearance styles");
            ConfigManager.reload();
            check(ConfigManager.get().settingsModeChosen && !ConfigManager.get().advancedSettings,
                    "basic mode did not survive reload");
            configScreen.chooseSettingsMode(true);
            configScreen.showOption("durationMs");
            check(configScreen.durationSlider.visible, "detailed mode did not expose timing");
        });
        run(4, "config layout", this::checkConfigLayout);
        run(0, "preview hint and focus", () -> {
            EditBox preview = configScreen.preview;
            check(configScreen.getFocused() == preview && preview.isFocused(), "the preview is not focused on open");
            String hint = Component.translatable("typinganimation.config.preview.hint").getString();
            check(preview.getValue().isEmpty() && hint.equals(suggestion(preview)),
                    "the preview hint is not shown on open (suggestion '" + suggestion(preview) + "')");
        });
        run(0, "screenshot config", () -> grab("config-screen"));
        run(1, "cycle appear style", () -> {
            AppearStyle before = ConfigManager.get().appearStyle;
            configScreen.showOption("appearStyle");
            configScreen.appearButton.onPress();
            check(ConfigManager.get().appearStyle != before, "appear style button did not change the config");
        });
        run(1, "move duration slider", () -> {
            int before = ConfigManager.get().durationMs;
            configScreen.showOption("durationMs");
            ConfigSlider s = configScreen.durationSlider;
            s.onClick(s.getX() + s.getWidth() * 0.8, s.getY() + 10);
            check(ConfigManager.get().durationMs != before, "duration slider did not change the config");
        });
        run(1, "toggle smooth cursor", () -> {
            configScreen.showOption("smoothCursor");
            boolean before = ConfigManager.get().smoothCursor;
            configScreen.smoothCursorButton.onPress();
            check(ConfigManager.get().smoothCursor != before, "smooth cursor button did not change the config");
            configScreen.smoothCursorButton.onPress();
        });
        run(1, "slider arrow keys", () -> {
            configScreen.showOption("durationMs");
            ConfigSlider s = configScreen.durationSlider;
            s.allowKeys();
            int before = ConfigManager.get().durationMs;
            s.keyPressed(InputConstants.KEY_RIGHT, 0, 0);
            check(ConfigManager.get().durationMs == Math.min(before + 10, TypingConfig.DURATION_MAX_MS),
                    "right arrow moved the duration slider from " + before + " to " + ConfigManager.get().durationMs);
            s.keyPressed(InputConstants.KEY_LEFT, 0, 0);
            s.keyPressed(InputConstants.KEY_LEFT, 0, 0);
            check(ConfigManager.get().durationMs == Math.max(before - 10, TypingConfig.DURATION_MIN_MS),
                    "left arrow moved the duration slider to " + ConfigManager.get().durationMs + " (from " + before + ")");
            s.keyPressed(InputConstants.KEY_RIGHT, 0, 0);
            check(ConfigManager.get().durationMs == before, "duration slider did not return to " + before);
        });
        run(1, "clicks keep the preview focused", () -> {
            configScreen.showOption("smoothCursor");
            boolean before = ConfigManager.get().smoothCursor;
            click(configScreen, configScreen.smoothCursorButton);
            check(ConfigManager.get().smoothCursor != before, "clicking smooth cursor did not change the config");
            check(configScreen.getFocused() == configScreen.preview, "clicking a button took the focus from the preview");
            click(configScreen, configScreen.smoothCursorButton);
            configScreen.showOption("durationMs");
            ConfigSlider s = configScreen.durationSlider;
            double x = s.getX() + s.getWidth() / 2.0;
            double y = s.getY() + s.getHeight() / 2.0;
            configScreen.mouseClicked(x, y, 0);
            check(configScreen.getFocused() == s, "the slider did not keep the focus while pressed");
            configScreen.mouseReleased(x, y, 0);
            check(configScreen.getFocused() == configScreen.preview,
                    "releasing the slider did not give the focus back to the preview");
        });
        run(1, "custom colour entry retains focus and validates HEX", () -> {
            configScreen.showOption("cursorHexColor");
            EditBox hex = (EditBox) configScreen.options().get("cursorHexColor");
            click(configScreen, hex);
            check(configScreen.getFocused() == hex, "HEX input lost focus to the preview");
            hex.setValue("#12ABEF");
            check("#12ABEF".equals(ConfigManager.get().cursorHexColor), "valid HEX colour was not applied");
            hex.setValue("#12");
            check("#12ABEF".equals(ConfigManager.get().cursorHexColor), "incomplete HEX overwrote the last valid colour");
        });
        run(1, "toggle enabled off", () -> {
            configScreen.showOption("enabled");
            configScreen.enabledButton.onPress();
            check(!ConfigManager.get().enabled, "enabled toggle did not switch off");
            check(!configScreen.appearButton.active && !configScreen.durationSlider.active,
                    "style options stay active while disabled");
            check(configScreen.optionsButtonToggle.active == ConfigAccess.canHideOptionsButton(),
                    "navigation availability does not match Mod Menu presence");
        });
        run(1, "toggle enabled on", () -> {
            configScreen.showOption("enabled");
            configScreen.enabledButton.onPress();
            check(ConfigManager.get().enabled, "enabled toggle did not switch on");
            check(configScreen.appearButton.active && configScreen.durationSlider.active,
                    "style options stay inactive after enabling");
        });
        run(1, "start demo", () -> {
            configScreen.demoButton.onPress();
            check(configScreen.demoRunning(), "demo did not start");
        });
        run(34, "screenshot config demo", () -> grab("config-demo"));
        run(1, "demo stopped by typing", () -> {
            check(configScreen.demoRunning(), "demo is not running");
            configScreen.setFocused(configScreen.preview);
            check(configScreen.charTyped('Z', 0), "preview did not take a typed char");
            check(!configScreen.demoRunning(), "demo kept running after the user typed");
            String v = configScreen.preview.getValue();
            check(v.indexOf('Z') >= 0, "demo erased the user's text: '" + v + "'");
            check(suggestion(configScreen.preview) == null, "the preview hint is still shown with text");
            check(Component.translatable("typinganimation.config.demo").getString()
                    .equals(configScreen.demoButton.getMessage().getString()), "demo button label not reset");
        });
        // turning the Options button off (and on again) takes effect on the Options screen we return to
        run(1, "options button off", () -> {
            configScreen.showOption("optionsButton");
            if (ConfigAccess.canHideOptionsButton()) {
                configScreen.optionsButtonToggle.onPress();
                check(!ConfigManager.get().optionsButton, "options button toggle did not change the config");
            } else {
                check(!configScreen.optionsButtonToggle.active && ConfigManager.get().optionsButton,
                        "settings could be hidden without Mod Menu");
            }
        });
        run(1, "press done", () -> configScreen.doneButton.onPress());
        waitFor(0, "back on options screen", 20, () -> mc.screen instanceof OptionsScreen);
        run(2, "options button visibility follows available settings entry", () ->
                check((OptionsButton.find(mc.screen) == null) == ConfigAccess.canHideOptionsButton(),
                        "the Options button visibility does not match Mod Menu availability"));
        run(1, "open config again", () -> mc.setScreen(new ConfigScreen(mc.screen)));
        run(3, "options button on", () -> {
            configScreen = (ConfigScreen) mc.screen;
            configScreen.showOption("optionsButton");
            if (ConfigAccess.canHideOptionsButton()) configScreen.optionsButtonToggle.onPress();
            check(ConfigManager.get().optionsButton, "options button toggle did not restore the config");
            configScreen.doneButton.onPress();
        });
        waitFor(0, "back on options screen (2)", 20, () -> mc.screen instanceof OptionsScreen);
        run(2, "options button back", () -> check(OptionsButton.find(mc.screen) != null,
                "the Options screen lacks the button after turning it on again"));
        run(1, "options opened with the button off", () -> {
            Screen back = mc.screen;
            ConfigManager.get().optionsButton = false;
            try {
                OptionsScreen second = new OptionsScreen(new TitleScreen(), mc.options);
                mc.setScreen(second);
                check((OptionsButton.find(second) == null) == ConfigAccess.canHideOptionsButton(),
                        "a moved config hid the only available settings entry");
            } finally {
                ConfigManager.get().optionsButton = true;
            }
            mc.setScreen(back);
        });
        run(1, "reset", () -> {
            mc.setScreen(new ConfigScreen(mc.screen));
            configScreen = (ConfigScreen) mc.screen;
            configScreen.resetButton.onPress();
            TypingConfig expectedDefaults = TypingConfig.defaults();
            expectedDefaults.settingsModeChosen = true;
            expectedDefaults.advancedSettings = true;
            check(ConfigManager.get().equals(expectedDefaults), "Reset did not restore controls and preserve mode: " + ConfigManager.get());
            String json = readConfigFile();
            check(json.contains("\"appearStyle\": \"slide_up\""), "reset config not saved: " + json);
            configScreen.doneButton.onPress();
            check(mc.screen instanceof OptionsScreen, "Done after Reset did not return to the Options screen");
        });
        run(1, "close options", () -> mc.setScreen(new TitleScreen()));

        // 10. the config screen in Russian (Cyrillic labels must be translated and fit), then back to English
        run(1, "switch to ru_ru", () -> switchLanguage("ru_ru"));
        waitFor(0, "ru_ru reload", 1200, this::reloadDone);
        run(2, "open config (ru_ru)", () -> mc.setScreen(new ConfigScreen(new TitleScreen())));
        run(4, "config layout (ru_ru)", () -> {
            checkConfigLayout();
            String title = configScreen.getTitle().getString();
            check(title.chars().anyMatch(c -> Character.UnicodeBlock.of(c) == Character.UnicodeBlock.CYRILLIC),
                    "config title not translated to Russian: " + title);
        });
        run(0, "screenshot config (ru_ru)", () -> grab("config-screen-ru_ru"));
        run(1, "switch back to " + "en_us", () -> {
            mc.setScreen(new TitleScreen());
            switchLanguage(originalLanguage);
        });
        waitFor(0, "language restore reload", 1200, this::reloadDone);
        run(2, "finish", this::finish);
    }

    /** Uses the real Options parent, without needing a world, to exercise in-game-only visibility. */
    private void addPauseOptionsButtonTests() {
        TypingConfig[] saved = new TypingConfig[1];
        Screen[] previous = new Screen[1];
        OptionsScreen[] paused = new OptionsScreen[1];
        OptionsScreen[] main = new OptionsScreen[1];
        run(1, "open pause options with its settings entry enabled", () -> {
            TypingConfig cfg = ConfigManager.get();
            saved[0] = cfg.copy();
            previous[0] = mc.screen;
            cfg.settingsModeChosen = true;
            cfg.advancedSettings = false;
            cfg.enabled = false;
            cfg.optionsButton = true;
            cfg.pauseOptionsButton = true;
            paused[0] = new OptionsScreen(new PauseScreen(true), mc.options);
            mc.setScreen(paused[0]);
            Button entry = OptionsButton.find(paused[0]);
            check(entry != null && entry.visible && entry.active,
                    "pause settings entry missing when enabled");
        });
        run(2, "hide pause settings entry through Basic controls", () -> {
            OptionsButton.find(paused[0]).onPress();
            ConfigScreen edit = (ConfigScreen) mc.screen;
            edit.showOption("pauseOptionsButton");
            AbstractWidget toggle = edit.options().get("pauseOptionsButton");
            check(toggle != null && toggle.visible && toggle.active,
                    "pause visibility toggle unavailable in Basic mode with animation disabled");
            click(edit, toggle);
            check(!ConfigManager.get().pauseOptionsButton && ConfigManager.get().optionsButton,
                    "pause toggle changed the global settings entry preference");
            edit.doneButton.onPress();
            check(mc.screen instanceof OptionsScreen returned
                            && returned instanceof OptionsButton.ParentAccess access
                            && access.typinganimation$lastScreen() instanceof PauseScreen,
                    "Done lost the pause options context");
            Button entry = OptionsButton.find(mc.screen);
            check(entry == null || (!entry.visible && !entry.active),
                    "pause settings entry stayed visible after returning from config");
            ConfigManager.reload();
            check(!ConfigManager.get().pauseOptionsButton && ConfigManager.get().optionsButton
                            && !ConfigManager.get().enabled,
                    "pause settings preference did not survive reload independently");
        });
        run(2, "hidden pause entry stays hidden when reopened", () -> {
            paused[0] = new OptionsScreen(new PauseScreen(true), mc.options);
            mc.setScreen(paused[0]);
            Button entry = OptionsButton.find(paused[0]);
            check(entry == null || (!entry.visible && !entry.active),
                    "reopening pause options restored a hidden settings entry");
        });
        run(2, "capture hidden pause settings entry", () -> grab("38-pause-options-hidden"));
        run(1, "title settings retain access when the pause entry is hidden", () -> {
            main[0] = new OptionsScreen(new TitleScreen(), mc.options);
            mc.setScreen(main[0]);
            Button entry = OptionsButton.find(main[0]);
            check(entry != null && entry.visible && entry.active,
                    "hiding the pause entry hid the title-menu entry");
        });
        run(2, "capture title-menu settings recovery entry", () -> grab("39-title-settings-entry"));
        run(1, "title settings can restore the pause entry", () -> {
            OptionsButton.find(main[0]).onPress();
            ConfigScreen edit = (ConfigScreen) mc.screen;
            edit.showOption("pauseOptionsButton");
            click(edit, edit.options().get("pauseOptionsButton"));
            check(ConfigManager.get().pauseOptionsButton,
                    "title-menu controls could not restore the pause entry");
            edit.doneButton.onPress();
            paused[0] = new OptionsScreen(new PauseScreen(true), mc.options);
            mc.setScreen(paused[0]);
            Button entry = OptionsButton.find(paused[0]);
            check(entry != null && entry.visible && entry.active,
                    "restored pause settings entry is missing");
            log("pause settings visibility: Basic control, disabled master, return/reopen, persistence and title recovery passed");
        });
        run(1, "restore after pause settings entry checks", () -> {
            ConfigManager.get().copyFrom(saved[0]);
            ConfigManager.save();
            mc.setScreen(previous[0]);
        });
    }

    private void switchLanguage(String code) {
        if (originalLanguage == null) {
            originalLanguage = mc.getLanguageManager().getSelected();
        }
        mc.getLanguageManager().setSelected(code);
        reload = mc.reloadResourcePacks();
    }

    private boolean reloadDone() {
        return reload != null && reload.isDone() && mc.getOverlay() == null;
    }

    private void styleRound(String shot, AppearStyle appear, RemoveStyle remove, String text) {
        // slower than the defaults so the screenshots show several chars in different phases
        run(16, "style " + appear + "/" + remove, () -> style(appear, remove, 700, 700));
        for (int i = 0; i < text.length(); i++) {
            final char c = text.charAt(i);
            run(1, appear + " type " + i, () -> {
                screen.chat.charTyped(c, 0);
                screen.plain.charTyped(c, 0);
            });
        }
        if (shot != null) {
            capture(shot + "-appear", 60);
        }
        for (int i = 0; i < 3; i++) {
            run(i == 0 ? 16 : 2, remove + " delete " + i, () -> {
                backspace(screen.chat);
                backspace(screen.plain);
            });
        }
        if (shot != null) {
            capture(shot + "-remove", 60);
        }
    }

    private void style(AppearStyle appear, RemoveStyle remove, int durationMs, int removeMs) {
        TypingConfig cfg = ConfigManager.get();
        cfg.appearStyle = appear;
        cfg.removeStyle = remove;
        cfg.durationMs = durationMs;
        cfg.removeDurationMs = removeMs;
        if (screen != null) {
            screen.statusLine = String.format(Locale.ROOT, "appear %s (%d ms), remove %s (%d ms)",
                    appear.name().toLowerCase(Locale.ROOT), durationMs, remove.name().toLowerCase(Locale.ROOT),
                    removeMs);
        }
    }

    /** Adds a step requesting a render-time screenshot {@code delayMs} after the step runs. */
    private void capture(String name, long delayMs) {
        run(0, "capture " + name, () -> screen.requestCapture(name, delayMs, null));
    }

    private static void checkSoundPackFallback() {
        var bundled = new ClasspathSoundPack();
        java.util.List<net.minecraft.server.packs.PackResources> complete = java.util.List.of(bundled);
        check(ClasspathSoundPack.includeIfMissing(net.minecraft.server.packs.PackType.CLIENT_RESOURCES, complete) == complete,
                "complete mod resource pack was duplicated");
        var partial = (net.minecraft.server.packs.PackResources) java.lang.reflect.Proxy.newProxyInstance(
                net.minecraft.server.packs.PackResources.class.getClassLoader(),
                new Class<?>[]{net.minecraft.server.packs.PackResources.class}, (proxy, method, args) -> {
                    // Match types, not remapped method names: this fixture also runs in production JARs.
                    if (args != null && args.length == 2 && args[0] instanceof net.minecraft.server.packs.PackType type
                            && args[1] instanceof net.minecraft.resources.ResourceLocation id && id.getPath().equals("sounds.json"))
                        return bundled.getResource(type, id);
                    return null;
                });
        java.util.List<net.minecraft.server.packs.PackResources> original = java.util.List.of(partial);
        var layered = ClasspathSoundPack.includeIfMissing(net.minecraft.server.packs.PackType.CLIENT_RESOURCES, original);
        check(layered.size() == 2 && layered.get(0) instanceof ClasspathSoundPack && layered.get(1) == partial,
                "partial override did not preserve fallback priority");
        check(ClasspathSoundPack.includeIfMissing(net.minecraft.server.packs.PackType.SERVER_DATA, original) == original,
                "client sounds altered server data packs");
    }


    /** Drives the actual vanilla BookEditScreen, including its page controls and signing dialog. */


    /** Optional compatibility is exercised against real Scholar widgets when the mod is installed. */
    private void addCommandBlockOverhaulTests() {
        if (!CommandBlockOverhaulCompatibilityProbe.available()) {
            if ("1".equals(System.getenv("TYPINGANIMATION_REQUIRE_COMMAND_OVERHAUL")))
                run(0, "require CommandBlockUIOverhaul fixture", () -> { throw new IllegalStateException("CommandBlockUIOverhaul was required but not loaded"); });
            return;
        }
        run(0, "open actual CommandBlockUIOverhaul editor", () -> {
            try { CommandBlockOverhaulCompatibilityProbe.prepare(); }
            catch (Exception failure) { throw new IllegalStateException("CommandBlockUIOverhaul fixture initialization", failure); }
        });
        waitFor(0, "CommandBlockUIOverhaul rendering, editing and native pixels", 600, () -> {
            try { return CommandBlockOverhaulCompatibilityProbe.tick(); }
            catch (Exception failure) { throw new IllegalStateException("CommandBlockUIOverhaul compatibility probe failed", failure); }
        });
        run(0, "capture CommandBlockUIOverhaul editor", () -> writeScreenshot("31-command-overhaul"));
        run(0, "restore after CommandBlockUIOverhaul checks", CommandBlockOverhaulCompatibilityProbe::cleanup);
    }

    private void addBetterCommandTests() {
        if (!BetterCommandCompatibilityProbe.available()) {
            if ("1".equals(System.getenv("TYPINGANIMATION_REQUIRE_BETTER_COMMAND")))
                run(0, "require Better Command Block UI fixture", () -> { throw new IllegalStateException("Better Command Block UI was required but not loaded"); });
            return;
        }
        run(0, "open actual Better Command Block UI editor", () -> {
            try { BetterCommandCompatibilityProbe.prepare(); }
            catch (Exception failure) { throw new IllegalStateException("Better Command Block UI fixture initialization", failure); }
        });
        waitFor(0, "Better Command Block UI rendering, editing and field gates", 600, () -> {
            try { return BetterCommandCompatibilityProbe.tick(); }
            catch (Exception failure) { throw new IllegalStateException("Better Command Block UI compatibility probe failed", failure); }
        });
        run(0, "capture Better Command Block UI editor", () -> writeScreenshot("35-better-command-editor"));
        run(0, "restore after Better Command Block UI checks", BetterCommandCompatibilityProbe::cleanup);
    }

    private void addScholarTests() {
        if (!ScholarCompatibilityProbe.available()) {
            if ("1".equals(System.getenv("TYPINGANIMATION_REQUIRE_SCHOLAR")))
                run(0, "require Scholar compatibility fixture", () -> { throw new IllegalStateException("Scholar was required but not loaded"); });
            return;
        }
        run(0, "open actual Scholar text boxes", () -> { try { ScholarCompatibilityProbe.prepare(); } catch (Exception failure) { throw new IllegalStateException(failure); } });
        waitFor(0, "Scholar pages, formatting, cursor, signing and page turns", 600, () -> {
            try { return ScholarCompatibilityProbe.tick(); }
            catch (Exception failure) { throw new IllegalStateException("Scholar compatibility probe failed", failure); }
        });
        run(0, "capture Scholar book widgets", () -> writeScreenshot("30-scholar-books"));
        run(0, "restore after Scholar compatibility checks", ScholarCompatibilityProbe::cleanup);
    }

    private void addBookTests() {
        run(1, "open real legacy book editor", () -> {
            beforeBookTest = ConfigManager.get().copy();
            ConfigManager.get().copyFrom(TypingConfig.defaults());
            ConfigManager.get().typingSounds = true;
            style(AppearStyle.POP, RemoveStyle.FADE, 300, 450);
            bookScreen = BookSelfTest.create();
            mc.setScreen(bookScreen);
            TypingSounds.resetTestCounters();
        });
        waitFor(1, "real book rendered", 100, () -> ((BookStateHolder) bookScreen).typinganimation$bookAnimation().frames >= 3);
        run(1, "book accepted character", () -> {
            bookScreen.charTyped('B', 0);
            check(TypingSounds.playedCount == 1, "book typing sound missing");
        });
        run(2, "book accepted space", () -> bookScreen.charTyped(' ', 0));
        run(2, "book accepted character 2", () -> bookScreen.charTyped('C', 0));
        run(2, "book accepted newline", () -> bookScreen.keyPressed(InputConstants.KEY_RETURN, 0, 0));
        run(2, "book accepted character 3", () -> bookScreen.charTyped('D', 0));
        run(3, "book cursor navigation is silent", () -> {
            check(TypingSounds.playedCount == 5, "book input sound count");
            bookScreen.keyPressed(InputConstants.KEY_LEFT, 0, 0);
            check(TypingSounds.playedCount == 5, "book navigation made a sound");
        });
        run(2, "book accepted deletion", () -> { bookScreen.keyPressed(InputConstants.KEY_RIGHT, 0, 0); bookScreen.keyPressed(InputConstants.KEY_BACKSPACE, 0, 0); });
        run(3, "book rendering evidence", () -> {
            BookAnimation a = ((BookStateHolder) bookScreen).typinganimation$bookAnimation();
            check(a.animatedFrames > 0, "real book never animated");
            check(a.ghostFrames > 0, "real book never drew deletion ghosts");
            check(a.caretGlides > 0, "real book cursor never glided");
            check(TypingSounds.playedCount == 6, "book deletion sound missing");
            bookScreen.keyPressed(InputConstants.KEY_PAGEDOWN, 0, 0);
        });
        run(3, "book page navigation resets animation", () -> {
            var book = (dev.typinganimation.mixin.BookTestAccessor) bookScreen;
            check(book.typinganimation$page() == 1, "book PageDown did not change page");
            check(((BookStateHolder) bookScreen).typinganimation$bookAnimation().ghostCount() == 0,
                    "book page change retained previous page ghosts");
            check(TypingSounds.playedCount == 6, "page turn made a typing sound");
            bookScreen.keyPressed(InputConstants.KEY_PAGEUP, 0, 0);
        });
        run(3, "book multiline toggle applies", () -> {
            ConfigManager.get().animateMultiline = false;
            bookScreen.charTyped('Z', 0);
            check(TypingSounds.playedCount == 6, "disabled book field made a sound");
        });
        run(2, "book signing mode", () -> {
            ConfigManager.get().animateMultiline = true;
            ((dev.typinganimation.mixin.BookTestAccessor) bookScreen).typinganimation$signButton().onPress();
        });
        run(3, "book signing title input", () -> bookScreen.charTyped('T', 0));
        run(3, "book signing verification", () -> {
            var book = (dev.typinganimation.mixin.BookTestAccessor) bookScreen;
            check("T".equals(book.typinganimation$title()), "book signing title input failed");
            check(TypingSounds.playedCount == 7, "book signing title sound missing");
        });
        run(0, "prepare maximum-width signing title", () -> BookSelfTest.prepareWideTitle(bookScreen));
        run(3, "capture native wide signing title", () -> bookPixels = BookSelfTest.wideTitlePixels(bookScreen));
        waitFor(0, "native wide title pixels ready", 100, () -> bookPixels.isDone());
        run(0, "baseline wide title minus final character", () -> BookSelfTest.saveWideNativeAndRemoveLast(bookScreen, bookPixels.join()));
        run(3, "capture wide title before final input", () -> bookPixels = BookSelfTest.wideTitlePixels(bookScreen));
        waitFor(0, "wide title background pixels ready", 100, () -> bookPixels.isDone());
        run(0, "type final wide title character", () -> BookSelfTest.saveWideBackgroundAndTypeLast(bookScreen, bookPixels.join()));
        run(6, "capture visibly fading wide title", () -> bookPixels = BookSelfTest.wideTitlePixels(bookScreen));
        waitFor(0, "animated wide title pixels ready", 100, () -> bookPixels.isDone());
        run(0, "wide title glyph remains visible past page text bounds", () -> BookSelfTest.verifyWideTitleAnimation(bookPixels.join()));
        run(45, "settle wide title animation", () -> TypingRenderer.forcePerChar = true);
        run(3, "capture settled wide title", () -> bookPixels = BookSelfTest.wideTitlePixels(bookScreen));
        waitFor(0, "settled wide title pixels ready", 100, () -> bookPixels.isDone());
        run(0, "wide title preserves native pixels", () -> {
            BookSelfTest.verifyWideTitleFidelity(bookPixels.join());
            TypingRenderer.forcePerChar = false;
            ((dev.typinganimation.mixin.BookTestAccessor) bookScreen).typinganimation$cancelButton().onPress();
        });
        run(20, "book vanilla pixel baseline", () -> ConfigManager.get().enabled = false);
        run(3, "capture book vanilla pixels", () -> bookPixels = BookSelfTest.pixels(bookScreen));
        waitFor(0, "book vanilla pixels ready", 100, () -> bookPixels.isDone());
        run(0, "prepare animated book pixel capture", () -> {
            bookVanillaPixels = bookPixels.join();
            ConfigManager.get().enabled = true;
            TypingRenderer.forcePerChar = true;
        });
        run(4, "capture animated book pixels", () -> bookPixels = BookSelfTest.pixels(bookScreen));
        waitFor(0, "book animated pixels ready", 100, () -> bookPixels.isDone());
        run(0, "book settled pixels match vanilla", () -> {
            check(java.util.Arrays.equals(bookVanillaPixels, bookPixels.join()),
                    "settled real book page/cursor differs from vanilla pixels");
            TypingRenderer.forcePerChar = false;
            ConfigManager.get().copyFrom(beforeBookTest);
            mc.setScreen(screen);
            log("real legacy book: typing/deletion/wrapping/caret/pages/signing/audio/toggle and vanilla pixels passed");
        });
    }

    private void addTypingSoundTests() {
        run(1, "prepare input sound tests", () -> {
            beforeSoundTest = ConfigManager.get().copy();
            ConfigManager.get().copyFrom(TypingConfig.defaults());
            ConfigManager.get().typingSounds = true;
            ConfigManager.get().soundVolume = .2f;
            ConfigManager.get().soundVariation = false;
            mc.setScreen(screen);
            checkSoundPackFallback();
            var manifest = TypingSounds.event(SoundPreset.TYPEWRITER, TypingSoundAction.KEY).getLocation().withPath("sounds.json");
            int manifestCount = mc.getResourceManager().getResourceStack(manifest).size();
            check(manifestCount == 1, "expected one typing sound manifest, found " + manifestCount);
            for (SoundPreset preset : SoundPreset.values()) {
                for (TypingSoundAction action : TypingSoundAction.values()) {
                    var event = TypingSounds.event(preset, action);
                    var loaded = mc.getSoundManager().getSoundEvent(event.getLocation());
                    check(loaded != null && loaded.getWeight() > 0, "missing sound resource " + event.getLocation());
                    int variants = action == TypingSoundAction.KEY ? 4 : action == TypingSoundAction.ENTER ? 1 : 2;
                    for (int variant = 1; variant <= variants; variant++) {
                        var resource = event.getLocation().withPath("sounds/typing/" + preset.name().toLowerCase(java.util.Locale.ROOT)
                                + "/" + action.path() + "_" + variant + ".ogg");
                        check(mc.getResourceManager().getResource(resource).isPresent(), "missing OGG resource " + resource);
                    }
                }
            }
        });
        for (SoundPreset preset : SoundPreset.values()) {
            run(1, "type a key with " + preset, () -> {
                ConfigManager.get().soundPreset = preset;
                TypingSounds.resetTestCounters();
                screen.plain.setValue("");
                screen.plain.setMaxLength(512);
                screen.plain.setFocused(true);
                check(screen.plain.charTyped('A', 0), "plain field rejected input");
                check(TypingSounds.playedCount == 1 && TypingSounds.lastAction == TypingSoundAction.KEY
                        && TypingSounds.lastPreset == preset, "wrong key sound for " + preset);
                check(TypingSounds.lastVolume == .2f && TypingSounds.lastPitch == 1f, "audio controls ignored");
            });
            run(1, "space sound " + preset, () -> {
                check(screen.plain.charTyped(' ', 0), "plain field rejected space");
                check(TypingSounds.playedCount == 2 && TypingSounds.lastAction == TypingSoundAction.SPACE, "space sound missing");
            });
            run(1, "delete sound " + preset, () -> {
                key(screen.plain, InputConstants.KEY_BACKSPACE);
                check(TypingSounds.playedCount == 3 && TypingSounds.lastAction == TypingSoundAction.BACKSPACE, "delete sound missing");
            });
            run(1, "multiline enter sound " + preset, () -> {
                screen.multi.setValue("Line");
                screen.multi.setFocused(true);
                key(screen.multi, InputConstants.KEY_RETURN);
                check(TypingSounds.playedCount == 4 && TypingSounds.lastAction == TypingSoundAction.ENTER, "multiline enter sound missing");
            });
        }
        run(1, "programmatic updates and navigation are silent", () -> {
            TypingSounds.resetTestCounters();
            screen.plain.setValue("History / initialization");
            screen.multi.setValue("First\nSecond");
            key(screen.plain, InputConstants.KEY_LEFT);
            key(screen.plain, InputConstants.KEY_END);
            check(TypingSounds.playedCount == 0, "programmatic or caret-only sound");
        });
        run(1, "one sound for a legacy bulk-edit snapshot", () -> {
            // Legacy Screen.isPaste reads native Ctrl state, not the synthetic modifiers argument.
            // Check the accepted-input snapshot contract directly; actual key hooks are covered above.
            String before = screen.plain.getValue();
            screen.plain.insertText(" pasted text with many characters");
            check(!screen.plain.getValue().equals(before), "bulk insertion did not change text");
            TypingSounds.widgetEdited(screen.plain, before, screen.plain.getValue());
            check(TypingSounds.playedCount == 1 && TypingSounds.lastAction == TypingSoundAction.KEY, "paste emitted a sound burst");
        });
        run(1, "typing sound off and field gates", () -> {
            TypingSounds.resetTestCounters();
            ConfigManager.get().typingSounds = false;
            check(screen.plain.charTyped('x', 0), "plain field rejected input");
            ConfigManager.get().typingSounds = true;
            ConfigManager.get().animateOtherFields = false;
            check(screen.plain.charTyped('x', 0), "plain field rejected input");
            ConfigManager.get().animateOtherFields = true;
            ConfigManager.get().enabled = false;
            check(screen.plain.charTyped('x', 0), "plain field rejected input");
            ConfigManager.get().enabled = true;
            ConfigManager.get().soundVolume = 0;
            check(screen.plain.charTyped('x', 0), "plain field rejected input");
            ConfigManager.get().soundVolume = .2f;
            check(TypingSounds.playedCount == 0, "disabled or muted audio still played");
        });
        run(1, "delete and enter switches", () -> {
            ConfigManager.get().soundOnDelete = false;
            ConfigManager.get().soundOnEnter = false;
            key(screen.plain, InputConstants.KEY_BACKSPACE);
            key(screen.multi, InputConstants.KEY_RETURN);
            check(TypingSounds.playedCount == 0, "action audio toggle ignored");
            ConfigManager.get().soundOnDelete = true;
            ConfigManager.get().soundOnEnter = true;
        });
        for (boolean hanging : new boolean[]{false,true}) {
            run(1, "prepare audible sign " + hanging, () -> {
                signScreen = SignSelfTest.create(hanging);
                mc.setScreen(signScreen);
                TypingSounds.resetTestCounters();
            });
            run(2, "wait for sign editor render", () -> {});
            run(1, "sign key sound " + hanging, () -> {
                SignSelfTest.type(signScreen, 'A');
                check(TypingSounds.playedCount == 1 && TypingSounds.lastAction == TypingSoundAction.KEY, "sign key silent");
            });
            run(1, "sign return sound " + hanging, () -> {
                signScreen.keyPressed(InputConstants.KEY_RETURN, 0, 0);
                check(TypingSounds.playedCount == 2 && TypingSounds.lastAction == TypingSoundAction.ENTER, "sign Enter silent");
            });
            run(1, "sign arrows are silent " + hanging, () -> {
                SignSelfTest.down(signScreen);
                check(TypingSounds.playedCount == 2, "sign line navigation made a sound");
            });
        }
        run(1, "restore after audio input tests", () -> {
            check(TypingSounds.firstError == null, "audio path failed");
            ConfigManager.get().copyFrom(beforeSoundTest);
            log("selftest: all four typing sound presets, 16 resources, paste/mute/field gates and both sign editors passed");
        });
    }

    private static void key(Object widget, int keyCode) {
        if (widget instanceof EditBox b) {
            b.keyPressed(keyCode, 0, 0);
        } else if (widget instanceof MultiLineEditBox m) {
            m.keyPressed(keyCode, 0, 0);
        }
    }

    private static void backspace(EditBox box) {
        box.keyPressed(259, 0, 0);
    }

    private void fidelity(int mode) {
        asyncDone = false;
        asyncFailure = null;
        final String label = mode == 1 ? "idle path" : mode == 2 ? "per-char path" : "per-char path, translucent";
        screen.requestFidelity(mode, diff -> {
            asyncFailure = diff.isEmpty() ? null : "at-rest fidelity mismatch (" + label + "): " + diff;
            asyncDone = true;
            log("fidelity " + label + ": " + (diff.isEmpty() ? "pixel-identical to vanilla" : diff));
        });
    }

    private void checkAsync() {
        check(asyncFailure == null, asyncFailure);
    }

    /** The field shows its value without any animation (no ghosts, no appearing chars). */
    private static void checkSettled(EditBox box, String after) {
        FieldAnimationState st = ((TypingStateHolder) box).typinganimation$state();
        check(st.ghostCount() == 0, st.ghostCount() + " ghost(s) animating after " + after);
        CharTransform tf = new CharTransform();
        TypingConfig cfg = ConfigManager.get();
        for (int i = 0; i < box.getValue().length(); i++) {
            check(!st.appearTransform(i, cfg, tf), "char " + i + " animates in after " + after);
        }
    }

    // ================================================================ checks

    private void forceLoadMixinTargets() {
        ClassLoader loader = SelfTest.class.getClassLoader();
        Class<?>[] targets = {EditBox.class, MultiLineEditBox.class, ChatScreen.class, OptionsScreen.class,
                Minecraft.class, StringSplitter.class, LanguageManager.class,
                net.minecraft.client.gui.screens.inventory.AbstractSignEditScreen.class};
        for (Class<?> c : targets) {
            try {
                Class.forName(c.getName(), true, loader);
            } catch (Throwable t) {
                throw new AssertionError("could not load mixin target " + c.getName(), t);
            }
        }
        check(TypingStateHolder.class.isAssignableFrom(EditBox.class), "EditBox mixin not applied");
        check(TypingStateHolder.class.isAssignableFrom(MultiLineEditBox.class), "MultiLineEditBox mixin not applied");
        check(StringSplitterAccessor.class.isAssignableFrom(StringSplitter.class), "StringSplitter accessor not applied");
        check(mc.font.getSplitter() instanceof StringSplitterAccessor, "StringSplitter accessor not applied");
        for (String key : new String[]{"typinganimation.title", OptionsButton.KEY, "typinganimation.config.demo",
                "typinganimation.appear.slide_up"}) {
            check(Language.getInstance().has(key), "translation missing: " + key);
        }
        log("mixin targets loaded, translations present");
    }

    /** Left click (press + release) at the centre of {@code w}, through the screen like real input. */
    private static void click(Screen s, AbstractWidget w) {
        double x = w.getX() + w.getWidth() / 2.0;
        double y = w.getY() + w.getHeight() / 2.0;
        s.mouseClicked(x, y, 0);
        s.mouseReleased(x, y, 0);
    }

    /** Mapping-safe access keeps the same assertion in development and remapped production JARs. */
    private static String suggestion(EditBox box) {
        return ((dev.typinganimation.mixin.EditBoxTestAccessor) box).typinganimation$getSuggestion();
    }

    private static String readConfigFile() {
        try {
            return Files.readString(ConfigManager.path(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new AssertionError("can not read " + ConfigManager.path(), e);
        }
    }

    private void findOptionsButton() {
        Screen s = mc.screen;
        optionsButton = null;
        Button done = null;
        for (GuiEventListener l : s.children()) {
            if (l instanceof Button b && b.getMessage().getContents() instanceof TranslatableContents tc) {
                if (OptionsButton.KEY.equals(tc.getKey())) {
                    optionsButton = b;
                } else if ("gui.done".equals(tc.getKey())) {
                    done = b;
                }
            }
        }
        check(optionsButton != null, "Typing Animation button missing from the Options screen");
        check(!optionsButton.getMessage().getString().equals(OptionsButton.KEY), "options button label untranslated");
        check(optionsButton.getY() >= 0 && optionsButton.getY() + optionsButton.getHeight() <= s.height,
                "options button outside the screen");
        if (done != null) {
            check(optionsButton.getY() + optionsButton.getHeight() <= done.getY(),
                    "options button overlaps the Done button");
        }
        // 1.20.x: top-left corner button; it must stay clear of the centred title (drawn at y=15)
        int titleLeft = (s.width - mc.font.width(s.getTitle())) / 2;
        check(optionsButton.getX() + optionsButton.getWidth() <= titleLeft,
                "options button overlaps the screen title");
        for (GuiEventListener l : s.children()) {
            if (l instanceof AbstractWidget w && w != optionsButton && overlaps(w, optionsButton)) {
                throw new AssertionError("options button overlaps " + w.getMessage().getString());
            }
        }
    }

    private void checkConfigLayout() {
        configScreen = (ConfigScreen) mc.screen;
        check(configScreen.options().size() == 40, "config option/action count: " + configScreen.options().size());
        for (var entry : configScreen.options().entrySet()) {
            configScreen.showOption(entry.getKey());
            check(entry.getValue().visible, "detailed control is unreachable: " + entry.getKey());
            List<AbstractWidget> widgets = new ArrayList<>();
            for (GuiEventListener listener : configScreen.children()) {
                if (listener instanceof AbstractWidget widget && widget.visible) {
                    check(widget.getX() >= 0 && widget.getY() >= 0
                                    && widget.getX() + widget.getWidth() <= configScreen.width
                                    && widget.getY() + widget.getHeight() <= configScreen.height,
                            "config widget outside the screen: " + widget.getMessage().getString());
                    for (AbstractWidget previous : widgets) {
                        check(!overlaps(widget, previous), "config widgets overlap: "
                                + widget.getMessage().getString() + " / " + previous.getMessage().getString());
                    }
                    widgets.add(widget);
                }
            }
        }
        configScreen.showPage(0);
        configScreen.showOption("enabled");
        log("all 40 controls reachable with no overlap at " + configScreen.width + "x" + configScreen.height);
    }

    private static boolean overlaps(AbstractWidget a, AbstractWidget b) {
        return a.getX() < b.getX() + b.getWidth() && b.getX() < a.getX() + a.getWidth()
                && a.getY() < b.getY() + b.getHeight() && b.getY() < a.getY() + a.getHeight();
    }

    private void finish() {
        ConfigManager.get().copyFrom(original);
        ConfigManager.save();
        if (TypingRenderer.firstError != null) {
            throw new AssertionError("renderer error: " + TypingRenderer.firstError, TypingRenderer.firstError);
        }
        TypingRenderer.Stats s = TypingRenderer.STATS;
        log("render stats: " + s);
        check(s.transformedGlyphs > 0, "no animated glyph was drawn");
        check(s.ghostGlyphs > 0, "no removed-char ghost was drawn");
        check(s.glidingGlyphs > 0, "no reflow glide happened");
        check(s.caretGlides > 0, "the caret never glided");
        check(s.chatGlyphs > 0, "the CHAT-kind field was never drawn per char");
        check(s.multilineGlyphs > 0, "the multi-line field was never drawn per char");
        check(s.idleSegments > 0, "the idle fast path was never used");
        check(s.mismatches == 0, "formatter length mismatches: " + s.mismatches);
        check(s.multilineCaretGlides > 0, "the multi-line caret never glided");
        check(s.visibleCaptures > 0, "the EditBox visible-substring capture never ran");
        pass();
    }

    private void pass() {
        finished = true;
        TypingAnimationMod.LOGGER.info(TAG + "SELFTEST PASS");
        mc.stop();
    }

    private void fail(String reason, Throwable t) {
        if (finished) {
            return;
        }
        finished = true;
        StyleLibraryUiProbe.abort();
        try { ScholarCompatibilityProbe.abort(); } catch (Throwable ignored) { /* test-owned optional fixture */ }
        try { BetterCommandCompatibilityProbe.abort(); } catch (Throwable ignored) { /* test-owned optional fixture */ }
        try { CommandBlockOverhaulCompatibilityProbe.abort(); } catch (Throwable ignored) { /* test-owned optional fixture */ }
        try { CustomSoundPackProbe.abort(); } catch (Throwable ignored) { /* test-owned cleanup */ }
        try {
            if (original != null) {
                ConfigManager.get().copyFrom(original);
                ConfigManager.save();
            }
        } catch (Throwable ignored) {
            // best effort
        }
        TypingAnimationMod.LOGGER.error(TAG + "SELFTEST FAIL: " + reason, t);
        if (mc != null) {
            mc.stop();
        }
    }

    private static void log(String message) {
        TypingAnimationMod.LOGGER.info(TAG + "selftest: " + message);
    }

    // ================================================================ screenshots

    private static Path screenshotDir() {
        return Minecraft.getInstance().gameDirectory.toPath().toAbsolutePath().normalize().resolve("screenshots")
                .resolve("typinganimation-selftest");
    }

    private static void cleanScreenshotDir() {
        if (!SCREENSHOTS) {
            return;
        }
        Path dir = screenshotDir();
        try (Stream<Path> files = Files.exists(dir) ? Files.list(dir) : Stream.empty()) {
            files.filter(p -> p.toString().endsWith(".png")).forEach(p -> p.toFile().delete());
        } catch (Exception e) {
            log("could not clean " + dir + ": " + e);
        }
    }

    /** Tick-time screenshot of the last rendered frame. */
    private static void grab(String name) {
        writeScreenshot(name);
    }

    /** Reads back the main render target (render thread) and writes a PNG; returns its absolute path. */
    static String writeScreenshot(String name) {
        if (!SCREENSHOTS) {
            return null;
        }
        Minecraft mc = Minecraft.getInstance();
        File file = screenshotDir().resolve(String.format(Locale.ROOT, "%02d-%s.png", ++screenshotCounter, name))
                .toFile();
        try (NativeImage img = Screenshot.takeScreenshot(mc.getMainRenderTarget())) {
            Files.createDirectories(file.toPath().getParent());
            img.writeToFile(file);
            String path = file.getAbsolutePath();
            TypingAnimationMod.LOGGER.info(TAG + "SELFTEST SCREENSHOT " + path);
            return path;
        } catch (Exception e) {
            log("screenshot " + name + " failed: " + e);
            return null;
        }
    }
}
