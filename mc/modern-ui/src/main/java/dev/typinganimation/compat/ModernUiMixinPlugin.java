package dev.typinganimation.compat;

import dev.typinganimation.core.TypingAnimationMod;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;
import org.spongepowered.asm.mixin.transformer.meta.MixinMerged;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

/** Wires the optional bridge into Modern UI's merged EditBox renderer. */
public final class ModernUiMixinPlugin implements IMixinConfigPlugin {
    private static final String MODERN_EDIT_BOX = "icyllis.modernui.mc.text.mixin.MixinEditBox";
    private static final String MODERN_RENDERER = "icyllis/modernui/mc/text/ModernTextRenderer";
    private static final String MERGED = Type.getDescriptor(MixinMerged.class);

    @Override public void onLoad(String mixinPackage) { }
    @Override public String getRefMapperConfig() { return null; }
    @Override public boolean shouldApplyMixin(String targetClassName, String mixinClassName) { return true; }
    @Override public void acceptTargets(Set<String> myTargets, Set<String> otherTargets) { }
    @Override public List<String> getMixins() { return null; }
    @Override public void preApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) { }

    @Override
    public void postApply(String targetClassName, ClassNode target, String mixinClassName, IMixinInfo mixinInfo) {
        if (!mixinClassName.equals("dev.typinganimation.mixin.EditBoxMixin")) return;
        MethodNode begin = method(target, "typinganimation$modernUiBegin");
        MethodNode end = method(target, "typinganimation$modernUiEnd");
        MethodNode formatted = method(target, "typinganimation$modernUiText");
        MethodNode plain = method(target, "typinganimation$modernUiPlainText");
        boolean direct = formatted == null;
        if (direct) {
            formatted = method(target, "typinganimation$modernUiLegacyText");
            plain = method(target, "typinganimation$modernUiLegacyPlainText");
        }
        MethodNode hooked = method(target, "typinganimation$modernUiHooked");
        if (begin == null || end == null || formatted == null || hooked == null) return;
        AbstractInsnNode marker = falseConstant(hooked);
        if (marker == null) return;

        Type graphics = Type.getArgumentTypes(begin.desc)[0];
        String handlerDescriptor = Type.getMethodDescriptor(Type.VOID_TYPE, graphics, Type.INT_TYPE, Type.INT_TYPE,
                Type.FLOAT_TYPE, Type.getObjectType("org/spongepowered/asm/mixin/injection/callback/CallbackInfo"));
        for (MethodNode handler : target.methods) {
            if (!handler.desc.equals(handlerDescriptor) || !isModernUiHandler(handler)) continue;
            if (!install(target, handler, begin, end, formatted, plain, direct)) {
                TypingAnimationMod.LOGGER.warn("[typinganimation] Unrecognized Modern UI EditBox renderer; leaving its drawing intact");
            } else {
                hooked.instructions.set(marker, new InsnNode(Opcodes.ICONST_1));
                TypingAnimationMod.LOGGER.info("[typinganimation] Modern UI EditBox renderer connected");
            }
            return;
        }
    }

    private static boolean install(ClassNode target, MethodNode handler, MethodNode begin, MethodNode end,
                                   MethodNode formatted, MethodNode plain, boolean direct) {
        List<MethodInsnNode> formattedCalls = drawCalls(handler, formatted, target.name, direct);
        List<MethodInsnNode> plainCalls = plain == null ? List.of() : drawCalls(handler, plain, target.name, direct);
        // Verify the published call patterns before touching anything. The other String draws are the hint/caret/suggestion.
        int expectedFormatted = direct || plain != null ? 2 : 3;
        int expectedPlain = direct ? 4 : plain != null ? 3 : 0;
        if (formattedCalls.size() != expectedFormatted || plainCalls.size() != expectedPlain) return false;
        List<AbstractInsnNode> exits = new ArrayList<>();
        for (AbstractInsnNode insn : handler.instructions) {
            if (insn.getOpcode() == Opcodes.RETURN) exits.add(insn);
        }
        if (exits.size() != 1) return false;

        InsnList entry = new InsnList();
        entry.add(new VarInsnNode(Opcodes.ALOAD, 0));
        entry.add(new VarInsnNode(Opcodes.ALOAD, 1));
        entry.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, target.name, begin.name, begin.desc, false));
        handler.instructions.insert(entry);
        for (MethodInsnNode call : formattedCalls) replaceDraw(target, handler, call, formatted);
        if (plain != null) replaceDraw(target, handler, plainCalls.get(0), plain);
        if (direct) replaceDraw(target, handler, plainCalls.get(1), plain);

        InsnList exit = new InsnList();
        exit.add(new VarInsnNode(Opcodes.ALOAD, 0));
        exit.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, target.name, end.name, end.desc, false));
        handler.instructions.insertBefore(exits.get(0), exit);
        handler.maxStack = Math.max(2, handler.maxStack + 1);
        return true;
    }

    private static List<MethodInsnNode> drawCalls(MethodNode handler, MethodNode bridge, String owner, boolean direct) {
        Type[] arguments = Type.getArgumentTypes(bridge.desc);
        if (arguments.length < 3 || !arguments[arguments.length - 1].equals(Type.getObjectType(owner))) return List.of();
        // Bridge parameters are the draw receiver, its original arguments, and the EditBox. The types are already
        // mapped by the loader, so this also matches intermediary and SRG draw calls without hard-coded aliases.
        String descriptor = Type.getMethodDescriptor(Type.getReturnType(bridge.desc),
                Arrays.copyOfRange(arguments, 1, arguments.length - 1));
        String drawOwner = direct ? MODERN_RENDERER : arguments[0].getInternalName();
        List<MethodInsnNode> matches = new ArrayList<>();
        for (AbstractInsnNode insn : handler.instructions) {
            if (insn instanceof MethodInsnNode call && call.getOpcode() == Opcodes.INVOKEVIRTUAL
                    && call.owner.equals(drawOwner) && call.desc.equals(descriptor) && (!direct || call.name.equals("drawText"))) {
                matches.add(call);
            }
        }
        return matches;
    }

    private static void replaceDraw(ClassNode target, MethodNode handler, MethodInsnNode call, MethodNode bridge) {
        handler.instructions.insertBefore(call, new VarInsnNode(Opcodes.ALOAD, 0));
        handler.instructions.set(call, new MethodInsnNode(Opcodes.INVOKESTATIC, target.name, bridge.name, bridge.desc, false));
    }

    private static MethodNode method(ClassNode owner, String name) {
        for (MethodNode method : owner.methods) {
            if (method.name.equals(name)) return method;
        }
        return null;
    }

    private static AbstractInsnNode falseConstant(MethodNode method) {
        AbstractInsnNode constant = null;
        for (AbstractInsnNode insn : method.instructions) {
            if (insn.getOpcode() < 0) continue;
            if (constant == null && insn.getOpcode() == Opcodes.ICONST_0) constant = insn;
            else if (constant != null && insn.getOpcode() == Opcodes.IRETURN) return constant;
            else return null;
        }
        return null;
    }

    private static boolean isModernUiHandler(MethodNode handler) {
        if (handler.visibleAnnotations == null || (handler.access & Opcodes.ACC_STATIC) != 0) return false;
        for (var annotation : handler.visibleAnnotations) {
            if (!MERGED.equals(annotation.desc) || annotation.values == null) continue;
            for (int i = 0; i + 1 < annotation.values.size(); i += 2) {
                if ("mixin".equals(annotation.values.get(i)) && MODERN_EDIT_BOX.equals(annotation.values.get(i + 1))) return true;
            }
        }
        return false;
    }
}
