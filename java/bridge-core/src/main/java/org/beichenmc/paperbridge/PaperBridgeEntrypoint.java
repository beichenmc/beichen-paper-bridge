package org.beichenmc.paperbridge;

/**
 * Static JNI entrypoint invoked by {@code libxbeichen_paper_bridge.so}.
 * Every method executes synchronously on BeichenMC's single tick thread.
 */
public final class PaperBridgeEntrypoint {

    private PaperBridgeEntrypoint() {}

    public static int initialize(
        String initConfigJson,
        String bridgeConfigJson,
        String cacheDir,
        String pluginsDir
    ) {
        try {
            NativeHost.bindTickThread(Thread.currentThread());
            boolean ffmReady = FfmTransport.tryInit();
            if (ffmReady) {
                System.out.println("[paper-bridge] FFM hot-path transport active (scratch="
                    + (FfmTransport.scratchReqCap() / 1024) + "K/"
                    + (FfmTransport.scratchRespCap() / 1024) + "K, ring="
                    + (FfmTransport.ringCap() / 1024) + "K)");
            } else {
                System.out.println("[paper-bridge] FFM transport unavailable; using JNI fallback");
            }
            PaperBridgeRuntime.start(initConfigJson, bridgeConfigJson, cacheDir, pluginsDir);
            return 0;
        } catch (Throwable t) {
            t.printStackTrace();
            try {
                NativeHost.error("headless Paper initialization failed: " + t);
            } catch (Throwable ignored) {}
            return -1;
        } finally {
            NativeHost.flushTickRing();
        }
    }

    public static void onTick(long tick) {
        NativeHost.bindTickThread(Thread.currentThread());
        try {
            PaperBridgeRuntime rt = PaperBridgeRuntime.get();
            if (rt != null) {
                rt.onTick(tick);
            }
        } finally {
            NativeHost.flushTickRing();
        }
    }

    public static byte[] onEvent(int kind, byte[] eventJson) {
        NativeHost.bindTickThread(Thread.currentThread());
        try {
            PaperBridgeRuntime rt = PaperBridgeRuntime.get();
            if (rt == null) return null;
            return rt.onEvent(kind, eventJson);
        } finally {
            NativeHost.flushTickRing();
        }
    }

    public static byte[] onCommand(byte[] cmdReqJson) {
        NativeHost.bindTickThread(Thread.currentThread());
        try {
            PaperBridgeRuntime rt = PaperBridgeRuntime.get();
            if (rt == null) return null;
            return rt.onCommand(cmdReqJson);
        } finally {
            NativeHost.flushTickRing();
        }
    }

    public static byte[] onTabComplete(byte[] tabReqJson) {
        NativeHost.bindTickThread(Thread.currentThread());
        try {
            PaperBridgeRuntime rt = PaperBridgeRuntime.get();
            if (rt == null) return null;
            return rt.onTabComplete(tabReqJson);
        } finally {
            NativeHost.flushTickRing();
        }
    }

    public static long listenedEventsMask() {
        PaperBridgeRuntime rt = PaperBridgeRuntime.get();
        return rt != null ? rt.listenedEventsMask() : 0L;
    }

    public static boolean ownsCommand(String label) {
        PaperBridgeRuntime rt = PaperBridgeRuntime.get();
        return rt != null && rt.ownsCommand(label);
    }

    public static void shutdown() {
        NativeHost.bindTickThread(Thread.currentThread());
        try {
            PaperBridgeRuntime rt = PaperBridgeRuntime.get();
            if (rt != null) {
                rt.shutdown();
            }
        } finally {
            NativeHost.flushTickRing();
        }
    }
}
