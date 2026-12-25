/* SPDX-License-Identifier: GPL-3.0-only
 * xbeichen-paper-bridge — C shim for the BeichenMC native addon ABI and the
 * embedded headless Paper JVM (dynamic libjvm loading + JNI plumbing).
 *
 * This thin C shim pairs with the Blood module `pkg/xb_paper_bridge/jvm.blood`.
 * The shim:
 *   - exposes the `beichen-native-abi` AddonVtable (104 bytes) and forwards
 *     callbacks to Blood `@c_fn("pb_vtable_*")` implementations;
 *   - provides the host-call bridge (thread-local 8-deep response stack) and
 *     the thread-local active host scope used by synchronous callbacks;
 *   - dlopens `libjvm.so` with RTLD_NOW|RTLD_GLOBAL (never dlclosed), reuses an
 *     existing VM when present or calls JNI_CreateJavaVM, attaches the tick
 *     thread permanently, registers the 7 NativeHost native methods
 *     (including JDK 25 FFM dispatch table bootstrap), and
 *     resolves the 8 PaperBridgeEntrypoint static methods.
 */
#include "jni_abi.h"
#include "ffm_abi.h"

#include <dlfcn.h>
#include <stdarg.h>
#include <stdatomic.h>
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

/* ------------------------------------------------------------------------- */
/* Blood @c_fn vtable callbacks (implemented in pkg/xb_paper_bridge/lib.blood) */
/* ------------------------------------------------------------------------- */

extern int32_t pb_vtable_on_enable(
    uint64_t addon_ctx, uint64_t host_ctx, uint64_t host_call);

extern void pb_vtable_on_disable(
    uint64_t addon_ctx, uint64_t host_ctx, uint64_t host_call);

extern void pb_vtable_on_tick(
    uint64_t addon_ctx, uint64_t host_ctx, uint64_t host_call, uint64_t tick);

extern int32_t pb_vtable_on_event(
    uint64_t addon_ctx,
    uint64_t host_ctx,
    uint64_t host_call,
    uint32_t kind,
    const uint8_t *payload,
    size_t len,
    uint64_t resp_cb,
    uint64_t resp_ctx);

extern int32_t pb_vtable_on_command(
    uint64_t addon_ctx,
    uint64_t host_ctx,
    uint64_t host_call,
    const uint8_t *req,
    size_t len,
    uint64_t resp_cb,
    uint64_t resp_ctx);

extern int32_t pb_vtable_on_tab_complete(
    uint64_t addon_ctx,
    uint64_t host_ctx,
    uint64_t host_call,
    const uint8_t *req,
    size_t len,
    uint64_t resp_cb,
    uint64_t resp_ctx);

extern uint64_t pb_vtable_listened_events(uint64_t addon_ctx);

extern uint8_t pb_vtable_owns_command(
    uint64_t addon_ctx, const uint8_t *label, size_t len);

extern void pb_vtable_destroy(uint64_t addon_ctx);

/* ------------------------------------------------------------------------- */
/* Blood @c_fn JNI callbacks (implemented in pkg/xb_paper_bridge/jvm.blood)    */
/* ------------------------------------------------------------------------- */

extern int32_t pb_jni_call_json(const uint8_t *req, size_t len);

extern uint8_t pb_jni_send_raw_packet(
    int32_t eid, int32_t packet_id, const uint8_t *body, size_t len);

extern uint8_t pb_jni_broadcast_raw_packet(
    const uint8_t *world,
    size_t wlen,
    int32_t packet_id,
    const uint8_t *body,
    size_t len);

extern int32_t pb_jni_get_block_state_id(
    const uint8_t *world, size_t wlen, int32_t x, int32_t y, int32_t z);

extern int32_t pb_jni_get_block_state_id_if_loaded(
    const uint8_t *world, size_t wlen, int32_t x, int32_t y, int32_t z);

extern uint8_t pb_jni_set_block_state_id(
    const uint8_t *world,
    size_t wlen,
    int32_t x,
    int32_t y,
    int32_t z,
    int32_t state_id,
    int32_t flags);

/* ------------------------------------------------------------------------- */
/* C-ABI AddonVtable contract (matches beichen-native-abi, 104 bytes)         */
/* ------------------------------------------------------------------------- */

typedef void (*WriteBytesFn)(void *ctx, const uint8_t *data, size_t len);

typedef int32_t (*HostCallFn)(
    void *host_ctx,
    uint32_t op,
    const uint8_t *req_ptr,
    size_t req_len,
    WriteBytesFn resp_cb,
    void *resp_ctx);

typedef struct HostHandle {
    void *ctx;
    HostCallFn call;
} HostHandle;

typedef struct AddonVtable {
    uint32_t abi_version;
    void *addon_ctx;
    const uint8_t *name_ptr;
    size_t name_len;
    int32_t (*on_enable)(void *ctx, HostHandle host);
    void (*on_disable)(void *ctx, HostHandle host);
    void (*on_tick)(void *ctx, HostHandle host, uint64_t tick);
    int32_t (*on_event)(
        void *ctx,
        HostHandle host,
        uint32_t kind,
        const uint8_t *payload_ptr,
        size_t payload_len,
        WriteBytesFn resp_cb,
        void *resp_ctx);
    int32_t (*on_command)(
        void *ctx,
        HostHandle host,
        const uint8_t *req_ptr,
        size_t req_len,
        WriteBytesFn resp_cb,
        void *resp_ctx);
    int32_t (*on_tab_complete)(
        void *ctx,
        HostHandle host,
        const uint8_t *req_ptr,
        size_t req_len,
        WriteBytesFn resp_cb,
        void *resp_ctx);
    uint64_t (*listened_events)(void *ctx);
    bool (*owns_command)(void *ctx, const uint8_t *label_ptr, size_t label_len);
    void (*destroy)(void *ctx);
} AddonVtable;

_Static_assert(sizeof(HostHandle) == 16, "HostHandle must be 16 bytes");
_Static_assert(sizeof(AddonVtable) == 104, "AddonVtable must be 104 bytes");

static inline uint64_t pb_ptr_u64(const void *p) {
    return (uint64_t)(uintptr_t)p;
}

static inline uint64_t pb_fn_u64(HostCallFn f) {
    return (uint64_t)(uintptr_t)f;
}

static inline uint64_t pb_write_fn_u64(WriteBytesFn f) {
    return (uint64_t)(uintptr_t)f;
}

/* ------------------------------------------------------------------------- */
/* Static C vtable wrappers unpacking HostHandle by value                     */
/* ------------------------------------------------------------------------- */

static int32_t c_on_enable(void *addon_ctx, HostHandle host) {
    return pb_vtable_on_enable(
        pb_ptr_u64(addon_ctx), pb_ptr_u64(host.ctx), pb_fn_u64(host.call));
}

static void c_on_disable(void *addon_ctx, HostHandle host) {
    pb_vtable_on_disable(
        pb_ptr_u64(addon_ctx), pb_ptr_u64(host.ctx), pb_fn_u64(host.call));
}

static void c_on_tick(void *addon_ctx, HostHandle host, uint64_t tick) {
    pb_vtable_on_tick(
        pb_ptr_u64(addon_ctx), pb_ptr_u64(host.ctx), pb_fn_u64(host.call), tick);
}

static int32_t c_on_event(
    void *addon_ctx,
    HostHandle host,
    uint32_t kind,
    const uint8_t *payload,
    size_t len,
    WriteBytesFn resp_cb,
    void *resp_ctx) {
    return pb_vtable_on_event(
        pb_ptr_u64(addon_ctx),
        pb_ptr_u64(host.ctx),
        pb_fn_u64(host.call),
        kind,
        payload,
        len,
        pb_write_fn_u64(resp_cb),
        pb_ptr_u64(resp_ctx));
}

static int32_t c_on_command(
    void *addon_ctx,
    HostHandle host,
    const uint8_t *req,
    size_t len,
    WriteBytesFn resp_cb,
    void *resp_ctx) {
    return pb_vtable_on_command(
        pb_ptr_u64(addon_ctx),
        pb_ptr_u64(host.ctx),
        pb_fn_u64(host.call),
        req,
        len,
        pb_write_fn_u64(resp_cb),
        pb_ptr_u64(resp_ctx));
}

static int32_t c_on_tab_complete(
    void *addon_ctx,
    HostHandle host,
    const uint8_t *req,
    size_t len,
    WriteBytesFn resp_cb,
    void *resp_ctx) {
    return pb_vtable_on_tab_complete(
        pb_ptr_u64(addon_ctx),
        pb_ptr_u64(host.ctx),
        pb_fn_u64(host.call),
        req,
        len,
        pb_write_fn_u64(resp_cb),
        pb_ptr_u64(resp_ctx));
}

static uint64_t c_listened_events(void *addon_ctx) {
    return pb_vtable_listened_events(pb_ptr_u64(addon_ctx));
}

static bool c_owns_command(void *addon_ctx, const uint8_t *label, size_t len) {
    return pb_vtable_owns_command(pb_ptr_u64(addon_ctx), label, len) != 0u;
}

static void c_destroy(void *addon_ctx) {
    pb_vtable_destroy(pb_ptr_u64(addon_ctx));
}

static const uint8_t PB_ADDON_NAME[12] = {
    'p', 'a', 'p', 'e', 'r', '-', 'b', 'r', 'i', 'd', 'g', 'e'};

void pb_fill_vtable(uint64_t out_vtable_ptr, uint64_t addon_ctx) {
    if (out_vtable_ptr == 0u) {
        return;
    }
    AddonVtable *vt = (AddonVtable *)(uintptr_t)out_vtable_ptr;
    vt->abi_version = 1u;
    vt->addon_ctx = (void *)(uintptr_t)addon_ctx;
    vt->name_ptr = PB_ADDON_NAME;
    vt->name_len = 12u;
    vt->on_enable = c_on_enable;
    vt->on_disable = c_on_disable;
    vt->on_tick = c_on_tick;
    vt->on_event = c_on_event;
    vt->on_command = c_on_command;
    vt->on_tab_complete = c_on_tab_complete;
    vt->listened_events = c_listened_events;
    vt->owns_command = c_owns_command;
    vt->destroy = c_destroy;
}

/* ------------------------------------------------------------------------- */
/* Growable byte buffers + thread-local state                                 */
/* ------------------------------------------------------------------------- */

typedef struct PbByteBuf {
    uint8_t *data;
    size_t len;
    size_t cap;
} PbByteBuf;

#define PB_HOST_RESP_STACK_DEPTH 8u
#define PB_ERROR_MAX 1024u

typedef struct PbHostRespTls {
    PbByteBuf frames[PB_HOST_RESP_STACK_DEPTH];
    size_t depth;
    size_t current;
} PbHostRespTls;

static _Thread_local PbHostRespTls g_host_resp;
static _Thread_local PbByteBuf g_native_resp;
static _Thread_local PbByteBuf g_jni_result;
static _Thread_local char g_last_error[PB_ERROR_MAX];
static _Thread_local uint64_t g_scope_ctx;
static _Thread_local uint64_t g_scope_call;
static _Atomic uint64_t g_via_box;

static int pb_buf_reserve(PbByteBuf *b, size_t need) {
    if (need <= b->cap) {
        return 1;
    }
    size_t ncap = b->cap != 0u ? b->cap : 64u;
    while (ncap < need) {
        if (ncap > (SIZE_MAX / 2u)) {
            ncap = need;
            break;
        }
        ncap *= 2u;
    }
    uint8_t *nb = (uint8_t *)realloc(b->data, ncap);
    if (!nb) {
        return 0;
    }
    b->data = nb;
    b->cap = ncap;
    return 1;
}

static int pb_buf_assign(PbByteBuf *b, const uint8_t *data, size_t len) {
    if (!b) {
        return 0;
    }
    if (len == 0u || data == NULL) {
        b->len = 0u;
        return 1;
    }
    if (!pb_buf_reserve(b, len)) {
        b->len = 0u;
        return 0;
    }
    memcpy(b->data, data, len);
    b->len = len;
    return 1;
}

static int pb_buf_append(PbByteBuf *b, const uint8_t *data, size_t len) {
    if (!b) {
        return 0;
    }
    if (len == 0u || data == NULL) {
        return 1;
    }
    if (b->len > SIZE_MAX - len) {
        return 0;
    }
    size_t need = b->len + len;
    if (!pb_buf_reserve(b, need)) {
        return 0;
    }
    memcpy(b->data + b->len, data, len);
    b->len = need;
    return 1;
}

/* ------------------------------------------------------------------------- */
/* Host call bridge: 8-deep thread-local response buffer stack                */
/* ------------------------------------------------------------------------- */

static void pb_host_write_cb(void *ctx, const uint8_t *data, size_t len) {
    PbByteBuf *b = (PbByteBuf *)ctx;
    if (!b || (!data && len > 0u)) {
        return;
    }
    (void)pb_buf_append(b, data, len);
}

static const uint8_t PB_EMPTY_BYTE[1] = {0u};

int32_t pb_host_call_raw(
    uint64_t host_call_fn,
    uint64_t host_ctx,
    uint32_t op,
    const uint8_t *req,
    size_t req_len) {
    if (host_call_fn == 0u) {
        return -1;
    }
    if (g_host_resp.depth >= PB_HOST_RESP_STACK_DEPTH) {
        return -1;
    }
    if (!req) {
        req = PB_EMPTY_BYTE;
        req_len = 0u;
    }
    size_t idx = g_host_resp.depth;
    PbByteBuf *frame = &g_host_resp.frames[idx];
    frame->len = 0u;
    g_host_resp.depth = idx + 1u;

    HostCallFn call = (HostCallFn)(uintptr_t)host_call_fn;
    int32_t rc = call(
        (void *)(uintptr_t)host_ctx, op, req, req_len, pb_host_write_cb, frame);

    g_host_resp.depth = idx;
    g_host_resp.current = idx;
    return rc;
}

uint64_t pb_host_resp_len(void) {
    size_t idx = g_host_resp.current;
    if (idx >= PB_HOST_RESP_STACK_DEPTH) {
        return 0u;
    }
    return (uint64_t)g_host_resp.frames[idx].len;
}

uint64_t pb_host_copy_resp(uint8_t *out, size_t len) {
    size_t idx = g_host_resp.current;
    if (idx >= PB_HOST_RESP_STACK_DEPTH || !out || len == 0u) {
        return 0u;
    }
    PbByteBuf *b = &g_host_resp.frames[idx];
    size_t n = b->len < len ? b->len : len;
    if (n > 0u && b->data != NULL) {
        memcpy(out, b->data, n);
    }
    return (uint64_t)n;
}

void pb_host_scope_set(uint64_t host_ctx, uint64_t host_call) {
    g_scope_ctx = host_ctx;
    g_scope_call = host_call;
}

uint64_t pb_host_scope_ctx(void) {
    return g_scope_ctx;
}

uint64_t pb_host_scope_call(void) {
    return g_scope_call;
}

void xb_jni_set_via_box(uint64_t box_id) {
    atomic_store_explicit(&g_via_box, box_id, memory_order_seq_cst);
}

uint64_t xb_jni_get_via_box(void) {
    return atomic_load_explicit(&g_via_box, memory_order_seq_cst);
}

void pb_emit_bytes(
    uint64_t resp_cb, uint64_t resp_ctx, const uint8_t *data, size_t len) {
    if (resp_cb == 0u || (data == NULL && len > 0u)) {
        return;
    }
    WriteBytesFn f = (WriteBytesFn)(uintptr_t)resp_cb;
    f((void *)(uintptr_t)resp_ctx, data, len);
}

/* ------------------------------------------------------------------------- */
/* JNI error / result / native-response thread-local buffers                  */
/* ------------------------------------------------------------------------- */

static void xb_jni_set_error(const char *msg) {
    if (!msg || msg[0] == '\0') {
        msg = "unknown JNI error";
    }
    snprintf(g_last_error, sizeof(g_last_error), "%s", msg);
}

static void xb_jni_set_error_fmt(const char *fmt, ...) {
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(g_last_error, sizeof(g_last_error), fmt, ap);
    va_end(ap);
    if (g_last_error[0] == '\0') {
        snprintf(g_last_error, sizeof(g_last_error), "unknown JNI error");
    }
}

uint64_t xb_jni_last_error(uint8_t *out, size_t len) {
    if (!out || len == 0u) {
        return 0u;
    }
    size_t n = strlen(g_last_error);
    if (n > len) {
        n = len;
    }
    if (n > 0u) {
        memcpy(out, g_last_error, n);
    }
    return (uint64_t)n;
}

void xb_jni_set_native_resp(const uint8_t *data, size_t len) {
    (void)pb_buf_assign(&g_native_resp, data, len);
}

static const uint8_t *xb_native_resp_view(size_t *out_len) {
    if (out_len) {
        *out_len = g_native_resp.len;
    }
    return g_native_resp.data;
}

static void xb_native_resp_clear(void) {
    g_native_resp.len = 0u;
}

uint64_t xb_jni_result_len(void) {
    return (uint64_t)g_jni_result.len;
}

uint64_t xb_jni_copy_result(uint8_t *out, size_t len) {
    if (!out || len == 0u) {
        return 0u;
    }
    size_t n = g_jni_result.len < len ? g_jni_result.len : len;
    if (n > 0u && g_jni_result.data != NULL) {
        memcpy(out, g_jni_result.data, n);
    }
    return (uint64_t)n;
}

/* ------------------------------------------------------------------------- */
/* JNI helpers                                                                */
/* ------------------------------------------------------------------------- */

static bool xb_jni_has_exception(JNIEnv *env) {
    if (!env) {
        return false;
    }
    return XB_JNI_FN(env, XB_JNI_IDX_EXCEPTION_CHECK, xb_jni_ExceptionCheck_t)(
               env) == JNI_TRUE;
}

static void xb_jni_describe_clear(JNIEnv *env) {
    if (!env || !xb_jni_has_exception(env)) {
        return;
    }
    XB_JNI_FN(env, XB_JNI_IDX_EXCEPTION_DESCRIBE, xb_jni_ExceptionDescribe_t)(env);
    XB_JNI_FN(env, XB_JNI_IDX_EXCEPTION_CLEAR, xb_jni_ExceptionClear_t)(env);
}

static void xb_jni_capture_exception(JNIEnv *env, const char *method) {
    xb_jni_describe_clear(env);
    xb_jni_set_error_fmt("%s: JNI exception", method ? method : "jni");
}

static jstring xb_jni_new_string(JNIEnv *env, const char *s) {
    jstring js = XB_JNI_FN(env, XB_JNI_IDX_NEW_STRING_UTF, xb_jni_NewStringUTF_t)(
        env, s ? s : "");
    if (!js || xb_jni_has_exception(env)) {
        xb_jni_describe_clear(env);
        xb_jni_set_error("NewStringUTF failed");
        return NULL;
    }
    return js;
}

/* Reads a jbyteArray into a malloc'd buffer (NULL + len 0 for null/empty). */
static uint8_t *xb_jni_read_byte_array(
    JNIEnv *env, jbyteArray arr, size_t *out_len) {
    *out_len = 0u;
    if (arr == NULL) {
        return NULL;
    }
    jsize n = XB_JNI_FN(env, XB_JNI_IDX_GET_ARRAY_LENGTH, xb_jni_GetArrayLength_t)(
        env, (jarray)arr);
    if (n < 0 || xb_jni_has_exception(env)) {
        xb_jni_describe_clear(env);
        return NULL;
    }
    if (n == 0) {
        return NULL;
    }
    uint8_t *buf = (uint8_t *)malloc((size_t)n);
    if (!buf) {
        xb_jni_set_error("out of memory reading byte array");
        return NULL;
    }
    XB_JNI_FN(env, XB_JNI_IDX_GET_BYTE_ARRAY_REGION, xb_jni_GetByteArrayRegion_t)(
        env, arr, 0, n, (jbyte *)buf);
    if (xb_jni_has_exception(env)) {
        xb_jni_describe_clear(env);
        free(buf);
        return NULL;
    }
    *out_len = (size_t)n;
    return buf;
}

static jbyteArray xb_jni_make_byte_array(
    JNIEnv *env, const uint8_t *data, size_t len) {
    if (len > 0x7fffffffu) {
        xb_jni_set_error("byte array too large");
        return NULL;
    }
    jbyteArray arr = XB_JNI_FN(env, XB_JNI_IDX_NEW_BYTE_ARRAY, xb_jni_NewByteArray_t)(
        env, (jsize)len);
    if (!arr || xb_jni_has_exception(env)) {
        xb_jni_describe_clear(env);
        xb_jni_set_error("NewByteArray failed");
        return NULL;
    }
    if (len > 0u && data != NULL) {
        XB_JNI_FN(env, XB_JNI_IDX_SET_BYTE_ARRAY_REGION, xb_jni_SetByteArrayRegion_t)(
            env, arr, 0, (jsize)len, (const jbyte *)data);
        if (xb_jni_has_exception(env)) {
            xb_jni_describe_clear(env);
            xb_jni_set_error("SetByteArrayRegion failed");
            return NULL;
        }
    }
    return arr;
}

/* ------------------------------------------------------------------------- */
/* NativeHost native method trampolines (Java -> Blood @c_fn)                 */
/* ------------------------------------------------------------------------- */

static jbyteArray jni_call_json(JNIEnv *env, jclass cls, jbyteArray req_arr) {
    (void)cls;
    size_t req_len = 0u;
    uint8_t *req = xb_jni_read_byte_array(env, req_arr, &req_len);
    xb_native_resp_clear();
    int32_t rc = pb_jni_call_json(req, req_len);
    free(req);
    if (rc != 0) {
        return NULL;
    }
    size_t resp_len = 0u;
    const uint8_t *resp = xb_native_resp_view(&resp_len);
    return xb_jni_make_byte_array(env, resp, resp_len);
}

static jboolean jni_send_raw_packet(
    JNIEnv *env, jclass cls, jint eid, jint packet_id, jbyteArray body_arr) {
    (void)cls;
    size_t body_len = 0u;
    uint8_t *body = xb_jni_read_byte_array(env, body_arr, &body_len);
    uint8_t rc = pb_jni_send_raw_packet(
        (int32_t)eid, (int32_t)packet_id, body, body_len);
    free(body);
    return rc != 0u ? JNI_TRUE : JNI_FALSE;
}

static jboolean jni_broadcast_raw_packet(
    JNIEnv *env,
    jclass cls,
    jstring world,
    jint packet_id,
    jbyteArray body_arr) {
    (void)cls;
    const char *wchars = NULL;
    jsize wlen_s = 0;
    if (world != NULL) {
        wlen_s = XB_JNI_FN(env, XB_JNI_IDX_GET_STRING_UTF_LENGTH,
                           xb_jni_GetStringUTFLength_t)(env, world);
        if (wlen_s < 0 || xb_jni_has_exception(env)) {
            xb_jni_describe_clear(env);
            wlen_s = 0;
        } else {
            wchars = XB_JNI_FN(env, XB_JNI_IDX_GET_STRING_UTF_CHARS,
                               xb_jni_GetStringUTFChars_t)(env, world, NULL);
            if (!wchars || xb_jni_has_exception(env)) {
                xb_jni_describe_clear(env);
                wchars = NULL;
                wlen_s = 0;
            }
        }
    }
    size_t body_len = 0u;
    uint8_t *body = xb_jni_read_byte_array(env, body_arr, &body_len);
    size_t wlen = wlen_s > 0 ? (size_t)wlen_s : 0u;
    uint8_t rc = pb_jni_broadcast_raw_packet(
        (const uint8_t *)wchars, wlen, (int32_t)packet_id, body, body_len);
    free(body);
    if (wchars != NULL) {
        XB_JNI_FN(env, XB_JNI_IDX_RELEASE_STRING_UTF_CHARS,
                  xb_jni_ReleaseStringUTFChars_t)(env, world, wchars);
    }
    return rc != 0u ? JNI_TRUE : JNI_FALSE;
}

static jint jni_get_block_state_id(
    JNIEnv *env, jclass cls, jstring world, jint x, jint y, jint z) {
    (void)cls;
    if (world == NULL) {
        return -1;
    }
    jsize wlen_s = XB_JNI_FN(env, XB_JNI_IDX_GET_STRING_UTF_LENGTH,
                             xb_jni_GetStringUTFLength_t)(env, world);
    if (wlen_s < 0 || xb_jni_has_exception(env)) {
        xb_jni_describe_clear(env);
        return -1;
    }
    const char *wchars = XB_JNI_FN(env, XB_JNI_IDX_GET_STRING_UTF_CHARS,
                                   xb_jni_GetStringUTFChars_t)(env, world, NULL);
    if (!wchars || xb_jni_has_exception(env)) {
        xb_jni_describe_clear(env);
        return -1;
    }
    jint rc = (jint)pb_jni_get_block_state_id(
        (const uint8_t *)wchars, (size_t)wlen_s, (int32_t)x, (int32_t)y,
        (int32_t)z);
    XB_JNI_FN(env, XB_JNI_IDX_RELEASE_STRING_UTF_CHARS,
              xb_jni_ReleaseStringUTFChars_t)(env, world, wchars);
    return rc;
}

static jint jni_get_block_state_id_if_loaded(
    JNIEnv *env, jclass cls, jstring world, jint x, jint y, jint z) {
    (void)cls;
    if (world == NULL) {
        return -1;
    }
    jsize wlen_s = XB_JNI_FN(env, XB_JNI_IDX_GET_STRING_UTF_LENGTH,
                             xb_jni_GetStringUTFLength_t)(env, world);
    if (wlen_s < 0 || xb_jni_has_exception(env)) {
        xb_jni_describe_clear(env);
        return -1;
    }
    const char *wchars = XB_JNI_FN(env, XB_JNI_IDX_GET_STRING_UTF_CHARS,
                                   xb_jni_GetStringUTFChars_t)(env, world, NULL);
    if (!wchars || xb_jni_has_exception(env)) {
        xb_jni_describe_clear(env);
        return -1;
    }
    jint rc = (jint)pb_jni_get_block_state_id_if_loaded(
        (const uint8_t *)wchars, (size_t)wlen_s, (int32_t)x, (int32_t)y,
        (int32_t)z);
    XB_JNI_FN(env, XB_JNI_IDX_RELEASE_STRING_UTF_CHARS,
              xb_jni_ReleaseStringUTFChars_t)(env, world, wchars);
    return rc;
}

static jboolean jni_set_block_state_id(
    JNIEnv *env,
    jclass cls,
    jstring world,
    jint x,
    jint y,
    jint z,
    jint state_id,
    jint flags) {
    (void)cls;
    if (world == NULL || state_id < 0) {
        return JNI_FALSE;
    }
    jsize wlen_s = XB_JNI_FN(env, XB_JNI_IDX_GET_STRING_UTF_LENGTH,
                             xb_jni_GetStringUTFLength_t)(env, world);
    if (wlen_s < 0 || xb_jni_has_exception(env)) {
        xb_jni_describe_clear(env);
        return JNI_FALSE;
    }
    const char *wchars = XB_JNI_FN(env, XB_JNI_IDX_GET_STRING_UTF_CHARS,
                                   xb_jni_GetStringUTFChars_t)(env, world, NULL);
    if (!wchars || xb_jni_has_exception(env)) {
        xb_jni_describe_clear(env);
        return JNI_FALSE;
    }
    uint8_t rc = pb_jni_set_block_state_id(
        (const uint8_t *)wchars, (size_t)wlen_s, (int32_t)x, (int32_t)y,
        (int32_t)z, (int32_t)state_id, (int32_t)flags);
    XB_JNI_FN(env, XB_JNI_IDX_RELEASE_STRING_UTF_CHARS,
              xb_jni_ReleaseStringUTFChars_t)(env, world, wchars);
    return rc != 0u ? JNI_TRUE : JNI_FALSE;
}

static bool xb_ffm_ensure_init(void);
const XbFfmBridgeTable *xb_c_ffm_get_table(void);
int32_t xb_c_ffm_get_block(const uint8_t *world, uint32_t wlen, int32_t x, int32_t y, int32_t z, uint32_t if_loaded);
int32_t xb_c_ffm_set_block(const uint8_t *world, uint32_t wlen, int32_t x, int32_t y, int32_t z, int32_t state_id, int32_t flags);
int32_t xb_c_ffm_send_packet(int32_t eid, int32_t packet_id, const uint8_t *body, uint32_t body_len);
int32_t xb_c_ffm_broadcast_packet(const uint8_t *world, uint32_t wlen, int32_t packet_id, const uint8_t *body, uint32_t body_len);
int32_t xb_c_ffm_call_json(uint32_t req_len);
int32_t xb_c_ffm_world_query(uint32_t sub_op, const uint8_t *world, uint32_t wlen, int32_t a, int32_t b, int32_t c, const uint8_t *extra, uint32_t extra_len);
int32_t xb_c_ffm_entity_query(uint32_t sub_op, int32_t eid, int32_t arg1, const uint8_t *extra, uint32_t extra_len);
int32_t xb_c_ffm_flush_ring(uint32_t record_count, uint32_t total_bytes);
uint64_t xb_c_ffm_overflow_len(void);
uint64_t xb_c_ffm_copy_overflow(uint8_t *dst, uint64_t cap);
int32_t xb_c_ffm_bench_set_loopback(int32_t enabled);
uint64_t xb_c_ffm_bench_stats(uint32_t reset);

static jlong jni_get_ffm_table_address(JNIEnv *env, jclass cls) {
    (void)env;
    (void)cls;
    return (jlong)(uintptr_t)xb_c_ffm_get_table();
}

static bool xb_register_native_host_methods(JNIEnv *env, bool allow_missing) {
    jclass native_host = XB_JNI_FN(env, XB_JNI_IDX_FIND_CLASS, xb_jni_FindClass_t)(
        env, "org/beichenmc/paperbridge/NativeHost");
    if (!native_host || xb_jni_has_exception(env)) {
        if (allow_missing) {
            if (xb_jni_has_exception(env)) {
                XB_JNI_FN(env, XB_JNI_IDX_EXCEPTION_CLEAR, xb_jni_ExceptionClear_t)(env);
            }
            return true;
        }
        xb_jni_capture_exception(env, "FindClass NativeHost");
        return false;
    }
    JNINativeMethod methods[7];
    memset(methods, 0, sizeof(methods));
    methods[0].name = (char *)"callJson";
    methods[0].signature = (char *)"([B)[B";
    methods[0].fnPtr = (void *)(uintptr_t)jni_call_json;
    methods[1].name = (char *)"sendRawPacket";
    methods[1].signature = (char *)"(II[B)Z";
    methods[1].fnPtr = (void *)(uintptr_t)jni_send_raw_packet;
    methods[2].name = (char *)"broadcastRawPacket";
    methods[2].signature = (char *)"(Ljava/lang/String;I[B)Z";
    methods[2].fnPtr = (void *)(uintptr_t)jni_broadcast_raw_packet;
    methods[3].name = (char *)"getBlockStateId";
    methods[3].signature = (char *)"(Ljava/lang/String;III)I";
    methods[3].fnPtr = (void *)(uintptr_t)jni_get_block_state_id;
    methods[4].name = (char *)"getBlockStateIdIfLoaded";
    methods[4].signature = (char *)"(Ljava/lang/String;III)I";
    methods[4].fnPtr = (void *)(uintptr_t)jni_get_block_state_id_if_loaded;
    methods[5].name = (char *)"setBlockStateId";
    methods[5].signature = (char *)"(Ljava/lang/String;IIIII)Z";
    methods[5].fnPtr = (void *)(uintptr_t)jni_set_block_state_id;
    methods[6].name = (char *)"getFfmTableAddress";
    methods[6].signature = (char *)"()J";
    methods[6].fnPtr = (void *)(uintptr_t)jni_get_ffm_table_address;

    jint rrc = XB_JNI_FN(env, XB_JNI_IDX_REGISTER_NATIVES,
                         xb_jni_RegisterNatives_t)(
        env, native_host, methods, 7);
    if (rrc != 0 || xb_jni_has_exception(env)) {
        if (allow_missing) {
            if (xb_jni_has_exception(env)) {
                XB_JNI_FN(env, XB_JNI_IDX_EXCEPTION_CLEAR, xb_jni_ExceptionClear_t)(env);
            }
            XB_JNI_FN(env, XB_JNI_IDX_DELETE_LOCAL_REF, xb_jni_DeleteLocalRef_t)(
                env, native_host);
            return true;
        }
        xb_jni_capture_exception(env, "RegisterNatives NativeHost");
        XB_JNI_FN(env, XB_JNI_IDX_DELETE_LOCAL_REF, xb_jni_DeleteLocalRef_t)(
            env, native_host);
        return false;
    }
    XB_JNI_FN(env, XB_JNI_IDX_DELETE_LOCAL_REF, xb_jni_DeleteLocalRef_t)(
        env, native_host);
    return true;
}

jint xb_c_jni_onload(uint64_t vm_raw, uint64_t reserved_raw) {
    JavaVM *vm = (JavaVM *)(uintptr_t)vm_raw;
    (void)reserved_raw;
    if (vm == NULL) {
        return JNI_ERR;
    }
    void *env_raw = NULL;
    jint rc = (*vm)->GetEnv((void *)vm, &env_raw, JNI_VERSION_21);
    if (rc != JNI_OK || env_raw == NULL) {
        return JNI_VERSION_21;
    }
    (void)xb_register_native_host_methods((JNIEnv *)env_raw, true);
    return JNI_VERSION_21;
}

/* ------------------------------------------------------------------------- */
/* JVM handle + startup                                                       */
/* ------------------------------------------------------------------------- */

typedef struct XbJvmHandle {
    JavaVM *vm;
    jobject entrypoint;
    void *libjvm;
    jmethodID m_initialize;
    jmethodID m_on_tick;
    jmethodID m_on_event;
    jmethodID m_on_command;
    jmethodID m_on_tab_complete;
    jmethodID m_listened_events_mask;
    jmethodID m_owns_command;
    jmethodID m_shutdown;
} XbJvmHandle;

/* C JNI holds a `JavaVM *` (pointer to a `JavaVM` interface pointer), matching
 * the standard `JavaVM **` out-parameters of JNI_GetCreatedJavaVMs and
 * JNI_CreateJavaVM. */
typedef jint (*JniGetCreatedJavaVmsFn)(JavaVM **vm_buf, jsize buf_len, jsize *n_vms);
typedef jint (*JniCreateJavaVmFn)(JavaVM **pvm, void **penv, void *args);

static jmethodID xb_jni_get_static_method(
    JNIEnv *env,
    jobject cls,
    const char *name,
    const char *sig,
    const char *what) {
    jmethodID mid = XB_JNI_FN(env, XB_JNI_IDX_GET_STATIC_METHOD_ID,
                              xb_jni_GetStaticMethodID_t)(
        env, (jclass)cls, name, sig);
    if (!mid || xb_jni_has_exception(env)) {
        xb_jni_describe_clear(env);
        xb_jni_set_error_fmt("%s: GetStaticMethodID(%s %s) failed", what, name, sig);
        return NULL;
    }
    return mid;
}

uint64_t xb_jni_start_vm(
    const char *libjvm_path,
    const uint8_t *opts_nul_sep,
    size_t opts_len,
    uint32_t n_opts) {
    xb_jni_set_error("");

    if (!libjvm_path || libjvm_path[0] == '\0') {
        xb_jni_set_error("empty libjvm path");
        return 0u;
    }
    if (n_opts > 0u && !opts_nul_sep) {
        xb_jni_set_error("null JVM options buffer");
        return 0u;
    }
    if (n_opts > 4096u) {
        xb_jni_set_error("too many JVM options");
        return 0u;
    }

    dlerror();
    void *lib = dlopen(libjvm_path, RTLD_NOW | RTLD_GLOBAL);
    if (!lib) {
        const char *err = dlerror();
        xb_jni_set_error_fmt(
            "dlopen(%s) failed: %s", libjvm_path, err ? err : "unknown error");
        return 0u;
    }
    /* Never dlclose libjvm.so: HotSpot cannot be unloaded safely. */

    char *opts_copy = NULL;
    JavaVMOption *options = NULL;
    if (n_opts > 0u) {
        opts_copy = (char *)malloc(opts_len + 1u);
        options = (JavaVMOption *)calloc((size_t)n_opts, sizeof(JavaVMOption));
        if (!opts_copy || !options) {
            free(opts_copy);
            free(options);
            xb_jni_set_error("out of memory building JVM options");
            return 0u;
        }
        if (opts_len > 0u) {
            memcpy(opts_copy, opts_nul_sep, opts_len);
        }
        opts_copy[opts_len] = '\0';
        size_t off = 0u;
        for (uint32_t i = 0u; i < n_opts; i++) {
            if (off >= opts_len) {
                free(opts_copy);
                free(options);
                xb_jni_set_error("malformed NUL-separated JVM options buffer");
                return 0u;
            }
            char *s = opts_copy + off;
            options[i].optionString = s;
            options[i].extraInfo = NULL;
            off += strlen(s) + 1u;
        }
    }

    JavaVM *vm = NULL;
    JniGetCreatedJavaVmsFn get_vms = (JniGetCreatedJavaVmsFn)dlsym(
        lib, "JNI_GetCreatedJavaVMs");
    if (get_vms) {
        JavaVM *existing = NULL;
        jsize count = 0;
        jint grc = get_vms(&existing, 1, &count);
        if (grc == JNI_OK && count > 0 && existing != NULL) {
            vm = existing;
        }
    }

    if (vm == NULL) {
        JniCreateJavaVmFn create_vm = (JniCreateJavaVmFn)dlsym(
            lib, "JNI_CreateJavaVM");
        if (!create_vm) {
            const char *err = dlerror();
            xb_jni_set_error_fmt(
                "lookup JNI_CreateJavaVM failed: %s", err ? err : "symbol not found");
            free(opts_copy);
            free(options);
            return 0u;
        }
        JavaVMInitArgs args;
        memset(&args, 0, sizeof(args));
        args.version = JNI_VERSION_21;
        args.nOptions = (jint)n_opts;
        args.options = options;
        args.ignoreUnrecognized = JNI_TRUE;
        void *env_out = NULL;
        jint rc = create_vm(&vm, &env_out, &args);
        if (rc != JNI_OK || vm == NULL) {
            xb_jni_set_error_fmt("JNI_CreateJavaVM failed (rc=%d)", (int)rc);
            free(opts_copy);
            free(options);
            return 0u;
        }
    }
    free(opts_copy);
    free(options);

    void *env_raw = NULL;
    jint arc = (*vm)->AttachCurrentThread((void *)vm, &env_raw, NULL);
    if (arc != JNI_OK || env_raw == NULL) {
        xb_jni_set_error_fmt("AttachCurrentThread failed (rc=%d)", (int)arc);
        return 0u;
    }
    JNIEnv *env = (JNIEnv *)env_raw;

    /* Register all 7 NativeHost native methods (including getFfmTableAddress). */
    if (!xb_register_native_host_methods(env, false)) {
        return 0u;
    }
    if (!xb_ffm_ensure_init()) {
        xb_jni_set_error("out of memory initializing FFM scratch/ring buffers");
        return 0u;
    }

    /* Resolve PaperBridgeEntrypoint and cache the 8 static method IDs. */
    jclass entry_local = XB_JNI_FN(env, XB_JNI_IDX_FIND_CLASS, xb_jni_FindClass_t)(
        env, "org/beichenmc/paperbridge/PaperBridgeEntrypoint");
    if (!entry_local || xb_jni_has_exception(env)) {
        xb_jni_capture_exception(env, "FindClass PaperBridgeEntrypoint");
        return 0u;
    }
    jobject entry_global = XB_JNI_FN(env, XB_JNI_IDX_NEW_GLOBAL_REF,
                                     xb_jni_NewGlobalRef_t)(env, entry_local);
    XB_JNI_FN(env, XB_JNI_IDX_DELETE_LOCAL_REF, xb_jni_DeleteLocalRef_t)(
        env, entry_local);
    if (!entry_global || xb_jni_has_exception(env)) {
        xb_jni_capture_exception(env, "NewGlobalRef PaperBridgeEntrypoint");
        return 0u;
    }

    XbJvmHandle *h = (XbJvmHandle *)calloc(1u, sizeof(XbJvmHandle));
    if (!h) {
        XB_JNI_FN(env, XB_JNI_IDX_DELETE_GLOBAL_REF, xb_jni_DeleteGlobalRef_t)(
            env, entry_global);
        xb_jni_set_error("out of memory allocating JVM handle");
        return 0u;
    }
    h->vm = vm;
    h->entrypoint = entry_global;
    h->libjvm = lib;

    h->m_initialize = xb_jni_get_static_method(
        env, entry_global, "initialize",
        "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)I",
        "PaperBridgeEntrypoint.initialize");
    h->m_on_tick = xb_jni_get_static_method(
        env, entry_global, "onTick", "(J)V", "PaperBridgeEntrypoint.onTick");
    h->m_on_event = xb_jni_get_static_method(
        env, entry_global, "onEvent", "(I[B)[B", "PaperBridgeEntrypoint.onEvent");
    h->m_on_command = xb_jni_get_static_method(
        env, entry_global, "onCommand", "([B)[B", "PaperBridgeEntrypoint.onCommand");
    h->m_on_tab_complete = xb_jni_get_static_method(
        env, entry_global, "onTabComplete", "([B)[B",
        "PaperBridgeEntrypoint.onTabComplete");
    h->m_listened_events_mask = xb_jni_get_static_method(
        env, entry_global, "listenedEventsMask", "()J",
        "PaperBridgeEntrypoint.listenedEventsMask");
    h->m_owns_command = xb_jni_get_static_method(
        env, entry_global, "ownsCommand", "(Ljava/lang/String;)Z",
        "PaperBridgeEntrypoint.ownsCommand");
    h->m_shutdown = xb_jni_get_static_method(
        env, entry_global, "shutdown", "()V", "PaperBridgeEntrypoint.shutdown");

    if (!h->m_initialize || !h->m_on_tick || !h->m_on_event || !h->m_on_command ||
        !h->m_on_tab_complete || !h->m_listened_events_mask ||
        !h->m_owns_command || !h->m_shutdown) {
        XB_JNI_FN(env, XB_JNI_IDX_DELETE_GLOBAL_REF, xb_jni_DeleteGlobalRef_t)(
            env, entry_global);
        free(h);
        return 0u;
    }
    return (uint64_t)(uintptr_t)h;
}

/* ------------------------------------------------------------------------- */
/* PaperBridgeEntrypoint invokers                                             */
/* ------------------------------------------------------------------------- */

static JNIEnv *xb_jni_get_env(XbJvmHandle *h) {
    if (!h || !h->vm) {
        return NULL;
    }
    void *env_raw = NULL;
    jint rc = (*h->vm)->GetEnv((void *)h->vm, &env_raw, JNI_VERSION_21);
    if (rc == JNI_OK && env_raw != NULL) {
        return (JNIEnv *)env_raw;
    }
    if (rc == JNI_EDETACHED) {
        jint arc = (*h->vm)->AttachCurrentThread((void *)h->vm, &env_raw, NULL);
        if (arc == JNI_OK && env_raw != NULL) {
            return (JNIEnv *)env_raw;
        }
    }
    return NULL;
}

static bool xb_jni_push_frame(JNIEnv *env) {
    jint rc = XB_JNI_FN(env, XB_JNI_IDX_PUSH_LOCAL_FRAME, xb_jni_PushLocalFrame_t)(
        env, 32);
    if (rc != 0 || xb_jni_has_exception(env)) {
        xb_jni_describe_clear(env);
        return false;
    }
    return true;
}

static void xb_jni_pop_frame(JNIEnv *env) {
    (void)XB_JNI_FN(env, XB_JNI_IDX_POP_LOCAL_FRAME, xb_jni_PopLocalFrame_t)(
        env, NULL);
}

/* Copies a non-null jbyteArray result into g_jni_result: 1 ok, 0 null, -1 err. */
static int32_t xb_jni_capture_result(JNIEnv *env, jobject arr, const char *method) {
    if (arr == NULL) {
        g_jni_result.len = 0u;
        return 0;
    }
    jsize n = XB_JNI_FN(env, XB_JNI_IDX_GET_ARRAY_LENGTH, xb_jni_GetArrayLength_t)(
        env, (jarray)arr);
    if (n < 0 || xb_jni_has_exception(env)) {
        xb_jni_capture_exception(env, method);
        g_jni_result.len = 0u;
        return -1;
    }
    if (n == 0) {
        g_jni_result.len = 0u;
        return 1;
    }
    uint8_t *buf = (uint8_t *)malloc((size_t)n);
    if (!buf) {
        xb_jni_set_error_fmt("%s: out of memory reading result", method);
        g_jni_result.len = 0u;
        return -1;
    }
    XB_JNI_FN(env, XB_JNI_IDX_GET_BYTE_ARRAY_REGION, xb_jni_GetByteArrayRegion_t)(
        env, (jbyteArray)arr, 0, n, (jbyte *)buf);
    if (xb_jni_has_exception(env)) {
        xb_jni_capture_exception(env, method);
        free(buf);
        g_jni_result.len = 0u;
        return -1;
    }
    int ok = pb_buf_assign(&g_jni_result, buf, (size_t)n);
    free(buf);
    if (!ok) {
        xb_jni_set_error_fmt("%s: out of memory storing result", method);
        g_jni_result.len = 0u;
        return -1;
    }
    return 1;
}

int32_t xb_jni_initialize(
    uint64_t vm_handle,
    const char *init_json,
    const char *bridge_json,
    const char *cache_dir,
    const char *plugins_dir) {
    xb_jni_set_error("");
    XbJvmHandle *h = (XbJvmHandle *)(uintptr_t)vm_handle;
    if (!h || !h->vm || !h->entrypoint || !h->m_initialize) {
        xb_jni_set_error("initialize: invalid JVM handle");
        return -1;
    }
    if (!init_json || !bridge_json || !cache_dir || !plugins_dir) {
        xb_jni_set_error("initialize: null argument");
        return -1;
    }
    JNIEnv *env = xb_jni_get_env(h);
    if (!env) {
        xb_jni_set_error("initialize: unable to attach current thread");
        return -1;
    }
    if (!xb_jni_push_frame(env)) {
        xb_jni_set_error("initialize: PushLocalFrame failed");
        return -1;
    }
    jint res = -1;
    jstring j_init = xb_jni_new_string(env, init_json);
    jstring j_cfg = xb_jni_new_string(env, bridge_json);
    jstring j_cache = xb_jni_new_string(env, cache_dir);
    jstring j_plugins = xb_jni_new_string(env, plugins_dir);
    if (j_init && j_cfg && j_cache && j_plugins) {
        res = XB_JNI_FN(env, XB_JNI_IDX_CALL_STATIC_INT_METHOD,
                        xb_jni_CallStaticIntMethod_t)(
            env, (jclass)h->entrypoint, h->m_initialize, j_init, j_cfg, j_cache,
            j_plugins);
        if (xb_jni_has_exception(env)) {
            xb_jni_capture_exception(env, "initialize");
            res = -1;
        } else if (res != 0) {
            xb_jni_set_error_fmt(
                "PaperBridgeEntrypoint.initialize returned %d", (int)res);
            res = -1;
        }
    } else {
        res = -1;
    }
    xb_jni_pop_frame(env);
    return (int32_t)res;
}

int32_t xb_jni_on_tick(uint64_t vm_handle, int64_t tick) {
    xb_jni_set_error("");
    XbJvmHandle *h = (XbJvmHandle *)(uintptr_t)vm_handle;
    if (!h || !h->vm || !h->entrypoint || !h->m_on_tick) {
        xb_jni_set_error("onTick: invalid JVM handle");
        return -1;
    }
    JNIEnv *env = xb_jni_get_env(h);
    if (!env) {
        xb_jni_set_error("onTick: unable to attach current thread");
        return -1;
    }
    if (!xb_jni_push_frame(env)) {
        xb_jni_set_error("onTick: PushLocalFrame failed");
        return -1;
    }
    XB_JNI_FN(env, XB_JNI_IDX_CALL_STATIC_VOID_METHOD,
              xb_jni_CallStaticVoidMethod_t)(
        env, (jclass)h->entrypoint, h->m_on_tick, (jlong)tick);
    int32_t rc = 0;
    if (xb_jni_has_exception(env)) {
        xb_jni_capture_exception(env, "onTick");
        rc = -1;
    }
    xb_jni_pop_frame(env);
    return rc;
}

int32_t xb_jni_on_event(
    uint64_t vm_handle, int32_t kind, const uint8_t *payload, size_t len) {
    xb_jni_set_error("");
    g_jni_result.len = 0u;
    XbJvmHandle *h = (XbJvmHandle *)(uintptr_t)vm_handle;
    if (!h || !h->vm || !h->entrypoint || !h->m_on_event) {
        xb_jni_set_error("onEvent: invalid JVM handle");
        return -1;
    }
    JNIEnv *env = xb_jni_get_env(h);
    if (!env) {
        xb_jni_set_error("onEvent: unable to attach current thread");
        return -1;
    }
    if (!xb_jni_push_frame(env)) {
        xb_jni_set_error("onEvent: PushLocalFrame failed");
        return -1;
    }
    int32_t out_rc = -1;
    jbyteArray arr = xb_jni_make_byte_array(env, payload, len);
    if (arr != NULL) {
        jobject res = XB_JNI_FN(env, XB_JNI_IDX_CALL_STATIC_OBJECT_METHOD,
                                xb_jni_CallStaticObjectMethod_t)(
            env, (jclass)h->entrypoint, h->m_on_event, (jint)kind, arr);
        if (xb_jni_has_exception(env)) {
            xb_jni_capture_exception(env, "onEvent");
            out_rc = -1;
        } else {
            out_rc = xb_jni_capture_result(env, res, "onEvent");
        }
    }
    xb_jni_pop_frame(env);
    return out_rc;
}

int32_t xb_jni_on_command(
    uint64_t vm_handle, const uint8_t *req, size_t len) {
    xb_jni_set_error("");
    g_jni_result.len = 0u;
    XbJvmHandle *h = (XbJvmHandle *)(uintptr_t)vm_handle;
    if (!h || !h->vm || !h->entrypoint || !h->m_on_command) {
        xb_jni_set_error("onCommand: invalid JVM handle");
        return -1;
    }
    JNIEnv *env = xb_jni_get_env(h);
    if (!env) {
        xb_jni_set_error("onCommand: unable to attach current thread");
        return -1;
    }
    if (!xb_jni_push_frame(env)) {
        xb_jni_set_error("onCommand: PushLocalFrame failed");
        return -1;
    }
    int32_t out_rc = -1;
    jbyteArray arr = xb_jni_make_byte_array(env, req, len);
    if (arr != NULL) {
        jobject res = XB_JNI_FN(env, XB_JNI_IDX_CALL_STATIC_OBJECT_METHOD,
                                xb_jni_CallStaticObjectMethod_t)(
            env, (jclass)h->entrypoint, h->m_on_command, arr);
        if (xb_jni_has_exception(env)) {
            xb_jni_capture_exception(env, "onCommand");
            out_rc = -1;
        } else {
            out_rc = xb_jni_capture_result(env, res, "onCommand");
        }
    }
    xb_jni_pop_frame(env);
    return out_rc;
}

int32_t xb_jni_on_tab_complete(
    uint64_t vm_handle, const uint8_t *req, size_t len) {
    xb_jni_set_error("");
    g_jni_result.len = 0u;
    XbJvmHandle *h = (XbJvmHandle *)(uintptr_t)vm_handle;
    if (!h || !h->vm || !h->entrypoint || !h->m_on_tab_complete) {
        xb_jni_set_error("onTabComplete: invalid JVM handle");
        return -1;
    }
    JNIEnv *env = xb_jni_get_env(h);
    if (!env) {
        xb_jni_set_error("onTabComplete: unable to attach current thread");
        return -1;
    }
    if (!xb_jni_push_frame(env)) {
        xb_jni_set_error("onTabComplete: PushLocalFrame failed");
        return -1;
    }
    int32_t out_rc = -1;
    jbyteArray arr = xb_jni_make_byte_array(env, req, len);
    if (arr != NULL) {
        jobject res = XB_JNI_FN(env, XB_JNI_IDX_CALL_STATIC_OBJECT_METHOD,
                                xb_jni_CallStaticObjectMethod_t)(
            env, (jclass)h->entrypoint, h->m_on_tab_complete, arr);
        if (xb_jni_has_exception(env)) {
            xb_jni_capture_exception(env, "onTabComplete");
            out_rc = -1;
        } else {
            out_rc = xb_jni_capture_result(env, res, "onTabComplete");
        }
    }
    xb_jni_pop_frame(env);
    return out_rc;
}

uint64_t xb_jni_listened_events_mask(uint64_t vm_handle) {
    xb_jni_set_error("");
    XbJvmHandle *h = (XbJvmHandle *)(uintptr_t)vm_handle;
    if (!h || !h->vm || !h->entrypoint || !h->m_listened_events_mask) {
        xb_jni_set_error("listenedEventsMask: invalid JVM handle");
        return 0u;
    }
    JNIEnv *env = xb_jni_get_env(h);
    if (!env) {
        xb_jni_set_error("listenedEventsMask: unable to attach current thread");
        return 0u;
    }
    if (!xb_jni_push_frame(env)) {
        xb_jni_set_error("listenedEventsMask: PushLocalFrame failed");
        return 0u;
    }
    jlong v = XB_JNI_FN(env, XB_JNI_IDX_CALL_STATIC_LONG_METHOD,
                        xb_jni_CallStaticLongMethod_t)(
        env, (jclass)h->entrypoint, h->m_listened_events_mask);
    uint64_t out = (uint64_t)v;
    if (xb_jni_has_exception(env)) {
        xb_jni_capture_exception(env, "listenedEventsMask");
        out = 0u;
    }
    xb_jni_pop_frame(env);
    return out;
}

uint8_t xb_jni_owns_command(uint64_t vm_handle, const char *label) {
    xb_jni_set_error("");
    XbJvmHandle *h = (XbJvmHandle *)(uintptr_t)vm_handle;
    if (!h || !h->vm || !h->entrypoint || !h->m_owns_command) {
        xb_jni_set_error("ownsCommand: invalid JVM handle");
        return 0u;
    }
    if (!label) {
        return 0u;
    }
    JNIEnv *env = xb_jni_get_env(h);
    if (!env) {
        xb_jni_set_error("ownsCommand: unable to attach current thread");
        return 0u;
    }
    if (!xb_jni_push_frame(env)) {
        xb_jni_set_error("ownsCommand: PushLocalFrame failed");
        return 0u;
    }
    uint8_t out = 0u;
    jstring j_label = xb_jni_new_string(env, label);
    if (j_label != NULL) {
        jboolean v = XB_JNI_FN(env, XB_JNI_IDX_CALL_STATIC_BOOLEAN_METHOD,
                               xb_jni_CallStaticBooleanMethod_t)(
            env, (jclass)h->entrypoint, h->m_owns_command, j_label);
        if (xb_jni_has_exception(env)) {
            xb_jni_capture_exception(env, "ownsCommand");
        } else {
            out = v != JNI_FALSE ? 1u : 0u;
        }
    }
    xb_jni_pop_frame(env);
    return out;
}

int32_t xb_jni_shutdown(uint64_t vm_handle) {
    xb_jni_set_error("");
    XbJvmHandle *h = (XbJvmHandle *)(uintptr_t)vm_handle;
    if (!h || !h->vm || !h->entrypoint || !h->m_shutdown) {
        xb_jni_set_error("shutdown: invalid JVM handle");
        return -1;
    }
    JNIEnv *env = xb_jni_get_env(h);
    if (!env) {
        xb_jni_set_error("shutdown: unable to attach current thread");
        return -1;
    }
    if (!xb_jni_push_frame(env)) {
        xb_jni_set_error("shutdown: PushLocalFrame failed");
        return -1;
    }
    XB_JNI_FN(env, XB_JNI_IDX_CALL_STATIC_VOID_METHOD,
              xb_jni_CallStaticVoidMethod_t)(
        env, (jclass)h->entrypoint, h->m_shutdown);
    int32_t rc = 0;
    if (xb_jni_has_exception(env)) {
        xb_jni_capture_exception(env, "shutdown");
        rc = -1;
    }
    xb_jni_pop_frame(env);
    return rc;
}

/* ------------------------------------------------------------------------- */
/* JDK 25 FFM (java.lang.foreign) hot-path bridge                             */
/* ------------------------------------------------------------------------- */

/* Lazy-initialized state: zero heap allocation / zero dirty RSS in Idle mode. */
static _Atomic int g_ffm_init_state = 0; /* 0 = uninit, 1 = init, 2 = ready */
static uint8_t *g_ffm_scratch_req = NULL;
static uint8_t *g_ffm_scratch_resp = NULL;
static uint8_t *g_ffm_ring_buf = NULL;
static XbFfmBridgeTable g_ffm_table;

static _Thread_local PbByteBuf g_ffm_tmp_buf;
static _Thread_local bool g_loopback_active;
static _Thread_local uint64_t g_loopback_saved_ctx;
static _Thread_local uint64_t g_loopback_saved_call;
static _Atomic uint64_t g_bench_calls = 0u;
static uint8_t g_loopback_sentinel = 1u;

static inline uint16_t xb_read_u16_le(const uint8_t *p) {
    return (uint16_t)((uint16_t)p[0] | ((uint16_t)p[1] << 8u));
}

static inline uint32_t xb_read_u32_le(const uint8_t *p) {
    return (uint32_t)p[0]
        | ((uint32_t)p[1] << 8u)
        | ((uint32_t)p[2] << 16u)
        | ((uint32_t)p[3] << 24u);
}

static inline int32_t xb_read_i32_le(const uint8_t *p) {
    return (int32_t)xb_read_u32_le(p);
}

static inline void xb_write_u16_le(uint8_t *p, uint16_t v) {
    p[0] = (uint8_t)(v & 0xffu);
    p[1] = (uint8_t)((v >> 8u) & 0xffu);
}

static inline void xb_write_u32_le(uint8_t *p, uint32_t v) {
    p[0] = (uint8_t)(v & 0xffu);
    p[1] = (uint8_t)((v >> 8u) & 0xffu);
    p[2] = (uint8_t)((v >> 16u) & 0xffu);
    p[3] = (uint8_t)((v >> 24u) & 0xffu);
}

static inline void xb_write_i32_le(uint8_t *p, int32_t v) {
    xb_write_u32_le(p, (uint32_t)v);
}

static inline void xb_write_f64_le(uint8_t *p, double d) {
    uint64_t u = 0u;
    memcpy(&u, &d, sizeof(u));
    p[0] = (uint8_t)(u & 0xffu);
    p[1] = (uint8_t)((u >> 8u) & 0xffu);
    p[2] = (uint8_t)((u >> 16u) & 0xffu);
    p[3] = (uint8_t)((u >> 24u) & 0xffu);
    p[4] = (uint8_t)((u >> 32u) & 0xffu);
    p[5] = (uint8_t)((u >> 40u) & 0xffu);
    p[6] = (uint8_t)((u >> 48u) & 0xffu);
    p[7] = (uint8_t)((u >> 56u) & 0xffu);
}

static bool xb_ffm_ensure_init(void) {
    int st = atomic_load_explicit(&g_ffm_init_state, memory_order_acquire);
    if (st == 2) {
        return true;
    }
    for (;;) {
        int expected = 0;
        if (atomic_compare_exchange_weak_explicit(
                &g_ffm_init_state, &expected, 1,
                memory_order_acq_rel, memory_order_acquire)) {
            uint8_t *req = (uint8_t *)aligned_alloc(64u, XB_FFM_SCRATCH_REQ_CAP);
            uint8_t *resp = (uint8_t *)aligned_alloc(64u, XB_FFM_SCRATCH_RESP_CAP);
            uint8_t *ring = (uint8_t *)aligned_alloc(64u, XB_FFM_RING_CAP);
            if (!req || !resp || !ring) {
                free(req);
                free(resp);
                free(ring);
                atomic_store_explicit(&g_ffm_init_state, 0, memory_order_release);
                return false;
            }
            memset(req, 0, XB_FFM_SCRATCH_REQ_CAP);
            memset(resp, 0, XB_FFM_SCRATCH_RESP_CAP);
            memset(ring, 0, XB_FFM_RING_CAP);
            g_ffm_scratch_req = req;
            g_ffm_scratch_resp = resp;
            g_ffm_ring_buf = ring;

            memset(&g_ffm_table, 0, sizeof(g_ffm_table));
            g_ffm_table.abi_version = XB_FFM_ABI_VERSION;
            g_ffm_table.struct_size = (uint32_t)sizeof(XbFfmBridgeTable);
            g_ffm_table.scratch_req = req;
            g_ffm_table.scratch_req_cap = XB_FFM_SCRATCH_REQ_CAP;
            g_ffm_table.scratch_resp_cap = XB_FFM_SCRATCH_RESP_CAP;
            g_ffm_table.scratch_resp = resp;
            g_ffm_table.ring_buf = ring;
            g_ffm_table.ring_cap = XB_FFM_RING_CAP;
            g_ffm_table.flags = XB_FFM_FLAG_LOOPBACK_BENCH;
            g_ffm_table.fn_get_block = (void *)(uintptr_t)xb_c_ffm_get_block;
            g_ffm_table.fn_set_block = (void *)(uintptr_t)xb_c_ffm_set_block;
            g_ffm_table.fn_send_packet = (void *)(uintptr_t)xb_c_ffm_send_packet;
            g_ffm_table.fn_broadcast_packet = (void *)(uintptr_t)xb_c_ffm_broadcast_packet;
            g_ffm_table.fn_call_json = (void *)(uintptr_t)xb_c_ffm_call_json;
            g_ffm_table.fn_world_query = (void *)(uintptr_t)xb_c_ffm_world_query;
            g_ffm_table.fn_entity_query = (void *)(uintptr_t)xb_c_ffm_entity_query;
            g_ffm_table.fn_flush_ring = (void *)(uintptr_t)xb_c_ffm_flush_ring;
            g_ffm_table.fn_overflow_len = (void *)(uintptr_t)xb_c_ffm_overflow_len;
            g_ffm_table.fn_copy_overflow = (void *)(uintptr_t)xb_c_ffm_copy_overflow;
            g_ffm_table.fn_bench_set_loopback = (void *)(uintptr_t)xb_c_ffm_bench_set_loopback;
            g_ffm_table.fn_bench_stats = (void *)(uintptr_t)xb_c_ffm_bench_stats;
            g_ffm_table.reserved0 = 0u;
            g_ffm_table.reserved1 = 0u;

            atomic_store_explicit(&g_ffm_init_state, 2, memory_order_release);
            return true;
        }
        if (expected == 2) {
            return true;
        }
    }
}

const XbFfmBridgeTable *xb_c_ffm_get_table(void) {
    if (!xb_ffm_ensure_init()) {
        return NULL;
    }
    return &g_ffm_table;
}

static inline const PbByteBuf *xb_ffm_last_host_frame(void) {
    size_t idx = g_host_resp.current;
    if (idx >= PB_HOST_RESP_STACK_DEPTH) {
        return NULL;
    }
    return &g_host_resp.frames[idx];
}

/* Stack-first scratch writer: zero heap allocation for typical payloads. */
typedef struct XbWriter {
    uint8_t *buf;
    size_t len;
    size_t cap;
    bool using_tls;
    bool oom;
} XbWriter;

static inline void xb_writer_init(XbWriter *w, uint8_t *stack, size_t stack_cap) {
    w->buf = stack;
    w->len = 0u;
    w->cap = stack_cap;
    w->using_tls = false;
    w->oom = false;
}

static bool xb_writer_reserve(XbWriter *w, size_t extra) {
    if (w->oom) {
        return false;
    }
    if (extra > SIZE_MAX - w->len) {
        w->oom = true;
        return false;
    }
    size_t need = w->len + extra;
    if (need <= w->cap) {
        return true;
    }
    if (!pb_buf_reserve(&g_ffm_tmp_buf, need)) {
        w->oom = true;
        return false;
    }
    if (!w->using_tls && w->len > 0u) {
        memcpy(g_ffm_tmp_buf.data, w->buf, w->len);
    }
    w->buf = g_ffm_tmp_buf.data;
    w->cap = g_ffm_tmp_buf.cap;
    w->using_tls = true;
    return true;
}

static inline void xb_writer_put_byte(XbWriter *w, uint8_t b) {
    if (xb_writer_reserve(w, 1u)) {
        w->buf[w->len++] = b;
    }
}

static inline void xb_writer_put_bytes(XbWriter *w, const void *data, size_t n) {
    if (n == 0u) {
        return;
    }
    if (xb_writer_reserve(w, n)) {
        memcpy(w->buf + w->len, data, n);
        w->len += n;
    }
}

static inline void xb_writer_put_cstr(XbWriter *w, const char *s) {
    xb_writer_put_bytes(w, s, strlen(s));
}

static void xb_writer_put_i32_dec(XbWriter *w, int32_t v) {
    char tmp[16];
    int n = snprintf(tmp, sizeof(tmp), "%d", (int)v);
    if (n > 0) {
        xb_writer_put_bytes(w, tmp, (size_t)n);
    }
}

static void xb_writer_put_json_str(XbWriter *w, const uint8_t *s, size_t n) {
    static const char HEX[] = "0123456789abcdef";
    xb_writer_put_byte(w, '"');
    for (size_t i = 0u; i < n; i++) {
        uint8_t c = s[i];
        switch (c) {
            case '"':  xb_writer_put_bytes(w, "\\\"", 2u); break;
            case '\\': xb_writer_put_bytes(w, "\\\\", 2u); break;
            case '\b': xb_writer_put_bytes(w, "\\b", 2u); break;
            case '\f': xb_writer_put_bytes(w, "\\f", 2u); break;
            case '\n': xb_writer_put_bytes(w, "\\n", 2u); break;
            case '\r': xb_writer_put_bytes(w, "\\r", 2u); break;
            case '\t': xb_writer_put_bytes(w, "\\t", 2u); break;
            default:
                if (c < 0x20u) {
                    char esc[6] = {'\\', 'u', '0', '0', HEX[(c >> 4u) & 0xfu], HEX[c & 0xfu]};
                    xb_writer_put_bytes(w, esc, 6u);
                } else {
                    xb_writer_put_byte(w, c);
                }
                break;
        }
    }
    xb_writer_put_byte(w, '"');
}

/* ------------------------------------------------------------------------- */
/* Zero-allocation JSON response field reader (top-level object keys)         */
/* ------------------------------------------------------------------------- */

static inline void xb_json_skip_ws(const uint8_t *s, size_t len, size_t *pos) {
    while (*pos < len) {
        uint8_t c = s[*pos];
        if (c == ' ' || c == '\t' || c == '\r' || c == '\n') {
            (*pos)++;
        } else {
            break;
        }
    }
}

static bool xb_json_skip_string(const uint8_t *s, size_t len, size_t *pos) {
    if (*pos >= len || s[*pos] != '"') {
        return false;
    }
    (*pos)++;
    while (*pos < len) {
        uint8_t c = s[(*pos)++];
        if (c == '\\') {
            if (*pos >= len) {
                return false;
            }
            (*pos)++;
        } else if (c == '"') {
            return true;
        }
    }
    return false;
}

static bool xb_json_skip_value(const uint8_t *s, size_t len, size_t *pos) {
    xb_json_skip_ws(s, len, pos);
    if (*pos >= len) {
        return false;
    }
    uint8_t c = s[*pos];
    if (c == '"') {
        return xb_json_skip_string(s, len, pos);
    }
    if (c == '{' || c == '[') {
        int depth = 1;
        (*pos)++;
        while (*pos < len && depth > 0) {
            uint8_t ch = s[*pos];
            if (ch == '"') {
                if (!xb_json_skip_string(s, len, pos)) {
                    return false;
                }
            } else if (ch == '{' || ch == '[') {
                depth++;
                (*pos)++;
            } else if (ch == '}' || ch == ']') {
                depth--;
                (*pos)++;
            } else {
                (*pos)++;
            }
        }
        return depth == 0;
    }
    while (*pos < len) {
        uint8_t ch = s[*pos];
        if (ch == ',' || ch == '}' || ch == ']' || ch == ' ' || ch == '\t' || ch == '\r' || ch == '\n') {
            break;
        }
        (*pos)++;
    }
    return true;
}

/* Finds a top-level field in a JSON object; returns offset of value start. */
static bool xb_json_find_field(
    const uint8_t *s, size_t len, const char *key, size_t *out_val_pos) {
    size_t klen = strlen(key);
    size_t pos = 0u;
    xb_json_skip_ws(s, len, &pos);
    if (pos >= len || s[pos] != '{') {
        return false;
    }
    pos++;
    for (;;) {
        xb_json_skip_ws(s, len, &pos);
        if (pos >= len) {
            return false;
        }
        if (s[pos] == '}') {
            return false;
        }
        if (s[pos] != '"') {
            return false;
        }
        size_t key_start = pos + 1u;
        if (!xb_json_skip_string(s, len, &pos)) {
            return false;
        }
        size_t key_end = pos - 1u;
        xb_json_skip_ws(s, len, &pos);
        if (pos >= len || s[pos] != ':') {
            return false;
        }
        pos++;
        xb_json_skip_ws(s, len, &pos);
        if ((key_end - key_start) == klen && memcmp(s + key_start, key, klen) == 0) {
            *out_val_pos = pos;
            return true;
        }
        if (!xb_json_skip_value(s, len, &pos)) {
            return false;
        }
        xb_json_skip_ws(s, len, &pos);
        if (pos < len && s[pos] == ',') {
            pos++;
            continue;
        }
        return false;
    }
}

static bool xb_json_val_is_str_eq(
    const uint8_t *s, size_t len, size_t val_pos, const char *expected) {
    if (val_pos >= len || s[val_pos] != '"') {
        return false;
    }
    size_t end = val_pos;
    if (!xb_json_skip_string(s, len, &end)) {
        return false;
    }
    size_t elen = strlen(expected);
    size_t slen = (end - 1u) - (val_pos + 1u);
    return slen == elen && memcmp(s + val_pos + 1u, expected, elen) == 0;
}

static bool xb_json_val_read_bool(
    const uint8_t *s, size_t len, size_t val_pos, bool *out) {
    if (val_pos + 4u <= len && memcmp(s + val_pos, "true", 4u) == 0) {
        *out = true;
        return true;
    }
    if (val_pos + 5u <= len && memcmp(s + val_pos, "false", 5u) == 0) {
        *out = false;
        return true;
    }
    return false;
}

static bool xb_json_val_read_i32(
    const uint8_t *s, size_t len, size_t val_pos, int32_t *out) {
    if (val_pos >= len) {
        return false;
    }
    if (s[val_pos] != '-' && (s[val_pos] < '0' || s[val_pos] > '9')) {
        return false;
    }
    char tmp[64];
    size_t n = 0u;
    while (val_pos + n < len && n + 1u < sizeof(tmp)) {
        uint8_t c = s[val_pos + n];
        if ((c >= '0' && c <= '9') || c == '-' || c == '+') {
            tmp[n++] = (char)c;
        } else {
            break;
        }
    }
    if (n == 0u) {
        return false;
    }
    tmp[n] = '\0';
    char *endp = NULL;
    long v = strtol(tmp, &endp, 10);
    if (!endp || *endp != '\0') {
        return false;
    }
    *out = (int32_t)v;
    return true;
}

static bool xb_json_val_read_f64(
    const uint8_t *s, size_t len, size_t val_pos, double *out) {
    if (val_pos >= len) {
        return false;
    }
    if (s[val_pos] != '-' && (s[val_pos] < '0' || s[val_pos] > '9')) {
        return false;
    }
    char tmp[128];
    size_t n = 0u;
    while (val_pos + n < len && n + 1u < sizeof(tmp)) {
        uint8_t c = s[val_pos + n];
        if ((c >= '0' && c <= '9') || c == '-' || c == '+' || c == '.' || c == 'e' || c == 'E') {
            tmp[n++] = (char)c;
        } else {
            break;
        }
    }
    if (n == 0u) {
        return false;
    }
    tmp[n] = '\0';
    char *endp = NULL;
    double v = strtod(tmp, &endp);
    if (!endp || *endp != '\0') {
        return false;
    }
    *out = v;
    return true;
}

static int xb_hex_val(uint8_t c) {
    if (c >= '0' && c <= '9') return (int)(c - '0');
    if (c >= 'a' && c <= 'f') return (int)(c - 'a' + 10);
    if (c >= 'A' && c <= 'F') return (int)(c - 'A' + 10);
    return -1;
}

static bool xb_parse_hex4(const uint8_t *s, size_t len, size_t pos, uint32_t *out) {
    if (pos + 4u > len) {
        return false;
    }
    uint32_t v = 0u;
    for (size_t i = 0u; i < 4u; i++) {
        int h = xb_hex_val(s[pos + i]);
        if (h < 0) {
            return false;
        }
        v = (v << 4u) | (uint32_t)h;
    }
    *out = v;
    return true;
}

static void xb_append_utf8(uint8_t *dst, size_t cap, size_t *out_len, uint32_t cp) {
    if (cp <= 0x7fu) {
        if (*out_len < cap) dst[*out_len] = (uint8_t)cp;
        (*out_len)++;
    } else if (cp <= 0x7ffu) {
        if (*out_len + 2u <= cap) {
            dst[*out_len] = (uint8_t)(0xc0u | (cp >> 6u));
            dst[*out_len + 1u] = (uint8_t)(0x80u | (cp & 0x3fu));
        }
        *out_len += 2u;
    } else if (cp <= 0xffffu) {
        if (*out_len + 3u <= cap) {
            dst[*out_len] = (uint8_t)(0xe0u | (cp >> 12u));
            dst[*out_len + 1u] = (uint8_t)(0x80u | ((cp >> 6u) & 0x3fu));
            dst[*out_len + 2u] = (uint8_t)(0x80u | (cp & 0x3fu));
        }
        *out_len += 3u;
    } else if (cp <= 0x10ffffu) {
        if (*out_len + 4u <= cap) {
            dst[*out_len] = (uint8_t)(0xf0u | (cp >> 18u));
            dst[*out_len + 1u] = (uint8_t)(0x80u | ((cp >> 12u) & 0x3fu));
            dst[*out_len + 2u] = (uint8_t)(0x80u | ((cp >> 6u) & 0x3fu));
            dst[*out_len + 3u] = (uint8_t)(0x80u | (cp & 0x3fu));
        }
        *out_len += 4u;
    }
}

/* Unescapes a JSON string value at val_pos into dst[0..cap].
 * Sets *out_len to the full decoded byte length (may exceed cap).
 * Returns false if value is null or not a valid JSON string. */
static bool xb_json_val_unescape_str(
    const uint8_t *s, size_t len, size_t val_pos,
    uint8_t *dst, size_t cap, size_t *out_len) {
    if (val_pos >= len || s[val_pos] != '"') {
        return false;
    }
    size_t pos = val_pos + 1u;
    size_t w = 0u;
    while (pos < len) {
        uint8_t c = s[pos++];
        if (c == '"') {
            *out_len = w;
            return true;
        }
        if (c == '\\') {
            if (pos >= len) {
                return false;
            }
            uint8_t e = s[pos++];
            uint8_t out_b = e;
            switch (e) {
                case '"':  out_b = '"'; break;
                case '\\': out_b = '\\'; break;
                case '/':  out_b = '/'; break;
                case 'b':  out_b = '\b'; break;
                case 'f':  out_b = '\f'; break;
                case 'n':  out_b = '\n'; break;
                case 'r':  out_b = '\r'; break;
                case 't':  out_b = '\t'; break;
                case 'u': {
                    uint32_t u1 = 0u;
                    if (!xb_parse_hex4(s, len, pos, &u1)) {
                        return false;
                    }
                    pos += 4u;
                    uint32_t cp = u1;
                    if (u1 >= 0xd800u && u1 <= 0xdbffu && pos + 6u <= len &&
                        s[pos] == '\\' && s[pos + 1u] == 'u') {
                        uint32_t u2 = 0u;
                        if (xb_parse_hex4(s, len, pos + 2u, &u2) &&
                            u2 >= 0xdc00u && u2 <= 0xdfffu) {
                            pos += 6u;
                            cp = 0x10000u + (((u1 - 0xd800u) << 10u) | (u2 - 0xdc00u));
                        }
                    }
                    xb_append_utf8(dst, cap, &w, cp);
                    continue;
                }
                default:
                    return false;
            }
            if (w < cap) {
                dst[w] = out_b;
            }
            w++;
        } else {
            if (w < cap) {
                dst[w] = c;
            }
            w++;
        }
    }
    return false;
}

static int32_t xb_ffm_copy_json_str_to_resp(
    const uint8_t *resp, size_t resp_len, size_t val_pos) {
    size_t decoded_len = 0u;
    if (!xb_json_val_unescape_str(
            resp, resp_len, val_pos, g_ffm_scratch_resp,
            XB_FFM_SCRATCH_RESP_CAP, &decoded_len)) {
        return 0;
    }
    if (decoded_len <= XB_FFM_SCRATCH_RESP_CAP) {
        return (int32_t)decoded_len;
    }
    if (!pb_buf_reserve(&g_native_resp, decoded_len)) {
        return XB_FFM_ERR;
    }
    size_t full_len = 0u;
    if (!xb_json_val_unescape_str(
            resp, resp_len, val_pos, g_native_resp.data,
            decoded_len, &full_len)) {
        return XB_FFM_ERR;
    }
    g_native_resp.len = full_len;
    return XB_FFM_OVERFLOW;
}

static bool xb_json_is_err_resp(const uint8_t *resp, size_t resp_len) {
    size_t res_pos = 0u;
    return xb_json_find_field(resp, resp_len, "res", &res_pos)
        && xb_json_val_is_str_eq(resp, resp_len, res_pos, "err");
}

/* ------------------------------------------------------------------------- */
/* FFM hot-path operations                                                    */
/* ------------------------------------------------------------------------- */

int32_t xb_c_ffm_get_block(
    const uint8_t *world,
    uint32_t wlen,
    int32_t x,
    int32_t y,
    int32_t z,
    uint32_t if_loaded) {
    if (!world || wlen > 65535u) {
        return XB_FFM_ERR;
    }
    if (xb_jni_get_via_box() != 0u) {
        return if_loaded != 0u
            ? pb_jni_get_block_state_id_if_loaded(world, (size_t)wlen, x, y, z)
            : pb_jni_get_block_state_id(world, (size_t)wlen, x, y, z);
    }
    uint64_t host_ctx = g_scope_ctx;
    uint64_t host_call = g_scope_call;
    if (host_ctx == 0u || host_call == 0u) {
        return XB_FFM_ERR;
    }
    uint8_t stack[512];
    XbWriter w;
    xb_writer_init(&w, stack, sizeof(stack));
    size_t total = 14u + (size_t)wlen;
    if (!xb_writer_reserve(&w, total)) {
        return XB_FFM_ERR;
    }
    xb_write_u16_le(w.buf, (uint16_t)wlen);
    if (wlen > 0u) {
        memcpy(w.buf + 2u, world, (size_t)wlen);
    }
    xb_write_i32_le(w.buf + 2u + wlen, x);
    xb_write_i32_le(w.buf + 6u + wlen, y);
    xb_write_i32_le(w.buf + 10u + wlen, z);
    uint32_t op = if_loaded != 0u
        ? XB_HOST_OP_GET_BLOCK_STATE_ID_IF_LOADED
        : XB_HOST_OP_GET_BLOCK_STATE_ID_BIN;
    int32_t rc = pb_host_call_raw(host_call, host_ctx, op, w.buf, total);
    if (rc != 0) {
        return XB_FFM_ERR;
    }
    const PbByteBuf *frame = xb_ffm_last_host_frame();
    if (!frame || frame->len < 4u || !frame->data) {
        return XB_FFM_ERR;
    }
    uint32_t raw = xb_read_u32_le(frame->data);
    if (raw == UINT32_MAX) {
        return -1;
    }
    return (int32_t)raw;
}

int32_t xb_c_ffm_set_block(
    const uint8_t *world,
    uint32_t wlen,
    int32_t x,
    int32_t y,
    int32_t z,
    int32_t state_id,
    int32_t flags) {
    if (!world || wlen > 65535u) {
        return XB_FFM_ERR;
    }
    if (state_id < 0) {
        return 0;
    }
    if (xb_jni_get_via_box() != 0u) {
        return (int32_t)pb_jni_set_block_state_id(
            world, (size_t)wlen, x, y, z, state_id, flags);
    }
    uint64_t host_ctx = g_scope_ctx;
    uint64_t host_call = g_scope_call;
    if (host_ctx == 0u || host_call == 0u) {
        return XB_FFM_ERR;
    }
    uint8_t stack[512];
    XbWriter w;
    xb_writer_init(&w, stack, sizeof(stack));
    size_t total = 19u + (size_t)wlen;
    if (!xb_writer_reserve(&w, total)) {
        return XB_FFM_ERR;
    }
    xb_write_u16_le(w.buf, (uint16_t)wlen);
    if (wlen > 0u) {
        memcpy(w.buf + 2u, world, (size_t)wlen);
    }
    xb_write_i32_le(w.buf + 2u + wlen, x);
    xb_write_i32_le(w.buf + 6u + wlen, y);
    xb_write_i32_le(w.buf + 10u + wlen, z);
    xb_write_u32_le(w.buf + 14u + wlen, (uint32_t)state_id);
    w.buf[18u + wlen] = (uint8_t)(flags & 0xff);
    int32_t rc = pb_host_call_raw(
        host_call, host_ctx, XB_HOST_OP_SET_BLOCK_STATE_ID_BIN, w.buf, total);
    if (rc != 0) {
        return XB_FFM_ERR;
    }
    const PbByteBuf *frame = xb_ffm_last_host_frame();
    if (frame && frame->len > 0u && frame->data && frame->data[0] != 0u) {
        return 1;
    }
    return 0;
}

int32_t xb_c_ffm_send_packet(
    int32_t eid, int32_t packet_id, const uint8_t *body, uint32_t body_len) {
    if (!body && body_len > 0u) {
        return XB_FFM_ERR;
    }
    if (xb_jni_get_via_box() != 0u) {
        return (int32_t)pb_jni_send_raw_packet(
            eid, packet_id, body, (size_t)body_len);
    }
    uint64_t host_ctx = g_scope_ctx;
    uint64_t host_call = g_scope_call;
    if (host_ctx == 0u || host_call == 0u) {
        return 0;
    }
    uint8_t stack[512];
    XbWriter w;
    xb_writer_init(&w, stack, sizeof(stack));
    size_t total = 8u + (size_t)body_len;
    if (!xb_writer_reserve(&w, total)) {
        return XB_FFM_ERR;
    }
    xb_write_i32_le(w.buf, eid);
    xb_write_i32_le(w.buf + 4u, packet_id);
    if (body_len > 0u) {
        memcpy(w.buf + 8u, body, (size_t)body_len);
    }
    int32_t rc = pb_host_call_raw(
        host_call, host_ctx, XB_HOST_OP_SEND_RAW_PACKET_BIN, w.buf, total);
    return rc == 0 ? 1 : 0;
}

int32_t xb_c_ffm_broadcast_packet(
    const uint8_t *world,
    uint32_t wlen,
    int32_t packet_id,
    const uint8_t *body,
    uint32_t body_len) {
    if ((!world && wlen > 0u) || wlen > 65535u || (!body && body_len > 0u)) {
        return XB_FFM_ERR;
    }
    if (xb_jni_get_via_box() != 0u) {
        return (int32_t)pb_jni_broadcast_raw_packet(
            world, (size_t)wlen, packet_id, body, (size_t)body_len);
    }
    uint64_t host_ctx = g_scope_ctx;
    uint64_t host_call = g_scope_call;
    if (host_ctx == 0u || host_call == 0u) {
        return 0;
    }
    uint8_t stack[512];
    XbWriter w;
    xb_writer_init(&w, stack, sizeof(stack));
    size_t total = 6u + (size_t)wlen + (size_t)body_len;
    if (!xb_writer_reserve(&w, total)) {
        return XB_FFM_ERR;
    }
    xb_write_u16_le(w.buf, (uint16_t)wlen);
    if (wlen > 0u) {
        memcpy(w.buf + 2u, world, (size_t)wlen);
    }
    xb_write_i32_le(w.buf + 2u + wlen, packet_id);
    if (body_len > 0u) {
        memcpy(w.buf + 6u + wlen, body, (size_t)body_len);
    }
    int32_t rc = pb_host_call_raw(
        host_call, host_ctx, XB_HOST_OP_BROADCAST_RAW_PACKET_BIN, w.buf, total);
    return rc == 0 ? 1 : 0;
}

int32_t xb_c_ffm_call_json(uint32_t req_len) {
    if (!xb_ffm_ensure_init() || req_len > XB_FFM_SCRATCH_REQ_CAP) {
        return XB_FFM_ERR;
    }
    xb_native_resp_clear();
    if (xb_jni_get_via_box() != 0u) {
        int32_t rc = pb_jni_call_json(g_ffm_scratch_req, (size_t)req_len);
        if (rc != 0) {
            return XB_FFM_ERR;
        }
        size_t resp_len = 0u;
        const uint8_t *resp = xb_native_resp_view(&resp_len);
        if (resp_len <= XB_FFM_SCRATCH_RESP_CAP) {
            if (resp_len > 0u && resp != NULL) {
                memcpy(g_ffm_scratch_resp, resp, resp_len);
            }
            return (int32_t)resp_len;
        }
        return XB_FFM_OVERFLOW;
    }
    uint64_t host_ctx = g_scope_ctx;
    uint64_t host_call = g_scope_call;
    if (host_ctx == 0u || host_call == 0u) {
        return XB_FFM_ERR;
    }
    int32_t rc = pb_host_call_raw(
        host_call, host_ctx, XB_HOST_OP_JSON, g_ffm_scratch_req, (size_t)req_len);
    if (rc != 0) {
        return XB_FFM_ERR;
    }
    const PbByteBuf *frame = xb_ffm_last_host_frame();
    if (!frame) {
        return 0;
    }
    if (frame->len <= XB_FFM_SCRATCH_RESP_CAP) {
        if (frame->len > 0u && frame->data != NULL) {
            memcpy(g_ffm_scratch_resp, frame->data, frame->len);
        }
        return (int32_t)frame->len;
    }
    xb_jni_set_native_resp(frame->data, frame->len);
    return XB_FFM_OVERFLOW;
}

static bool xb_split_nul_pair(
    const uint8_t *extra,
    uint32_t extra_len,
    const uint8_t **out_a,
    size_t *out_alen,
    const uint8_t **out_b,
    size_t *out_blen) {
    if (!extra || extra_len == 0u) {
        return false;
    }
    const uint8_t *nul = (const uint8_t *)memchr(extra, 0, (size_t)extra_len);
    if (!nul) {
        return false;
    }
    size_t alen = (size_t)(nul - extra);
    size_t blen = (size_t)extra_len - alen - 1u;
    if (alen == 0u || blen == 0u) {
        return false;
    }
    *out_a = extra;
    *out_alen = alen;
    *out_b = nul + 1u;
    *out_blen = blen;
    return true;
}

static int32_t xb_ffm_dispatch_json_internal(
    const uint8_t *req,
    size_t req_len,
    bool allow_via,
    const uint8_t **out_resp,
    size_t *out_resp_len) {
    if (allow_via && xb_jni_get_via_box() != 0u) {
        xb_native_resp_clear();
        int32_t rc = pb_jni_call_json(req, req_len);
        if (rc != 0) {
            return XB_FFM_ERR;
        }
        *out_resp = xb_native_resp_view(out_resp_len);
        return 0;
    }
    uint64_t host_ctx = g_scope_ctx;
    uint64_t host_call = g_scope_call;
    if (host_ctx == 0u || host_call == 0u) {
        return XB_FFM_ERR;
    }
    int32_t rc = pb_host_call_raw(host_call, host_ctx, XB_HOST_OP_JSON, req, req_len);
    if (rc != 0) {
        return XB_FFM_ERR;
    }
    const PbByteBuf *frame = xb_ffm_last_host_frame();
    *out_resp = frame ? frame->data : NULL;
    *out_resp_len = frame ? frame->len : 0u;
    return 0;
}

int32_t xb_c_ffm_world_query(
    uint32_t sub_op,
    const uint8_t *world,
    uint32_t wlen,
    int32_t a,
    int32_t b,
    int32_t c,
    const uint8_t *extra,
    uint32_t extra_len) {
    if (!xb_ffm_ensure_init()) {
        return XB_FFM_ERR;
    }
    uint8_t stack[512];
    XbWriter w;
    xb_writer_init(&w, stack, sizeof(stack));

    const uint8_t *default_world = (const uint8_t *)"world";
    const uint8_t *use_world = world;
    size_t use_wlen = (size_t)wlen;

    switch (sub_op) {
        case XB_WQ_HIGHEST_BLOCK_Y: {
            if (!use_world || use_wlen == 0u) {
                return XB_FFM_ERR;
            }
            const uint8_t *hm = (extra && extra_len > 0u)
                ? extra
                : (const uint8_t *)"MOTION_BLOCKING";
            size_t hlen = (extra && extra_len > 0u)
                ? (size_t)extra_len
                : 15u;
            xb_writer_put_cstr(&w, "{\"op\":\"highest_block_y\",\"world\":");
            xb_writer_put_json_str(&w, use_world, use_wlen);
            xb_writer_put_cstr(&w, ",\"x\":");
            xb_writer_put_i32_dec(&w, a);
            xb_writer_put_cstr(&w, ",\"z\":");
            xb_writer_put_i32_dec(&w, b);
            xb_writer_put_cstr(&w, ",\"heightmap\":");
            xb_writer_put_json_str(&w, hm, hlen);
            xb_writer_put_byte(&w, '}');
            break;
        }
        case XB_WQ_IS_CHUNK_LOADED:
            if (!use_world || use_wlen == 0u) {
                return XB_FFM_ERR;
            }
            xb_writer_put_cstr(&w, "{\"op\":\"is_chunk_loaded\",\"world\":");
            xb_writer_put_json_str(&w, use_world, use_wlen);
            xb_writer_put_cstr(&w, ",\"cx\":");
            xb_writer_put_i32_dec(&w, a);
            xb_writer_put_cstr(&w, ",\"cz\":");
            xb_writer_put_i32_dec(&w, b);
            xb_writer_put_byte(&w, '}');
            break;
        case XB_WQ_REQUEST_CHUNK:
            if (!use_world || use_wlen == 0u) {
                return XB_FFM_ERR;
            }
            xb_writer_put_cstr(&w, "{\"op\":\"request_chunk\",\"world\":");
            xb_writer_put_json_str(&w, use_world, use_wlen);
            xb_writer_put_cstr(&w, ",\"cx\":");
            xb_writer_put_i32_dec(&w, a);
            xb_writer_put_cstr(&w, ",\"cz\":");
            xb_writer_put_i32_dec(&w, b);
            xb_writer_put_byte(&w, '}');
            break;
        case XB_WQ_BIOME_AT:
            if (!use_world || use_wlen == 0u) {
                return XB_FFM_ERR;
            }
            xb_writer_put_cstr(&w, "{\"op\":\"biome_at\",\"world\":");
            xb_writer_put_json_str(&w, use_world, use_wlen);
            xb_writer_put_cstr(&w, ",\"pos\":{\"x\":");
            xb_writer_put_i32_dec(&w, a);
            xb_writer_put_cstr(&w, ",\"y\":");
            xb_writer_put_i32_dec(&w, b);
            xb_writer_put_cstr(&w, ",\"z\":");
            xb_writer_put_i32_dec(&w, c);
            xb_writer_put_cstr(&w, "}}");
            break;
        case XB_WQ_GET_TEMPERATURE:
            if (!use_world || use_wlen == 0u) {
                return XB_FFM_ERR;
            }
            xb_writer_put_cstr(&w, "{\"op\":\"get_temperature\",\"world\":");
            xb_writer_put_json_str(&w, use_world, use_wlen);
            xb_writer_put_cstr(&w, ",\"pos\":{\"x\":");
            xb_writer_put_i32_dec(&w, a);
            xb_writer_put_cstr(&w, ",\"y\":");
            xb_writer_put_i32_dec(&w, b);
            xb_writer_put_cstr(&w, ",\"z\":");
            xb_writer_put_i32_dec(&w, c);
            xb_writer_put_cstr(&w, "}}");
            break;
        case XB_WQ_GET_GAME_RULE:
            if (!extra || extra_len == 0u) {
                return XB_FFM_ERR;
            }
            if (!use_world || use_wlen == 0u) {
                use_world = default_world;
                use_wlen = 5u;
            }
            xb_writer_put_cstr(&w, "{\"op\":\"get_game_rule\",\"world\":");
            xb_writer_put_json_str(&w, use_world, use_wlen);
            xb_writer_put_cstr(&w, ",\"name\":");
            xb_writer_put_json_str(&w, extra, (size_t)extra_len);
            xb_writer_put_byte(&w, '}');
            break;
        default:
            return XB_FFM_ERR;
    }

    if (w.oom) {
        return XB_FFM_ERR;
    }
    const uint8_t *resp = NULL;
    size_t resp_len = 0u;
    if (xb_ffm_dispatch_json_internal(w.buf, w.len, false, &resp, &resp_len) != 0) {
        return XB_FFM_ERR;
    }
    if (sub_op == XB_WQ_REQUEST_CHUNK) {
        return (resp && resp_len > 0u && xb_json_is_err_resp(resp, resp_len))
            ? XB_FFM_ERR
            : 0;
    }
    if (!resp || resp_len == 0u) {
        return 0;
    }
    if (xb_json_is_err_resp(resp, resp_len)) {
        return XB_FFM_ERR;
    }
    size_t res_pos = 0u;
    size_t val_pos = 0u;
    if (!xb_json_find_field(resp, resp_len, "res", &res_pos)
        || !xb_json_find_field(resp, resp_len, "value", &val_pos)) {
        return 0;
    }

    switch (sub_op) {
        case XB_WQ_HIGHEST_BLOCK_Y: {
            int32_t v = 0;
            if (!xb_json_val_is_str_eq(resp, resp_len, res_pos, "int")
                || !xb_json_val_read_i32(resp, resp_len, val_pos, &v)) {
                return 0;
            }
            xb_write_i32_le(g_ffm_scratch_resp, v);
            return 4;
        }
        case XB_WQ_IS_CHUNK_LOADED: {
            bool v = false;
            if (!xb_json_val_is_str_eq(resp, resp_len, res_pos, "bool")
                || !xb_json_val_read_bool(resp, resp_len, val_pos, &v)) {
                return 0;
            }
            g_ffm_scratch_resp[0] = v ? 1u : 0u;
            return 1;
        }
        case XB_WQ_BIOME_AT:
            if (!xb_json_val_is_str_eq(resp, resp_len, res_pos, "text")) {
                return 0;
            }
            return xb_ffm_copy_json_str_to_resp(resp, resp_len, val_pos);
        case XB_WQ_GET_TEMPERATURE: {
            double v = 0.0;
            if (!xb_json_val_is_str_eq(resp, resp_len, res_pos, "float")
                || !xb_json_val_read_f64(resp, resp_len, val_pos, &v)) {
                return 0;
            }
            xb_write_f64_le(g_ffm_scratch_resp, v);
            return 8;
        }
        case XB_WQ_GET_GAME_RULE:
            if (!xb_json_val_is_str_eq(resp, resp_len, res_pos, "opt_text")) {
                return 0;
            }
            return xb_ffm_copy_json_str_to_resp(resp, resp_len, val_pos);
        default:
            return XB_FFM_ERR;
    }
}

int32_t xb_c_ffm_entity_query(
    uint32_t sub_op,
    int32_t eid,
    int32_t arg1,
    const uint8_t *extra,
    uint32_t extra_len) {
    if (!xb_ffm_ensure_init()) {
        return XB_FFM_ERR;
    }
    uint8_t stack[512];
    XbWriter w;
    xb_writer_init(&w, stack, sizeof(stack));
    bool allow_via = false;

    switch (sub_op) {
        case XB_EQ_EXPLICIT_PERMISSION: {
            const uint8_t *uuid = NULL, *node = NULL;
            size_t ulen = 0u, nlen = 0u;
            if (!xb_split_nul_pair(extra, extra_len, &uuid, &ulen, &node, &nlen)) {
                return XB_FFM_ERR;
            }
            xb_writer_put_cstr(&w, "{\"op\":\"explicit_permission\",\"uuid\":");
            xb_writer_put_json_str(&w, uuid, ulen);
            xb_writer_put_cstr(&w, ",\"node\":");
            xb_writer_put_json_str(&w, node, nlen);
            xb_writer_put_byte(&w, '}');
            break;
        }
        case XB_EQ_HAS_PERMISSION: {
            const uint8_t *uuid = NULL, *node = NULL;
            size_t ulen = 0u, nlen = 0u;
            if (!xb_split_nul_pair(extra, extra_len, &uuid, &ulen, &node, &nlen)) {
                return XB_FFM_ERR;
            }
            xb_writer_put_cstr(&w, "{\"op\":\"has_permission\",\"uuid\":");
            xb_writer_put_json_str(&w, uuid, ulen);
            xb_writer_put_cstr(&w, ",\"node\":");
            xb_writer_put_json_str(&w, node, nlen);
            xb_writer_put_byte(&w, '}');
            break;
        }
        case XB_EQ_GET_ITEM_COOLDOWN:
            if (!extra || extra_len == 0u) {
                return XB_FFM_ERR;
            }
            xb_writer_put_cstr(&w, "{\"op\":\"get_item_cooldown\",\"eid\":");
            xb_writer_put_i32_dec(&w, eid);
            xb_writer_put_cstr(&w, ",\"group\":");
            xb_writer_put_json_str(&w, extra, (size_t)extra_len);
            xb_writer_put_byte(&w, '}');
            break;
        case XB_EQ_GET_CURSOR_STACK:
            allow_via = true;
            xb_writer_put_cstr(&w, "{\"op\":\"get_cursor_stack\",\"eid\":");
            xb_writer_put_i32_dec(&w, eid);
            xb_writer_put_byte(&w, '}');
            break;
        case XB_EQ_REMOVE_ENTITY:
            xb_writer_put_cstr(&w, "{\"op\":\"remove_entity\",\"eid\":");
            xb_writer_put_i32_dec(&w, eid);
            xb_writer_put_byte(&w, '}');
            break;
        case XB_EQ_HIDE_ENTITY:
            xb_writer_put_cstr(&w, "{\"op\":\"hide_entity\",\"viewer_eid\":");
            xb_writer_put_i32_dec(&w, eid);
            xb_writer_put_cstr(&w, ",\"target_eid\":");
            xb_writer_put_i32_dec(&w, arg1);
            xb_writer_put_byte(&w, '}');
            break;
        case XB_EQ_SHOW_ENTITY:
            xb_writer_put_cstr(&w, "{\"op\":\"show_entity\",\"viewer_eid\":");
            xb_writer_put_i32_dec(&w, eid);
            xb_writer_put_cstr(&w, ",\"target_eid\":");
            xb_writer_put_i32_dec(&w, arg1);
            xb_writer_put_byte(&w, '}');
            break;
        case XB_EQ_MOUNT_ENTITY:
            xb_writer_put_cstr(&w, "{\"op\":\"mount_entity\",\"passenger_eid\":");
            xb_writer_put_i32_dec(&w, eid);
            xb_writer_put_cstr(&w, ",\"vehicle_eid\":");
            xb_writer_put_i32_dec(&w, arg1);
            xb_writer_put_byte(&w, '}');
            break;
        case XB_EQ_DISMOUNT_ENTITY:
            xb_writer_put_cstr(&w, "{\"op\":\"dismount_entity\",\"eid\":");
            xb_writer_put_i32_dec(&w, eid);
            xb_writer_put_byte(&w, '}');
            break;
        default:
            return XB_FFM_ERR;
    }

    if (w.oom) {
        return XB_FFM_ERR;
    }
    const uint8_t *resp = NULL;
    size_t resp_len = 0u;
    if (xb_ffm_dispatch_json_internal(w.buf, w.len, allow_via, &resp, &resp_len) != 0) {
        return XB_FFM_ERR;
    }

    if (sub_op >= XB_EQ_REMOVE_ENTITY && sub_op <= XB_EQ_DISMOUNT_ENTITY) {
        return (resp && resp_len > 0u && xb_json_is_err_resp(resp, resp_len))
            ? XB_FFM_ERR
            : 0;
    }
    if (!resp || resp_len == 0u) {
        if (sub_op == XB_EQ_HAS_PERMISSION) {
            g_ffm_scratch_resp[0] = 0u;
            return 1;
        }
        return 0;
    }
    if (xb_json_is_err_resp(resp, resp_len)) {
        return XB_FFM_ERR;
    }

    size_t res_pos = 0u;
    size_t val_pos = 0u;
    switch (sub_op) {
        case XB_EQ_EXPLICIT_PERMISSION: {
            bool v = false;
            if (!xb_json_find_field(resp, resp_len, "res", &res_pos)
                || !xb_json_val_is_str_eq(resp, resp_len, res_pos, "opt_bool")
                || !xb_json_find_field(resp, resp_len, "value", &val_pos)
                || !xb_json_val_read_bool(resp, resp_len, val_pos, &v)) {
                return 0;
            }
            g_ffm_scratch_resp[0] = v ? 1u : 0u;
            return 1;
        }
        case XB_EQ_HAS_PERMISSION: {
            bool v = false;
            if (xb_json_find_field(resp, resp_len, "value", &val_pos)) {
                (void)xb_json_val_read_bool(resp, resp_len, val_pos, &v);
            }
            g_ffm_scratch_resp[0] = v ? 1u : 0u;
            return 1;
        }
        case XB_EQ_GET_ITEM_COOLDOWN: {
            int32_t v = 0;
            if (!xb_json_find_field(resp, resp_len, "res", &res_pos)
                || !xb_json_val_is_str_eq(resp, resp_len, res_pos, "int")
                || !xb_json_find_field(resp, resp_len, "value", &val_pos)
                || !xb_json_val_read_i32(resp, resp_len, val_pos, &v)) {
                return 0;
            }
            xb_write_i32_le(g_ffm_scratch_resp, v);
            return 4;
        }
        case XB_EQ_GET_CURSOR_STACK:
            if (!xb_json_find_field(resp, resp_len, "value", &val_pos)) {
                return 0;
            }
            return xb_ffm_copy_json_str_to_resp(resp, resp_len, val_pos);
        default:
            return XB_FFM_ERR;
    }
}

int32_t xb_c_ffm_flush_ring(uint32_t record_count, uint32_t total_bytes) {
    if (!xb_ffm_ensure_init()) {
        return XB_FFM_ERR;
    }
    if (record_count == 0u && total_bytes == 0u) {
        return 0;
    }
    if (total_bytes > XB_FFM_RING_CAP) {
        return XB_FFM_ERR;
    }

    const uint8_t *ring = g_ffm_ring_buf;
    /* Pass 1: validate every record header, payload bounds, and exact total_bytes. */
    uint32_t off = 0u;
    for (uint32_t i = 0u; i < record_count; i++) {
        if (off > total_bytes || total_bytes - off < 8u) {
            return XB_FFM_ERR;
        }
        const uint8_t *hdr = ring + off;
        uint16_t op = xb_read_u16_le(hdr);
        uint32_t plen = xb_read_u32_le(hdr + 4u);
        if (plen > XB_FFM_RING_CAP) {
            return XB_FFM_ERR;
        }
        uint32_t aligned = (plen + 3u) & ~3u;
        if (aligned < plen || total_bytes - off - 8u < aligned) {
            return XB_FFM_ERR;
        }
        const uint8_t *p = hdr + 8u;
        switch (op) {
            case XB_RING_OP_SET_BLOCK: {
                if (plen < 20u) {
                    return XB_FFM_ERR;
                }
                uint16_t wlen = xb_read_u16_le(p);
                if (plen != 20u + (uint32_t)wlen) {
                    return XB_FFM_ERR;
                }
                break;
            }
            case XB_RING_OP_SEND_PACKET: {
                if (plen < 12u) {
                    return XB_FFM_ERR;
                }
                uint32_t blen = xb_read_u32_le(p + 8u);
                if (blen > plen - 12u || plen != 12u + blen) {
                    return XB_FFM_ERR;
                }
                break;
            }
            case XB_RING_OP_BROADCAST_PACKET: {
                if (plen < 12u) {
                    return XB_FFM_ERR;
                }
                uint16_t wlen = xb_read_u16_le(p);
                uint32_t blen = xb_read_u32_le(p + 8u);
                if (blen > plen - 12u || plen != 12u + (uint32_t)wlen + blen) {
                    return XB_FFM_ERR;
                }
                break;
            }
            case XB_RING_OP_JSON_MUTATION:
                break;
            case XB_RING_OP_ENTITY_OP: {
                if (plen < 16u) {
                    return XB_FFM_ERR;
                }
                uint32_t elen = xb_read_u32_le(p + 12u);
                if (elen > plen - 16u || plen != 16u + elen) {
                    return XB_FFM_ERR;
                }
                break;
            }
            default:
                return XB_FFM_ERR;
        }
        off += 8u + aligned;
    }
    if (off != total_bytes) {
        return XB_FFM_ERR;
    }

    uint64_t host_ctx = g_scope_ctx;
    uint64_t host_call = g_scope_call;
    if (host_ctx == 0u || host_call == 0u) {
        return XB_FFM_ERR;
    }

    /* Pass 2: zero-copy dispatch directly from ring_buf. */
    uint64_t via_box = xb_jni_get_via_box();
    off = 0u;
    int32_t applied = 0;
    for (uint32_t i = 0u; i < record_count; i++) {
        const uint8_t *hdr = ring + off;
        uint16_t op = xb_read_u16_le(hdr);
        uint32_t plen = xb_read_u32_le(hdr + 4u);
        const uint8_t *p = hdr + 8u;
        int32_t rc = 0;

        switch (op) {
            case XB_RING_OP_SET_BLOCK: {
                uint16_t wlen = xb_read_u16_le(p);
                uint8_t bflags = p[2];
                int32_t x = xb_read_i32_le(p + 4u);
                int32_t y = xb_read_i32_le(p + 8u);
                int32_t z = xb_read_i32_le(p + 12u);
                int32_t state_id = xb_read_i32_le(p + 16u);
                rc = xb_c_ffm_set_block(
                    p + 20u, (uint32_t)wlen, x, y, z, state_id, (int32_t)bflags);
                break;
            }
            case XB_RING_OP_SEND_PACKET: {
                int32_t eid = xb_read_i32_le(p);
                int32_t packet_id = xb_read_i32_le(p + 4u);
                uint32_t blen = xb_read_u32_le(p + 8u);
                rc = xb_c_ffm_send_packet(eid, packet_id, p + 12u, blen);
                break;
            }
            case XB_RING_OP_BROADCAST_PACKET: {
                uint16_t wlen = xb_read_u16_le(p);
                int32_t packet_id = xb_read_i32_le(p + 4u);
                uint32_t blen = xb_read_u32_le(p + 8u);
                rc = xb_c_ffm_broadcast_packet(
                    p + 12u, (uint32_t)wlen, packet_id, p + 12u + wlen, blen);
                break;
            }
            case XB_RING_OP_JSON_MUTATION: {
                if (via_box != 0u) {
                    xb_native_resp_clear();
                    rc = pb_jni_call_json(p, (size_t)plen);
                } else {
                    rc = pb_host_call_raw(host_call, host_ctx, XB_HOST_OP_JSON, p, (size_t)plen);
                }
                break;
            }
            case XB_RING_OP_ENTITY_OP: {
                uint32_t sub_op = xb_read_u32_le(p);
                int32_t eid = xb_read_i32_le(p + 4u);
                int32_t arg1 = xb_read_i32_le(p + 8u);
                uint32_t elen = xb_read_u32_le(p + 12u);
                rc = xb_c_ffm_entity_query(sub_op, eid, arg1, p + 16u, elen);
                break;
            }
            default:
                return XB_FFM_ERR;
        }
        if (rc < 0) {
            return XB_FFM_ERR;
        }
        applied++;
        off += 8u + ((plen + 3u) & ~3u);
    }
    return applied;
}

uint64_t xb_c_ffm_overflow_len(void) {
    return (uint64_t)g_native_resp.len;
}

uint64_t xb_c_ffm_copy_overflow(uint8_t *dst, uint64_t cap) {
    if (!dst || cap == 0u) {
        return 0u;
    }
    size_t n = g_native_resp.len;
    if ((uint64_t)n > cap) {
        n = (size_t)cap;
    }
    if (n > 0u && g_native_resp.data != NULL) {
        memcpy(dst, g_native_resp.data, n);
    }
    return (uint64_t)n;
}

/* ------------------------------------------------------------------------- */
/* Deterministic loopback host for native/Java FFM microbenchmarks & tests    */
/* ------------------------------------------------------------------------- */

static int32_t xb_ffm_loopback_host_call(
    void *host_ctx,
    uint32_t op,
    const uint8_t *req_ptr,
    size_t req_len,
    WriteBytesFn resp_cb,
    void *resp_ctx) {
    (void)host_ctx;
    atomic_fetch_add_explicit(&g_bench_calls, 1u, memory_order_relaxed);

    switch (op) {
        case XB_HOST_OP_SEND_RAW_PACKET_BIN:
        case XB_HOST_OP_BROADCAST_RAW_PACKET_BIN:
            return 0;
        case XB_HOST_OP_GET_BLOCK_STATE_ID_BIN:
        case XB_HOST_OP_GET_BLOCK_STATE_ID_IF_LOADED: {
            uint32_t state = 42u;
            if (req_ptr && req_len >= 14u) {
                uint16_t wlen = xb_read_u16_le(req_ptr);
                if (req_len >= 14u + (size_t)wlen) {
                    int32_t x = xb_read_i32_le(req_ptr + 2u + wlen);
                    int32_t y = xb_read_i32_le(req_ptr + 6u + wlen);
                    int32_t z = xb_read_i32_le(req_ptr + 10u + wlen);
                    if (op == XB_HOST_OP_GET_BLOCK_STATE_ID_IF_LOADED && y < -64) {
                        state = UINT32_MAX;
                    } else {
                        state = ((uint32_t)(x * 31 + y * 17 + z) & 0x7fffu);
                    }
                }
            }
            uint8_t out[4];
            xb_write_u32_le(out, state);
            if (resp_cb) {
                resp_cb(resp_ctx, out, 4u);
            }
            return 0;
        }
        case XB_HOST_OP_SET_BLOCK_STATE_ID_BIN: {
            uint8_t changed = 1u;
            if (resp_cb) {
                resp_cb(resp_ctx, &changed, 1u);
            }
            return 0;
        }
        case XB_HOST_OP_JSON: {
            const char *reply = "{\"res\":\"ok\"}";
            if (req_ptr && req_len > 0u) {
                size_t op_pos = 0u;
                if (xb_json_find_field(req_ptr, req_len, "op", &op_pos)) {
                    if (xb_json_val_is_str_eq(req_ptr, req_len, op_pos, "highest_block_y")) {
                        reply = "{\"res\":\"int\",\"value\":64}";
                    } else if (xb_json_val_is_str_eq(req_ptr, req_len, op_pos, "is_chunk_loaded")) {
                        reply = "{\"res\":\"bool\",\"value\":true}";
                    } else if (xb_json_val_is_str_eq(req_ptr, req_len, op_pos, "biome_at")) {
                        reply = "{\"res\":\"text\",\"value\":\"minecraft:plains\"}";
                    } else if (xb_json_val_is_str_eq(req_ptr, req_len, op_pos, "get_temperature")) {
                        reply = "{\"res\":\"float\",\"value\":0.8}";
                    } else if (xb_json_val_is_str_eq(req_ptr, req_len, op_pos, "get_game_rule")) {
                        reply = "{\"res\":\"opt_text\",\"value\":\"true\"}";
                    } else if (xb_json_val_is_str_eq(req_ptr, req_len, op_pos, "explicit_permission")) {
                        reply = "{\"res\":\"opt_bool\",\"value\":true}";
                    } else if (xb_json_val_is_str_eq(req_ptr, req_len, op_pos, "has_permission")) {
                        reply = "{\"res\":\"bool\",\"value\":true}";
                    } else if (xb_json_val_is_str_eq(req_ptr, req_len, op_pos, "get_item_cooldown")) {
                        reply = "{\"res\":\"int\",\"value\":12}";
                    } else if (xb_json_val_is_str_eq(req_ptr, req_len, op_pos, "get_cursor_stack")) {
                        reply = "{\"res\":\"text\",\"value\":\"AQUAAA==\"}";
                    }
                }
            }
            if (resp_cb) {
                resp_cb(resp_ctx, (const uint8_t *)reply, strlen(reply));
            }
            return 0;
        }
        default:
            return -1;
    }
}

int32_t xb_c_ffm_bench_set_loopback(int32_t enabled) {
    if (enabled != 0) {
        if (!xb_ffm_ensure_init()) {
            return XB_FFM_ERR;
        }
        if (!g_loopback_active) {
            g_loopback_saved_ctx = g_scope_ctx;
            g_loopback_saved_call = g_scope_call;
            g_loopback_active = true;
        }
        g_scope_ctx = (uint64_t)(uintptr_t)&g_loopback_sentinel;
        g_scope_call = (uint64_t)(uintptr_t)xb_ffm_loopback_host_call;
        return 0;
    }
    if (g_loopback_active) {
        g_scope_ctx = g_loopback_saved_ctx;
        g_scope_call = g_loopback_saved_call;
        g_loopback_active = false;
    }
    return 0;
}

uint64_t xb_c_ffm_bench_stats(uint32_t reset) {
    if (reset != 0u) {
        return atomic_exchange_explicit(&g_bench_calls, 0u, memory_order_acq_rel);
    }
    return atomic_load_explicit(&g_bench_calls, memory_order_acquire);
}

/* ------------------------------------------------------------------------- */
/* Blood slice-friendly wrappers (non-exported internal helpers)             */
/* ------------------------------------------------------------------------- */

uint64_t xb_shim_ffm_table_u64(uint32_t offset) {
    const XbFfmBridgeTable *t = xb_c_ffm_get_table();
    if (!t || offset > sizeof(XbFfmBridgeTable) - 8u) {
        return 0u;
    }
    uint64_t v = 0u;
    memcpy(&v, ((const uint8_t *)t) + offset, sizeof(v));
    return v;
}

uint32_t xb_shim_ffm_table_u32(uint32_t offset) {
    const XbFfmBridgeTable *t = xb_c_ffm_get_table();
    if (!t || offset > sizeof(XbFfmBridgeTable) - 4u) {
        return 0u;
    }
    uint32_t v = 0u;
    memcpy(&v, ((const uint8_t *)t) + offset, sizeof(v));
    return v;
}

uint64_t xb_shim_ffm_is_initialized(void) {
    return atomic_load_explicit(&g_ffm_init_state, memory_order_acquire) == 2 ? 1u : 0u;
}

void xb_shim_ffm_write_req(const uint8_t *data, size_t len) {
    if (!xb_ffm_ensure_init() || len > XB_FFM_SCRATCH_REQ_CAP) {
        return;
    }
    if (len > 0u && data != NULL) {
        memcpy(g_ffm_scratch_req, data, len);
    }
}

uint64_t xb_shim_ffm_read_resp(uint8_t *out, size_t len) {
    if (!xb_ffm_ensure_init() || !out || len == 0u) {
        return 0u;
    }
    size_t n = len < XB_FFM_SCRATCH_RESP_CAP ? len : XB_FFM_SCRATCH_RESP_CAP;
    memcpy(out, g_ffm_scratch_resp, n);
    return (uint64_t)n;
}

void xb_shim_ffm_write_ring(const uint8_t *data, size_t len) {
    if (!xb_ffm_ensure_init() || len > XB_FFM_RING_CAP) {
        return;
    }
    if (len > 0u && data != NULL) {
        memcpy(g_ffm_ring_buf, data, len);
    }
}

uint64_t xb_shim_ffm_copy_overflow(uint8_t *out, size_t len) {
    return xb_c_ffm_copy_overflow(out, (uint64_t)len);
}

int32_t xb_shim_ffm_get_block(
    const uint8_t *world, size_t wlen, int32_t x, int32_t y, int32_t z, uint32_t if_loaded) {
    return xb_c_ffm_get_block(world, (uint32_t)wlen, x, y, z, if_loaded);
}

int32_t xb_shim_ffm_set_block(
    const uint8_t *world, size_t wlen, int32_t x, int32_t y, int32_t z, int32_t state_id, int32_t flags) {
    return xb_c_ffm_set_block(world, (uint32_t)wlen, x, y, z, state_id, flags);
}

int32_t xb_shim_ffm_send_packet(
    int32_t eid, int32_t packet_id, const uint8_t *body, size_t body_len) {
    return xb_c_ffm_send_packet(eid, packet_id, body, (uint32_t)body_len);
}

int32_t xb_shim_ffm_broadcast_packet(
    const uint8_t *world, size_t wlen, int32_t packet_id, const uint8_t *body, size_t body_len) {
    return xb_c_ffm_broadcast_packet(world, (uint32_t)wlen, packet_id, body, (uint32_t)body_len);
}

int32_t xb_shim_ffm_world_query(
    uint32_t sub_op,
    const uint8_t *world,
    size_t wlen,
    int32_t a,
    int32_t b,
    int32_t c,
    const uint8_t *extra,
    size_t extra_len) {
    return xb_c_ffm_world_query(sub_op, world, (uint32_t)wlen, a, b, c, extra, (uint32_t)extra_len);
}

int32_t xb_shim_ffm_entity_query(
    uint32_t sub_op,
    int32_t eid,
    int32_t arg1,
    const uint8_t *extra,
    size_t extra_len) {
    return xb_c_ffm_entity_query(sub_op, eid, arg1, extra, (uint32_t)extra_len);
}

/* Deterministic test host capturing last request op/bytes and supporting overflow responses. */
static _Thread_local uint32_t g_cap_last_op;
static _Thread_local uint8_t g_cap_last_req[4096];
static _Thread_local size_t g_cap_last_req_len;
static _Thread_local uint32_t g_cap_overflow_len;
static _Thread_local uint8_t g_cap_sentinel = 1u;

static int32_t xb_shim_capture_host_call(
    void *host_ctx,
    uint32_t op,
    const uint8_t *req_ptr,
    size_t req_len,
    WriteBytesFn resp_cb,
    void *resp_ctx) {
    (void)host_ctx;
    g_cap_last_op = op;
    g_cap_last_req_len = req_len < sizeof(g_cap_last_req) ? req_len : sizeof(g_cap_last_req);
    if (g_cap_last_req_len > 0u && req_ptr != NULL) {
        memcpy(g_cap_last_req, req_ptr, g_cap_last_req_len);
    }
    if (!resp_cb) {
        return 0;
    }
    if (op == XB_HOST_OP_GET_BLOCK_STATE_ID_BIN || op == XB_HOST_OP_GET_BLOCK_STATE_ID_IF_LOADED) {
        uint8_t out[4];
        xb_write_u32_le(out, 50u); /* host state 50 -> paper state 5 in ViaBridge test */
        resp_cb(resp_ctx, out, 4u);
        return 0;
    }
    if (op == XB_HOST_OP_SET_BLOCK_STATE_ID_BIN) {
        uint8_t out[1] = {1u};
        resp_cb(resp_ctx, out, 1u);
        return 0;
    }
    if (op == XB_HOST_OP_JSON) {
        if (g_cap_overflow_len > 0u) {
            uint8_t chunk[1024];
            memset(chunk, 'A', sizeof(chunk));
            size_t rem = (size_t)g_cap_overflow_len;
            while (rem > 0u) {
                size_t n = rem < sizeof(chunk) ? rem : sizeof(chunk);
                resp_cb(resp_ctx, chunk, n);
                rem -= n;
            }
            return 0;
        }
        if (req_ptr && req_len > 0u) {
            size_t op_pos = 0u;
            if (xb_json_find_field(req_ptr, req_len, "op", &op_pos)
                && xb_json_val_is_str_eq(req_ptr, req_len, op_pos, "get_cursor_stack")) {
                const char *reply = "{\"res\":\"ok\",\"value\":\"AQYAAA==\"}";
                resp_cb(resp_ctx, (const uint8_t *)reply, strlen(reply));
                return 0;
            }
        }
        const char *reply = "{\"res\":\"ok\"}";
        resp_cb(resp_ctx, (const uint8_t *)reply, strlen(reply));
        return 0;
    }
    return 0;
}

void xb_shim_ffm_install_capture_host(uint32_t overflow_len) {
    g_cap_last_op = 0u;
    g_cap_last_req_len = 0u;
    g_cap_overflow_len = overflow_len;
    g_scope_ctx = (uint64_t)(uintptr_t)&g_cap_sentinel;
    g_scope_call = (uint64_t)(uintptr_t)xb_shim_capture_host_call;
}

uint32_t xb_shim_ffm_capture_last_op(void) {
    return g_cap_last_op;
}

uint64_t xb_shim_ffm_capture_last_req(uint8_t *out, size_t len) {
    if (!out || len == 0u) {
        return g_cap_last_req_len;
    }
    size_t n = g_cap_last_req_len < len ? g_cap_last_req_len : len;
    if (n > 0u) {
        memcpy(out, g_cap_last_req, n);
    }
    return (uint64_t)n;
}

uint64_t xb_shim_ffm_capture_last_req_len(void) {
    return (uint64_t)g_cap_last_req_len;
}
