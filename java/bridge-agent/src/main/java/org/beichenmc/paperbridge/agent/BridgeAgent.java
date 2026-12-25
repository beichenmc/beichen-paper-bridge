package org.beichenmc.paperbridge.agent;

import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassHierarchyResolver;
import java.lang.classfile.ClassModel;
import java.lang.classfile.ClassTransform;
import java.lang.classfile.CodeBuilder;
import java.lang.classfile.CodeElement;
import java.lang.classfile.CodeModel;
import java.lang.classfile.CodeTransform;
import java.lang.classfile.Label;
import java.lang.classfile.MethodBuilder;
import java.lang.classfile.MethodElement;
import java.lang.classfile.MethodModel;
import java.lang.classfile.TypeKind;
import java.lang.classfile.instruction.ReturnInstruction;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDescs;
import java.lang.constant.MethodTypeDesc;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.AccessFlag;
import java.security.ProtectionDomain;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/**
 * Zero-dependency JDK 25 {@code java.lang.classfile} premain agent installed via
 * {@code -javaagent:paper-bridge-agent.jar} when {@code beichen-paper-bridge} boots
 * the embedded JVM.
 *
 * <p>Transforms Paper 26.3 classes at load time to run headlessly on top of BeichenMC:
 * <ul>
 *   <li>Recognizes BeichenMC's JNI-attached tick thread in {@code TickThread.isTickThread()} and {@code PacketProcessor.isSameThread()}.</li>
 *   <li>Skips TCP socket bind in {@code ServerConnectionListener.startTcpServerListener}.</li>
 *   <li>Replaces {@code MinecraftServer.runServer()} tick loop with BeichenMC tick-driven control.</li>
 *   <li>Routes outbound packets on virtual {@code Connection}s to BeichenMC's raw packet sink.</li>
 *   <li>Synchronizes block reads/writes, permissions, player/inventory/border mutations, entities, recipes, and custom worlds.</li>
 * </ul>
 */
public final class BridgeAgent {

    private static final ClassDesc CD_HOOKS = ClassDesc.of("org.beichenmc.paperbridge.agent.BridgeHooks");
    private static final ClassDesc CD_Object = ConstantDescs.CD_Object;
    private static final ClassDesc CD_String = ConstantDescs.CD_String;
    private static final ClassDesc CD_Boolean = ConstantDescs.CD_Boolean;
    private static final ClassDesc CD_Integer = ConstantDescs.CD_Integer;
    private static final ClassDesc CD_Double = ConstantDescs.CD_Double;
    private static final ClassDesc CD_CompletableFuture = ClassDesc.ofDescriptor(CompletableFuture.class.descriptorString());
    private static final ClassDesc CD_void = ConstantDescs.CD_void;
    private static final ClassDesc CD_boolean = ConstantDescs.CD_boolean;
    private static final ClassDesc CD_int = ConstantDescs.CD_int;
    private static final ClassDesc CD_long = ConstantDescs.CD_long;
    private static final ClassDesc CD_float = ConstantDescs.CD_float;
    private static final ClassDesc CD_double = ConstantDescs.CD_double;

    // Common MethodTypeDesc constants for BridgeHooks / JDK unboxing
    private static final MethodTypeDesc MTD_V = MethodTypeDesc.of(CD_void);
    private static final MethodTypeDesc MTD_Z = MethodTypeDesc.of(CD_boolean);
    private static final MethodTypeDesc MTD_I = MethodTypeDesc.of(CD_int);
    private static final MethodTypeDesc MTD_D = MethodTypeDesc.of(CD_double);
    private static final MethodTypeDesc MTD_O_V = MethodTypeDesc.of(CD_void, CD_Object);
    private static final MethodTypeDesc MTD_O_Z = MethodTypeDesc.of(CD_boolean, CD_Object);
    private static final MethodTypeDesc MTD_O_O = MethodTypeDesc.of(CD_Object, CD_Object);
    private static final MethodTypeDesc MTD_O_O_V = MethodTypeDesc.of(CD_void, CD_Object, CD_Object);
    private static final MethodTypeDesc MTD_O_O_Z = MethodTypeDesc.of(CD_boolean, CD_Object, CD_Object);
    private static final MethodTypeDesc MTD_O_O_O = MethodTypeDesc.of(CD_Object, CD_Object, CD_Object);
    private static final MethodTypeDesc MTD_O_O_B = MethodTypeDesc.of(CD_Boolean, CD_Object, CD_Object);
    private static final MethodTypeDesc MTD_O_O_I = MethodTypeDesc.of(CD_Integer, CD_Object, CD_Object);
    private static final MethodTypeDesc MTD_O_O_CF = MethodTypeDesc.of(CD_CompletableFuture, CD_Object, CD_Object);
    private static final MethodTypeDesc MTD_O_S_B = MethodTypeDesc.of(CD_Boolean, CD_Object, CD_String);
    private static final MethodTypeDesc MTD_O_S_S = MethodTypeDesc.of(CD_String, CD_Object, CD_String);
    private static final MethodTypeDesc MTD_O_S_I_V = MethodTypeDesc.of(CD_void, CD_Object, CD_String, CD_int);
    private static final MethodTypeDesc MTD_O_Z_V = MethodTypeDesc.of(CD_void, CD_Object, CD_boolean);
    private static final MethodTypeDesc MTD_O_I_V = MethodTypeDesc.of(CD_void, CD_Object, CD_int);
    private static final MethodTypeDesc MTD_O_J_V = MethodTypeDesc.of(CD_void, CD_Object, CD_long);
    private static final MethodTypeDesc MTD_O_F_V = MethodTypeDesc.of(CD_void, CD_Object, CD_float);
    private static final MethodTypeDesc MTD_O_D_V = MethodTypeDesc.of(CD_void, CD_Object, CD_double);
    private static final MethodTypeDesc MTD_O_D_J_V = MethodTypeDesc.of(CD_void, CD_Object, CD_double, CD_long);
    private static final MethodTypeDesc MTD_O_I_O_V = MethodTypeDesc.of(CD_void, CD_Object, CD_int, CD_Object);
    private static final MethodTypeDesc MTD_O_O_I_V = MethodTypeDesc.of(CD_void, CD_Object, CD_Object, CD_int);
    private static final MethodTypeDesc MTD_O_O_Z_V = MethodTypeDesc.of(CD_void, CD_Object, CD_Object, CD_boolean);
    private static final MethodTypeDesc MTD_O_O_O_V = MethodTypeDesc.of(CD_void, CD_Object, CD_Object, CD_Object);
    private static final MethodTypeDesc MTD_O_O_O_I_V = MethodTypeDesc.of(CD_void, CD_Object, CD_Object, CD_Object, CD_int);
    private static final MethodTypeDesc MTD_O_O_O_I_Z = MethodTypeDesc.of(CD_boolean, CD_Object, CD_Object, CD_Object, CD_int);
    private static final MethodTypeDesc MTD_O_I_I_B = MethodTypeDesc.of(CD_Boolean, CD_Object, CD_int, CD_int);
    private static final MethodTypeDesc MTD_O_I_I_Z_B = MethodTypeDesc.of(CD_Boolean, CD_Object, CD_int, CD_int, CD_boolean);
    private static final MethodTypeDesc MTD_O_I_I_O_I = MethodTypeDesc.of(CD_Integer, CD_Object, CD_int, CD_int, CD_Object);
    private static final MethodTypeDesc MTD_O_O_I_I_I = MethodTypeDesc.of(CD_Integer, CD_Object, CD_Object, CD_int, CD_int);
    private static final MethodTypeDesc MTD_O_I_I_I_O = MethodTypeDesc.of(CD_Object, CD_Object, CD_int, CD_int, CD_int);
    private static final MethodTypeDesc MTD_O_I_I_I_D = MethodTypeDesc.of(CD_Double, CD_Object, CD_int, CD_int, CD_int);
    private static final MethodTypeDesc MTD_O_I_I_I_F_V = MethodTypeDesc.of(CD_void, CD_Object, CD_int, CD_int, CD_int, CD_float);
    private static final MethodTypeDesc MTD_O_D_D_D_F_Z_Z_B =
        MethodTypeDesc.of(CD_Boolean, CD_Object, CD_double, CD_double, CD_double, CD_float, CD_boolean, CD_boolean);

    private static final Map<String, ClassRule> RULES = buildRules();
    private static final Set<String> TARGET_CLASSES = Collections.unmodifiableSet(RULES.keySet());

    private BridgeAgent() {}

    public static void premain(String args, Instrumentation inst) {
        install(inst);
    }

    public static void agentmain(String args, Instrumentation inst) {
        install(inst);
    }

    private static void install(Instrumentation inst) {
        inst.addTransformer(new BridgeTransformer(), false);
    }

    /** Returns {@code true} if {@code internalName} (e.g. {@code "net/minecraft/world/level/Level"}) has transform rules. */
    public static boolean isTargetClass(String internalName) {
        return internalName != null && RULES.containsKey(internalName);
    }

    /** Returns all target JVM internal binary class names. */
    public static Set<String> targetClassNames() {
        return TARGET_CLASSES;
    }

    /**
     * Builds a cached {@link ClassHierarchyResolver} suitable for both transformation and
     * {@code ClassFile.of(...).verify(...)} without triggering class loading or initialization.
     */
    public static ClassHierarchyResolver hierarchyResolver(ClassLoader loader) {
        // Never use ClassHierarchyResolver.defaultResolver() here: in JDK 25 it loads
        // classes via Class.forName/loadClass, which triggers duplicate-definition LinkageError
        // when invoked re-entrantly from ClassFileTransformer.transform().
        ClassLoader sys = ClassLoader.getSystemClassLoader();
        ClassLoader primary = loader != null ? loader : sys;
        ClassHierarchyResolver base = primary != null
            ? ClassHierarchyResolver.ofResourceParsing(primary)
            : ClassHierarchyResolver.of(Set.of(), Map.of());
        if (sys != null && sys != primary) {
            base = base.orElse(ClassHierarchyResolver.ofResourceParsing(sys));
        }
        return base.cached();
    }

    /**
     * Inspects which hook rules match declared concrete methods of {@code classBytes}.
     * Returns a map of {@code hookId -> matchedMethodCount} in rule declaration order.
     */
    public static Map<String, Integer> inspectMatches(String internalName, byte[] classBytes) {
        ClassRule rule = internalName == null ? null : RULES.get(internalName);
        if (rule == null || classBytes == null) {
            return Map.of();
        }
        ClassModel cm = ClassFile.of().parse(classBytes);
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (MethodModel mm : cm.methods()) {
            if (isSkippable(mm)) {
                continue;
            }
            String name = mm.methodName().stringValue();
            MethodTypeDesc desc = mm.methodTypeSymbol();
            boolean isStatic = mm.flags().has(AccessFlag.STATIC);
            for (MethodHook hook : rule.hooks) {
                if (hook.matcher.matches(name, desc, isStatic)) {
                    counts.merge(hook.id, 1, Integer::sum);
                }
            }
        }
        return counts;
    }

    /**
     * Transforms {@code classBytes} if {@code internalName} is a target class with at least one
     * matching method. Returns {@code null} when no transformation applies.
     */
    public static byte[] transformClass(String internalName, byte[] classBytes, ClassLoader loader) {
        ClassRule rule = internalName == null ? null : RULES.get(internalName);
        if (rule == null || classBytes == null) {
            return null;
        }
        ClassModel cm = ClassFile.of().parse(classBytes);
        Map<String, List<MethodHook>> methodHooks = new LinkedHashMap<>();
        for (MethodModel mm : cm.methods()) {
            if (isSkippable(mm)) {
                continue;
            }
            String name = mm.methodName().stringValue();
            MethodTypeDesc desc = mm.methodTypeSymbol();
            boolean isStatic = mm.flags().has(AccessFlag.STATIC);
            List<MethodHook> matched = null;
            for (MethodHook hook : rule.hooks) {
                if (hook.matcher.matches(name, desc, isStatic)) {
                    if (matched == null) {
                        matched = new ArrayList<>(2);
                    }
                    matched.add(hook);
                }
            }
            if (matched != null) {
                methodHooks.put(methodKey(name, desc), matched);
            }
        }
        if (methodHooks.isEmpty()) {
            return null;
        }

        ClassFile cf = ClassFile.of(ClassFile.ClassHierarchyResolverOption.of(hierarchyResolver(loader)));
        ClassTransform transform = (cb, ce) -> {
            if (ce instanceof MethodModel mm && !isSkippable(mm)) {
                MethodTypeDesc mtd = mm.methodTypeSymbol();
                List<MethodHook> hooks = methodHooks.get(methodKey(mm.methodName().stringValue(), mtd));
                if (hooks != null) {
                    boolean isStatic = mm.flags().has(AccessFlag.STATIC);
                    cb.transformMethod(mm, (MethodBuilder mb, MethodElement me) -> {
                        if (me instanceof CodeModel codeModel) {
                            if (hooks.size() == 1 && hooks.getFirst().bodyReplacer != null) {
                                BodyReplacer replacer = hooks.getFirst().bodyReplacer;
                                mb.withCode(code -> replacer.emit(code, mtd, isStatic));
                            } else {
                                mb.transformCode(codeModel, createCodeTransform(mtd, isStatic, hooks));
                            }
                        } else {
                            mb.with(me);
                        }
                    });
                    return;
                }
            }
            cb.with(ce);
        };
        return cf.transformClass(cm, transform);
    }

    private static boolean isSkippable(MethodModel mm) {
        var flags = mm.flags();
        return flags.has(AccessFlag.ABSTRACT) || flags.has(AccessFlag.NATIVE);
    }

    private static String methodKey(String name, MethodTypeDesc desc) {
        return name + desc.descriptorString();
    }

    private static CodeTransform createCodeTransform(MethodTypeDesc mtd, boolean isStatic, List<MethodHook> hooks) {
        return new CodeTransform() {
            private int[] savedLocals;

            @Override
            public void atStart(CodeBuilder cb) {
                savedLocals = new int[hooks.size()];
                for (int i = 0; i < hooks.size(); i++) {
                    savedLocals[i] = hooks.get(i).enter.emit(cb, mtd, isStatic);
                }
            }

            @Override
            public void accept(CodeBuilder cb, CodeElement element) {
                if (element instanceof ReturnInstruction) {
                    for (int i = hooks.size() - 1; i >= 0; i--) {
                        hooks.get(i).exit.emit(cb, mtd, isStatic, savedLocals[i]);
                    }
                }
                cb.with(element);
            }
        };
    }

    private static final class BridgeTransformer implements ClassFileTransformer {
        @Override
        public byte[] transform(
            ClassLoader loader,
            String className,
            Class<?> classBeingRedefined,
            ProtectionDomain protectionDomain,
            byte[] classfileBuffer
        ) {
            if (className == null || !RULES.containsKey(className)) {
                return null;
            }
            try {
                return transformClass(className, classfileBuffer, loader);
            } catch (Throwable t) {
                System.err.println("[paper-bridge-agent] Failed to transform " + className + ": " + t);
                t.printStackTrace(System.err);
                return null;
            }
        }
    }

    // ---- Rule Model ----

    private record ClassRule(List<MethodHook> hooks) {}

    @FunctionalInterface
    private interface MethodMatcher {
        boolean matches(String name, MethodTypeDesc desc, boolean isStatic);
    }

    @FunctionalInterface
    private interface EnterEmitter {
        EnterEmitter NONE = (cb, mtd, isStatic) -> -1;
        int emit(CodeBuilder cb, MethodTypeDesc mtd, boolean isStatic);
    }

    @FunctionalInterface
    private interface ExitEmitter {
        ExitEmitter NONE = (cb, mtd, isStatic, savedLocal) -> {};
        void emit(CodeBuilder cb, MethodTypeDesc mtd, boolean isStatic, int savedLocal);
    }

    @FunctionalInterface
    private interface BodyReplacer {
        void emit(CodeBuilder cb, MethodTypeDesc mtd, boolean isStatic);
    }

    private record MethodHook(
        String id,
        MethodMatcher matcher,
        EnterEmitter enter,
        ExitEmitter exit,
        BodyReplacer bodyReplacer
    ) {
        static MethodHook enterExit(String id, MethodMatcher matcher, EnterEmitter enter, ExitEmitter exit) {
            return new MethodHook(id, matcher, enter, exit, null);
        }

        static MethodHook enterOnly(String id, MethodMatcher matcher, EnterEmitter enter) {
            return new MethodHook(id, matcher, enter, ExitEmitter.NONE, null);
        }

        static MethodHook exitOnly(String id, MethodMatcher matcher, ExitEmitter exit) {
            return new MethodHook(id, matcher, EnterEmitter.NONE, exit, null);
        }

        static MethodHook replaceBody(String id, MethodMatcher matcher, BodyReplacer replacer) {
            return new MethodHook(id, matcher, EnterEmitter.NONE, ExitEmitter.NONE, replacer);
        }
    }

    // ---- Matchers ----

    private static MethodMatcher named(String target) {
        return (name, desc, isStatic) -> name.equals(target);
    }

    private static MethodMatcher namedArgs(String target, int argCount) {
        return (name, desc, isStatic) -> name.equals(target) && desc.parameterCount() == argCount;
    }

    private static MethodMatcher namedParams(String target, ClassDesc... params) {
        return (name, desc, isStatic) -> {
            if (!name.equals(target) || desc.parameterCount() != params.length) {
                return false;
            }
            for (int i = 0; i < params.length; i++) {
                if (!desc.parameterType(i).equals(params[i])) {
                    return false;
                }
            }
            return true;
        };
    }

    private static MethodMatcher namedArgType(String target, int argCount, int argIndex, ClassDesc paramType) {
        return (name, desc, isStatic) ->
            name.equals(target)
                && desc.parameterCount() == argCount
                && desc.parameterType(argIndex).equals(paramType);
    }

    private static MethodMatcher anyOf(MethodMatcher... matchers) {
        return (name, desc, isStatic) -> {
            for (MethodMatcher m : matchers) {
                if (m.matches(name, desc, isStatic)) {
                    return true;
                }
            }
            return false;
        };
    }

    // ---- Slot & Load Helpers (handles category-2 long/double accurately) ----

    private static int argSlot(MethodTypeDesc mtd, boolean isStatic, int argIndex) {
        int slot = isStatic ? 0 : 1;
        for (int i = 0; i < argIndex; i++) {
            slot += TypeKind.from(mtd.parameterType(i)).slotSize();
        }
        return slot;
    }

    private static void loadArg(CodeBuilder cb, MethodTypeDesc mtd, boolean isStatic, int argIndex) {
        TypeKind kind = TypeKind.from(mtd.parameterType(argIndex)).asLoadable();
        cb.loadLocal(kind, argSlot(mtd, isStatic, argIndex));
    }

    private static void loadThisAndArgs(CodeBuilder cb, MethodTypeDesc mtd, boolean isStatic, int... argIndices) {
        if (!isStatic) {
            cb.aload(0);
        }
        for (int idx : argIndices) {
            loadArg(cb, mtd, isStatic, idx);
        }
    }

    // ---- Reusable Bytecode Emitters ----

    private static EnterEmitter enterIfTrueReturnTrue(String hookName, MethodTypeDesc hookDesc, int... argIndices) {
        return (cb, mtd, isStatic) -> {
            loadThisAndArgs(cb, mtd, isStatic, argIndices);
            cb.invokestatic(CD_HOOKS, hookName, hookDesc);
            Label proceed = cb.newLabel();
            cb.ifeq(proceed);
            cb.iconst_1();
            cb.ireturn();
            cb.labelBinding(proceed);
            return -1;
        };
    }

    private static EnterEmitter enterIfTrueReturnVoid(String hookName, MethodTypeDesc hookDesc, int... argIndices) {
        return (cb, mtd, isStatic) -> {
            loadThisAndArgs(cb, mtd, isStatic, argIndices);
            cb.invokestatic(CD_HOOKS, hookName, hookDesc);
            Label proceed = cb.newLabel();
            cb.ifeq(proceed);
            cb.return_();
            cb.labelBinding(proceed);
            return -1;
        };
    }

    private static EnterEmitter enterIfNonNullReturnObject(String hookName, MethodTypeDesc hookDesc, int... argIndices) {
        return (cb, mtd, isStatic) -> {
            loadThisAndArgs(cb, mtd, isStatic, argIndices);
            cb.invokestatic(CD_HOOKS, hookName, hookDesc);
            cb.dup();
            Label isNull = cb.newLabel();
            cb.ifnull(isNull);
            ClassDesc retType = mtd.returnType();
            if (!retType.equals(hookDesc.returnType()) && !retType.equals(CD_Object)) {
                cb.checkcast(retType);
            }
            cb.areturn();
            cb.labelBinding(isNull);
            cb.pop();
            return -1;
        };
    }

    private static EnterEmitter enterIfNonNullReturnUnboxedInt(String hookName, MethodTypeDesc hookDesc, int... argIndices) {
        return (cb, mtd, isStatic) -> {
            loadThisAndArgs(cb, mtd, isStatic, argIndices);
            cb.invokestatic(CD_HOOKS, hookName, hookDesc);
            cb.dup();
            Label isNull = cb.newLabel();
            cb.ifnull(isNull);
            cb.invokevirtual(CD_Integer, "intValue", MTD_I);
            cb.ireturn();
            cb.labelBinding(isNull);
            cb.pop();
            return -1;
        };
    }

    private static EnterEmitter enterIfNonNullReturnIntPositive(String hookName, MethodTypeDesc hookDesc, int... argIndices) {
        return (cb, mtd, isStatic) -> {
            loadThisAndArgs(cb, mtd, isStatic, argIndices);
            cb.invokestatic(CD_HOOKS, hookName, hookDesc);
            cb.dup();
            Label isNull = cb.newLabel();
            cb.ifnull(isNull);
            cb.invokevirtual(CD_Integer, "intValue", MTD_I);
            Label retTrue = cb.newLabel();
            cb.ifgt(retTrue);
            cb.iconst_0();
            cb.ireturn();
            cb.labelBinding(retTrue);
            cb.iconst_1();
            cb.ireturn();
            cb.labelBinding(isNull);
            cb.pop();
            return -1;
        };
    }

    private static EnterEmitter enterIfNonNullReturnUnboxedBoolean(String hookName, MethodTypeDesc hookDesc, int... argIndices) {
        return (cb, mtd, isStatic) -> {
            loadThisAndArgs(cb, mtd, isStatic, argIndices);
            cb.invokestatic(CD_HOOKS, hookName, hookDesc);
            cb.dup();
            Label isNull = cb.newLabel();
            cb.ifnull(isNull);
            cb.invokevirtual(CD_Boolean, "booleanValue", MTD_Z);
            cb.ireturn();
            cb.labelBinding(isNull);
            cb.pop();
            return -1;
        };
    }

    private static EnterEmitter enterIfNonNullReturnUnboxedDouble(String hookName, MethodTypeDesc hookDesc, int... argIndices) {
        return (cb, mtd, isStatic) -> {
            loadThisAndArgs(cb, mtd, isStatic, argIndices);
            cb.invokestatic(CD_HOOKS, hookName, hookDesc);
            cb.dup();
            Label isNull = cb.newLabel();
            cb.ifnull(isNull);
            cb.invokevirtual(CD_Double, "doubleValue", MTD_D);
            cb.dreturn();
            cb.labelBinding(isNull);
            cb.pop();
            return -1;
        };
    }

    private static EnterEmitter enterGetBlockStateIfLoaded() {
        return (cb, mtd, isStatic) -> {
            loadThisAndArgs(cb, mtd, isStatic, 0);
            cb.invokestatic(CD_HOOKS, "getBlockStateIfLoadedHook", MTD_O_O_O);
            cb.dup();
            Label isNull = cb.newLabel();
            cb.ifnull(isNull);
            cb.dup();
            cb.getstatic(CD_HOOKS, "UNLOADED_SENTINEL", CD_Object);
            Label notSentinel = cb.newLabel();
            cb.if_acmpne(notSentinel);
            cb.pop();
            cb.aconst_null();
            cb.areturn();
            cb.labelBinding(notSentinel);
            ClassDesc retType = mtd.returnType();
            if (!retType.equals(CD_Object)) {
                cb.checkcast(retType);
            }
            cb.areturn();
            cb.labelBinding(isNull);
            cb.pop();
            return -1;
        };
    }

    private static EnterEmitter enterVoid(String hookName, MethodTypeDesc hookDesc, int... argIndices) {
        return (cb, mtd, isStatic) -> {
            loadThisAndArgs(cb, mtd, isStatic, argIndices);
            cb.invokestatic(CD_HOOKS, hookName, hookDesc);
            return -1;
        };
    }

    private static ExitEmitter exitVoid(String hookName, MethodTypeDesc hookDesc, int... argIndices) {
        return (cb, mtd, isStatic, savedLocal) -> {
            loadThisAndArgs(cb, mtd, isStatic, argIndices);
            cb.invokestatic(CD_HOOKS, hookName, hookDesc);
        };
    }

    private static ExitEmitter exitThisArgsAndBoolConst(String hookName, MethodTypeDesc hookDesc, boolean flag, int... argIndices) {
        return (cb, mtd, isStatic, savedLocal) -> {
            loadThisAndArgs(cb, mtd, isStatic, argIndices);
            cb.loadConstant(flag ? 1 : 0);
            cb.invokestatic(CD_HOOKS, hookName, hookDesc);
        };
    }

    private static ExitEmitter exitThisArgsAndIntConst(String hookName, MethodTypeDesc hookDesc, int value, int... argIndices) {
        return (cb, mtd, isStatic, savedLocal) -> {
            loadThisAndArgs(cb, mtd, isStatic, argIndices);
            cb.loadConstant(value);
            cb.invokestatic(CD_HOOKS, hookName, hookDesc);
        };
    }

    private static ExitEmitter exitIfRetTrue(String hookName, MethodTypeDesc hookDesc, boolean includeThis, int... argIndices) {
        return (cb, mtd, isStatic, savedLocal) -> {
            cb.dup();
            Label skip = cb.newLabel();
            cb.ifeq(skip);
            if (includeThis && !isStatic) {
                cb.aload(0);
            }
            for (int idx : argIndices) {
                loadArg(cb, mtd, isStatic, idx);
            }
            cb.invokestatic(CD_HOOKS, hookName, hookDesc);
            cb.labelBinding(skip);
        };
    }

    private static ExitEmitter exitIfRetTrueWithBoolConst(String hookName, MethodTypeDesc hookDesc, boolean flag, int... argIndices) {
        return (cb, mtd, isStatic, savedLocal) -> {
            cb.dup();
            Label skip = cb.newLabel();
            cb.ifeq(skip);
            loadThisAndArgs(cb, mtd, isStatic, argIndices);
            cb.loadConstant(flag ? 1 : 0);
            cb.invokestatic(CD_HOOKS, hookName, hookDesc);
            cb.labelBinding(skip);
        };
    }

    // ---- Complete 31-Class Paper 26.3 Hook Table ----

    private static Map<String, ClassRule> buildRules() {
        Map<String, ClassRule> rules = new LinkedHashMap<>();

        // 0. Recognize BeichenMC's JNI-attached tick thread as Paper's primary tick thread.
        rules.put("ca/spottedleaf/moonrise/common/util/TickThread", new ClassRule(List.of(
            MethodHook.enterOnly("IsTickThread", namedArgs("isTickThread", 0),
                enterIfTrueReturnTrue("isOnTickThread", MTD_Z))
        )));

        // 0b. Recognize BeichenMC's tick thread in MC 26.3's PacketProcessor.isSameThread().
        rules.put("net/minecraft/network/PacketProcessor", new ClassRule(List.of(
            MethodHook.enterOnly("IsTickThread", namedArgs("isSameThread", 0),
                enterIfTrueReturnTrue("isOnTickThread", MTD_Z))
        )));

        // 1. Suppress Paper's TCP port bind — BeichenMC owns all real network sockets.
        rules.put("net/minecraft/server/network/ServerConnectionListener", new ClassRule(List.of(
            MethodHook.replaceBody("SkipTcpListener", named("startTcpServerListener"), (cb, mtd, isStatic) -> {
                cb.aload(0);
                cb.invokestatic(CD_HOOKS, "startTcpListenerHook", MTD_O_V);
                cb.return_();
            })
        )));

        // 1b. Capture messages written to Paper's console sender.
        rules.put("com/destroystokyo/paper/console/TerminalConsoleCommandSender", new ClassRule(List.of(
            MethodHook.exitOnly("ConsoleMessage", namedArgs("sendMessage", 1),
                exitVoid("consoleMessageHook", MTD_O_O_V, 0))
        )));
        rules.put("org/bukkit/craftbukkit/command/CraftConsoleCommandSender", new ClassRule(List.of(
            MethodHook.exitOnly("ConsoleMessage", namedParams("sendRawMessage", CD_String),
                exitVoid("consoleMessageHook", MTD_O_O_V, 0))
        )));

        // 2. Intercept MinecraftServer.runServer() and mirror MinecraftServer.sendSystemMessage(Component).
        rules.put("net/minecraft/server/MinecraftServer", new ClassRule(List.of(
            MethodHook.enterOnly("RunServer", namedArgs("runServer", 0),
                enterIfTrueReturnVoid("runServerHook", MTD_O_Z)),
            MethodHook.exitOnly("ConsoleMessage", namedArgs("sendSystemMessage", 1),
                exitVoid("consoleMessageHook", MTD_O_O_V, 0))
        )));

        // 3. Intercept outbound packets on virtual Connection instances.
        rules.put("net/minecraft/network/Connection", new ClassRule(List.of(
            MethodHook.enterOnly("OutboundPacket", namedArgs("send", 3),
                enterIfTrueReturnVoid("outboundPacketHook", MTD_O_O_Z, 0))
        )));

        // 4. Intercept Level block reads/writes & heightmap queries.
        rules.put("net/minecraft/world/level/Level", new ClassRule(List.of(
            MethodHook.enterOnly("GetBlockState", namedArgs("getBlockState", 1),
                enterIfNonNullReturnObject("getBlockStateHook", MTD_O_O_O, 0)),
            MethodHook.enterOnly("GetBlockStateIfLoaded", namedArgs("getBlockStateIfLoaded", 1),
                enterGetBlockStateIfLoaded()),
            MethodHook.enterOnly("LevelGetHeight", namedArgs("getHeight", 3),
                enterIfNonNullReturnUnboxedInt("levelGetHeightHook", MTD_O_O_I_I_I, 0, 1, 2)),
            // Always invoke setBlockHook (no short-circuit) and OR with original boolean return.
            MethodHook.exitOnly("SetBlock", namedArgs("setBlock", 4), (cb, mtd, isStatic, savedLocal) -> {
                loadThisAndArgs(cb, mtd, isStatic, 0, 1, 2);
                cb.invokestatic(CD_HOOKS, "setBlockHook", MTD_O_O_O_I_Z);
                cb.ior();
            })
        )));

        // 4b. Intercept CraftWorld heightmaps, chunk queries/loads, PvP, time, weather, difficulty, spawn, explosions, effects, temperature, gamerules.
        rules.put("org/bukkit/craftbukkit/CraftWorld", new ClassRule(List.of(
            MethodHook.enterOnly("WorldHighestBlockY", namedArgs("getHighestBlockYAt", 3),
                enterIfNonNullReturnUnboxedInt("highestBlockYHook", MTD_O_I_I_O_I, 0, 1, 2)),
            MethodHook.enterOnly("WorldIsChunkLoaded", namedParams("isChunkLoaded", CD_int, CD_int),
                enterIfNonNullReturnUnboxedBoolean("isChunkLoadedHook", MTD_O_I_I_B, 0, 1)),
            MethodHook.enterOnly("WorldLoadChunk", namedParams("loadChunk", CD_int, CD_int, CD_boolean),
                enterIfNonNullReturnUnboxedBoolean("loadChunkHook", MTD_O_I_I_Z_B, 0, 1, 2)),
            MethodHook.enterExit("WorldSetPvp", namedParams("setPVP", CD_boolean),
                (cb, mtd, isStatic) -> {
                    cb.invokestatic(CD_HOOKS, "worldSetPvpEnterHook", MTD_V);
                    return -1;
                },
                exitVoid("worldSetPvpExitHook", MTD_O_Z_V, 0)),
            MethodHook.exitOnly("WorldSetTime", namedParams("setFullTime", CD_long),
                exitVoid("worldSetTimeHook", MTD_O_J_V, 0)),
            MethodHook.exitOnly("WorldWeather", anyOf(
                    namedParams("setStorm", CD_boolean),
                    namedParams("setThundering", CD_boolean)),
                exitVoid("worldWeatherHook", MTD_O_V)),
            MethodHook.exitOnly("WorldDifficulty", namedArgs("setDifficulty", 1),
                exitVoid("worldDifficultyHook", MTD_O_O_V, 0)),
            MethodHook.exitOnly("WorldSpawnLocation", namedParams("setSpawnLocation", CD_int, CD_int, CD_int, CD_float),
                exitIfRetTrue("worldSpawnLocationHook", MTD_O_I_I_I_F_V, true, 0, 1, 2, 3)),
            MethodHook.enterOnly("WorldCreateExplosion", namedArgs("createExplosion", 8),
                enterIfNonNullReturnUnboxedBoolean("worldCreateExplosionHook", MTD_O_D_D_D_F_Z_Z_B, 0, 1, 2, 3, 4, 5)),
            MethodHook.exitOnly("WorldPlayEffect", namedArgType("playEffect", 4, 2, CD_int),
                exitVoid("worldPlayEffectHook", MTD_O_O_O_I_V, 0, 1, 2)),
            MethodHook.enterOnly("WorldGetTemperature", namedParams("getTemperature", CD_int, CD_int, CD_int),
                enterIfNonNullReturnUnboxedDouble("worldGetTemperatureHook", MTD_O_I_I_I_D, 0, 1, 2)),
            MethodHook.enterOnly("WorldGetGameRuleString", namedParams("getGameRuleValue", CD_String),
                enterIfNonNullReturnObject("worldGetGameRuleStringHook", MTD_O_S_S, 0))
        )));

        // 4b1. Intercept CraftRegionAccessor.getBiome(int, int, int).
        rules.put("org/bukkit/craftbukkit/CraftRegionAccessor", new ClassRule(List.of(
            MethodHook.enterOnly("RegionGetBiome", namedParams("getBiome", CD_int, CD_int, CD_int),
                enterIfNonNullReturnObject("regionGetBiomeHook", MTD_O_I_I_I_O, 0, 1, 2))
        )));

        // 4b2. Intercept CraftBlock.breakNaturally funnel.
        rules.put("org/bukkit/craftbukkit/block/CraftBlock", new ClassRule(List.of(
            MethodHook.enterOnly("BlockBreakNaturally", namedArgs("breakNaturally", 4),
                enterIfNonNullReturnUnboxedBoolean("blockBreakNaturallyHook", MTD_O_O_B, 0))
        )));

        // 4c. Mirror MC 26.3 GameRules.set(GameRule, T, ServerLevel).
        rules.put("net/minecraft/world/level/gamerules/GameRules", new ClassRule(List.of(
            MethodHook.exitOnly("GameRuleSet", namedArgs("set", 3), (cb, mtd, isStatic, savedLocal) -> {
                loadArg(cb, mtd, isStatic, 0);
                loadArg(cb, mtd, isStatic, 1);
                loadArg(cb, mtd, isStatic, 2);
                cb.invokestatic(CD_HOOKS, "gameRuleSetHook", MTD_O_O_O_V);
            })
        )));

        // 5. Bridge PermissibleBase.hasPermission(String).
        rules.put("org/bukkit/permissions/PermissibleBase", new ClassRule(List.of(
            MethodHook.enterOnly("HasPermission", namedParams("hasPermission", CD_String),
                enterIfNonNullReturnUnboxedBoolean("checkPermissionHook", MTD_O_S_B, 0))
        )));

        // 6a. CraftEntity declaring methods.
        rules.put("org/bukkit/craftbukkit/entity/CraftEntity", new ClassRule(List.of(
            MethodHook.exitOnly("PlayerVelocity", namedArgs("setVelocity", 1),
                exitVoid("playerVelocityHook", MTD_O_O_V, 0)),
            MethodHook.exitOnly("PlayerFireTicks", namedArgs("setFireTicks", 1),
                exitVoid("playerFireTicksHook", MTD_O_I_V, 0)),
            MethodHook.exitOnly("PlayerFallDistance", namedParams("setFallDistance", CD_float),
                exitVoid("playerFallDistanceHook", MTD_O_F_V, 0)),
            MethodHook.exitOnly("PlayerInvulnerable", namedParams("setInvulnerable", CD_boolean),
                exitVoid("playerInvulnerableHook", MTD_O_Z_V, 0)),
            MethodHook.enterOnly("PlayerTeleportAsync", namedArgs("teleportAsync", 3),
                enterIfNonNullReturnObject("playerTeleportAsyncHook", MTD_O_O_CF, 0)),
            MethodHook.enterOnly("EntityTeleport0", namedArgs("teleport0", 3),
                enterIfTrueReturnTrue("entityTeleportHook", MTD_O_O_Z, 0)),
            MethodHook.exitOnly("EntityCustomName", anyOf(
                    namedArgs("setCustomName", 1),
                    namedArgs("customName", 1),
                    namedParams("setCustomNameVisible", CD_boolean)),
                exitVoid("entityCustomNameHook", MTD_O_V)),
            MethodHook.exitOnly("EntityFlags", anyOf(
                    namedParams("setGlowing", CD_boolean),
                    namedParams("setSilent", CD_boolean),
                    namedParams("setGravity", CD_boolean)),
                exitVoid("entityFlagsHook", MTD_O_V))
        )));

        // 6a2. Mirror AttributeMap mutations.
        rules.put("net/minecraft/world/entity/ai/attributes/AttributeMap", new ClassRule(List.of(
            MethodHook.exitOnly("AttributeModified", namedArgs("onAttributeModified", 1),
                exitVoid("attributeModifiedHook", MTD_O_O_V, 0))
        )));

        // 6b. CraftLivingEntity declaring methods.
        rules.put("org/bukkit/craftbukkit/entity/CraftLivingEntity", new ClassRule(List.of(
            MethodHook.exitOnly("PlayerHealth", namedArgs("setHealth", 1),
                exitVoid("playerHealthHook", MTD_O_D_V, 0)),
            MethodHook.exitOnly("PlayerMaxHealth", namedArgs("setMaxHealth", 1),
                exitVoid("playerMaxHealthHook", MTD_O_D_V, 0)),
            MethodHook.exitOnly("PlayerAbsorption", namedArgs("setAbsorptionAmount", 1),
                exitVoid("playerAbsorptionHook", MTD_O_D_V, 0)),
            MethodHook.exitOnly("PlayerAddPotion", namedArgs("addPotionEffect", 1),
                exitIfRetTrueWithBoolConst("playerPotionHook", MTD_O_O_Z_V, true, 0)),
            MethodHook.exitOnly("PlayerRemovePotion", namedArgs("removePotionEffect", 1),
                exitThisArgsAndBoolConst("playerPotionHook", MTD_O_O_Z_V, false, 0)),
            MethodHook.exitOnly("PlayerClearPotions", namedArgs("clearActivePotionEffects", 0),
                exitVoid("playerClearPotionsHook", MTD_O_V)),
            MethodHook.exitOnly("PlayerSwingMainHand", namedArgs("swingMainHand", 0),
                exitThisArgsAndBoolConst("playerSwingHandHook", MTD_O_Z_V, false)),
            MethodHook.exitOnly("PlayerSwingOffHand", namedArgs("swingOffHand", 0),
                exitThisArgsAndBoolConst("playerSwingHandHook", MTD_O_Z_V, true)),
            MethodHook.exitOnly("EntityFlags", anyOf(
                    namedParams("setAI", CD_boolean),
                    namedParams("setCollidable", CD_boolean)),
                exitVoid("entityFlagsHook", MTD_O_V))
        )));

        // 6b2. CraftMob & CraftTameableAnimal declaring methods.
        rules.put("org/bukkit/craftbukkit/entity/CraftMob", new ClassRule(List.of(
            MethodHook.exitOnly("MobSetTarget", namedArgs("setTarget", 1),
                exitVoid("mobSetTargetHook", MTD_O_O_V, 0))
        )));
        rules.put("org/bukkit/craftbukkit/entity/CraftTameableAnimal", new ClassRule(List.of(
            MethodHook.exitOnly("TameableSetOwner", namedArgs("setOwner", 1),
                exitVoid("tameableSetOwnerHook", MTD_O_O_V, 0))
        )));

        // 6c. CraftHumanEntity declaring methods.
        rules.put("org/bukkit/craftbukkit/entity/CraftHumanEntity", new ClassRule(List.of(
            MethodHook.exitOnly("PlayerFood", namedArgs("setFoodLevel", 1),
                exitVoid("playerFoodHook", MTD_O_I_V, 0)),
            MethodHook.exitOnly("PlayerSaturation", namedArgs("setSaturation", 1),
                exitVoid("playerSaturationHook", MTD_O_F_V, 0)),
            MethodHook.exitOnly("PlayerOpenInventory", namedArgs("openInventory", 1),
                exitVoid("playerOpenInventoryHook", MTD_O_O_V, 0)),
            MethodHook.exitOnly("PlayerCloseInventory", namedArgs("closeInventory", 1),
                exitVoid("playerCloseInventoryHook", MTD_O_V)),
            MethodHook.enterOnly("PlayerEnderChestAccess", namedArgs("getEnderChest", 0),
                enterVoid("playerEnderChestAccessHook", MTD_O_V)),
            MethodHook.enterOnly("PlayerGetCooldown", namedArgs("getCooldown", 1),
                enterIfNonNullReturnUnboxedInt("playerGetCooldownHook", MTD_O_O_I, 0)),
            MethodHook.enterOnly("PlayerHasCooldown", namedArgs("hasCooldown", 1),
                enterIfNonNullReturnIntPositive("playerGetCooldownHook", MTD_O_O_I, 0))
        )));

        // 6d. CraftPlayer declaring methods.
        rules.put("org/bukkit/craftbukkit/entity/CraftPlayer", new ClassRule(List.of(
            MethodHook.enterOnly("PlayerTeleport0", namedArgs("teleport0", 3),
                enterIfTrueReturnTrue("playerTeleportHook", MTD_O_O_Z, 0)),
            MethodHook.exitOnly("PlayerGameMode", namedArgs("setGameMode", 1),
                exitVoid("playerGameModeHook", MTD_O_O_V, 0)),
            MethodHook.exitOnly("PlayerMaxHealth", namedArgs("setMaxHealth", 1),
                exitVoid("playerMaxHealthHook", MTD_O_D_V, 0)),
            MethodHook.exitOnly("PlayerFlight", anyOf(named("setAllowFlight"), named("setFlying")),
                exitVoid("playerFlightReflectHook", MTD_O_V)),
            MethodHook.exitOnly("PlayerXp", anyOf(
                    named("setExp"),
                    named("setLevel"),
                    named("giveExp"),
                    named("giveExpLevels"),
                    named("setTotalExperience")),
                exitVoid("playerXpReflectHook", MTD_O_V)),
            MethodHook.exitOnly("PlayerKick", anyOf(namedArgs("kickPlayer", 1), namedArgs("kick", 2)),
                exitVoid("playerKickHook", MTD_O_O_V, 0)),
            MethodHook.exitOnly("PlayerHideEntity", namedArgs("hideEntity0", 2),
                exitThisArgsAndBoolConst("playerHideShowHook", MTD_O_O_Z_V, true, 1)),
            MethodHook.exitOnly("PlayerShowEntity", namedArgs("showEntity0", 2),
                exitThisArgsAndBoolConst("playerHideShowHook", MTD_O_O_Z_V, false, 1)),
            MethodHook.exitOnly("PlayerSpectatorTarget", namedArgs("setSpectatorTarget", 1),
                exitVoid("playerSpectatorTargetHook", MTD_O_O_V, 0)),
            MethodHook.exitOnly("PlayerTabListName", anyOf(
                    namedArgs("setPlayerListName", 1),
                    namedArgs("playerListName", 1)),
                exitVoid("playerTabListNameHook", MTD_O_O_V, 0)),
            MethodHook.exitOnly("PlayerTabListHeaderFooter", anyOf(
                    namedArgs("updatePlayerListHeaderFooter", 0),
                    namedArgs("adventure$sendPlayerListHeaderAndFooter", 0)),
                exitVoid("playerTabListHeaderFooterHook", MTD_O_V)),
            MethodHook.exitOnly("PlayerTransfer", namedParams("transfer", CD_String, CD_int),
                exitVoid("playerTransferHook", MTD_O_S_I_V, 0, 1)),
            MethodHook.exitOnly("PlayerRespawnLocation", namedArgs("setRespawnLocation", 2),
                exitVoid("playerRespawnLocationHook", MTD_O_O_Z_V, 0, 1)),
            MethodHook.exitOnly("PlayerSendBlockChange", namedArgs("sendBlockChange", 2),
                exitVoid("playerSendBlockChangeHook", MTD_O_O_O_V, 0, 1))
        )));

        // 6f. Intercept ServerItemCooldowns.
        rules.put("net/minecraft/world/item/ServerItemCooldowns", new ClassRule(List.of(
            MethodHook.exitOnly("PlayerItemCooldownStarted", namedArgs("onCooldownStarted", 2),
                exitVoid("playerItemCooldownHook", MTD_O_O_I_V, 0, 1)),
            MethodHook.exitOnly("PlayerItemCooldownEnded", namedArgs("onCooldownEnded", 1),
                exitThisArgsAndIntConst("playerItemCooldownHook", MTD_O_O_I_V, 0, 0))
        )));

        // 6e. Intercept ServerPlayer.initMenu(AbstractContainerMenu).
        rules.put("net/minecraft/server/level/ServerPlayer", new ClassRule(List.of(
            MethodHook.exitOnly("PlayerInitMenu", namedArgs("initMenu", 1),
                exitVoid("playerInitMenuHook", MTD_O_O_V, 0))
        )));

        // 7. Mirror CraftInventory & CraftInventoryPlayer mutations.
        rules.put("org/bukkit/craftbukkit/inventory/CraftInventory", new ClassRule(List.of(
            MethodHook.exitOnly("InventorySetItem", namedArgs("setItem", 2),
                exitVoid("inventorySetItemReflectHook", MTD_O_I_O_V, 0, 1)),
            MethodHook.exitOnly("InventoryBulkMutate", anyOf(
                    named("addItem"),
                    named("removeItem"),
                    named("removeItemAnySlot"),
                    named("clear"),
                    named("setContents"),
                    named("setStorageContents")),
                exitVoid("inventoryMutatedReflectHook", MTD_O_V))
        )));
        rules.put("org/bukkit/craftbukkit/inventory/CraftInventoryPlayer", new ClassRule(List.of(
            MethodHook.exitOnly("PlayerInventoryMutate", anyOf(
                    named("setItem"),
                    named("setItemInMainHand"),
                    named("setItemInOffHand"),
                    named("setItemInHand"),
                    named("setHelmet"),
                    named("setChestplate"),
                    named("setLeggings"),
                    named("setBoots"),
                    named("setArmorContents"),
                    named("setExtraContents"),
                    named("setStorageContents")),
                exitVoid("inventoryMutatedReflectHook", MTD_O_V)),
            MethodHook.exitOnly("PlayerHeldSlot", namedArgs("setHeldItemSlot", 1),
                exitVoid("playerHeldSlotReflectHook", MTD_O_I_V, 0))
        )));

        // 7b. Mirror direct NMS Inventory mutations.
        rules.put("net/minecraft/world/entity/player/Inventory", new ClassRule(List.of(
            MethodHook.exitOnly("NmsInventorySetItem", namedArgs("setItem", 2),
                exitVoid("nmsInventorySetItemHook", MTD_O_I_O_V, 0, 1)),
            MethodHook.exitOnly("NmsInventoryRemoveSlot", anyOf(
                    namedParams("removeItem", CD_int, CD_int),
                    namedParams("removeItemNoUpdate", CD_int)),
                exitVoid("nmsInventorySlotDirtyHook", MTD_O_I_V, 0)),
            MethodHook.exitOnly("NmsInventoryClear", namedArgs("clearContent", 0),
                exitVoid("nmsInventoryClearHook", MTD_O_V))
        )));

        // 7b2. Mirror SimpleContainer mutations.
        rules.put("net/minecraft/world/SimpleContainer", new ClassRule(List.of(
            MethodHook.exitOnly("SimpleContainerMutate", anyOf(
                    namedArgs("setItem", 2),
                    namedParams("removeItem", CD_int, CD_int),
                    namedParams("removeItemNoUpdate", CD_int),
                    namedArgs("clearContent", 0)),
                exitVoid("simpleContainerMutatedHook", MTD_O_V))
        )));

        // 7c. Mirror non-player entity spawns, experience orbs, removals, riding, and forced poses.
        rules.put("net/minecraft/server/level/ServerLevel", new ClassRule(List.of(
            MethodHook.exitOnly("ServerLevelAddEntity", namedArgs("addEntity", 2),
                exitIfRetTrue("entityAddedHook", MTD_O_O_V, true, 0))
        )));
        rules.put("org/bukkit/craftbukkit/entity/CraftExperienceOrb", new ClassRule(List.of(
            MethodHook.exitOnly("ExperienceOrbSetValue", namedParams("setExperience", CD_int),
                exitVoid("experienceOrbSetValueHook", MTD_O_I_V, 0))
        )));
        rules.put("net/minecraft/world/entity/Entity", new ClassRule(List.of(
            MethodHook.exitOnly("EntityRemoved", namedArgs("setRemoved", 2),
                exitVoid("entityRemovedHook", MTD_O_V)),
            MethodHook.exitOnly("EntityStartRiding", namedArgs("startRiding", 3),
                exitIfRetTrue("entityStartRidingHook", MTD_O_O_V, true, 0)),
            MethodHook.enterExit("EntityRemoveVehicle", namedParams("removeVehicle", CD_boolean),
                (cb, mtd, isStatic) -> {
                    int prevSlot = cb.allocateLocal(TypeKind.REFERENCE);
                    cb.aload(0);
                    cb.invokestatic(CD_HOOKS, "entityBeforeRemoveVehicleHook", MTD_O_O);
                    cb.astore(prevSlot);
                    return prevSlot;
                },
                (cb, mtd, isStatic, prevSlot) -> {
                    cb.aload(0);
                    cb.aload(prevSlot);
                    cb.invokestatic(CD_HOOKS, "entityAfterRemoveVehicleHook", MTD_O_O_V);
                }),
            MethodHook.exitOnly("EntitySetPose", namedArgs("setPose", 1),
                exitVoid("entitySetPoseHook", MTD_O_O_V, 0))
        )));

        // 8. Mirror CraftWorldBorder mutations.
        rules.put("org/bukkit/craftbukkit/CraftWorldBorder", new ClassRule(List.of(
            MethodHook.exitOnly("WorldBorderSync", anyOf(
                    namedArgs("setCenter", 2),
                    namedArgs("setSize", 1),
                    namedArgs("setDamageAmount", 1),
                    namedArgs("setDamageBuffer", 1),
                    namedArgs("setWarningDistance", 1),
                    namedArgs("setWarningTimeTicks", 1),
                    namedArgs("reset", 0)),
                exitVoid("worldBorderSyncHook", MTD_O_V)),
            MethodHook.exitOnly("WorldBorderLerp", namedArgs("changeSize", 2),
                exitVoid("worldBorderLerpHook", MTD_O_D_J_V, 0, 1))
        )));

        // 9. Mirror CraftServer recipe & world creation/unload.
        rules.put("org/bukkit/craftbukkit/CraftServer", new ClassRule(List.of(
            MethodHook.exitOnly("AddRecipe", namedArgs("addRecipe", 1),
                exitIfRetTrue("addRecipeHook", MTD_O_V, false, 0)),
            MethodHook.exitOnly("RemoveRecipe", namedArgs("removeRecipe", 1), (cb, mtd, isStatic, savedLocal) -> {
                loadArg(cb, mtd, isStatic, 0);
                cb.invokestatic(CD_HOOKS, "removeRecipeHook", MTD_O_V);
            }),
            MethodHook.exitOnly("RemoveRecipes", namedArgs("removeRecipes", 1), (cb, mtd, isStatic, savedLocal) -> {
                loadArg(cb, mtd, isStatic, 0);
                cb.invokestatic(CD_HOOKS, "removeRecipesHook", MTD_O_V);
            }),
            MethodHook.exitOnly("ClearRecipes", anyOf(namedArgs("clearRecipes", 0), namedArgs("resetRecipes", 0)),
                (cb, mtd, isStatic, savedLocal) -> cb.invokestatic(CD_HOOKS, "clearRecipesHook", MTD_V)),
            MethodHook.exitOnly("CreateWorld", namedArgs("createWorld", 1), (cb, mtd, isStatic, savedLocal) -> {
                cb.dup();
                Label skip = cb.newLabel();
                cb.ifnull(skip);
                cb.dup();
                loadArg(cb, mtd, isStatic, 0);
                cb.swap();
                cb.invokestatic(CD_HOOKS, "createWorldHook", MTD_O_O_V);
                cb.labelBinding(skip);
            }),
            MethodHook.exitOnly("UnloadWorld", namedArgs("unloadWorld", 2),
                exitIfRetTrue("unloadWorldHook", MTD_O_V, false, 0))
        )));

        return Collections.unmodifiableMap(rules);
    }
}
