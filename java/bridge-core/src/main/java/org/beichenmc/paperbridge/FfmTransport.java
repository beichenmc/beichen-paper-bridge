package org.beichenmc.paperbridge;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.AddressLayout;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * JDK 25 Foreign Function & Memory ({@code java.lang.foreign}) hot-path transport
 * for {@code libxbeichen_paper_bridge.so}.
 *
 * <p>Uses a frozen 160-byte {@code XbFfmBridgeTable} with preallocated off-heap scratch
 * buffers (256 KiB req, 256 KiB resp) and a 512 KiB 4-byte-aligned tick-delta ring buffer.
 * Strictly tick-thread only for scratch/ring operations; callers on other threads must
 * route through {@code PaperBridgeRuntime.callViaHostPump} or {@code enqueueMainThread}.
 */
public final class FfmTransport {

    public static final int ABI_VERSION = 1;
    public static final int STRUCT_SIZE = 160;
    public static final int EXPECTED_SCRATCH_REQ_CAP = 262_144;
    public static final int EXPECTED_SCRATCH_RESP_CAP = 262_144;
    public static final int EXPECTED_RING_CAP = 524_288;
    public static final int RING_HIGH_WATER = 393_216;
    public static final int RING_MAX_PACKET_BODY = 65_536;
    public static final int WORLD_CACHE_CAP = 128;
    static final int TEMP_WORLD_CAP = 4_096;

    public static final int ERR = -1;
    public static final int OVERFLOW = -2;

    // Table offsets (little-endian, 160 bytes)
    static final long OFF_ABI_VERSION = 0;
    static final long OFF_STRUCT_SIZE = 4;
    static final long OFF_SCRATCH_REQ = 8;
    static final long OFF_SCRATCH_REQ_CAP = 16;
    static final long OFF_SCRATCH_RESP_CAP = 20;
    static final long OFF_SCRATCH_RESP = 24;
    static final long OFF_RING_BUF = 32;
    static final long OFF_RING_CAP = 40;
    static final long OFF_FLAGS = 44;
    static final long OFF_FN_GET_BLOCK = 48;
    static final long OFF_FN_SET_BLOCK = 56;
    static final long OFF_FN_SEND_PACKET = 64;
    static final long OFF_FN_BROADCAST_PACKET = 72;
    static final long OFF_FN_CALL_JSON = 80;
    static final long OFF_FN_WORLD_QUERY = 88;
    static final long OFF_FN_ENTITY_QUERY = 96;
    static final long OFF_FN_FLUSH_RING = 104;
    static final long OFF_FN_OVERFLOW_LEN = 112;
    static final long OFF_FN_COPY_OVERFLOW = 120;
    static final long OFF_FN_BENCH_SET_LOOPBACK = 128;
    static final long OFF_FN_BENCH_STATS = 136;

    // World query sub-opcodes
    public static final int WQ_HIGHEST_BLOCK_Y = 1;
    public static final int WQ_IS_CHUNK_LOADED = 2;
    public static final int WQ_REQUEST_CHUNK = 3;
    public static final int WQ_BIOME_AT = 4;
    public static final int WQ_GET_TEMPERATURE = 5;
    public static final int WQ_GET_GAME_RULE = 6;

    // Entity query/op sub-opcodes
    public static final int EQ_EXPLICIT_PERMISSION = 1;
    public static final int EQ_HAS_PERMISSION = 2;
    public static final int EQ_GET_ITEM_COOLDOWN = 3;
    public static final int EQ_GET_CURSOR_STACK = 4;
    public static final int EQ_REMOVE_ENTITY = 5;
    public static final int EQ_HIDE_ENTITY = 6;
    public static final int EQ_SHOW_ENTITY = 7;
    public static final int EQ_MOUNT_ENTITY = 8;
    public static final int EQ_DISMOUNT_ENTITY = 9;

    // Ring buffer opcodes
    public static final int RING_OP_SET_BLOCK = 1;
    public static final int RING_OP_SEND_PACKET = 2;
    public static final int RING_OP_BROADCAST_PACKET = 3;
    public static final int RING_OP_JSON_MUTATION = 4;
    public static final int RING_OP_ENTITY_OP = 5;

    static final ValueLayout.OfByte BYTE = ValueLayout.JAVA_BYTE;
    static final ValueLayout.OfShort SHORT_LE = ValueLayout.JAVA_SHORT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
    static final ValueLayout.OfInt INT_LE = ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
    static final ValueLayout.OfLong LONG_LE = ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
    static final ValueLayout.OfDouble DOUBLE_LE = ValueLayout.JAVA_DOUBLE_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
    static final AddressLayout ADDR = ValueLayout.ADDRESS;

    private static volatile Instance ACTIVE;

    private FfmTransport() {}

    static final class InternedWorld {
        final MemorySegment segment;
        final int byteLen;

        InternedWorld(MemorySegment segment, int byteLen) {
            this.segment = segment;
            this.byteLen = byteLen;
        }
    }

    static final class Instance {
        final long tableAddress;
        final MemorySegment scratchReq;
        final int scratchReqCap;
        final MemorySegment scratchResp;
        final int scratchRespCap;
        final MemorySegment ringBuf;
        final int ringCap;
        final int flags;
        final MemorySegment tempWorldBuf;

        final MethodHandle fnGetBlock;
        final MethodHandle fnSetBlock;
        final MethodHandle fnSendPacket;
        final MethodHandle fnBroadcastPacket;
        final MethodHandle fnCallJson;
        final MethodHandle fnWorldQuery;
        final MethodHandle fnEntityQuery;
        final MethodHandle fnFlushRing;
        final MethodHandle fnOverflowLen;
        final MethodHandle fnCopyOverflow;
        final MethodHandle fnBenchSetLoopback;
        final MethodHandle fnBenchStats;

        private final ConcurrentHashMap<String, InternedWorld> worldCache = new ConcurrentHashMap<>(16);
        private final AtomicInteger worldCacheCount = new AtomicInteger(0);
        private final Object worldCacheLock = new Object();

        // Tick-thread-only ring buffer state
        int ringPos;
        int ringCount;

        Instance(
            long tableAddress,
            MemorySegment scratchReq,
            int scratchReqCap,
            MemorySegment scratchResp,
            int scratchRespCap,
            MemorySegment ringBuf,
            int ringCap,
            int flags,
            MethodHandle fnGetBlock,
            MethodHandle fnSetBlock,
            MethodHandle fnSendPacket,
            MethodHandle fnBroadcastPacket,
            MethodHandle fnCallJson,
            MethodHandle fnWorldQuery,
            MethodHandle fnEntityQuery,
            MethodHandle fnFlushRing,
            MethodHandle fnOverflowLen,
            MethodHandle fnCopyOverflow,
            MethodHandle fnBenchSetLoopback,
            MethodHandle fnBenchStats
        ) {
            this.tableAddress = tableAddress;
            this.scratchReq = scratchReq;
            this.scratchReqCap = scratchReqCap;
            this.scratchResp = scratchResp;
            this.scratchRespCap = scratchRespCap;
            this.ringBuf = ringBuf;
            this.ringCap = ringCap;
            this.flags = flags;
            this.tempWorldBuf = Arena.global().allocate(TEMP_WORLD_CAP);
            this.fnGetBlock = fnGetBlock;
            this.fnSetBlock = fnSetBlock;
            this.fnSendPacket = fnSendPacket;
            this.fnBroadcastPacket = fnBroadcastPacket;
            this.fnCallJson = fnCallJson;
            this.fnWorldQuery = fnWorldQuery;
            this.fnEntityQuery = fnEntityQuery;
            this.fnFlushRing = fnFlushRing;
            this.fnOverflowLen = fnOverflowLen;
            this.fnCopyOverflow = fnCopyOverflow;
            this.fnBenchSetLoopback = fnBenchSetLoopback;
            this.fnBenchStats = fnBenchStats;
        }

        InternedWorld internWorld(String world) {
            InternedWorld cached = worldCache.get(world);
            if (cached != null) {
                return cached;
            }
            if (worldCacheCount.get() < WORLD_CACHE_CAP) {
                synchronized (worldCacheLock) {
                    cached = worldCache.get(world);
                    if (cached != null) {
                        return cached;
                    }
                    if (worldCacheCount.get() < WORLD_CACHE_CAP) {
                        byte[] bytes = world.getBytes(StandardCharsets.UTF_8);
                        MemorySegment seg = Arena.global().allocate(bytes.length + 1L);
                        if (bytes.length > 0) {
                            MemorySegment.copy(bytes, 0, seg, BYTE, 0, bytes.length);
                        }
                        seg.set(BYTE, bytes.length, (byte) 0);
                        InternedWorld entry = new InternedWorld(seg, bytes.length);
                        worldCache.put(world, entry);
                        worldCacheCount.incrementAndGet();
                        return entry;
                    }
                }
            }
            // Cache capped at WORLD_CACHE_CAP: write transiently into dedicated temp buffer.
            byte[] bytes = world.getBytes(StandardCharsets.UTF_8);
            int n = Math.min(bytes.length, TEMP_WORLD_CAP - 1);
            if (n > 0) {
                MemorySegment.copy(bytes, 0, tempWorldBuf, BYTE, 0, n);
            }
            tempWorldBuf.set(BYTE, n, (byte) 0);
            return new InternedWorld(tempWorldBuf, n);
        }

        int worldCacheSize() {
            return worldCacheCount.get();
        }
    }

    // ---- Bootstrap & Lifecycle ----

    public static boolean isAvailable() {
        return ACTIVE != null;
    }

    public static boolean tryInit() {
        if (ACTIVE != null) {
            return true;
        }
        long addr;
        try {
            addr = NativeHost.getFfmTableAddress();
        } catch (UnsatisfiedLinkError ignored) {
            return false;
        } catch (Throwable t) {
            System.err.println("[paper-bridge][ffm] getFfmTableAddress failed: " + t);
            return false;
        }
        return initFromAddress(addr);
    }

    public static boolean tryInitFromLibrary(Path soPath) {
        if (soPath == null) {
            return false;
        }
        try {
            SymbolLookup lookup = SymbolLookup.libraryLookup(soPath, Arena.global());
            MemorySegment sym = lookup.find("xb_ffm_get_table").orElse(null);
            if (sym == null || sym.address() == 0L) {
                return false;
            }
            MethodHandle getter = Linker.nativeLinker().downcallHandle(
                sym, FunctionDescriptor.of(ADDR)
            );
            MemorySegment tablePtr = (MemorySegment) getter.invokeExact();
            return initFromAddress(tablePtr.address());
        } catch (Throwable t) {
            System.err.println("[paper-bridge][ffm] tryInitFromLibrary failed: " + t);
            return false;
        }
    }

    public static synchronized boolean initFromAddress(long addr) {
        if (addr == 0L) {
            return false;
        }
        Instance current = ACTIVE;
        if (current != null && current.tableAddress == addr) {
            return true;
        }
        try {
            MemorySegment table = MemorySegment.ofAddress(addr).reinterpret(STRUCT_SIZE, Arena.global(), null);
            int abiVersion = table.get(INT_LE, OFF_ABI_VERSION);
            int structSize = table.get(INT_LE, OFF_STRUCT_SIZE);
            if (abiVersion != ABI_VERSION || structSize != STRUCT_SIZE) {
                System.err.println("[paper-bridge][ffm] ABI mismatch: version=" + abiVersion + " size=" + structSize);
                return false;
            }

            long scratchReqAddr = table.get(ADDR, OFF_SCRATCH_REQ).address();
            int scratchReqCap = table.get(INT_LE, OFF_SCRATCH_REQ_CAP);
            int scratchRespCap = table.get(INT_LE, OFF_SCRATCH_RESP_CAP);
            long scratchRespAddr = table.get(ADDR, OFF_SCRATCH_RESP).address();
            long ringBufAddr = table.get(ADDR, OFF_RING_BUF).address();
            int ringCap = table.get(INT_LE, OFF_RING_CAP);
            int flags = table.get(INT_LE, OFF_FLAGS);

            if (scratchReqAddr == 0L || scratchRespAddr == 0L || ringBufAddr == 0L
                || scratchReqCap <= 0 || scratchRespCap <= 0 || ringCap <= 0) {
                System.err.println("[paper-bridge][ffm] Invalid off-heap buffer descriptors");
                return false;
            }

            MemorySegment scratchReq = MemorySegment.ofAddress(scratchReqAddr).reinterpret(scratchReqCap, Arena.global(), null);
            MemorySegment scratchResp = MemorySegment.ofAddress(scratchRespAddr).reinterpret(scratchRespCap, Arena.global(), null);
            MemorySegment ringBuf = MemorySegment.ofAddress(ringBufAddr).reinterpret(ringCap, Arena.global(), null);

            Linker linker = Linker.nativeLinker();
            MethodHandle fnGetBlock = bindRequired(linker, table, OFF_FN_GET_BLOCK,
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ADDR, ValueLayout.JAVA_INT,
                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT));
            MethodHandle fnSetBlock = bindRequired(linker, table, OFF_FN_SET_BLOCK,
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ADDR, ValueLayout.JAVA_INT,
                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT));
            MethodHandle fnSendPacket = bindRequired(linker, table, OFF_FN_SEND_PACKET,
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                    ADDR, ValueLayout.JAVA_INT));
            MethodHandle fnBroadcastPacket = bindRequired(linker, table, OFF_FN_BROADCAST_PACKET,
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ADDR, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                    ADDR, ValueLayout.JAVA_INT));
            MethodHandle fnCallJson = bindRequired(linker, table, OFF_FN_CALL_JSON,
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT));
            MethodHandle fnWorldQuery = bindRequired(linker, table, OFF_FN_WORLD_QUERY,
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ADDR, ValueLayout.JAVA_INT,
                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                    ADDR, ValueLayout.JAVA_INT));
            MethodHandle fnEntityQuery = bindRequired(linker, table, OFF_FN_ENTITY_QUERY,
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                    ValueLayout.JAVA_INT, ADDR, ValueLayout.JAVA_INT));
            MethodHandle fnFlushRing = bindRequired(linker, table, OFF_FN_FLUSH_RING,
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT));
            MethodHandle fnOverflowLen = bindRequired(linker, table, OFF_FN_OVERFLOW_LEN,
                FunctionDescriptor.of(ValueLayout.JAVA_LONG));
            MethodHandle fnCopyOverflow = bindRequired(linker, table, OFF_FN_COPY_OVERFLOW,
                FunctionDescriptor.of(ValueLayout.JAVA_LONG, ADDR, ValueLayout.JAVA_LONG));
            MethodHandle fnBenchSetLoopback = bindOptional(linker, table, OFF_FN_BENCH_SET_LOOPBACK,
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT));
            MethodHandle fnBenchStats = bindOptional(linker, table, OFF_FN_BENCH_STATS,
                FunctionDescriptor.of(ValueLayout.JAVA_LONG, ValueLayout.JAVA_INT));

            ACTIVE = new Instance(
                addr,
                scratchReq, scratchReqCap,
                scratchResp, scratchRespCap,
                ringBuf, ringCap,
                flags,
                fnGetBlock, fnSetBlock, fnSendPacket, fnBroadcastPacket,
                fnCallJson, fnWorldQuery, fnEntityQuery, fnFlushRing,
                fnOverflowLen, fnCopyOverflow, fnBenchSetLoopback, fnBenchStats
            );
            return true;
        } catch (Throwable t) {
            System.err.println("[paper-bridge][ffm] initFromAddress failed: " + t);
            return false;
        }
    }

    private static MethodHandle bindRequired(Linker linker, MemorySegment table, long offset, FunctionDescriptor desc) {
        long ptr = table.get(ADDR, offset).address();
        if (ptr == 0L) {
            throw new IllegalStateException("Missing required FFM function pointer at offset " + offset);
        }
        return linker.downcallHandle(MemorySegment.ofAddress(ptr), desc);
    }

    private static MethodHandle bindOptional(Linker linker, MemorySegment table, long offset, FunctionDescriptor desc) {
        long ptr = table.get(ADDR, offset).address();
        if (ptr == 0L) {
            return null;
        }
        return linker.downcallHandle(MemorySegment.ofAddress(ptr), desc);
    }

    static Instance activeOrNull() {
        return ACTIVE;
    }

    // ---- Buffer / Ring Sizing Helpers (pure Java, unit-testable) ----

    public static int align4(int n) {
        return (n + 3) & ~3;
    }

    public static int alignedRecordSize(int payloadLen) {
        return 8 + align4(payloadLen);
    }

    public static int scratchReqCap() {
        Instance inst = ACTIVE;
        return inst != null ? inst.scratchReqCap : 0;
    }

    public static int scratchRespCap() {
        Instance inst = ACTIVE;
        return inst != null ? inst.scratchRespCap : 0;
    }

    public static int ringCap() {
        Instance inst = ACTIVE;
        return inst != null ? inst.ringCap : 0;
    }

    public static int pendingRingCount() {
        Instance inst = ACTIVE;
        return inst != null ? inst.ringCount : 0;
    }

    public static int pendingRingBytes() {
        Instance inst = ACTIVE;
        return inst != null ? inst.ringPos : 0;
    }

    public static int worldCacheSize() {
        Instance inst = ACTIVE;
        return inst != null ? inst.worldCacheSize() : 0;
    }

    // ---- Zero-allocation ASCII/UTF-8 scratch helpers ----

    private static int writeStringToScratch(MemorySegment scratch, int offset, int cap, String s) {
        int len = s.length();
        boolean ascii = true;
        if (offset + len <= cap) {
            for (int i = 0; i < len; i++) {
                char c = s.charAt(i);
                if (c > 0x7F) {
                    ascii = false;
                    break;
                }
                scratch.set(BYTE, offset + i, (byte) c);
            }
            if (ascii) {
                return len;
            }
        }
        byte[] utf8 = s.getBytes(StandardCharsets.UTF_8);
        if (offset + utf8.length > cap) {
            return -1;
        }
        if (utf8.length > 0) {
            MemorySegment.copy(utf8, 0, scratch, BYTE, offset, utf8.length);
        }
        return utf8.length;
    }

    private static int writeNulPairToScratch(MemorySegment scratch, int cap, String first, String second) {
        int n1 = writeStringToScratch(scratch, 0, cap, first);
        if (n1 < 0 || n1 + 1 > cap) {
            return -1;
        }
        scratch.set(BYTE, n1, (byte) 0);
        int n2 = writeStringToScratch(scratch, n1 + 1, cap, second);
        if (n2 < 0) {
            return -1;
        }
        return n1 + 1 + n2;
    }

    private static void zeroPad(MemorySegment buf, int from, int to) {
        for (int p = from; p < to; p++) {
            buf.set(BYTE, p, (byte) 0);
        }
    }

    // ---- Pure-Java Ring Record Writers (unit-testable without native .so) ----

    static int writeSetBlockRecord(
        MemorySegment ring, int pos, int cap,
        MemorySegment worldSeg, int worldLen,
        int x, int y, int z, int stateId, int blockFlags
    ) {
        if (worldLen < 0 || worldLen > 65_535) {
            return -1;
        }
        int payloadLen = 20 + worldLen;
        int recSize = alignedRecordSize(payloadLen);
        if (pos + recSize > cap) {
            return -1;
        }
        ring.set(SHORT_LE, pos, (short) RING_OP_SET_BLOCK);
        ring.set(SHORT_LE, pos + 2, (short) 0);
        ring.set(INT_LE, pos + 4, payloadLen);
        ring.set(SHORT_LE, pos + 8, (short) worldLen);
        ring.set(BYTE, pos + 10, (byte) (blockFlags & 0xFF));
        ring.set(BYTE, pos + 11, (byte) 0);
        ring.set(INT_LE, pos + 12, x);
        ring.set(INT_LE, pos + 16, y);
        ring.set(INT_LE, pos + 20, z);
        ring.set(INT_LE, pos + 24, stateId);
        if (worldLen > 0) {
            MemorySegment.copy(worldSeg, 0, ring, pos + 28, worldLen);
        }
        zeroPad(ring, pos + 8 + payloadLen, pos + recSize);
        return pos + recSize;
    }

    static int writeSendPacketRecord(
        MemorySegment ring, int pos, int cap,
        int eid, int packetId, byte[] body, int bodyOff, int bodyLen
    ) {
        int payloadLen = 12 + bodyLen;
        int recSize = alignedRecordSize(payloadLen);
        if (pos + recSize > cap) {
            return -1;
        }
        ring.set(SHORT_LE, pos, (short) RING_OP_SEND_PACKET);
        ring.set(SHORT_LE, pos + 2, (short) 0);
        ring.set(INT_LE, pos + 4, payloadLen);
        ring.set(INT_LE, pos + 8, eid);
        ring.set(INT_LE, pos + 12, packetId);
        ring.set(INT_LE, pos + 16, bodyLen);
        if (bodyLen > 0) {
            MemorySegment.copy(body, bodyOff, ring, BYTE, pos + 20, bodyLen);
        }
        zeroPad(ring, pos + 8 + payloadLen, pos + recSize);
        return pos + recSize;
    }

    static int writeSendPacketRecord(
        MemorySegment ring, int pos, int cap,
        int eid, int packetId, MemorySegment bodySeg, int bodyOff, int bodyLen
    ) {
        int payloadLen = 12 + bodyLen;
        int recSize = alignedRecordSize(payloadLen);
        if (pos + recSize > cap) {
            return -1;
        }
        ring.set(SHORT_LE, pos, (short) RING_OP_SEND_PACKET);
        ring.set(SHORT_LE, pos + 2, (short) 0);
        ring.set(INT_LE, pos + 4, payloadLen);
        ring.set(INT_LE, pos + 8, eid);
        ring.set(INT_LE, pos + 12, packetId);
        ring.set(INT_LE, pos + 16, bodyLen);
        if (bodyLen > 0) {
            MemorySegment.copy(bodySeg, bodyOff, ring, pos + 20, bodyLen);
        }
        zeroPad(ring, pos + 8 + payloadLen, pos + recSize);
        return pos + recSize;
    }

    static int writeBroadcastPacketRecord(
        MemorySegment ring, int pos, int cap,
        MemorySegment worldSeg, int worldLen,
        int packetId, byte[] body, int bodyOff, int bodyLen
    ) {
        if (worldLen < 0 || worldLen > 65_535) {
            return -1;
        }
        int payloadLen = 12 + worldLen + bodyLen;
        int recSize = alignedRecordSize(payloadLen);
        if (pos + recSize > cap) {
            return -1;
        }
        ring.set(SHORT_LE, pos, (short) RING_OP_BROADCAST_PACKET);
        ring.set(SHORT_LE, pos + 2, (short) 0);
        ring.set(INT_LE, pos + 4, payloadLen);
        ring.set(SHORT_LE, pos + 8, (short) worldLen);
        ring.set(SHORT_LE, pos + 10, (short) 0);
        ring.set(INT_LE, pos + 12, packetId);
        ring.set(INT_LE, pos + 16, bodyLen);
        if (worldLen > 0) {
            MemorySegment.copy(worldSeg, 0, ring, pos + 20, worldLen);
        }
        if (bodyLen > 0) {
            MemorySegment.copy(body, bodyOff, ring, BYTE, pos + 20 + worldLen, bodyLen);
        }
        zeroPad(ring, pos + 8 + payloadLen, pos + recSize);
        return pos + recSize;
    }

    static int writeJsonMutationRecord(
        MemorySegment ring, int pos, int cap,
        byte[] json, int jsonOff, int jsonLen
    ) {
        int recSize = alignedRecordSize(jsonLen);
        if (pos + recSize > cap) {
            return -1;
        }
        ring.set(SHORT_LE, pos, (short) RING_OP_JSON_MUTATION);
        ring.set(SHORT_LE, pos + 2, (short) 0);
        ring.set(INT_LE, pos + 4, jsonLen);
        if (jsonLen > 0) {
            MemorySegment.copy(json, jsonOff, ring, BYTE, pos + 8, jsonLen);
        }
        zeroPad(ring, pos + 8 + jsonLen, pos + recSize);
        return pos + recSize;
    }

    static int writeEntityOpRecord(
        MemorySegment ring, int pos, int cap,
        int subOp, int eid, int arg1, byte[] extra, int extraOff, int extraLen
    ) {
        int payloadLen = 16 + extraLen;
        int recSize = alignedRecordSize(payloadLen);
        if (pos + recSize > cap) {
            return -1;
        }
        ring.set(SHORT_LE, pos, (short) RING_OP_ENTITY_OP);
        ring.set(SHORT_LE, pos + 2, (short) 0);
        ring.set(INT_LE, pos + 4, payloadLen);
        ring.set(INT_LE, pos + 8, subOp);
        ring.set(INT_LE, pos + 12, eid);
        ring.set(INT_LE, pos + 16, arg1);
        ring.set(INT_LE, pos + 20, extraLen);
        if (extraLen > 0) {
            MemorySegment.copy(extra, extraOff, ring, BYTE, pos + 24, extraLen);
        }
        zeroPad(ring, pos + 8 + payloadLen, pos + recSize);
        return pos + recSize;
    }

    // ---- Ring Buffer Flush Barrier & Enqueue Operations ----

    public static int flushRing() {
        Instance inst = ACTIVE;
        if (inst == null || inst.ringCount == 0) {
            return 0;
        }
        int count = inst.ringCount;
        int bytes = inst.ringPos;
        // Reset before downcall so re-entrant hooks or errors cannot double-flush stale records.
        inst.ringCount = 0;
        inst.ringPos = 0;
        try {
            return (int) inst.fnFlushRing.invokeExact(count, bytes);
        } catch (Throwable t) {
            System.err.println("[paper-bridge][ffm] flushRing failed: " + t);
            return ERR;
        }
    }

    private static void flushIfPending(Instance inst) {
        if (inst.ringCount > 0) {
            flushRing();
        }
    }

    private static void ensureRingSpace(Instance inst, int recSize) {
        if (inst.ringCount > 0 && (inst.ringPos + recSize > inst.ringCap || inst.ringPos >= RING_HIGH_WATER)) {
            flushRing();
        }
    }

    public static boolean enqueueSetBlock(String world, int x, int y, int z, int stateId, int flags) {
        Instance inst = ACTIVE;
        if (inst == null || world == null) {
            return false;
        }
        InternedWorld w = inst.internWorld(world);
        if (w.byteLen > 65_535) {
            return false;
        }
        int recSize = alignedRecordSize(20 + w.byteLen);
        if (recSize > inst.ringCap) {
            flushIfPending(inst);
            return setBlockDirect(world, x, y, z, stateId, flags);
        }
        ensureRingSpace(inst, recSize);
        int next = writeSetBlockRecord(inst.ringBuf, inst.ringPos, inst.ringCap, w.segment, w.byteLen, x, y, z, stateId, flags);
        if (next < 0) {
            return false;
        }
        inst.ringPos = next;
        inst.ringCount++;
        return true;
    }

    public static boolean enqueueSendPacket(int eid, int packetId, byte[] body) {
        Instance inst = ACTIVE;
        if (inst == null) {
            return false;
        }
        int bodyLen = body != null ? body.length : 0;
        if (bodyLen > RING_MAX_PACKET_BODY) {
            flushIfPending(inst);
            return sendPacketDirect(eid, packetId, body);
        }
        int recSize = alignedRecordSize(12 + bodyLen);
        ensureRingSpace(inst, recSize);
        int next = writeSendPacketRecord(inst.ringBuf, inst.ringPos, inst.ringCap, eid, packetId, body, 0, bodyLen);
        if (next < 0) {
            return sendPacketDirect(eid, packetId, body);
        }
        inst.ringPos = next;
        inst.ringCount++;
        return true;
    }

    public static boolean enqueueSendPacketFromBuffer(int eid, int packetId, ByteBuffer nioBuf, int bodyLen) {
        Instance inst = ACTIVE;
        if (inst == null) {
            return false;
        }
        if (bodyLen > RING_MAX_PACKET_BODY) {
            flushIfPending(inst);
            return sendPacketDirectFromBuffer(eid, packetId, nioBuf, bodyLen);
        }
        int recSize = alignedRecordSize(12 + bodyLen);
        ensureRingSpace(inst, recSize);
        MemorySegment src = bodyLen > 0 ? MemorySegment.ofBuffer(nioBuf) : MemorySegment.NULL;
        int next = writeSendPacketRecord(inst.ringBuf, inst.ringPos, inst.ringCap, eid, packetId, src, 0, bodyLen);
        if (next < 0) {
            return sendPacketDirectFromBuffer(eid, packetId, nioBuf, bodyLen);
        }
        inst.ringPos = next;
        inst.ringCount++;
        return true;
    }

    public static boolean enqueueBroadcastPacket(String world, int packetId, byte[] body) {
        Instance inst = ACTIVE;
        if (inst == null || world == null) {
            return false;
        }
        int bodyLen = body != null ? body.length : 0;
        if (bodyLen > RING_MAX_PACKET_BODY) {
            flushIfPending(inst);
            return broadcastPacketDirect(world, packetId, body);
        }
        InternedWorld w = inst.internWorld(world);
        if (w.byteLen > 65_535) {
            return false;
        }
        int recSize = alignedRecordSize(12 + w.byteLen + bodyLen);
        if (recSize > inst.ringCap) {
            flushIfPending(inst);
            return broadcastPacketDirect(world, packetId, body);
        }
        ensureRingSpace(inst, recSize);
        int next = writeBroadcastPacketRecord(inst.ringBuf, inst.ringPos, inst.ringCap, w.segment, w.byteLen, packetId, body, 0, bodyLen);
        if (next < 0) {
            return broadcastPacketDirect(world, packetId, body);
        }
        inst.ringPos = next;
        inst.ringCount++;
        return true;
    }

    public static boolean enqueueJsonMutation(byte[] json) {
        Instance inst = ACTIVE;
        if (inst == null || json == null) {
            return false;
        }
        if (json.length > RING_MAX_PACKET_BODY) {
            return false;
        }
        int recSize = alignedRecordSize(json.length);
        if (recSize > inst.ringCap) {
            return false;
        }
        ensureRingSpace(inst, recSize);
        int next = writeJsonMutationRecord(inst.ringBuf, inst.ringPos, inst.ringCap, json, 0, json.length);
        if (next < 0) {
            return false;
        }
        inst.ringPos = next;
        inst.ringCount++;
        return true;
    }

    public static boolean enqueueEntityOp(int subOp, int eid, int arg1) {
        return enqueueEntityOp(subOp, eid, arg1, null);
    }

    public static boolean enqueueEntityOp(int subOp, int eid, int arg1, byte[] extra) {
        Instance inst = ACTIVE;
        if (inst == null) {
            return false;
        }
        int extraLen = extra != null ? extra.length : 0;
        if (extraLen > RING_MAX_PACKET_BODY) {
            return false;
        }
        int recSize = alignedRecordSize(16 + extraLen);
        ensureRingSpace(inst, recSize);
        int next = writeEntityOpRecord(inst.ringBuf, inst.ringPos, inst.ringCap, subOp, eid, arg1, extra, 0, extraLen);
        if (next < 0) {
            return false;
        }
        inst.ringPos = next;
        inst.ringCount++;
        return true;
    }

    // ---- Direct FFM Hot-Path Operations (strictly flush pending ring before reads/sync writes) ----

    public static int getBlockStateId(String world, int x, int y, int z, boolean ifLoaded) {
        Instance inst = ACTIVE;
        if (inst == null || world == null) {
            return -1;
        }
        flushIfPending(inst);
        InternedWorld w = inst.internWorld(world);
        try {
            return (int) inst.fnGetBlock.invokeExact(w.segment, w.byteLen, x, y, z, ifLoaded ? 1 : 0);
        } catch (Throwable t) {
            System.err.println("[paper-bridge][ffm] getBlock failed: " + t);
            return -1;
        }
    }

    public static boolean setBlockDirect(String world, int x, int y, int z, int stateId, int flags) {
        Instance inst = ACTIVE;
        if (inst == null || world == null) {
            return false;
        }
        flushIfPending(inst);
        InternedWorld w = inst.internWorld(world);
        try {
            int rc = (int) inst.fnSetBlock.invokeExact(w.segment, w.byteLen, x, y, z, stateId, flags);
            return rc > 0;
        } catch (Throwable t) {
            System.err.println("[paper-bridge][ffm] setBlock failed: " + t);
            return false;
        }
    }

    public static boolean sendPacketDirect(int eid, int packetId, byte[] body) {
        Instance inst = ACTIVE;
        if (inst == null) {
            return false;
        }
        int bodyLen = body != null ? body.length : 0;
        if (bodyLen == 0) {
            try {
                int rc = (int) inst.fnSendPacket.invokeExact(eid, packetId, MemorySegment.NULL, 0);
                return rc > 0;
            } catch (Throwable t) {
                System.err.println("[paper-bridge][ffm] sendPacket failed: " + t);
                return false;
            }
        }
        if (bodyLen <= inst.scratchReqCap) {
            MemorySegment.copy(body, 0, inst.scratchReq, BYTE, 0, bodyLen);
            try {
                int rc = (int) inst.fnSendPacket.invokeExact(eid, packetId, inst.scratchReq, bodyLen);
                return rc > 0;
            } catch (Throwable t) {
                System.err.println("[paper-bridge][ffm] sendPacket failed: " + t);
                return false;
            }
        }
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment tmp = arena.allocate(bodyLen);
            MemorySegment.copy(body, 0, tmp, BYTE, 0, bodyLen);
            int rc = (int) inst.fnSendPacket.invokeExact(eid, packetId, tmp, bodyLen);
            return rc > 0;
        } catch (Throwable t) {
            System.err.println("[paper-bridge][ffm] sendPacket (large) failed: " + t);
            return false;
        }
    }

    public static boolean sendPacketDirectFromBuffer(int eid, int packetId, ByteBuffer nioBuf, int bodyLen) {
        Instance inst = ACTIVE;
        if (inst == null) {
            return false;
        }
        if (bodyLen <= 0) {
            try {
                int rc = (int) inst.fnSendPacket.invokeExact(eid, packetId, MemorySegment.NULL, 0);
                return rc > 0;
            } catch (Throwable t) {
                System.err.println("[paper-bridge][ffm] sendPacket(buf) failed: " + t);
                return false;
            }
        }
        MemorySegment src = MemorySegment.ofBuffer(nioBuf);
        if (bodyLen <= inst.scratchReqCap) {
            MemorySegment.copy(src, 0, inst.scratchReq, 0, bodyLen);
            try {
                int rc = (int) inst.fnSendPacket.invokeExact(eid, packetId, inst.scratchReq, bodyLen);
                return rc > 0;
            } catch (Throwable t) {
                System.err.println("[paper-bridge][ffm] sendPacket(buf) failed: " + t);
                return false;
            }
        }
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment tmp = arena.allocate(bodyLen);
            MemorySegment.copy(src, 0, tmp, 0, bodyLen);
            int rc = (int) inst.fnSendPacket.invokeExact(eid, packetId, tmp, bodyLen);
            return rc > 0;
        } catch (Throwable t) {
            System.err.println("[paper-bridge][ffm] sendPacket(buf large) failed: " + t);
            return false;
        }
    }

    public static boolean broadcastPacketDirect(String world, int packetId, byte[] body) {
        Instance inst = ACTIVE;
        if (inst == null || world == null) {
            return false;
        }
        InternedWorld w = inst.internWorld(world);
        int bodyLen = body != null ? body.length : 0;
        if (bodyLen == 0) {
            try {
                int rc = (int) inst.fnBroadcastPacket.invokeExact(w.segment, w.byteLen, packetId, MemorySegment.NULL, 0);
                return rc > 0;
            } catch (Throwable t) {
                System.err.println("[paper-bridge][ffm] broadcastPacket failed: " + t);
                return false;
            }
        }
        if (bodyLen <= inst.scratchReqCap) {
            MemorySegment.copy(body, 0, inst.scratchReq, BYTE, 0, bodyLen);
            try {
                int rc = (int) inst.fnBroadcastPacket.invokeExact(w.segment, w.byteLen, packetId, inst.scratchReq, bodyLen);
                return rc > 0;
            } catch (Throwable t) {
                System.err.println("[paper-bridge][ffm] broadcastPacket failed: " + t);
                return false;
            }
        }
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment tmp = arena.allocate(bodyLen);
            MemorySegment.copy(body, 0, tmp, BYTE, 0, bodyLen);
            int rc = (int) inst.fnBroadcastPacket.invokeExact(w.segment, w.byteLen, packetId, tmp, bodyLen);
            return rc > 0;
        } catch (Throwable t) {
            System.err.println("[paper-bridge][ffm] broadcastPacket (large) failed: " + t);
            return false;
        }
    }

    /**
     * Calls {@code fn_call_json} using preallocated {@code scratch_req}/{@code scratch_resp}.
     * Returns {@code null} when {@code requestJson.length > scratchReqCap} so the caller can
     * fall back to JNI transparently.
     */
    public static byte[] callJson(byte[] requestJson) {
        Instance inst = ACTIVE;
        if (inst == null || requestJson == null || requestJson.length > inst.scratchReqCap) {
            return null;
        }
        flushIfPending(inst);
        if (requestJson.length > 0) {
            MemorySegment.copy(requestJson, 0, inst.scratchReq, BYTE, 0, requestJson.length);
        }
        try {
            int rc = (int) inst.fnCallJson.invokeExact(requestJson.length);
            if (rc == OVERFLOW) {
                return readOverflowBytes(inst);
            }
            if (rc <= 0) {
                return new byte[0];
            }
            byte[] out = new byte[rc];
            MemorySegment.copy(inst.scratchResp, BYTE, 0, out, 0, rc);
            return out;
        } catch (Throwable t) {
            System.err.println("[paper-bridge][ffm] callJson failed: " + t);
            return new byte[0];
        }
    }

    private static byte[] readOverflowBytes(Instance inst) throws Throwable {
        long olen = (long) inst.fnOverflowLen.invokeExact();
        if (olen <= 0L || olen > Integer.MAX_VALUE) {
            return new byte[0];
        }
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment tmp = arena.allocate(olen);
            long copied = (long) inst.fnCopyOverflow.invokeExact(tmp, olen);
            if (copied <= 0L) {
                return new byte[0];
            }
            int len = (int) Math.min(copied, Integer.MAX_VALUE);
            byte[] out = new byte[len];
            MemorySegment.copy(tmp, BYTE, 0, out, 0, len);
            return out;
        }
    }

    // ---- Typed Zero-JSON World Queries ----

    public static Integer highestBlockY(String world, int x, int z, String heightmap) {
        Instance inst = ACTIVE;
        if (inst == null || world == null) {
            return null;
        }
        flushIfPending(inst);
        InternedWorld w = inst.internWorld(world);
        String hm = heightmap != null ? heightmap : "MOTION_BLOCKING";
        int extraLen = writeStringToScratch(inst.scratchReq, 0, inst.scratchReqCap, hm);
        if (extraLen < 0) {
            return null;
        }
        try {
            int rc = (int) inst.fnWorldQuery.invokeExact(
                WQ_HIGHEST_BLOCK_Y, w.segment, w.byteLen, x, z, 0, inst.scratchReq, extraLen
            );
            if (rc == 4) {
                return inst.scratchResp.get(INT_LE, 0);
            }
            return null;
        } catch (Throwable t) {
            System.err.println("[paper-bridge][ffm] highestBlockY failed: " + t);
            return null;
        }
    }

    public static Boolean isChunkLoaded(String world, int cx, int cz) {
        Instance inst = ACTIVE;
        if (inst == null || world == null) {
            return null;
        }
        flushIfPending(inst);
        InternedWorld w = inst.internWorld(world);
        try {
            int rc = (int) inst.fnWorldQuery.invokeExact(
                WQ_IS_CHUNK_LOADED, w.segment, w.byteLen, cx, cz, 0, MemorySegment.NULL, 0
            );
            if (rc == 1) {
                return inst.scratchResp.get(BYTE, 0) != 0;
            }
            return null;
        } catch (Throwable t) {
            System.err.println("[paper-bridge][ffm] isChunkLoaded failed: " + t);
            return null;
        }
    }

    public static boolean requestChunk(String world, int cx, int cz) {
        Instance inst = ACTIVE;
        if (inst == null || world == null) {
            return false;
        }
        flushIfPending(inst);
        InternedWorld w = inst.internWorld(world);
        try {
            int rc = (int) inst.fnWorldQuery.invokeExact(
                WQ_REQUEST_CHUNK, w.segment, w.byteLen, cx, cz, 0, MemorySegment.NULL, 0
            );
            return rc == 0;
        } catch (Throwable t) {
            System.err.println("[paper-bridge][ffm] requestChunk failed: " + t);
            return false;
        }
    }

    public static String biomeAt(String world, int x, int y, int z) {
        Instance inst = ACTIVE;
        if (inst == null || world == null) {
            return null;
        }
        flushIfPending(inst);
        InternedWorld w = inst.internWorld(world);
        try {
            int rc = (int) inst.fnWorldQuery.invokeExact(
                WQ_BIOME_AT, w.segment, w.byteLen, x, y, z, MemorySegment.NULL, 0
            );
            if (rc > 0) {
                byte[] out = new byte[rc];
                MemorySegment.copy(inst.scratchResp, BYTE, 0, out, 0, rc);
                return new String(out, StandardCharsets.UTF_8);
            }
            return null;
        } catch (Throwable t) {
            System.err.println("[paper-bridge][ffm] biomeAt failed: " + t);
            return null;
        }
    }

    public static Double getTemperature(String world, int x, int y, int z) {
        Instance inst = ACTIVE;
        if (inst == null || world == null) {
            return null;
        }
        flushIfPending(inst);
        InternedWorld w = inst.internWorld(world);
        try {
            int rc = (int) inst.fnWorldQuery.invokeExact(
                WQ_GET_TEMPERATURE, w.segment, w.byteLen, x, y, z, MemorySegment.NULL, 0
            );
            if (rc == 8) {
                return inst.scratchResp.get(DOUBLE_LE, 0);
            }
            return null;
        } catch (Throwable t) {
            System.err.println("[paper-bridge][ffm] getTemperature failed: " + t);
            return null;
        }
    }

    public static String getGameRule(String world, String rule) {
        Instance inst = ACTIVE;
        if (inst == null || rule == null || rule.isEmpty()) {
            return null;
        }
        flushIfPending(inst);
        InternedWorld w = inst.internWorld(world != null ? world : "world");
        int extraLen = writeStringToScratch(inst.scratchReq, 0, inst.scratchReqCap, rule);
        if (extraLen < 0) {
            return null;
        }
        try {
            int rc = (int) inst.fnWorldQuery.invokeExact(
                WQ_GET_GAME_RULE, w.segment, w.byteLen, 0, 0, 0, inst.scratchReq, extraLen
            );
            if (rc > 0) {
                byte[] out = new byte[rc];
                MemorySegment.copy(inst.scratchResp, BYTE, 0, out, 0, rc);
                return new String(out, StandardCharsets.UTF_8);
            }
            return null;
        } catch (Throwable t) {
            System.err.println("[paper-bridge][ffm] getGameRule failed: " + t);
            return null;
        }
    }

    // ---- Typed Zero-JSON Entity Queries & Mutations ----

    public static Boolean explicitPermission(String uuid, String node) {
        Instance inst = ACTIVE;
        if (inst == null || uuid == null || node == null) {
            return null;
        }
        flushIfPending(inst);
        int extraLen = writeNulPairToScratch(inst.scratchReq, inst.scratchReqCap, uuid, node);
        if (extraLen < 0) {
            return null;
        }
        try {
            int rc = (int) inst.fnEntityQuery.invokeExact(
                EQ_EXPLICIT_PERMISSION, 0, 0, inst.scratchReq, extraLen
            );
            if (rc == 1) {
                return inst.scratchResp.get(BYTE, 0) != 0;
            }
            return null;
        } catch (Throwable t) {
            System.err.println("[paper-bridge][ffm] explicitPermission failed: " + t);
            return null;
        }
    }

    public static boolean hasPermission(String uuid, String node) {
        Instance inst = ACTIVE;
        if (inst == null || uuid == null || node == null) {
            return false;
        }
        flushIfPending(inst);
        int extraLen = writeNulPairToScratch(inst.scratchReq, inst.scratchReqCap, uuid, node);
        if (extraLen < 0) {
            return false;
        }
        try {
            int rc = (int) inst.fnEntityQuery.invokeExact(
                EQ_HAS_PERMISSION, 0, 0, inst.scratchReq, extraLen
            );
            return rc == 1 && inst.scratchResp.get(BYTE, 0) != 0;
        } catch (Throwable t) {
            System.err.println("[paper-bridge][ffm] hasPermission failed: " + t);
            return false;
        }
    }

    public static Integer getItemCooldown(int eid, String group) {
        Instance inst = ACTIVE;
        if (inst == null || group == null || group.isEmpty()) {
            return null;
        }
        flushIfPending(inst);
        int extraLen = writeStringToScratch(inst.scratchReq, 0, inst.scratchReqCap, group);
        if (extraLen < 0) {
            return null;
        }
        try {
            int rc = (int) inst.fnEntityQuery.invokeExact(
                EQ_GET_ITEM_COOLDOWN, eid, 0, inst.scratchReq, extraLen
            );
            if (rc == 4) {
                return inst.scratchResp.get(INT_LE, 0);
            }
            return null;
        } catch (Throwable t) {
            System.err.println("[paper-bridge][ffm] getItemCooldown failed: " + t);
            return null;
        }
    }

    public static String getCursorStack(int eid) {
        Instance inst = ACTIVE;
        if (inst == null) {
            return "";
        }
        flushIfPending(inst);
        try {
            int rc = (int) inst.fnEntityQuery.invokeExact(
                EQ_GET_CURSOR_STACK, eid, 0, MemorySegment.NULL, 0
            );
            if (rc == OVERFLOW) {
                byte[] overflow = readOverflowBytes(inst);
                return overflow.length > 0 ? new String(overflow, StandardCharsets.UTF_8) : "";
            }
            if (rc > 0) {
                byte[] out = new byte[rc];
                MemorySegment.copy(inst.scratchResp, BYTE, 0, out, 0, rc);
                return new String(out, StandardCharsets.UTF_8);
            }
            return "";
        } catch (Throwable t) {
            System.err.println("[paper-bridge][ffm] getCursorStack failed: " + t);
            return "";
        }
    }

    public static int entityOpDirect(int subOp, int eid, int arg1) {
        Instance inst = ACTIVE;
        if (inst == null) {
            return ERR;
        }
        flushIfPending(inst);
        try {
            return (int) inst.fnEntityQuery.invokeExact(subOp, eid, arg1, MemorySegment.NULL, 0);
        } catch (Throwable t) {
            System.err.println("[paper-bridge][ffm] entityOpDirect(" + subOp + ") failed: " + t);
            return ERR;
        }
    }

    // ---- Benchmark / Loopback Helpers ----

    static int benchSetLoopback(boolean enabled) {
        Instance inst = ACTIVE;
        if (inst == null || inst.fnBenchSetLoopback == null) {
            return ERR;
        }
        try {
            return (int) inst.fnBenchSetLoopback.invokeExact(enabled ? 1 : 0);
        } catch (Throwable t) {
            System.err.println("[paper-bridge][ffm] benchSetLoopback failed: " + t);
            return ERR;
        }
    }

    static long benchStats(boolean reset) {
        Instance inst = ACTIVE;
        if (inst == null || inst.fnBenchStats == null) {
            return -1L;
        }
        try {
            return (long) inst.fnBenchStats.invokeExact(reset ? 1 : 0);
        } catch (Throwable t) {
            System.err.println("[paper-bridge][ffm] benchStats failed: " + t);
            return -1L;
        }
    }
}
