/* SPDX-License-Identifier: GPL-3.0-only
 * xbeichen-paper-bridge — Frozen JDK 25 FFM (java.lang.foreign) hot-path ABI.
 *
 * Shared verbatim between C (`c_shim/jni_shim.c`), Blood (`pkg/xb_paper_bridge/`),
 * and Java (`org.beichenmc.paperbridge.FfmTransport`).
 *
 * Licensed under GPLv3 (see repository root LICENSE).
 */
#ifndef XB_FFM_ABI_H
#define XB_FFM_ABI_H

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

#define XB_FFM_ABI_VERSION       1u
#define XB_FFM_SCRATCH_REQ_CAP   262144u /* 256 KiB */
#define XB_FFM_SCRATCH_RESP_CAP  262144u /* 256 KiB */
#define XB_FFM_RING_CAP          524288u /* 512 KiB */

#define XB_FFM_ERR               (-1)
#define XB_FFM_OVERFLOW          (-2)

#define XB_FFM_FLAG_LOOPBACK_BENCH 1u

/* Host opcodes (mirrors pkg/xb_paper_bridge/config.blood). */
#define XB_HOST_OP_JSON                         1u
#define XB_HOST_OP_SEND_RAW_PACKET_BIN          2u
#define XB_HOST_OP_BROADCAST_RAW_PACKET_BIN     3u
#define XB_HOST_OP_GET_BLOCK_STATE_ID_BIN       4u
#define XB_HOST_OP_SET_BLOCK_STATE_ID_BIN       5u
#define XB_HOST_OP_GET_BLOCK_STATE_ID_IF_LOADED 6u

/* World query sub-ops (xb_ffm_world_query). */
#define XB_WQ_HIGHEST_BLOCK_Y   1u
#define XB_WQ_IS_CHUNK_LOADED   2u
#define XB_WQ_REQUEST_CHUNK     3u
#define XB_WQ_BIOME_AT          4u
#define XB_WQ_GET_TEMPERATURE   5u
#define XB_WQ_GET_GAME_RULE     6u

/* Entity query / mutation sub-ops (xb_ffm_entity_query). */
#define XB_EQ_EXPLICIT_PERMISSION  1u
#define XB_EQ_HAS_PERMISSION       2u
#define XB_EQ_GET_ITEM_COOLDOWN    3u
#define XB_EQ_GET_CURSOR_STACK     4u
#define XB_EQ_REMOVE_ENTITY        5u
#define XB_EQ_HIDE_ENTITY          6u
#define XB_EQ_SHOW_ENTITY          7u
#define XB_EQ_MOUNT_ENTITY         8u
#define XB_EQ_DISMOUNT_ENTITY      9u

/* Tick-delta ring buffer record ops (little-endian, 8B header, 4B aligned). */
#define XB_RING_OP_SET_BLOCK         1u
#define XB_RING_OP_SEND_PACKET       2u
#define XB_RING_OP_BROADCAST_PACKET  3u
#define XB_RING_OP_JSON_MUTATION     4u
#define XB_RING_OP_ENTITY_OP         5u

/* Exact 160-byte function/buffer dispatch table exposed to JDK 25 FFM. */
typedef struct XbFfmBridgeTable {
    uint32_t abi_version;          /* offset   0: XB_FFM_ABI_VERSION (1) */
    uint32_t struct_size;          /* offset   4: 160 */
    uint8_t *scratch_req;          /* offset   8 */
    uint32_t scratch_req_cap;      /* offset  16: XB_FFM_SCRATCH_REQ_CAP */
    uint32_t scratch_resp_cap;     /* offset  20: XB_FFM_SCRATCH_RESP_CAP */
    uint8_t *scratch_resp;         /* offset  24 */
    uint8_t *ring_buf;             /* offset  32 */
    uint32_t ring_cap;             /* offset  40: XB_FFM_RING_CAP */
    uint32_t flags;                /* offset  44: XB_FFM_FLAG_LOOPBACK_BENCH */
    void *fn_get_block;            /* offset  48 */
    void *fn_set_block;            /* offset  56 */
    void *fn_send_packet;          /* offset  64 */
    void *fn_broadcast_packet;     /* offset  72 */
    void *fn_call_json;            /* offset  80 */
    void *fn_world_query;          /* offset  88 */
    void *fn_entity_query;         /* offset  96 */
    void *fn_flush_ring;           /* offset 104 */
    void *fn_overflow_len;         /* offset 112 */
    void *fn_copy_overflow;        /* offset 120 */
    void *fn_bench_set_loopback;   /* offset 128 */
    void *fn_bench_stats;          /* offset 136 */
    uint64_t reserved0;            /* offset 144 */
    uint64_t reserved1;            /* offset 152 */
} XbFfmBridgeTable;

_Static_assert(sizeof(XbFfmBridgeTable) == 160u, "XbFfmBridgeTable size must be 160 bytes");
_Static_assert(offsetof(XbFfmBridgeTable, abi_version) == 0u, "offset abi_version");
_Static_assert(offsetof(XbFfmBridgeTable, struct_size) == 4u, "offset struct_size");
_Static_assert(offsetof(XbFfmBridgeTable, scratch_req) == 8u, "offset scratch_req");
_Static_assert(offsetof(XbFfmBridgeTable, scratch_req_cap) == 16u, "offset scratch_req_cap");
_Static_assert(offsetof(XbFfmBridgeTable, scratch_resp_cap) == 20u, "offset scratch_resp_cap");
_Static_assert(offsetof(XbFfmBridgeTable, scratch_resp) == 24u, "offset scratch_resp");
_Static_assert(offsetof(XbFfmBridgeTable, ring_buf) == 32u, "offset ring_buf");
_Static_assert(offsetof(XbFfmBridgeTable, ring_cap) == 40u, "offset ring_cap");
_Static_assert(offsetof(XbFfmBridgeTable, flags) == 44u, "offset flags");
_Static_assert(offsetof(XbFfmBridgeTable, fn_get_block) == 48u, "offset fn_get_block");
_Static_assert(offsetof(XbFfmBridgeTable, fn_set_block) == 56u, "offset fn_set_block");
_Static_assert(offsetof(XbFfmBridgeTable, fn_send_packet) == 64u, "offset fn_send_packet");
_Static_assert(offsetof(XbFfmBridgeTable, fn_broadcast_packet) == 72u, "offset fn_broadcast_packet");
_Static_assert(offsetof(XbFfmBridgeTable, fn_call_json) == 80u, "offset fn_call_json");
_Static_assert(offsetof(XbFfmBridgeTable, fn_world_query) == 88u, "offset fn_world_query");
_Static_assert(offsetof(XbFfmBridgeTable, fn_entity_query) == 96u, "offset fn_entity_query");
_Static_assert(offsetof(XbFfmBridgeTable, fn_flush_ring) == 104u, "offset fn_flush_ring");
_Static_assert(offsetof(XbFfmBridgeTable, fn_overflow_len) == 112u, "offset fn_overflow_len");
_Static_assert(offsetof(XbFfmBridgeTable, fn_copy_overflow) == 120u, "offset fn_copy_overflow");
_Static_assert(offsetof(XbFfmBridgeTable, fn_bench_set_loopback) == 128u, "offset fn_bench_set_loopback");
_Static_assert(offsetof(XbFfmBridgeTable, fn_bench_stats) == 136u, "offset fn_bench_stats");
_Static_assert(offsetof(XbFfmBridgeTable, reserved0) == 144u, "offset reserved0");
_Static_assert(offsetof(XbFfmBridgeTable, reserved1) == 152u, "offset reserved1");

/* Exported FFM entry points (defined in c_shim/jni_shim.c). */
const XbFfmBridgeTable *xb_ffm_get_table(void);

int32_t xb_ffm_get_block(
    const uint8_t *world, uint32_t wlen, int32_t x, int32_t y, int32_t z, uint32_t if_loaded);

int32_t xb_ffm_set_block(
    const uint8_t *world, uint32_t wlen, int32_t x, int32_t y, int32_t z, int32_t state_id, int32_t flags);

int32_t xb_ffm_send_packet(
    int32_t eid, int32_t packet_id, const uint8_t *body, uint32_t body_len);

int32_t xb_ffm_broadcast_packet(
    const uint8_t *world, uint32_t wlen, int32_t packet_id, const uint8_t *body, uint32_t body_len);

int32_t xb_ffm_call_json(uint32_t req_len);

int32_t xb_ffm_world_query(
    uint32_t sub_op,
    const uint8_t *world,
    uint32_t wlen,
    int32_t a,
    int32_t b,
    int32_t c,
    const uint8_t *extra,
    uint32_t extra_len);

int32_t xb_ffm_entity_query(
    uint32_t sub_op,
    int32_t eid,
    int32_t arg1,
    const uint8_t *extra,
    uint32_t extra_len);

int32_t xb_ffm_flush_ring(uint32_t record_count, uint32_t total_bytes);

uint64_t xb_ffm_overflow_len(void);

uint64_t xb_ffm_copy_overflow(uint8_t *dst, uint64_t cap);

int32_t xb_ffm_bench_set_loopback(int32_t enabled);

uint64_t xb_ffm_bench_stats(uint32_t reset);

#ifdef __cplusplus
}
#endif

#endif /* XB_FFM_ABI_H */
