package org.beichenmc.paperbridge.agent;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.MethodModel;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDescs;
import java.lang.constant.MethodTypeDesc;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static java.lang.classfile.ClassFile.ACC_PUBLIC;
import static java.lang.classfile.ClassFile.ACC_STATIC;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies every JDK 25 {@code java.lang.classfile} bytecode transformation pattern in
 * {@link BridgeAgent} against synthetic classes: verifies bytecode via {@code ClassFile.of().verify(...)},
 * loads transformed bytes in an isolated {@link ClassLoader}, and executes them end-to-end.
 */
class ClassFileTransformTest {

    private static final ClassDesc CD_Object = ConstantDescs.CD_Object;
    private static final ClassDesc CD_String = ConstantDescs.CD_String;
    private static final ClassDesc CD_boolean = ConstantDescs.CD_boolean;
    private static final ClassDesc CD_int = ConstantDescs.CD_int;
    private static final ClassDesc CD_long = ConstantDescs.CD_long;
    private static final ClassDesc CD_float = ConstantDescs.CD_float;
    private static final ClassDesc CD_double = ConstantDescs.CD_double;
    private static final ClassDesc CD_void = ConstantDescs.CD_void;
    private static final ClassDesc CD_CF = ClassDesc.of("java.util.concurrent.CompletableFuture");

    @AfterEach
    void resetHooks() {
        BridgeHooks.ACTIVE = false;
        BridgeHooks.HANDLER = null;
        BridgeHooks.bindTickThread(null);
    }

    @Test
    void nonTargetClassReturnsNullWithoutParsing() {
        assertFalse(BridgeAgent.isTargetClass("com/example/NotATarget"));
        assertNull(BridgeAgent.transformClass("com/example/NotATarget", new byte[]{1, 2, 3}, getClass().getClassLoader()));
        assertTrue(BridgeAgent.inspectMatches("com/example/NotATarget", new byte[]{1, 2, 3}).isEmpty());
        assertEquals(31, BridgeAgent.targetClassNames().size());
    }

    @Test
    void staticIsTickThreadHookOverridesReturnOnlyOnBoundThread() throws Exception {
        String name = "ca/spottedleaf/moonrise/common/util/TickThread";
        byte[] raw = ClassFile.of().build(ClassDesc.ofInternalName(name), cb -> {
            cb.withFlags(ACC_PUBLIC);
            cb.withMethodBody("isTickThread", MethodTypeDesc.of(CD_boolean), ACC_PUBLIC | ACC_STATIC, code -> {
                code.iconst_0();
                code.ireturn();
            });
        });

        assertEquals(Map.of("IsTickThread", 1), BridgeAgent.inspectMatches(name, raw));
        byte[] transformed = transformAndVerify(name, raw);
        Class<?> cls = loadIsolated(name, transformed);
        Method m = cls.getMethod("isTickThread");

        BridgeHooks.bindTickThread(null);
        assertEquals(false, m.invoke(null));

        BridgeHooks.bindTickThread(Thread.currentThread());
        assertEquals(true, m.invoke(null));
    }

    @Test
    void skipTcpListenerReplacesMethodBody() throws Exception {
        String name = "net/minecraft/server/network/ServerConnectionListener";
        AtomicBoolean hookCalled = new AtomicBoolean();
        BridgeHooks.HANDLER = stubHandler((proxy, method, args) -> {
            if (method.getName().equals("onStartTcpListener")) {
                hookCalled.set(true);
            }
            return defaultValue(method.getReturnType());
        });

        byte[] raw = ClassFile.of().build(ClassDesc.ofInternalName(name), cb -> {
            cb.withFlags(ACC_PUBLIC);
            cb.withMethodBody("<init>", MethodTypeDesc.of(CD_void), ACC_PUBLIC, code -> {
                code.aload(0);
                code.invokespecial(CD_Object, "<init>", MethodTypeDesc.of(CD_void));
                code.return_();
            });
            cb.withMethodBody("startTcpServerListener", MethodTypeDesc.of(CD_void, CD_Object), ACC_PUBLIC, code -> {
                code.new_(ClassDesc.of("java.lang.IllegalStateException"));
                code.dup();
                code.ldc("should be skipped");
                code.invokespecial(ClassDesc.of("java.lang.IllegalStateException"), "<init>", MethodTypeDesc.of(CD_void, CD_String));
                code.athrow();
            });
        });

        byte[] transformed = transformAndVerify(name, raw);
        Class<?> cls = loadIsolated(name, transformed);
        Object inst = cls.getDeclaredConstructor().newInstance();
        cls.getMethod("startTcpServerListener", Object.class).invoke(inst, (Object) null);
        assertTrue(hookCalled.get());
    }

    @Test
    void levelHooksCoverObjectOverrideSentinelCheckcastAndNonShortCircuitSetBlock() throws Exception {
        String name = "net/minecraft/world/level/Level";
        AtomicReference<Object> getBlockRet = new AtomicReference<>();
        AtomicReference<Object> getIfLoadedRet = new AtomicReference<>();
        AtomicReference<Integer> setBlockCalls = new AtomicReference<>(0);
        AtomicBoolean setBlockHookRet = new AtomicBoolean(false);

        BridgeHooks.ACTIVE = true;
        BridgeHooks.HANDLER = stubHandler((proxy, method, args) -> switch (method.getName()) {
            case "onGetBlockState" -> getBlockRet.get();
            case "onGetBlockStateIfLoaded" -> getIfLoadedRet.get();
            case "onSetBlock" -> {
                setBlockCalls.set(setBlockCalls.get() + 1);
                yield setBlockHookRet.get();
            }
            default -> defaultValue(method.getReturnType());
        });

        byte[] raw = ClassFile.of().build(ClassDesc.ofInternalName(name), cb -> {
            cb.withFlags(ACC_PUBLIC);
            cb.withMethodBody("<init>", MethodTypeDesc.of(CD_void), ACC_PUBLIC, code -> {
                code.aload(0);
                code.invokespecial(CD_Object, "<init>", MethodTypeDesc.of(CD_void));
                code.return_();
            });
            cb.withMethodBody("getBlockState", MethodTypeDesc.of(CD_String, CD_Object), ACC_PUBLIC, code -> {
                code.ldc("fallback");
                code.areturn();
            });
            cb.withMethodBody("getBlockStateIfLoaded", MethodTypeDesc.of(CD_String, CD_Object), ACC_PUBLIC, code -> {
                code.ldc("loaded-fallback");
                code.areturn();
            });
            // Multiple return sites in setBlock to verify ALL ReturnInstructions are instrumented!
            cb.withMethodBody("setBlock", MethodTypeDesc.of(CD_boolean, CD_Object, CD_Object, CD_int, CD_int), ACC_PUBLIC, code -> {
                var elseLabel = code.newLabel();
                code.iload(3); // flags
                code.ifeq(elseLabel);
                code.iconst_1();
                code.ireturn();
                code.labelBinding(elseLabel);
                code.iconst_0();
                code.ireturn();
            });
        });

        byte[] transformed = transformAndVerify(name, raw);
        Class<?> cls = loadIsolated(name, transformed);
        Object inst = cls.getDeclaredConstructor().newInstance();
        Method getState = cls.getMethod("getBlockState", Object.class);
        Method getIfLoaded = cls.getMethod("getBlockStateIfLoaded", Object.class);
        Method setBlock = cls.getMethod("setBlock", Object.class, Object.class, int.class, int.class);

        // getBlockState: null falls back, String overrides with checkcast
        assertEquals("fallback", getState.invoke(inst, "pos"));
        getBlockRet.set("override");
        assertEquals("override", getState.invoke(inst, "pos"));

        // getBlockStateIfLoaded: null falls back, UNLOADED_SENTINEL returns null, String overrides
        assertEquals("loaded-fallback", getIfLoaded.invoke(inst, "pos"));
        getIfLoadedRet.set(BridgeHooks.UNLOADED_SENTINEL);
        assertNull(getIfLoaded.invoke(inst, "pos"));
        getIfLoadedRet.set("live-state");
        assertEquals("live-state", getIfLoaded.invoke(inst, "pos"));

        // setBlock: hook ALWAYS executes on BOTH return paths and ORs with original return
        setBlockHookRet.set(false);
        assertEquals(true, setBlock.invoke(inst, "p", "s", 1, 0));
        assertEquals(1, setBlockCalls.get());

        setBlockHookRet.set(true);
        assertEquals(false == false, setBlock.invoke(inst, "p", "s", 0, 0)); // false | true == true
        assertEquals(2, setBlockCalls.get());

        setBlockHookRet.set(false);
        assertEquals(false, setBlock.invoke(inst, "p", "s", 0, 0));
        assertEquals(3, setBlockCalls.get());
    }

    @Test
    void craftWorldHandlesCategory2ParamsTemperatureExplosionAndEnterExitPvp() throws Exception {
        String name = "org/bukkit/craftbukkit/CraftWorld";
        List<String> events = new ArrayList<>();
        AtomicReference<Double> tempOverride = new AtomicReference<>();
        AtomicReference<Boolean> boomOverride = new AtomicReference<>();

        BridgeHooks.ACTIVE = true;
        BridgeHooks.HANDLER = stubHandler((proxy, method, args) -> switch (method.getName()) {
            case "onWorldSetTime" -> {
                events.add("time:" + args[1]);
                yield null;
            }
            case "onWorldSetPvp" -> {
                events.add("pvp:" + args[1]);
                yield null;
            }
            case "onWorldCreateExplosion" -> {
                events.add("boom:" + args[1] + "," + args[2] + "," + args[3] + "," + args[4] + "," + args[5] + "," + args[6]);
                yield boomOverride.get();
            }
            case "onGetTemperature" -> {
                events.add("temp:" + args[1] + "," + args[2] + "," + args[3]);
                yield tempOverride.get();
            }
            case "onWorldSpawnLocationChanged" -> {
                events.add("spawn:" + args[1] + "," + args[2] + "," + args[3] + "," + args[4]);
                yield null;
            }
            default -> defaultValue(method.getReturnType());
        });

        byte[] raw = ClassFile.of().build(ClassDesc.ofInternalName(name), cb -> {
            cb.withFlags(ACC_PUBLIC);
            cb.withMethodBody("<init>", MethodTypeDesc.of(CD_void), ACC_PUBLIC, code -> {
                code.aload(0);
                code.invokespecial(CD_Object, "<init>", MethodTypeDesc.of(CD_void));
                code.return_();
            });
            cb.withMethodBody("setFullTime", MethodTypeDesc.of(CD_void, CD_long), ACC_PUBLIC, code -> code.return_());
            cb.withMethodBody("setPVP", MethodTypeDesc.of(CD_void, CD_boolean), ACC_PUBLIC, code -> {
                // Simulate nested GameRules.set calling markPvpSyncedInCall on second invocation
                code.iload(1);
                var skip = code.newLabel();
                code.ifeq(skip);
                code.invokestatic(ClassDesc.of("org.beichenmc.paperbridge.agent.BridgeHooks"), "markPvpSyncedInCall", MethodTypeDesc.of(CD_void));
                code.labelBinding(skip);
                code.return_();
            });
            cb.withMethodBody(
                "createExplosion",
                MethodTypeDesc.of(CD_boolean, CD_double, CD_double, CD_double, CD_float, CD_boolean, CD_boolean, CD_Object, CD_Object),
                ACC_PUBLIC,
                code -> {
                    code.iconst_0();
                    code.ireturn();
                }
            );
            cb.withMethodBody("getTemperature", MethodTypeDesc.of(CD_double, CD_int, CD_int, CD_int), ACC_PUBLIC, code -> {
                code.ldc(0.5d);
                code.dreturn();
            });
            cb.withMethodBody("setSpawnLocation", MethodTypeDesc.of(CD_boolean, CD_int, CD_int, CD_int, CD_float), ACC_PUBLIC, code -> {
                code.iload(1);
                code.ireturn();
            });
        });

        byte[] transformed = transformAndVerify(name, raw);
        Class<?> cls = loadIsolated(name, transformed);
        Object inst = cls.getDeclaredConstructor().newInstance();

        cls.getMethod("setFullTime", long.class).invoke(inst, 18000L);
        assertEquals("time:18000", events.getLast());

        // setPVP(false) calls onWorldSetPvp; setPVP(true) simulates nested markPvpSyncedInCall() -> suppressed
        events.clear();
        cls.getMethod("setPVP", boolean.class).invoke(inst, false);
        cls.getMethod("setPVP", boolean.class).invoke(inst, true);
        assertEquals(List.of("pvp:false"), events);

        // createExplosion with 3 doubles (6 slots!) + float + 2 booleans + 2 trailing Objects
        events.clear();
        boomOverride.set(true);
        boolean boomed = (Boolean) cls.getMethod(
            "createExplosion",
            double.class, double.class, double.class, float.class, boolean.class, boolean.class, Object.class, Object.class
        ).invoke(inst, 1.5d, 64.25d, -3.75d, 4.0f, true, false, null, null);
        assertTrue(boomed);
        assertEquals(List.of("boom:1.5,64.25,-3.75,4.0,true,false"), events);

        // getTemperature double override vs fallback
        tempOverride.set(null);
        assertEquals(0.5d, cls.getMethod("getTemperature", int.class, int.class, int.class).invoke(inst, 1, 2, 3));
        tempOverride.set(1.25d);
        assertEquals(1.25d, cls.getMethod("getTemperature", int.class, int.class, int.class).invoke(inst, 4, 5, 6));

        // setSpawnLocation only fires hook when returning true (x != 0)
        events.clear();
        assertEquals(false, cls.getMethod("setSpawnLocation", int.class, int.class, int.class, float.class).invoke(inst, 0, 70, 0, 90.0f));
        assertTrue(events.isEmpty());
        assertEquals(true, cls.getMethod("setSpawnLocation", int.class, int.class, int.class, float.class).invoke(inst, 1, 70, 2, 45.0f));
        assertEquals(List.of("spawn:1,70,2,45.0"), events);
    }

    @Test
    void entityRemoveVehiclePreservesLocalAcrossMultipleReturnsAndCraftWorldBorderHandlesDoubleLong() throws Exception {
        String entityName = "net/minecraft/world/entity/Entity";
        List<String> events = new ArrayList<>();
        AtomicReference<Object> prevVehicle = new AtomicReference<>("horse-42");

        BridgeHooks.ACTIVE = true;
        BridgeHooks.HANDLER = stubHandler((proxy, method, args) -> switch (method.getName()) {
            case "onEntityBeforeRemoveVehicle" -> prevVehicle.get();
            case "onEntityAfterRemoveVehicle" -> {
                events.add("after:" + args[1]);
                yield null;
            }
            case "onWorldBorderLerp" -> {
                events.add("lerp:" + args[1] + ":" + args[2]);
                yield null;
            }
            case "onCreateWorld" -> {
                events.add("world:" + args[0] + "->" + args[1]);
                yield null;
            }
            default -> defaultValue(method.getReturnType());
        });

        byte[] rawEntity = ClassFile.of().build(ClassDesc.ofInternalName(entityName), cb -> {
            cb.withFlags(ACC_PUBLIC);
            cb.withMethodBody("<init>", MethodTypeDesc.of(CD_void), ACC_PUBLIC, code -> {
                code.aload(0);
                code.invokespecial(CD_Object, "<init>", MethodTypeDesc.of(CD_void));
                code.return_();
            });
            cb.withMethodBody("removeVehicle", MethodTypeDesc.of(CD_void, CD_boolean), ACC_PUBLIC, code -> {
                var other = code.newLabel();
                code.iload(1);
                code.ifeq(other);
                code.return_();
                code.labelBinding(other);
                code.return_();
            });
        });

        Class<?> entityCls = loadIsolated(entityName, transformAndVerify(entityName, rawEntity));
        Object entity = entityCls.getDeclaredConstructor().newInstance();
        entityCls.getMethod("removeVehicle", boolean.class).invoke(entity, true);
        prevVehicle.set(null);
        entityCls.getMethod("removeVehicle", boolean.class).invoke(entity, false);
        assertEquals(List.of("after:horse-42"), events);

        // CraftWorldBorder.changeSize(double, long)
        String borderName = "org/bukkit/craftbukkit/CraftWorldBorder";
        byte[] rawBorder = ClassFile.of().build(ClassDesc.ofInternalName(borderName), cb -> {
            cb.withFlags(ACC_PUBLIC);
            cb.withMethodBody("<init>", MethodTypeDesc.of(CD_void), ACC_PUBLIC, code -> {
                code.aload(0);
                code.invokespecial(CD_Object, "<init>", MethodTypeDesc.of(CD_void));
                code.return_();
            });
            cb.withMethodBody("changeSize", MethodTypeDesc.of(CD_void, CD_double, CD_long), ACC_PUBLIC, code -> code.return_());
        });
        events.clear();
        Class<?> borderCls = loadIsolated(borderName, transformAndVerify(borderName, rawBorder));
        Object border = borderCls.getDeclaredConstructor().newInstance();
        borderCls.getMethod("changeSize", double.class, long.class).invoke(border, 128.5d, 600L);
        assertEquals(List.of("lerp:128.5:600"), events);

        // CraftServer.createWorld(creator) returns created world and swaps args cleanly
        String serverName = "org/bukkit/craftbukkit/CraftServer";
        byte[] rawServer = ClassFile.of().build(ClassDesc.ofInternalName(serverName), cb -> {
            cb.withFlags(ACC_PUBLIC);
            cb.withMethodBody("<init>", MethodTypeDesc.of(CD_void), ACC_PUBLIC, code -> {
                code.aload(0);
                code.invokespecial(CD_Object, "<init>", MethodTypeDesc.of(CD_void));
                code.return_();
            });
            cb.withMethodBody("createWorld", MethodTypeDesc.of(CD_String, CD_Object), ACC_PUBLIC, code -> {
                var notNull = code.newLabel();
                code.aload(1);
                code.ifnonnull(notNull);
                code.aconst_null();
                code.areturn();
                code.labelBinding(notNull);
                code.ldc("created-world");
                code.areturn();
            });
        });
        events.clear();
        Class<?> serverCls = loadIsolated(serverName, transformAndVerify(serverName, rawServer));
        Object server = serverCls.getDeclaredConstructor().newInstance();
        assertNull(serverCls.getMethod("createWorld", Object.class).invoke(server, (Object) null));
        assertTrue(events.isEmpty());
        assertEquals("created-world", serverCls.getMethod("createWorld", Object.class).invoke(server, "creator-1"));
        assertEquals(List.of("world:creator-1->created-world"), events);
    }

    @Test
    void cooldownAndTeleportAsyncOverridesVerifyAndExecute() throws Exception {
        String humanName = "org/bukkit/craftbukkit/entity/CraftHumanEntity";
        AtomicReference<Integer> cdOverride = new AtomicReference<>();
        BridgeHooks.ACTIVE = true;
        BridgeHooks.HANDLER = stubHandler((proxy, method, args) -> switch (method.getName()) {
            case "onPlayerGetCooldown" -> cdOverride.get();
            case "onPlayerTeleport" -> Boolean.TRUE;
            default -> defaultValue(method.getReturnType());
        });

        byte[] rawHuman = ClassFile.of().build(ClassDesc.ofInternalName(humanName), cb -> {
            cb.withFlags(ACC_PUBLIC);
            cb.withMethodBody("<init>", MethodTypeDesc.of(CD_void), ACC_PUBLIC, code -> {
                code.aload(0);
                code.invokespecial(CD_Object, "<init>", MethodTypeDesc.of(CD_void));
                code.return_();
            });
            cb.withMethodBody("getCooldown", MethodTypeDesc.of(CD_int, CD_Object), ACC_PUBLIC, code -> {
                code.iconst_5();
                code.ireturn();
            });
            cb.withMethodBody("hasCooldown", MethodTypeDesc.of(CD_boolean, CD_Object), ACC_PUBLIC, code -> {
                code.iconst_1();
                code.ireturn();
            });
        });

        Class<?> humanCls = loadIsolated(humanName, transformAndVerify(humanName, rawHuman));
        Object human = humanCls.getDeclaredConstructor().newInstance();
        cdOverride.set(null);
        assertEquals(5, humanCls.getMethod("getCooldown", Object.class).invoke(human, "pearl"));
        assertEquals(true, humanCls.getMethod("hasCooldown", Object.class).invoke(human, "pearl"));
        cdOverride.set(0);
        assertEquals(0, humanCls.getMethod("getCooldown", Object.class).invoke(human, "pearl"));
        assertEquals(false, humanCls.getMethod("hasCooldown", Object.class).invoke(human, "pearl"));
        cdOverride.set(42);
        assertEquals(42, humanCls.getMethod("getCooldown", Object.class).invoke(human, "pearl"));
        assertEquals(true, humanCls.getMethod("hasCooldown", Object.class).invoke(human, "pearl"));

        String entityName = "org/bukkit/craftbukkit/entity/CraftEntity";
        byte[] rawEntity = ClassFile.of().build(ClassDesc.ofInternalName(entityName), cb -> {
            cb.withFlags(ACC_PUBLIC);
            cb.withMethodBody("<init>", MethodTypeDesc.of(CD_void), ACC_PUBLIC, code -> {
                code.aload(0);
                code.invokespecial(CD_Object, "<init>", MethodTypeDesc.of(CD_void));
                code.return_();
            });
            cb.withMethodBody("teleportAsync", MethodTypeDesc.of(CD_CF, CD_Object, CD_Object, CD_Object), ACC_PUBLIC, code -> {
                code.aconst_null();
                code.areturn();
            });
        });
        Class<?> entityCls = loadIsolated(entityName, transformAndVerify(entityName, rawEntity));
        Object entity = entityCls.getDeclaredConstructor().newInstance();
        @SuppressWarnings("unchecked")
        CompletableFuture<Boolean> fut = (CompletableFuture<Boolean>) entityCls
            .getMethod("teleportAsync", Object.class, Object.class, Object.class)
            .invoke(entity, "loc", "cause", "flags");
        assertNotNull(fut);
        assertTrue(fut.getNow(false));
    }

    @Test
    void reflectiveHelpersGuardInactiveAndInvokeHandler() {
        AtomicReference<String> called = new AtomicReference<>();
        BridgeHooks.HANDLER = stubHandler((proxy, method, args) -> {
            called.set(method.getName());
            return defaultValue(method.getReturnType());
        });

        Object fakePlayer = new Object() {
            public int getLevel() { return 7; }
            public float getExp() { return 0.5f; }
            public boolean getAllowFlight() { return true; }
            public boolean isFlying() { return false; }
        };

        BridgeHooks.ACTIVE = false;
        BridgeHooks.playerXpReflectHook(fakePlayer);
        assertNull(called.get());

        BridgeHooks.ACTIVE = true;
        BridgeHooks.playerXpReflectHook(fakePlayer);
        assertEquals("onPlayerXp", called.get());
        BridgeHooks.playerFlightReflectHook(fakePlayer);
        assertEquals("onPlayerFlight", called.get());

        Object fakeInv = new Object() {
            public Object getHolder() { return "holder-1"; }
        };
        BridgeHooks.playerHeldSlotReflectHook(fakeInv, 3);
        assertEquals("onPlayerHeldSlot", called.get());
        BridgeHooks.inventoryMutatedReflectHook(fakeInv);
        assertEquals("onPlayerInventoryMutated", called.get());
        BridgeHooks.inventorySetItemReflectHook(fakeInv, 1, "item");
        assertEquals("onPlayerInventoryMutated", called.get());
    }

    private byte[] transformAndVerify(String internalName, byte[] raw) {
        byte[] transformed = BridgeAgent.transformClass(internalName, raw, getClass().getClassLoader());
        assertNotNull(transformed, "Expected transformClass to modify " + internalName);
        ClassFile verifier = ClassFile.of(
            ClassFile.ClassHierarchyResolverOption.of(BridgeAgent.hierarchyResolver(getClass().getClassLoader()))
        );
        List<VerifyError> errors = verifier.verify(transformed);
        assertTrue(errors.isEmpty(), () -> "Bytecode verification failed for " + internalName + ": " + errors);

        ClassModel cm = verifier.parse(transformed);
        assertFalse(cm.methods().isEmpty());
        for (MethodModel mm : cm.methods()) {
            assertNotNull(mm.methodName());
        }
        return transformed;
    }

    private static Class<?> loadIsolated(String internalName, byte[] bytes) throws ClassNotFoundException {
        String binaryName = internalName.replace('/', '.');
        ClassLoader parent = ClassFileTransformTest.class.getClassLoader();
        ClassLoader cl = new ClassLoader(parent) {
            @Override
            protected Class<?> findClass(String name) throws ClassNotFoundException {
                if (name.equals(binaryName)) {
                    return defineClass(name, bytes, 0, bytes.length);
                }
                throw new ClassNotFoundException(name);
            }
        };
        return cl.loadClass(binaryName);
    }

    private static BridgeHooks.Handler stubHandler(InvocationHandler ih) {
        return (BridgeHooks.Handler) Proxy.newProxyInstance(
            BridgeHooks.Handler.class.getClassLoader(),
            new Class<?>[]{BridgeHooks.Handler.class},
            ih
        );
    }

    private static Object defaultValue(Class<?> type) {
        if (!type.isPrimitive()) return null;
        if (type == boolean.class) return false;
        if (type == int.class) return 0;
        if (type == long.class) return 0L;
        if (type == float.class) return 0f;
        if (type == double.class) return 0d;
        return null;
    }

    @Test
    void hierarchyResolverNeverCallsLoadClass() {
        ClassLoader noLoadLoader = new ClassLoader(ClassFileTransformTest.class.getClassLoader()) {
            @Override
            public Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                throw new AssertionError("hierarchyResolver must not call loadClass for " + name);
            }
        };
        var resolver = BridgeAgent.hierarchyResolver(noLoadLoader);
        var objInfo = resolver.getClassInfo(ConstantDescs.CD_Object);
        assertEquals(java.lang.classfile.ClassHierarchyResolver.ClassHierarchyInfo.ofClass(null), objInfo);
        var listInfo = resolver.getClassInfo(ClassDesc.of("java.util.ArrayList"));
        assertEquals(
            java.lang.classfile.ClassHierarchyResolver.ClassHierarchyInfo.ofClass(ClassDesc.of("java.util.AbstractList")),
            listInfo
        );
        var ifaceInfo = resolver.getClassInfo(ClassDesc.of("java.util.List"));
        assertEquals(java.lang.classfile.ClassHierarchyResolver.ClassHierarchyInfo.ofInterface(), ifaceInfo);
    }
}
