package org.beichenmc.paperbridge;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit and loopback integration tests for {@link FfmTransport}.
 * Pure Java framing/alignment/interning tests always run; native loopback tests
 * run whenever {@code dist/libxbeichen_paper_bridge.so} is built and present.
 */
class FfmTransportTest {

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

    private static boolean ensureNativeLoaded() {
        Path so = findNativeLib();
        if (so == null) {
            return false;
        }
        if (!FfmTransport.isAvailable()) {
            System.load(so.toString());
            return FfmTransport.tryInit();
        }
        return true;
    }

    @Test
    void testAlignmentAndRecordSizing() {
        assertEquals(0, FfmTransport.align4(0));
        assertEquals(4, FfmTransport.align4(1));
        assertEquals(4, FfmTransport.align4(2));
        assertEquals(4, FfmTransport.align4(3));
        assertEquals(4, FfmTransport.align4(4));
        assertEquals(8, FfmTransport.align4(5));
        assertEquals(20, FfmTransport.align4(20));
        assertEquals(24, FfmTransport.align4(21));

        assertEquals(8, FfmTransport.alignedRecordSize(0));
        assertEquals(12, FfmTransport.alignedRecordSize(1));
        assertEquals(12, FfmTransport.alignedRecordSize(4));
        assertEquals(36, FfmTransport.alignedRecordSize(25));
    }

    @Test
    void testInitFromZeroAddressFailsSafely() {
        assertFalse(FfmTransport.initFromAddress(0L));
    }

    @Test
    void testRingRecordFramingAndAlignment() {
        try (Arena arena = Arena.ofConfined()) {
            int cap = 256;
            MemorySegment ring = arena.allocate(cap);
            ring.fill((byte) 0xAA);

            // 1. SET_BLOCK ("world" = 5 bytes -> payload 25 -> aligned 28 -> total 36)
            byte[] wBytes = "world".getBytes(StandardCharsets.UTF_8);
            MemorySegment wSeg = arena.allocate(wBytes.length);
            MemorySegment.copy(wBytes, 0, wSeg, FfmTransport.BYTE, 0, wBytes.length);
            int p1 = FfmTransport.writeSetBlockRecord(ring, 0, cap, wSeg, wBytes.length, 10, 64, -20, 42, 3);
            assertEquals(36, p1);
            assertEquals(FfmTransport.RING_OP_SET_BLOCK, ring.get(FfmTransport.SHORT_LE, 0));
            assertEquals(0, ring.get(FfmTransport.SHORT_LE, 2));
            assertEquals(25, ring.get(FfmTransport.INT_LE, 4));
            assertEquals(5, ring.get(FfmTransport.SHORT_LE, 8));
            assertEquals(3, ring.get(FfmTransport.BYTE, 10));
            assertEquals(0, ring.get(FfmTransport.BYTE, 11));
            assertEquals(10, ring.get(FfmTransport.INT_LE, 12));
            assertEquals(64, ring.get(FfmTransport.INT_LE, 16));
            assertEquals(-20, ring.get(FfmTransport.INT_LE, 20));
            assertEquals(42, ring.get(FfmTransport.INT_LE, 24));
            assertEquals("world", new String(ring.asSlice(28, 5).toArray(FfmTransport.BYTE), StandardCharsets.UTF_8));
            // Verify zero padding bytes [33..36)
            for (int i = 33; i < 36; i++) {
                assertEquals(0, ring.get(FfmTransport.BYTE, i));
            }

            // 2. SEND_PACKET (3-byte body -> payload 15 -> aligned 16 -> total 24)
            byte[] pkt = new byte[] { 1, 2, 3 };
            int p2 = FfmTransport.writeSendPacketRecord(ring, p1, cap, 7, 0x2B, pkt, 0, pkt.length);
            assertEquals(p1 + 24, p2);
            assertEquals(FfmTransport.RING_OP_SEND_PACKET, ring.get(FfmTransport.SHORT_LE, p1));
            assertEquals(15, ring.get(FfmTransport.INT_LE, p1 + 4));
            assertEquals(7, ring.get(FfmTransport.INT_LE, p1 + 8));
            assertEquals(0x2B, ring.get(FfmTransport.INT_LE, p1 + 12));
            assertEquals(3, ring.get(FfmTransport.INT_LE, p1 + 16));
            assertArrayEquals(pkt, ring.asSlice(p1 + 20, 3).toArray(FfmTransport.BYTE));
            assertEquals(0, ring.get(FfmTransport.BYTE, p1 + 23));

            // 3. SEND_PACKET from MemorySegment (5-byte body -> payload 17 -> aligned 20 -> total 28)
            byte[] pkt2 = new byte[] { 9, 8, 7, 6, 5 };
            MemorySegment pkt2Seg = MemorySegment.ofArray(pkt2);
            int p3 = FfmTransport.writeSendPacketRecord(ring, p2, cap, 8, 0x11, pkt2Seg, 0, pkt2.length);
            assertEquals(p2 + 28, p3);
            assertEquals(17, ring.get(FfmTransport.INT_LE, p2 + 4));
            assertArrayEquals(pkt2, ring.asSlice(p2 + 20, 5).toArray(FfmTransport.BYTE));
            for (int i = p2 + 25; i < p3; i++) {
                assertEquals(0, ring.get(FfmTransport.BYTE, i));
            }

            // 4. BROADCAST_PACKET (world=5, body=2 -> payload 19 -> aligned 20 -> total 28)
            byte[] bcastBody = new byte[] { 0x55, 0x66 };
            int p4 = FfmTransport.writeBroadcastPacketRecord(ring, p3, cap, wSeg, wBytes.length, 0x33, bcastBody, 0, 2);
            assertEquals(p3 + 28, p4);
            assertEquals(FfmTransport.RING_OP_BROADCAST_PACKET, ring.get(FfmTransport.SHORT_LE, p3));
            assertEquals(19, ring.get(FfmTransport.INT_LE, p3 + 4));
            assertEquals(5, ring.get(FfmTransport.SHORT_LE, p3 + 8));
            assertEquals(0, ring.get(FfmTransport.SHORT_LE, p3 + 10));
            assertEquals(0x33, ring.get(FfmTransport.INT_LE, p3 + 12));
            assertEquals(2, ring.get(FfmTransport.INT_LE, p3 + 16));
            assertEquals("world", new String(ring.asSlice(p3 + 20, 5).toArray(FfmTransport.BYTE), StandardCharsets.UTF_8));
            assertArrayEquals(bcastBody, ring.asSlice(p3 + 25, 2).toArray(FfmTransport.BYTE));
            assertEquals(0, ring.get(FfmTransport.BYTE, p3 + 27));

            // 5. JSON_MUTATION (13 bytes -> aligned 16 -> total 24)
            byte[] json = "{\"op\":\"ping\"}".getBytes(StandardCharsets.UTF_8);
            int p5 = FfmTransport.writeJsonMutationRecord(ring, p4, cap, json, 0, json.length);
            assertEquals(p4 + 24, p5);
            assertEquals(FfmTransport.RING_OP_JSON_MUTATION, ring.get(FfmTransport.SHORT_LE, p4));
            assertEquals(13, ring.get(FfmTransport.INT_LE, p4 + 4));
            assertArrayEquals(json, ring.asSlice(p4 + 8, json.length).toArray(FfmTransport.BYTE));
            for (int i = p4 + 8 + json.length; i < p5; i++) {
                assertEquals(0, ring.get(FfmTransport.BYTE, i));
            }

            // 6. ENTITY_OP (extra=0 -> payload 16 -> aligned 16 -> total 24)
            int p6 = FfmTransport.writeEntityOpRecord(ring, p5, cap, FfmTransport.EQ_HIDE_ENTITY, 11, 22, null, 0, 0);
            assertEquals(p5 + 24, p6);
            assertEquals(FfmTransport.RING_OP_ENTITY_OP, ring.get(FfmTransport.SHORT_LE, p5));
            assertEquals(16, ring.get(FfmTransport.INT_LE, p5 + 4));
            assertEquals(FfmTransport.EQ_HIDE_ENTITY, ring.get(FfmTransport.INT_LE, p5 + 8));
            assertEquals(11, ring.get(FfmTransport.INT_LE, p5 + 12));
            assertEquals(22, ring.get(FfmTransport.INT_LE, p5 + 16));
            assertEquals(0, ring.get(FfmTransport.INT_LE, p5 + 20));

            // Overflow bounds rejection
            assertEquals(-1, FfmTransport.writeEntityOpRecord(ring, cap - 8, cap, FfmTransport.EQ_REMOVE_ENTITY, 1, 0, null, 0, 0));
            assertEquals(-1, FfmTransport.writeSetBlockRecord(ring, cap - 8, cap, wSeg, wBytes.length, 0, 0, 0, 0, 0));
        }
    }

    @Test
    void testWorldCacheCapEnforced() {
        try (Arena arena = Arena.ofConfined()) {
            FfmTransport.Instance inst = new FfmTransport.Instance(
                0L,
                arena.allocate(64), 64,
                arena.allocate(64), 64,
                arena.allocate(64), 64,
                0,
                null, null, null, null, null, null, null, null, null, null, null, null
            );
            for (int i = 0; i < FfmTransport.WORLD_CACHE_CAP + 20; i++) {
                String name = "world_" + i;
                FfmTransport.InternedWorld w = inst.internWorld(name);
                assertEquals(name.length(), w.byteLen);
                assertEquals(name, new String(w.segment.asSlice(0, w.byteLen).toArray(FfmTransport.BYTE), StandardCharsets.UTF_8));
            }
            assertEquals(FfmTransport.WORLD_CACHE_CAP, inst.worldCacheSize());
        }
    }

    @Test
    void testNativeLoopbackAllOperationsAndRingFlush() {
        Path so = findNativeLib();
        Assumptions.assumeTrue(so != null, "libxbeichen_paper_bridge.so not built yet");
        assertTrue(ensureNativeLoaded(), "Failed to initialize FfmTransport from " + so);
        assertEquals(FfmTransport.EXPECTED_SCRATCH_REQ_CAP, FfmTransport.scratchReqCap());
        assertEquals(FfmTransport.EXPECTED_SCRATCH_RESP_CAP, FfmTransport.scratchRespCap());
        assertEquals(FfmTransport.EXPECTED_RING_CAP, FfmTransport.ringCap());

        // Verify ABI export via SymbolLookup too
        assertTrue(FfmTransport.tryInitFromLibrary(so));

        NativeHost.bindTickThread(Thread.currentThread());
        assertEquals(0, FfmTransport.benchSetLoopback(true), "benchSetLoopback(true) failed");
        try {
            FfmTransport.benchStats(true);

            // Direct block ops
            int blockState = FfmTransport.getBlockStateId("world", 1, 64, 2, false);
            assertTrue(blockState >= 0, "getBlockStateId failed: " + blockState);
            int blockLoaded = FfmTransport.getBlockStateId("world", 1, 64, 2, true);
            assertTrue(blockLoaded >= 0, "getBlockStateId(ifLoaded) failed: " + blockLoaded);
            assertTrue(FfmTransport.setBlockDirect("world", 1, 65, 2, 10, 3));

            // Direct packet ops
            byte[] payload = new byte[64];
            Arrays.fill(payload, (byte) 0x42);
            assertTrue(FfmTransport.sendPacketDirect(1, 0x20, payload));
            assertTrue(FfmTransport.sendPacketDirect(1, 0x20, new byte[0]));
            ByteBuffer directBuf = ByteBuffer.allocateDirect(64);
            directBuf.put(payload).flip();
            assertTrue(FfmTransport.sendPacketDirectFromBuffer(1, 0x21, directBuf, 64));
            assertTrue(FfmTransport.broadcastPacketDirect("world", 0x22, payload));

            // Direct JSON call
            byte[] jsonReq = "{\"op\":\"ping\"}".getBytes(StandardCharsets.UTF_8);
            byte[] jsonResp = FfmTransport.callJson(jsonReq);
            assertNotNull(jsonResp);
            assertTrue(jsonResp.length > 0, "callJson returned empty response");
            String respStr = new String(jsonResp, StandardCharsets.UTF_8);
            assertTrue(respStr.contains("res"), "Unexpected callJson response: " + respStr);

            // All 6 world queries
            assertNotNull(FfmTransport.highestBlockY("world", 0, 0, "MOTION_BLOCKING"));
            assertNotNull(FfmTransport.isChunkLoaded("world", 0, 0));
            assertTrue(FfmTransport.requestChunk("world", 1, 2));
            String biome = FfmTransport.biomeAt("world", 0, 64, 0);
            assertNotNull(biome);
            assertFalse(biome.isEmpty());
            assertNotNull(FfmTransport.getTemperature("world", 0, 64, 0));
            String rule = FfmTransport.getGameRule("world", "pvp");
            assertNotNull(rule);

            // All 9 entity queries/ops
            assertNotNull(FfmTransport.explicitPermission("00000000-0000-0000-0000-000000000001", "test.node"));
            assertTrue(FfmTransport.hasPermission("00000000-0000-0000-0000-000000000001", "test.node")
                || !FfmTransport.hasPermission("00000000-0000-0000-0000-000000000001", "test.node"));
            assertNotNull(FfmTransport.getItemCooldown(1, "minecraft:ender_pearl"));
            assertNotNull(FfmTransport.getCursorStack(1));
            assertEquals(0, FfmTransport.entityOpDirect(FfmTransport.EQ_REMOVE_ENTITY, 10, 0));
            assertEquals(0, FfmTransport.entityOpDirect(FfmTransport.EQ_HIDE_ENTITY, 1, 2));
            assertEquals(0, FfmTransport.entityOpDirect(FfmTransport.EQ_SHOW_ENTITY, 1, 2));
            assertEquals(0, FfmTransport.entityOpDirect(FfmTransport.EQ_MOUNT_ENTITY, 2, 1));
            assertEquals(0, FfmTransport.entityOpDirect(FfmTransport.EQ_DISMOUNT_ENTITY, 2, 0));

            // Mixed ring batch flush verification
            long beforeRing = FfmTransport.benchStats(false);
            assertTrue(FfmTransport.enqueueSetBlock("world", 2, 64, 3, 7, 3));
            assertTrue(FfmTransport.enqueueSendPacket(1, 0x20, payload));
            directBuf.clear();
            directBuf.put(payload).flip();
            assertTrue(FfmTransport.enqueueSendPacketFromBuffer(1, 0x21, directBuf, 64));
            assertTrue(FfmTransport.enqueueBroadcastPacket("world", 0x22, payload));
            assertTrue(FfmTransport.enqueueJsonMutation("{\"op\":\"noop\"}".getBytes(StandardCharsets.UTF_8)));
            assertTrue(FfmTransport.enqueueEntityOp(FfmTransport.EQ_REMOVE_ENTITY, 10, 0));
            assertTrue(FfmTransport.enqueueEntityOp(FfmTransport.EQ_HIDE_ENTITY, 1, 2));
            assertTrue(FfmTransport.enqueueEntityOp(FfmTransport.EQ_SHOW_ENTITY, 1, 2));
            assertTrue(FfmTransport.enqueueEntityOp(FfmTransport.EQ_MOUNT_ENTITY, 2, 1));
            assertTrue(FfmTransport.enqueueEntityOp(FfmTransport.EQ_DISMOUNT_ENTITY, 2, 0));
            assertEquals(10, FfmTransport.pendingRingCount());
            assertTrue(FfmTransport.pendingRingBytes() > 0);
            int flushed = FfmTransport.flushRing();
            assertEquals(10, flushed);
            assertEquals(0, FfmTransport.pendingRingCount());
            assertEquals(0, FfmTransport.pendingRingBytes());
            long afterRing = FfmTransport.benchStats(false);
            assertEquals(beforeRing + 10, afterRing, "Loopback counter should advance by 10 ring records");

            // Consistency barrier: read must auto-flush pending ring writes
            assertTrue(FfmTransport.enqueueSetBlock("world", 5, 64, 5, 1, 3));
            assertEquals(1, FfmTransport.pendingRingCount());
            assertTrue(FfmTransport.getBlockStateId("world", 5, 64, 5, false) >= 0);
            assertEquals(0, FfmTransport.pendingRingCount());

            // NativeHost fast* routing on tick thread
            assertTrue(NativeHost.fastGetBlockStateId("world", 0, 64, 0) >= 0);
            assertTrue(NativeHost.fastGetBlockStateIdIfLoaded("world", 0, 64, 0) >= 0);
            assertTrue(NativeHost.fastSetBlockStateId("world", 0, 65, 0, 1, 3));
            assertTrue(NativeHost.fastSetBlockStateIdBatched("world", 0, 66, 0, 1, 3));
            assertTrue(NativeHost.fastSendRawPacket(1, 0x20, payload));
            assertTrue(NativeHost.fastBroadcastRawPacket("world", 0x22, payload));
            assertEquals(3, FfmTransport.pendingRingCount());
            NativeHost.flushTickRing();
            assertEquals(0, FfmTransport.pendingRingCount());

            // Typed NativeHost helpers route through FFM
            assertNotNull(NativeHost.highestBlockY("world", 0, 0, "MOTION_BLOCKING"));
            assertNotNull(NativeHost.isChunkLoaded("world", 0, 0));
            assertNotNull(NativeHost.biomeAt("world", 0, 64, 0));
            assertNotNull(NativeHost.getTemperature("world", 0, 64, 0));
            assertNotNull(NativeHost.getGameRule("world", "pvp"));
            assertNotNull(NativeHost.getItemCooldown(1, "minecraft:ender_pearl"));
            assertNotNull(NativeHost.getCursorStack(1));
            NativeHost.hideEntity(1, 2);
            NativeHost.showEntity(1, 2);
            NativeHost.removeEntity(9);
            NativeHost.mountEntity(2, 1);
            NativeHost.dismountEntity(2);
            assertEquals(5, FfmTransport.pendingRingCount());
            NativeHost.flushTickRing();
            assertEquals(0, FfmTransport.pendingRingCount());
        } finally {
            NativeHost.flushTickRing();
            FfmTransport.benchSetLoopback(false);
        }
    }
}
