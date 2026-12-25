package org.beichenmc.paperbridge;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.nio.charset.StandardCharsets;

/**
 * Native bridge to BeichenMC's tick-thread {@code HostHandle}.
 *
 * <p>The 7 {@code native} methods are bound via {@code RegisterNatives} by
 * {@code libxbeichen_paper_bridge.so} (and via {@code JNI_OnLoad} for standalone tests).
 * When JDK 25 FFM ({@link FfmTransport}) is initialized, the {@code fast*} and typed
 * helper methods bypass JNI marshalling and JSON serialization on the hot path, falling
 * back transparently to the raw JNI methods otherwise.
 */
public final class NativeHost {

    public static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

    private static volatile Thread tickThread;

    private NativeHost() {}

    public static void bindTickThread(Thread thread) {
        tickThread = thread;
        org.beichenmc.paperbridge.agent.BridgeHooks.bindTickThread(thread);
    }

    public static boolean isOnTickThread() {
        Thread t = tickThread;
        return t != null && Thread.currentThread() == t;
    }

    // ---- Native methods bound by C/Blood via JNI RegisterNatives (do not rename/change signatures) ----

    public static native byte[] callJson(byte[] requestJson);

    public static native boolean sendRawPacket(int eid, int packetId, byte[] body);

    public static native boolean broadcastRawPacket(String world, int packetId, byte[] body);

    public static native int getBlockStateId(String world, int x, int y, int z);

    public static native int getBlockStateIdIfLoaded(String world, int x, int y, int z);

    public static native boolean setBlockStateId(String world, int x, int y, int z, int stateId, int flags);

    public static native long getFfmTableAddress();

    // ---- Hot-path routing helpers (FFM when active, JNI fallback otherwise) ----

    public static void flushTickRing() {
        if (FfmTransport.isAvailable() && isOnTickThread()) {
            FfmTransport.flushRing();
        }
    }

    public static byte[] fastCallJson(byte[] requestJson) {
        if (FfmTransport.isAvailable() && isOnTickThread()) {
            byte[] res = FfmTransport.callJson(requestJson);
            if (res != null) {
                return res;
            }
        }
        return callJson(requestJson);
    }

    public static boolean fastSendRawPacket(int eid, int packetId, byte[] body) {
        if (FfmTransport.isAvailable() && isOnTickThread()) {
            return FfmTransport.enqueueSendPacket(eid, packetId, body);
        }
        return sendRawPacket(eid, packetId, body);
    }

    public static boolean fastBroadcastRawPacket(String world, int packetId, byte[] body) {
        if (FfmTransport.isAvailable() && isOnTickThread()) {
            return FfmTransport.enqueueBroadcastPacket(world, packetId, body);
        }
        return broadcastRawPacket(world, packetId, body);
    }

    public static int fastGetBlockStateId(String world, int x, int y, int z) {
        if (FfmTransport.isAvailable() && isOnTickThread()) {
            return FfmTransport.getBlockStateId(world, x, y, z, false);
        }
        return getBlockStateId(world, x, y, z);
    }

    public static int fastGetBlockStateIdIfLoaded(String world, int x, int y, int z) {
        if (FfmTransport.isAvailable() && isOnTickThread()) {
            return FfmTransport.getBlockStateId(world, x, y, z, true);
        }
        return getBlockStateIdIfLoaded(world, x, y, z);
    }

    public static boolean fastSetBlockStateId(String world, int x, int y, int z, int stateId, int flags) {
        if (FfmTransport.isAvailable() && isOnTickThread()) {
            return FfmTransport.setBlockDirect(world, x, y, z, stateId, flags);
        }
        return setBlockStateId(world, x, y, z, stateId, flags);
    }

    public static boolean fastSetBlockStateIdBatched(String world, int x, int y, int z, int stateId, int flags) {
        if (FfmTransport.isAvailable() && isOnTickThread()) {
            return FfmTransport.enqueueSetBlock(world, x, y, z, stateId, flags);
        }
        return setBlockStateId(world, x, y, z, stateId, flags);
    }

    // ---- Typed convenience helpers ----

    private static boolean canSyncHostCall() {
        if (isOnTickThread()) {
            return true;
        }
        PaperBridgeRuntime rt = PaperBridgeRuntime.get();
        return rt != null && rt.isOnActiveAsyncPumpThread();
    }

    public static JsonObject call(JsonObject req) {
        byte[] payload = GSON.toJson(req).getBytes(StandardCharsets.UTF_8);
        byte[] raw;
        if (isOnTickThread()) {
            raw = fastCallJson(payload);
        } else {
            PaperBridgeRuntime rt = PaperBridgeRuntime.get();
            if (rt != null && rt.isOnActiveAsyncPumpThread()) {
                raw = rt.callViaHostPump(() -> fastCallJson(payload), null);
                if (raw == null) {
                    JsonObject err = new JsonObject();
                    err.addProperty("res", "err");
                    err.addProperty("message", "async host pump timeout");
                    return err;
                }
            } else {
                // Queue fire-and-forget mutations from background async threads onto the next tick.
                if (rt != null) {
                    rt.enqueueMainThread(() -> fastCallJson(payload));
                }
                JsonObject ok = new JsonObject();
                ok.addProperty("res", "ok");
                return ok;
            }
        }
        if (raw == null || raw.length == 0) {
            JsonObject err = new JsonObject();
            err.addProperty("res", "err");
            err.addProperty("message", "empty host response");
            return err;
        }
        JsonElement el = JsonParser.parseString(new String(raw, StandardCharsets.UTF_8));
        JsonObject out = el.isJsonObject() ? el.getAsJsonObject() : new JsonObject();
        if ("err".equals(str(out, "res")) && !"log".equals(str(req, "op"))) {
            System.err.println("[paper-bridge][host-err] op=" + str(req, "op") + " req=" + req + " resp=" + out);
        }
        return out;
    }

    public static void log(String level, String message) {
        if (!isOnTickThread()) {
            System.out.println("[paper-bridge][" + level + "] " + message);
            return;
        }
        JsonObject req = new JsonObject();
        req.addProperty("op", "log");
        req.addProperty("level", level);
        req.addProperty("message", message);
        call(req);
    }

    public static void info(String message) {
        log("info", message);
    }

    public static void warn(String message) {
        log("warn", message);
    }

    public static void error(String message) {
        log("error", message);
    }

    public static Boolean explicitPermission(String uuid, String node) {
        if (isOnTickThread()) {
            if (FfmTransport.isAvailable() && uuid != null && node != null) {
                return FfmTransport.explicitPermission(uuid, node);
            }
        } else {
            PaperBridgeRuntime rt = PaperBridgeRuntime.get();
            if (rt != null && rt.isOnActiveAsyncPumpThread()) {
                return rt.callViaHostPump(() -> explicitPermission(uuid, node), null);
            }
            return null;
        }
        JsonObject req = new JsonObject();
        req.addProperty("op", "explicit_permission");
        req.addProperty("uuid", uuid);
        req.addProperty("node", node);
        JsonObject resp = call(req);
        if ("opt_bool".equals(str(resp, "res")) && resp.has("value") && !resp.get("value").isJsonNull()) {
            return resp.get("value").getAsBoolean();
        }
        return null;
    }

    public static boolean hasPermission(String uuid, String node) {
        if (isOnTickThread()) {
            if (FfmTransport.isAvailable() && uuid != null && node != null) {
                return FfmTransport.hasPermission(uuid, node);
            }
        } else {
            PaperBridgeRuntime rt = PaperBridgeRuntime.get();
            if (rt != null && rt.isOnActiveAsyncPumpThread()) {
                return Boolean.TRUE.equals(rt.callViaHostPump(() -> hasPermission(uuid, node), Boolean.FALSE));
            }
            return false;
        }
        JsonObject req = new JsonObject();
        req.addProperty("op", "has_permission");
        req.addProperty("uuid", uuid);
        req.addProperty("node", node);
        JsonObject resp = call(req);
        return resp.has("value") && !resp.get("value").isJsonNull() && resp.get("value").getAsBoolean();
    }

    public static void registerCommand(String name, int opLevel, boolean replacesBuiltin) {
        JsonObject spec = new JsonObject();
        spec.addProperty("name", name);
        spec.addProperty("op_level", opLevel);
        spec.addProperty("replaces_builtin", replacesBuiltin);
        spec.add("aliases", new com.google.gson.JsonArray());
        JsonObject req = new JsonObject();
        req.addProperty("op", "register_command");
        req.add("spec", spec);
        call(req);
    }

    public static void broadcastCommandTrees() {
        JsonObject req = new JsonObject();
        req.addProperty("op", "broadcast_command_trees");
        call(req);
    }

    public static Integer highestBlockY(String world, int x, int z, String heightmap) {
        if (!isOnTickThread() || world == null) return null;
        if (FfmTransport.isAvailable()) {
            return FfmTransport.highestBlockY(world, x, z, heightmap);
        }
        JsonObject req = new JsonObject();
        req.addProperty("op", "highest_block_y");
        req.addProperty("world", world);
        req.addProperty("x", x);
        req.addProperty("z", z);
        req.addProperty("heightmap", heightmap != null ? heightmap : "MOTION_BLOCKING");
        JsonObject resp = call(req);
        if ("int".equals(str(resp, "res")) && resp.has("value") && !resp.get("value").isJsonNull()) {
            return resp.get("value").getAsInt();
        }
        return null;
    }

    public static Boolean isChunkLoaded(String world, int cx, int cz) {
        if (!isOnTickThread() || world == null) return null;
        if (FfmTransport.isAvailable()) {
            return FfmTransport.isChunkLoaded(world, cx, cz);
        }
        JsonObject req = new JsonObject();
        req.addProperty("op", "is_chunk_loaded");
        req.addProperty("world", world);
        req.addProperty("cx", cx);
        req.addProperty("cz", cz);
        JsonObject resp = call(req);
        if ("bool".equals(str(resp, "res")) && resp.has("value") && !resp.get("value").isJsonNull()) {
            return resp.get("value").getAsBoolean();
        }
        return null;
    }

    public static void requestChunk(String world, int cx, int cz) {
        if (world == null) return;
        if (isOnTickThread() && FfmTransport.isAvailable()) {
            FfmTransport.requestChunk(world, cx, cz);
            return;
        }
        if (!isOnTickThread()) {
            PaperBridgeRuntime rt = PaperBridgeRuntime.get();
            if (rt != null && !rt.isOnActiveAsyncPumpThread()) {
                rt.enqueueMainThread(() -> requestChunk(world, cx, cz));
                return;
            }
        }
        JsonObject req = new JsonObject();
        req.addProperty("op", "request_chunk");
        req.addProperty("world", world);
        req.addProperty("cx", cx);
        req.addProperty("cz", cz);
        call(req);
    }

    public static void setGameRule(String world, String name, String value) {
        if (name == null || name.isEmpty() || value == null) return;
        JsonObject req = new JsonObject();
        req.addProperty("op", "set_game_rule");
        req.addProperty("world", world != null ? world : "world");
        req.addProperty("name", name);
        req.addProperty("value", value);
        call(req);
    }

    public static String getGameRule(String world, String name) {
        if (!isOnTickThread() || name == null || name.isEmpty()) return null;
        if (FfmTransport.isAvailable()) {
            return FfmTransport.getGameRule(world, name);
        }
        JsonObject req = new JsonObject();
        req.addProperty("op", "get_game_rule");
        req.addProperty("world", world != null ? world : "world");
        req.addProperty("name", name);
        JsonObject resp = call(req);
        if ("opt_text".equals(str(resp, "res")) && resp.has("value") && !resp.get("value").isJsonNull()) {
            return resp.get("value").getAsString();
        }
        return null;
    }

    public static String biomeAt(String world, int x, int y, int z) {
        if (!isOnTickThread() || world == null) return null;
        if (FfmTransport.isAvailable()) {
            return FfmTransport.biomeAt(world, x, y, z);
        }
        JsonObject pos = new JsonObject();
        pos.addProperty("x", x);
        pos.addProperty("y", y);
        pos.addProperty("z", z);
        JsonObject req = new JsonObject();
        req.addProperty("op", "biome_at");
        req.addProperty("world", world);
        req.add("pos", pos);
        JsonObject resp = call(req);
        if ("text".equals(str(resp, "res")) && resp.has("value") && !resp.get("value").isJsonNull()) {
            return resp.get("value").getAsString();
        }
        return null;
    }

    public static Double getTemperature(String world, int x, int y, int z) {
        if (!isOnTickThread() || world == null) return null;
        if (FfmTransport.isAvailable()) {
            return FfmTransport.getTemperature(world, x, y, z);
        }
        JsonObject pos = new JsonObject();
        pos.addProperty("x", x);
        pos.addProperty("y", y);
        pos.addProperty("z", z);
        JsonObject req = new JsonObject();
        req.addProperty("op", "get_temperature");
        req.addProperty("world", world);
        req.add("pos", pos);
        JsonObject resp = call(req);
        if ("float".equals(str(resp, "res")) && resp.has("value") && !resp.get("value").isJsonNull()) {
            return resp.get("value").getAsDouble();
        }
        return null;
    }

    public static void setInventorySlot(int eid, int slot, String stackB64) {
        if (slot < 0) return;
        JsonObject req = new JsonObject();
        req.addProperty("op", "set_inventory_slot");
        req.addProperty("eid", eid);
        req.addProperty("slot", slot);
        req.addProperty("stack_b64", stackB64 != null ? stackB64 : "");
        call(req);
    }

    public static String getCursorStack(int eid) {
        if (isOnTickThread()) {
            if (FfmTransport.isAvailable()) {
                return FfmTransport.getCursorStack(eid);
            }
        } else {
            PaperBridgeRuntime rt = PaperBridgeRuntime.get();
            if (rt != null && rt.isOnActiveAsyncPumpThread()) {
                String res = rt.callViaHostPump(() -> getCursorStack(eid), "");
                return res != null ? res : "";
            }
            return "";
        }
        JsonObject req = new JsonObject();
        req.addProperty("op", "get_cursor_stack");
        req.addProperty("eid", eid);
        JsonObject resp = call(req);
        String val = str(resp, "value");
        return val != null ? val : "";
    }

    public static Integer getItemCooldown(int eid, String group) {
        if (group == null || group.isEmpty()) return null;
        if (isOnTickThread()) {
            if (FfmTransport.isAvailable()) {
                return FfmTransport.getItemCooldown(eid, group);
            }
        } else {
            PaperBridgeRuntime rt = PaperBridgeRuntime.get();
            if (rt != null && rt.isOnActiveAsyncPumpThread()) {
                return rt.callViaHostPump(() -> getItemCooldown(eid, group), null);
            }
            return null;
        }
        JsonObject req = new JsonObject();
        req.addProperty("op", "get_item_cooldown");
        req.addProperty("eid", eid);
        req.addProperty("group", group);
        JsonObject resp = call(req);
        if ("int".equals(str(resp, "res")) && resp.has("value") && !resp.get("value").isJsonNull()) {
            return resp.get("value").getAsInt();
        }
        return null;
    }

    public static void setCursorStack(int eid, String stackB64) {
        JsonObject req = new JsonObject();
        req.addProperty("op", "set_cursor_stack");
        req.addProperty("eid", eid);
        req.addProperty("stack_b64", stackB64 != null ? stackB64 : "");
        call(req);
    }

    public static void setOpenGuiSlot(int eid, int slot, String stackB64) {
        if (slot < 0) return;
        JsonObject req = new JsonObject();
        req.addProperty("op", "set_open_gui_slot");
        req.addProperty("eid", eid);
        req.addProperty("slot", slot);
        req.addProperty("stack_b64", stackB64 != null ? stackB64 : "");
        call(req);
    }

    public static void hideEntity(int viewerEid, int targetEid) {
        if (isOnTickThread() && FfmTransport.isAvailable()) {
            FfmTransport.enqueueEntityOp(FfmTransport.EQ_HIDE_ENTITY, viewerEid, targetEid);
            return;
        }
        if (!isOnTickThread()) {
            PaperBridgeRuntime rt = PaperBridgeRuntime.get();
            if (rt != null && !rt.isOnActiveAsyncPumpThread()) {
                rt.enqueueMainThread(() -> hideEntity(viewerEid, targetEid));
                return;
            }
        }
        JsonObject req = new JsonObject();
        req.addProperty("op", "hide_entity");
        req.addProperty("viewer_eid", viewerEid);
        req.addProperty("target_eid", targetEid);
        call(req);
    }

    public static void showEntity(int viewerEid, int targetEid) {
        if (isOnTickThread() && FfmTransport.isAvailable()) {
            FfmTransport.enqueueEntityOp(FfmTransport.EQ_SHOW_ENTITY, viewerEid, targetEid);
            return;
        }
        if (!isOnTickThread()) {
            PaperBridgeRuntime rt = PaperBridgeRuntime.get();
            if (rt != null && !rt.isOnActiveAsyncPumpThread()) {
                rt.enqueueMainThread(() -> showEntity(viewerEid, targetEid));
                return;
            }
        }
        JsonObject req = new JsonObject();
        req.addProperty("op", "show_entity");
        req.addProperty("viewer_eid", viewerEid);
        req.addProperty("target_eid", targetEid);
        call(req);
    }

    public static Integer spawnItem(String world, double x, double y, double z, String stackB64, int pickupDelay) {
        if (world == null || stackB64 == null || stackB64.isEmpty()) return null;
        JsonObject pos = new JsonObject();
        pos.addProperty("x", x);
        pos.addProperty("y", y);
        pos.addProperty("z", z);
        JsonObject req = new JsonObject();
        req.addProperty("op", "spawn_item");
        req.addProperty("world", world);
        req.add("pos", pos);
        req.addProperty("stack_b64", stackB64);
        req.addProperty("pickup_delay", Math.max(0, pickupDelay));
        JsonObject resp = call(req);
        if ("opt_eid".equals(str(resp, "res")) && resp.has("eid") && !resp.get("eid").isJsonNull()) {
            return resp.get("eid").getAsInt();
        }
        return null;
    }

    public static Integer spawnXpOrb(String world, double x, double y, double z, int xp) {
        if (world == null || xp <= 0) return null;
        JsonObject pos = new JsonObject();
        pos.addProperty("x", x);
        pos.addProperty("y", y);
        pos.addProperty("z", z);
        JsonObject req = new JsonObject();
        req.addProperty("op", "spawn_xp_orb");
        req.addProperty("world", world);
        req.add("pos", pos);
        req.addProperty("xp", xp);
        JsonObject resp = call(req);
        if ("opt_eid".equals(str(resp, "res")) && resp.has("eid") && !resp.get("eid").isJsonNull()) {
            return resp.get("eid").getAsInt();
        }
        return null;
    }

    public static Integer summonEntity(String world, String kind, double x, double y, double z, String nbtB64) {
        if (world == null || kind == null || kind.isEmpty()) return null;
        JsonObject pos = new JsonObject();
        pos.addProperty("x", x);
        pos.addProperty("y", y);
        pos.addProperty("z", z);
        JsonObject req = new JsonObject();
        req.addProperty("op", "summon_entity");
        req.addProperty("world", world);
        req.addProperty("kind", kind);
        req.add("pos", pos);
        if (nbtB64 != null && !nbtB64.isEmpty()) {
            req.addProperty("nbt_b64", nbtB64);
        }
        JsonObject resp = call(req);
        if ("opt_eid".equals(str(resp, "res")) && resp.has("eid") && !resp.get("eid").isJsonNull()) {
            return resp.get("eid").getAsInt();
        }
        return null;
    }

    public static void removeEntity(int eid) {
        if (isOnTickThread() && FfmTransport.isAvailable()) {
            FfmTransport.enqueueEntityOp(FfmTransport.EQ_REMOVE_ENTITY, eid, 0);
            return;
        }
        if (!isOnTickThread()) {
            PaperBridgeRuntime rt = PaperBridgeRuntime.get();
            if (rt != null && !rt.isOnActiveAsyncPumpThread()) {
                rt.enqueueMainThread(() -> removeEntity(eid));
                return;
            }
        }
        JsonObject req = new JsonObject();
        req.addProperty("op", "remove_entity");
        req.addProperty("eid", eid);
        call(req);
    }

    public static void mergeEntityNbt(int eid, String nbtB64) {
        if (nbtB64 == null || nbtB64.isEmpty()) return;
        JsonObject req = new JsonObject();
        req.addProperty("op", "merge_entity_nbt");
        req.addProperty("eid", eid);
        req.addProperty("nbt_b64", nbtB64);
        call(req);
    }

    public static void teleportEntity(int eid, String world, double x, double y, double z, float yaw, float pitch) {
        JsonObject to = new JsonObject();
        to.addProperty("world", world != null ? world : "world");
        to.addProperty("x", x);
        to.addProperty("y", y);
        to.addProperty("z", z);
        to.addProperty("yaw", yaw);
        to.addProperty("pitch", pitch);
        JsonObject req = new JsonObject();
        req.addProperty("op", "teleport_entity");
        req.addProperty("eid", eid);
        req.add("to", to);
        call(req);
    }

    public static void mountEntity(int passengerEid, int vehicleEid) {
        if (isOnTickThread() && FfmTransport.isAvailable()) {
            FfmTransport.enqueueEntityOp(FfmTransport.EQ_MOUNT_ENTITY, passengerEid, vehicleEid);
            return;
        }
        if (!isOnTickThread()) {
            PaperBridgeRuntime rt = PaperBridgeRuntime.get();
            if (rt != null && !rt.isOnActiveAsyncPumpThread()) {
                rt.enqueueMainThread(() -> mountEntity(passengerEid, vehicleEid));
                return;
            }
        }
        JsonObject req = new JsonObject();
        req.addProperty("op", "mount_entity");
        req.addProperty("passenger_eid", passengerEid);
        req.addProperty("vehicle_eid", vehicleEid);
        call(req);
    }

    public static void dismountEntity(int eid) {
        if (isOnTickThread() && FfmTransport.isAvailable()) {
            FfmTransport.enqueueEntityOp(FfmTransport.EQ_DISMOUNT_ENTITY, eid, 0);
            return;
        }
        if (!isOnTickThread()) {
            PaperBridgeRuntime rt = PaperBridgeRuntime.get();
            if (rt != null && !rt.isOnActiveAsyncPumpThread()) {
                rt.enqueueMainThread(() -> dismountEntity(eid));
                return;
            }
        }
        JsonObject req = new JsonObject();
        req.addProperty("op", "dismount_entity");
        req.addProperty("eid", eid);
        call(req);
    }

    public static void setForcedPose(int eid, String pose) {
        JsonObject req = new JsonObject();
        req.addProperty("op", "set_forced_pose");
        req.addProperty("eid", eid);
        if (pose != null && !pose.isEmpty()) {
            req.addProperty("pose", pose);
        }
        call(req);
    }

    public static void removeRecipe(String id) {
        if (id == null || id.isEmpty()) return;
        JsonObject req = new JsonObject();
        req.addProperty("op", "remove_recipe");
        req.addProperty("id", id);
        call(req);
    }

    public static void kickPlayer(int eid, String reasonJson) {
        JsonObject req = new JsonObject();
        req.addProperty("op", "kick_player");
        req.addProperty("eid", eid);
        req.addProperty("reason_json", reasonJson != null && !reasonJson.isEmpty() ? reasonJson : "{\"text\":\"Disconnected\"}");
        call(req);
    }

    public static String str(JsonObject obj, String key) {
        return obj != null && obj.has(key) && !obj.get(key).isJsonNull()
            ? obj.get(key).getAsString()
            : null;
    }
}
