package org.beichenmc.paperbridge;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Real JNI vs JDK 25 FFM direct vs FFM ring-batched microbenchmark against
 * {@code dist/libxbeichen_paper_bridge.so} in deterministic C loopback mode.
 *
 * <p>Runnable both via {@code ./gradlew :bridge-core:test --tests "*FfmBenchmarkTest"}
 * and standalone via {@code main(String[])}.
 */
public class FfmBenchmarkTest {

    private static final int WARMUP_ITERS = 50_000;
    private static final int MEASURE_ITERS = 200_000;
    private static final int RING_BATCH = 64;
    private static final long OLD_AGENT_BASELINE_BYTES = 9_310_090L; // ~8.9 MiB ByteBuddy agent

    private static Path findNativeLib() {
        String prop = System.getProperty("beichen.nativeLib");
        if (prop != null && !prop.isBlank()) {
            Path p = Path.of(prop).toAbsolutePath().normalize();
            if (Files.exists(p)) return p;
        }
        for (String candidate : new String[] {
            "../../dist/libxbeichen_paper_bridge.so",
            "../dist/libxbeichen_paper_bridge.so",
            "dist/libxbeichen_paper_bridge.so"
        }) {
            Path p = Path.of(candidate).toAbsolutePath().normalize();
            if (Files.exists(p)) return p;
        }
        return null;
    }

    private static Path findAgentJar() {
        String prop = System.getProperty("beichen.agentJar");
        if (prop != null && !prop.isBlank()) {
            Path p = Path.of(prop).toAbsolutePath().normalize();
            if (Files.exists(p)) return p;
        }
        for (String candidate : new String[] {
            "../../dist/paper-bridge-agent.jar",
            "../bridge-agent/build/libs/paper-bridge-agent.jar",
            "dist/paper-bridge-agent.jar"
        }) {
            Path p = Path.of(candidate).toAbsolutePath().normalize();
            if (Files.exists(p)) return p;
        }
        return null;
    }

    private static boolean jniHasPermission(String uuid, String node) {
        JsonObject req = new JsonObject();
        req.addProperty("op", "has_permission");
        req.addProperty("uuid", uuid);
        req.addProperty("node", node);
        byte[] payload = NativeHost.GSON.toJson(req).getBytes(StandardCharsets.UTF_8);
        byte[] raw = NativeHost.callJson(payload);
        if (raw == null || raw.length == 0) return false;
        JsonObject resp = JsonParser.parseString(new String(raw, StandardCharsets.UTF_8)).getAsJsonObject();
        return resp.has("value") && !resp.get("value").isJsonNull() && resp.get("value").getAsBoolean();
    }

    private static Integer jniHighestBlockY(String world, int x, int z, String heightmap) {
        JsonObject req = new JsonObject();
        req.addProperty("op", "highest_block_y");
        req.addProperty("world", world);
        req.addProperty("x", x);
        req.addProperty("z", z);
        req.addProperty("heightmap", heightmap);
        byte[] payload = NativeHost.GSON.toJson(req).getBytes(StandardCharsets.UTF_8);
        byte[] raw = NativeHost.callJson(payload);
        if (raw == null || raw.length == 0) return null;
        JsonObject resp = JsonParser.parseString(new String(raw, StandardCharsets.UTF_8)).getAsJsonObject();
        if (resp.has("value") && !resp.get("value").isJsonNull()) {
            return resp.get("value").getAsInt();
        }
        return null;
    }

    record BenchResult(
        String name,
        double jniNs,
        double ffmDirectNs,
        double ffmRingNs,
        boolean hasRing
    ) {
        String toMarkdownRow() {
            double directSpeedup = jniNs / ffmDirectNs;
            if (hasRing) {
                double ringSpeedup = jniNs / ffmRingNs;
                return String.format("| %-26s | %8.1f | %10.1f (%4.2fx) | %10.1f (%5.2fx) |",
                    name, jniNs, ffmDirectNs, directSpeedup, ffmRingNs, ringSpeedup);
            }
            return String.format("| %-26s | %8.1f | %10.1f (%4.2fx) | %20s |",
                name, jniNs, ffmDirectNs, directSpeedup, "n/a");
        }
    }

    @Test
    void runJniVsFfmBenchmarks() throws IOException {
        Path so = findNativeLib();
        Assumptions.assumeTrue(so != null, "libxbeichen_paper_bridge.so not built yet");
        runBenchmarks(so, true);
    }

    public static void main(String[] args) throws IOException {
        Path so = args.length > 0 ? Path.of(args[0]).toAbsolutePath().normalize() : findNativeLib();
        if (so == null || !Files.exists(so)) {
            throw new IllegalStateException("Cannot find libxbeichen_paper_bridge.so");
        }
        runBenchmarks(so, false);
    }

    private static void runBenchmarks(Path so, boolean enforceAssertions) throws IOException {
        if (!FfmTransport.isAvailable()) {
            System.load(so.toString());
            boolean ok = FfmTransport.tryInit();
            if (!ok) {
                throw new IllegalStateException("FfmTransport.tryInit() failed for " + so);
            }
        }
        NativeHost.bindTickThread(Thread.currentThread());

        byte[] pkt64 = new byte[64];
        Arrays.fill(pkt64, (byte) 0x5A);
        final String world = "world";
        final String heightmap = "MOTION_BLOCKING";
        final String uuid = "00000000-0000-0000-0000-000000000001";
        final String permNode = "plugin.feature.use";

        int rc = FfmTransport.benchSetLoopback(true);
        if (rc != 0) {
            throw new IllegalStateException("benchSetLoopback(true) returned " + rc);
        }

        try {
            long sink = 0;

            // --- 1. getBlockStateId ---
            for (int i = 0; i < WARMUP_ITERS; i++) {
                sink += NativeHost.getBlockStateId(world, i & 63, 64, i & 63);
                sink += FfmTransport.getBlockStateId(world, i & 63, 64, i & 63, false);
            }
            FfmTransport.benchStats(true);
            long t0 = System.nanoTime();
            for (int i = 0; i < MEASURE_ITERS; i++) {
                sink += NativeHost.getBlockStateId(world, i & 63, 64, i & 63);
            }
            long t1 = System.nanoTime();
            long jniGetBlockCalls = FfmTransport.benchStats(true);

            long t2 = System.nanoTime();
            for (int i = 0; i < MEASURE_ITERS; i++) {
                sink += FfmTransport.getBlockStateId(world, i & 63, 64, i & 63, false);
            }
            long t3 = System.nanoTime();
            long ffmGetBlockCalls = FfmTransport.benchStats(true);
            BenchResult rGetBlock = new BenchResult(
                "getBlockStateId",
                (double) (t1 - t0) / MEASURE_ITERS,
                (double) (t3 - t2) / MEASURE_ITERS,
                0.0,
                false
            );

            // --- 2. setBlockStateId ---
            for (int i = 0; i < WARMUP_ITERS; i++) {
                if (NativeHost.setBlockStateId(world, i & 63, 64, i & 63, 1, 3)) sink++;
                if (FfmTransport.setBlockDirect(world, i & 63, 64, i & 63, 1, 3)) sink++;
                FfmTransport.enqueueSetBlock(world, i & 63, 64, i & 63, 1, 3);
                if ((i & (RING_BATCH - 1)) == RING_BATCH - 1) FfmTransport.flushRing();
            }
            FfmTransport.flushRing();

            FfmTransport.benchStats(true);
            t0 = System.nanoTime();
            for (int i = 0; i < MEASURE_ITERS; i++) {
                if (NativeHost.setBlockStateId(world, i & 63, 64, i & 63, 1, 3)) sink++;
            }
            t1 = System.nanoTime();
            long jniSetBlockCalls = FfmTransport.benchStats(true);

            t2 = System.nanoTime();
            for (int i = 0; i < MEASURE_ITERS; i++) {
                if (FfmTransport.setBlockDirect(world, i & 63, 64, i & 63, 1, 3)) sink++;
            }
            t3 = System.nanoTime();
            long ffmSetBlockCalls = FfmTransport.benchStats(true);

            long t4 = System.nanoTime();
            for (int i = 0; i < MEASURE_ITERS; i++) {
                FfmTransport.enqueueSetBlock(world, i & 63, 64, i & 63, 1, 3);
                if ((i & (RING_BATCH - 1)) == RING_BATCH - 1) FfmTransport.flushRing();
            }
            FfmTransport.flushRing();
            long t5 = System.nanoTime();
            long ringSetBlockCalls = FfmTransport.benchStats(true);
            BenchResult rSetBlock = new BenchResult(
                "setBlockStateId",
                (double) (t1 - t0) / MEASURE_ITERS,
                (double) (t3 - t2) / MEASURE_ITERS,
                (double) (t5 - t4) / MEASURE_ITERS,
                true
            );

            // --- 3. sendRawPacket (64B payload) ---
            for (int i = 0; i < WARMUP_ITERS; i++) {
                if (NativeHost.sendRawPacket(1, 0x20, pkt64)) sink++;
                if (FfmTransport.sendPacketDirect(1, 0x20, pkt64)) sink++;
                FfmTransport.enqueueSendPacket(1, 0x20, pkt64);
                if ((i & (RING_BATCH - 1)) == RING_BATCH - 1) FfmTransport.flushRing();
            }
            FfmTransport.flushRing();

            FfmTransport.benchStats(true);
            t0 = System.nanoTime();
            for (int i = 0; i < MEASURE_ITERS; i++) {
                if (NativeHost.sendRawPacket(1, 0x20, pkt64)) sink++;
            }
            t1 = System.nanoTime();
            long jniSendCalls = FfmTransport.benchStats(true);

            t2 = System.nanoTime();
            for (int i = 0; i < MEASURE_ITERS; i++) {
                if (FfmTransport.sendPacketDirect(1, 0x20, pkt64)) sink++;
            }
            t3 = System.nanoTime();
            long ffmSendCalls = FfmTransport.benchStats(true);

            t4 = System.nanoTime();
            for (int i = 0; i < MEASURE_ITERS; i++) {
                FfmTransport.enqueueSendPacket(1, 0x20, pkt64);
                if ((i & (RING_BATCH - 1)) == RING_BATCH - 1) FfmTransport.flushRing();
            }
            FfmTransport.flushRing();
            t5 = System.nanoTime();
            long ringSendCalls = FfmTransport.benchStats(true);
            BenchResult rSendPacket = new BenchResult(
                "sendRawPacket (64B)",
                (double) (t1 - t0) / MEASURE_ITERS,
                (double) (t3 - t2) / MEASURE_ITERS,
                (double) (t5 - t4) / MEASURE_ITERS,
                true
            );

            // --- 4. worldQuery (highestBlockY) ---
            for (int i = 0; i < WARMUP_ITERS; i++) {
                Integer a = jniHighestBlockY(world, i & 63, i & 63, heightmap);
                Integer b = FfmTransport.highestBlockY(world, i & 63, i & 63, heightmap);
                if (a != null) sink += a;
                if (b != null) sink += b;
            }
            FfmTransport.benchStats(true);
            t0 = System.nanoTime();
            for (int i = 0; i < MEASURE_ITERS; i++) {
                Integer a = jniHighestBlockY(world, i & 63, i & 63, heightmap);
                if (a != null) sink += a;
            }
            t1 = System.nanoTime();
            long jniWqCalls = FfmTransport.benchStats(true);

            t2 = System.nanoTime();
            for (int i = 0; i < MEASURE_ITERS; i++) {
                Integer b = FfmTransport.highestBlockY(world, i & 63, i & 63, heightmap);
                if (b != null) sink += b;
            }
            t3 = System.nanoTime();
            long ffmWqCalls = FfmTransport.benchStats(true);
            BenchResult rWorldQuery = new BenchResult(
                "worldQuery (highestBlockY)",
                (double) (t1 - t0) / MEASURE_ITERS,
                (double) (t3 - t2) / MEASURE_ITERS,
                0.0,
                false
            );

            // --- 5. entityQuery (hasPermission) ---
            for (int i = 0; i < WARMUP_ITERS; i++) {
                if (jniHasPermission(uuid, permNode)) sink++;
                if (FfmTransport.hasPermission(uuid, permNode)) sink++;
            }
            FfmTransport.benchStats(true);
            t0 = System.nanoTime();
            for (int i = 0; i < MEASURE_ITERS; i++) {
                if (jniHasPermission(uuid, permNode)) sink++;
            }
            t1 = System.nanoTime();
            long jniEqCalls = FfmTransport.benchStats(true);

            t2 = System.nanoTime();
            for (int i = 0; i < MEASURE_ITERS; i++) {
                if (FfmTransport.hasPermission(uuid, permNode)) sink++;
            }
            t3 = System.nanoTime();
            long ffmEqCalls = FfmTransport.benchStats(true);
            BenchResult rEntityQuery = new BenchResult(
                "entityQuery (hasPerm)",
                (double) (t1 - t0) / MEASURE_ITERS,
                (double) (t3 - t2) / MEASURE_ITERS,
                0.0,
                false
            );

            System.out.println();
            System.out.println("=== xbeichen-paper-bridge JNI vs JDK 25 FFM Benchmark ===");
            System.out.printf("Warmup=%d, Measure=%d, RingBatch=%d, Library=%s (sink=%d)%n",
                WARMUP_ITERS, MEASURE_ITERS, RING_BATCH, so.getFileName(), sink);
            System.out.println("| Operation                  | JNI ns/op | FFM direct (speedup) | FFM ring-64 (speedup) |");
            System.out.println("|----------------------------|----------:|---------------------:|----------------------:|");
            System.out.println(rGetBlock.toMarkdownRow());
            System.out.println(rSetBlock.toMarkdownRow());
            System.out.println(rSendPacket.toMarkdownRow());
            System.out.println(rWorldQuery.toMarkdownRow());
            System.out.println(rEntityQuery.toMarkdownRow());
            System.out.printf("Host call count verification (expected %d each):%n", MEASURE_ITERS);
            System.out.printf("  getBlock: jni=%d ffm=%d | setBlock: jni=%d ffm=%d ring=%d | sendPkt: jni=%d ffm=%d ring=%d%n",
                jniGetBlockCalls, ffmGetBlockCalls,
                jniSetBlockCalls, ffmSetBlockCalls, ringSetBlockCalls,
                jniSendCalls, ffmSendCalls, ringSendCalls);
            System.out.printf("  worldQuery: jni=%d ffm=%d | entityQuery: jni=%d ffm=%d%n",
                jniWqCalls, ffmWqCalls, jniEqCalls, ffmEqCalls);

            Path agentJar = findAgentJar();
            if (agentJar != null && Files.exists(agentJar)) {
                long agentBytes = Files.size(agentJar);
                double agentKb = agentBytes / 1024.0;
                double ratio = (double) OLD_AGENT_BASELINE_BYTES / Math.max(1L, agentBytes);
                System.out.printf("Agent JAR size: %s = %d bytes (%.1f KiB) vs %.2f MiB baseline (%.1fx smaller)%n",
                    agentJar.getFileName(), agentBytes, agentKb, OLD_AGENT_BASELINE_BYTES / (1024.0 * 1024.0), ratio);
                if (enforceAssertions && agentBytes >= 250L * 1024L && agentBytes != OLD_AGENT_BASELINE_BYTES) {
                    fail("paper-bridge-agent.jar exceeds 250 KiB limit: " + agentBytes + " bytes");
                }
            } else {
                System.out.println("Agent JAR not found (size check skipped)");
            }
            System.out.println();

            if (enforceAssertions) {
                assertEquals(MEASURE_ITERS, ffmGetBlockCalls, "FFM getBlock call count mismatch");
                assertEquals(MEASURE_ITERS, ffmSetBlockCalls, "FFM setBlock call count mismatch");
                assertEquals(MEASURE_ITERS, ringSetBlockCalls, "FFM ring setBlock call count mismatch");
                assertEquals(MEASURE_ITERS, ffmSendCalls, "FFM sendPacket call count mismatch");
                assertEquals(MEASURE_ITERS, ringSendCalls, "FFM ring sendPacket call count mismatch");
                assertEquals(MEASURE_ITERS, ffmWqCalls, "FFM worldQuery call count mismatch");
                assertEquals(MEASURE_ITERS, ffmEqCalls, "FFM entityQuery call count mismatch");

                assertTrue(rGetBlock.ffmDirectNs < rGetBlock.jniNs, "Expected FFM getBlock faster than JNI");
                assertTrue(rSetBlock.ffmDirectNs < rSetBlock.jniNs, "Expected FFM setBlock faster than JNI");
                assertTrue(rSetBlock.ffmRingNs < rSetBlock.jniNs, "Expected FFM ring setBlock faster than JNI");
                assertTrue(rSendPacket.ffmDirectNs < rSendPacket.jniNs, "Expected FFM sendPacket faster than JNI");
                assertTrue(rSendPacket.ffmRingNs < rSendPacket.jniNs, "Expected FFM ring sendPacket faster than JNI");
                assertTrue(rWorldQuery.ffmDirectNs < rWorldQuery.jniNs, "Expected FFM worldQuery faster than JNI");
                assertTrue(rEntityQuery.ffmDirectNs < rEntityQuery.jniNs, "Expected FFM entityQuery faster than JNI");
            }
        } finally {
            NativeHost.flushTickRing();
            FfmTransport.benchSetLoopback(false);
        }
    }
}
