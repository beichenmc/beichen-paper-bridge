package org.beichenmc.paperbridge;

import com.google.common.collect.ImmutableMultimap;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.mojang.authlib.GameProfile;
import com.mojang.authlib.properties.Property;
import com.mojang.authlib.properties.PropertyMap;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.embedded.EmbeddedChannel;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.game.ServerboundAttackPacket;
import net.minecraft.network.protocol.game.ServerboundClientTickEndPacket;
import net.minecraft.network.protocol.game.ServerboundSetCarriedItemPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.server.players.PlayerList;
import net.minecraft.world.entity.ai.attributes.AttributeInstance;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.level.GameType;
import org.beichenmc.paperbridge.agent.BridgeHooks;
import org.bukkit.Bukkit;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.craftbukkit.entity.CraftPlayer;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;

import java.lang.reflect.Field;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Maintains virtual Paper {@link ServerPlayer} instances backed by Netty {@link EmbeddedChannel}s
 * for every online BeichenMC player, keeping Paper's {@link PlayerList}, {@code Bukkit.getOnlinePlayers()},
 * and ProtocolLib's Netty pipeline hooks live and coherent without opening real sockets.
 */
public final class VirtualPlayerManager {

    private final MinecraftServer server;
    private final PacketPassthrough passthrough;

    private final Map<Integer, ServerPlayer> byEid = new ConcurrentHashMap<>();
    private final Map<UUID, ServerPlayer> byUuid = new ConcurrentHashMap<>();
    private final Map<Connection, Integer> connectionToEid = new ConcurrentHashMap<>();
    private final Map<Integer, EmbeddedChannel> channelsByEid = new ConcurrentHashMap<>();
    private final Map<Integer, Inventory> openMenusByEid = new ConcurrentHashMap<>();
    private final java.util.Set<Integer> dirtyInventories = ConcurrentHashMap.newKeySet();
    private final Map<Integer, Long> lastInvSyncTick = new ConcurrentHashMap<>();
    private final java.util.Set<Integer> dirtyEnderChests = ConcurrentHashMap.newKeySet();
    private final Map<Integer, Long> lastEnderSyncTick = new ConcurrentHashMap<>();

    private final Field playersListField;
    private final Field playersByUuidField;
    private final Field playersByNameField;
    private final Field connectionAddressField;
    private final Field serverLevelPlayersField;
    private final Field chatMessageChainField;

    public VirtualPlayerManager(MinecraftServer server, PacketPassthrough passthrough) {
        this.server = server;
        this.passthrough = passthrough;
        this.playersListField = findField(PlayerList.class, "players");
        this.playersByUuidField = findField(PlayerList.class, "playersByUUID");
        this.playersByNameField = findField(PlayerList.class, "playersByName");
        this.connectionAddressField = findField(Connection.class, "address");
        this.serverLevelPlayersField = findField(ServerLevel.class, "players");
        this.chatMessageChainField = findField(ServerGamePacketListenerImpl.class, "chatMessageChain");
    }

    /**
     * Pre-initialized virtual Netty channel + {@link Connection} created before
     * {@code AsyncPlayerPreLoginEvent} so Paper's channel init listeners, ViaVersion,
     * and PacketEvents inject cleanly on channel open rather than late-injecting on login/join.
     */
    public static final class PreparedChannel {
        final int eid;
        final UUID uuid;
        final String name;
        final GameProfile profile;
        final VirtualConnection conn;
        final VirtualChannel ch;
        final String hostname;
        final int port;
        final String brand;

        PreparedChannel(
            int eid,
            UUID uuid,
            String name,
            GameProfile profile,
            VirtualConnection conn,
            VirtualChannel ch,
            String hostname,
            int port,
            String brand
        ) {
            this.eid = eid;
            this.uuid = uuid;
            this.name = name;
            this.profile = profile;
            this.conn = conn;
            this.ch = ch;
            this.hostname = hostname;
            this.port = port;
            this.brand = brand;
        }

        public GameProfile profile() {
            return profile;
        }

        public String hostname() {
            return hostname;
        }

        public int port() {
            return port;
        }
    }

    private static Field findField(Class<?> cls, String name) {
        Class<?> c = cls;
        while (c != null) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException ignored) {
                c = c.getSuperclass();
            }
        }
        return null;
    }

    public ServerPlayer byEid(int eid) {
        return byEid.get(eid);
    }

    public ServerPlayer byUuid(UUID uuid) {
        return byUuid.get(uuid);
    }

    public CraftPlayer craftByEid(int eid) {
        ServerPlayer sp = byEid.get(eid);
        return sp != null ? sp.getBukkitEntity() : null;
    }

    public Integer eidForConnection(Connection conn) {
        return connectionToEid.get(conn);
    }

    public Collection<ServerPlayer> all() {
        return byEid.values();
    }

    public Inventory openMenuOf(int eid) {
        return openMenusByEid.get(eid);
    }

    public void setOpenMenu(int eid, Inventory inv) {
        if (inv == null) {
            openMenusByEid.remove(eid);
        } else {
            openMenusByEid.put(eid, inv);
        }
    }

    public List<Integer> eidsViewingMenu(Inventory inv) {
        if (inv == null || openMenusByEid.isEmpty()) return List.of();
        List<Integer> out = new java.util.ArrayList<>();
        for (Map.Entry<Integer, Inventory> e : openMenusByEid.entrySet()) {
            if (e.getValue() == inv) {
                out.add(e.getKey());
            }
        }
        return out;
    }

    public boolean hasOpenMenus() {
        return !openMenusByEid.isEmpty();
    }

    public void markInventoryDirty(int eid) {
        if (byEid.containsKey(eid)) {
            dirtyInventories.add(eid);
        }
    }

    /**
     * Maps MC 26.3 NMS {@code Inventory} slot indices ({@code 0..8} hotbar, {@code 9..35} main,
     * {@code 36..39} feet/legs/chest/head, {@code 40} offhand) to BeichenMC's 46-slot container-0
     * wire indices ({@code 5=head, 6=chest, 7=legs, 8=feet, 9..35=main, 36..44=hotbar, 45=offhand}).
     */
    public static int nmsSlotToHostSlot(int nmsSlot) {
        if (nmsSlot >= 0 && nmsSlot <= 8) return 36 + nmsSlot;
        if (nmsSlot >= 9 && nmsSlot <= 35) return nmsSlot;
        return switch (nmsSlot) {
            case 36 -> 8;  // FEET (boots)
            case 37 -> 7;  // LEGS (leggings)
            case 38 -> 6;  // CHEST (chestplate)
            case 39 -> 5;  // HEAD (helmet)
            case 40 -> 45; // OFFHAND
            default -> -1;
        };
    }

    public void markEnderChestDirty(int eid) {
        if (byEid.containsKey(eid)) {
            dirtyEnderChests.add(eid);
        }
    }

    public void flushDirtyInventories() {
        if (!dirtyInventories.isEmpty()) {
            java.util.Iterator<Integer> it = dirtyInventories.iterator();
            while (it.hasNext()) {
                Integer eid = it.next();
                it.remove();
                ServerPlayer sp = byEid.get(eid);
                if (sp != null) {
                    pushInventoryToHost(sp.getBukkitEntity());
                }
            }
        }
        flushDirtyEnderChests();
    }

    public void flushDirtyEnderChests() {
        if (dirtyEnderChests.isEmpty()) return;
        java.util.Iterator<Integer> it = dirtyEnderChests.iterator();
        while (it.hasNext()) {
            Integer eid = it.next();
            it.remove();
            ServerPlayer sp = byEid.get(eid);
            if (sp != null) {
                pushEnderChestToHost(sp);
            }
        }
    }

    @SuppressWarnings("unchecked")
    public void movePlayerLevel(ServerPlayer player, ServerLevel target) {
        if (player == null || target == null) return;
        ServerLevel current = player.level();
        if (current != target) {
            removeFromLevelPlayers(current, player);
            player.setServerLevel(target);
        }
        addToLevelPlayers(target, player);
    }

    @SuppressWarnings("unchecked")
    private void addToLevelPlayers(ServerLevel level, ServerPlayer player) {
        if (level == null || player == null || serverLevelPlayersField == null) return;
        try {
            List<ServerPlayer> list = (List<ServerPlayer>) serverLevelPlayersField.get(level);
            if (list != null && !list.contains(player)) {
                list.add(player);
            }
        } catch (Throwable ignored) {}
    }

    @SuppressWarnings("unchecked")
    private void removeFromLevelPlayers(ServerLevel level, ServerPlayer player) {
        if (level == null || player == null || serverLevelPlayersField == null) return;
        try {
            List<ServerPlayer> list = (List<ServerPlayer>) serverLevelPlayersField.get(level);
            if (list != null) {
                list.remove(player);
            }
        } catch (Throwable ignored) {}
    }

    public ServerLevel resolveLevel(String worldName) {
        if (worldName != null && !worldName.isEmpty()) {
            String clean = worldName.startsWith("minecraft:") ? worldName.substring("minecraft:".length()) : worldName;
            org.bukkit.World bw = Bukkit.getWorld(worldName);
            if (bw == null && !clean.equals(worldName)) {
                bw = Bukkit.getWorld(clean);
            }
            if (bw instanceof CraftWorld cw) {
                return cw.getHandle();
            }
            for (ServerLevel lvl : server.getAllLevels()) {
                String key = lvl.dimension().identifier().toString();
                if (key.equalsIgnoreCase(worldName)
                    || lvl.dimension().identifier().getPath().equalsIgnoreCase(clean)) {
                    return lvl;
                }
            }
            PaperBridgeRuntime rt = PaperBridgeRuntime.get();
            if (rt != null) {
                org.bukkit.World ensured = rt.ensureHostWorld(clean);
                if (ensured instanceof CraftWorld cw) {
                    return cw.getHandle();
                }
            }
        }
        return server.overworld();
    }

    /**
     * Step 1 of player join: creates and initializes the virtual Netty channel and runs
     * Paper's {@code ChannelInitializeListenerHolder}, ViaVersion, and PacketEvents injection
     * BEFORE {@code AsyncPlayerPreLoginEvent} / {@code PlayerLoginEvent} / {@code PlayerJoinEvent}.
     */
    public PreparedChannel prepareChannel(JsonObject dto) {
        int eid = dto.get("eid").getAsInt();
        UUID uuid = UUID.fromString(dto.get("uuid").getAsString());
        String name = dto.get("name").getAsString();

        // Remove any stale session for the same EID or UUID.
        if (byEid.containsKey(eid)) {
            handleQuit(eid);
        }
        ServerPlayer existingUuid = byUuid.get(uuid);
        if (existingUuid != null) {
            handleQuit(existingUuid.getId());
        }

        ImmutableMultimap.Builder<String, Property> propBuilder = ImmutableMultimap.builder();
        if (dto.has("properties") && dto.get("properties").isJsonArray()) {
            JsonArray arr = dto.getAsJsonArray("properties");
            for (JsonElement el : arr) {
                if (!el.isJsonObject()) continue;
                JsonObject po = el.getAsJsonObject();
                String pn = NativeHost.str(po, "name");
                String pv = NativeHost.str(po, "value");
                String ps = NativeHost.str(po, "signature");
                if (pn != null && pv != null) {
                    propBuilder.put(pn, ps != null ? new Property(pn, pv, ps) : new Property(pn, pv));
                }
            }
        }
        GameProfile profile = new GameProfile(uuid, name, new PropertyMap(propBuilder.build()));

        String ip = NativeHost.str(dto, "remote_ip");
        int port = dto.has("remote_port") && !dto.get("remote_port").isJsonNull()
            ? dto.get("remote_port").getAsInt()
            : 25565;
        String hostname = NativeHost.str(dto, "hostname");
        if (hostname == null || hostname.isEmpty()) {
            hostname = (ip != null && !ip.isEmpty()) ? ip : "localhost";
        }
        String brand = NativeHost.str(dto, "brand");

        VirtualConnection conn = new VirtualConnection(eid, passthrough);
        VirtualChannel ch = new VirtualChannel();
        ch.pipeline().addLast("splitter", new ChannelInboundHandlerAdapter());
        ch.pipeline().addLast("decoder", new ChannelInboundHandlerAdapter());
        ch.pipeline().addLast("prepender", new ChannelOutboundHandlerAdapter());
        ch.pipeline().addLast("encoder", new ChannelOutboundHandlerAdapter() {
            @Override
            public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
                if (msg instanceof Packet<?>) {
                    passthrough.forwardPacket(eid, msg);
                }
                promise.setSuccess();
            }
        });
        ch.pipeline().addLast("packet_handler", conn);
        conn.channel = ch;
        conn.hostname = hostname;
        try {
            String hostOnly = hostname.contains(":") ? hostname.substring(0, hostname.indexOf(':')) : hostname;
            conn.virtualHost = InetSocketAddress.createUnresolved(hostOnly, 25565);
        } catch (Throwable ignored) {}
        conn.protocolVersion = dto.has("protocol_version") && !dto.get("protocol_version").isJsonNull()
            ? dto.get("protocol_version").getAsInt()
            : 777;

        if (connectionAddressField != null) {
            try {
                SocketAddress addr = new InetSocketAddress(ip != null && !ip.isEmpty() ? ip : "127.0.0.1", port);
                connectionAddressField.set(conn, addr);
            } catch (Throwable ignored) {}
        }

        if (server.getConnection() != null) {
            try {
                List<Connection> conns = server.getConnection().getConnections();
                if (conns != null && !conns.contains(conn)) {
                    conns.add(conn);
                }
            } catch (Throwable ignored) {}
        }

        // Invoke Paper channel init listeners (ViaVersion, PacketEvents, ProtocolLib) before login events fire.
        try {
            io.papermc.paper.network.ChannelInitializeListenerHolder.callListeners(ch);
        } catch (Throwable t) {
            NativeHost.warn("ChannelInitializeListenerHolder.callListeners warning: " + t);
        }
        initViaVersionChannelIfPresent(ch, uuid, name, conn.protocolVersion);
        initPacketEventsChannelIfPresent(ch, uuid, name, conn.protocolVersion);

        return new PreparedChannel(eid, uuid, name, profile, conn, ch, hostname, port, brand);
    }

    /**
     * Creates and registers a virtual {@link ServerPlayer} matching the BeichenMC {@code PlayerDto}.
     */
    public ServerPlayer handleJoin(JsonObject dto) {
        return finishJoin(dto, prepareChannel(dto));
    }

    /**
     * Step 2 of player join: constructs the virtual {@link ServerPlayer} using the pre-initialized
     * Netty channel from {@link #prepareChannel(JsonObject)}, registers it in Paper's {@link PlayerList},
     * sets client brand/hostname, and pulls the player's live inventory from BeichenMC.
     */
    @SuppressWarnings("unchecked")
    public ServerPlayer finishJoin(JsonObject dto, PreparedChannel prep) {
        if (prep == null) return null;
        int eid = prep.eid;
        UUID uuid = prep.uuid;
        String name = prep.name;
        String worldName = NativeHost.str(dto, "world");
        ServerLevel level = resolveLevel(worldName);

        BridgeHooks.enterHostSync();
        try {
            ServerPlayer player = new ServerPlayer(server, level, prep.profile, ClientInformation.createDefault());
            player.setId(eid);

            CommonListenerCookie cookie = CommonListenerCookie.createInitial(prep.profile, false);
            ServerGamePacketListenerImpl listener = new ServerGamePacketListenerImpl(server, prep.conn, player, cookie);
            if (prep.brand != null && !prep.brand.isEmpty()) {
                listener.clientBrand = prep.brand;
            }
            player.connection = listener;
            player.valid = true;

            syncStateFromDto(player, dto);
            addToLevelPlayers(player.level(), player);

            // Register in Paper's PlayerList collections directly without spamming login packets.
            PlayerList plist = server.getPlayerList();
            if (playersListField != null) {
                List<ServerPlayer> list = (List<ServerPlayer>) playersListField.get(plist);
                if (!list.contains(player)) {
                    list.add(player);
                }
            }
            if (playersByUuidField != null) {
                Map<UUID, ServerPlayer> map = (Map<UUID, ServerPlayer>) playersByUuidField.get(plist);
                map.put(uuid, player);
            }
            if (playersByNameField != null) {
                Map<String, ServerPlayer> map = (Map<String, ServerPlayer>) playersByNameField.get(plist);
                map.put(name.toLowerCase(java.util.Locale.ROOT), player);
            }

            byEid.put(eid, player);
            byUuid.put(uuid, player);
            connectionToEid.put(prep.conn, eid);
            channelsByEid.put(eid, prep.ch);

            // Sync initial inventory and ender chest from BeichenMC.
            syncInventoryFromHost(player, server.getTickCount(), true);
            syncEnderChestFromHost(player, server.getTickCount(), true);
            return player;
        } catch (Throwable t) {
            NativeHost.error("Failed to create virtual ServerPlayer for " + name + ": " + t);
            t.printStackTrace();
            try {
                prep.ch.runPendingTasks();
                prep.ch.finishAndReleaseAll();
                prep.ch.close();
            } catch (Throwable ignored) {}
            return null;
        } finally {
            BridgeHooks.exitHostSync();
        }
    }

    @SuppressWarnings("unchecked")
    public ServerPlayer handleQuit(int eid) {
        ServerPlayer player = byEid.remove(eid);
        openMenusByEid.remove(eid);
        dirtyInventories.remove(eid);
        lastInvSyncTick.remove(eid);
        dirtyEnderChests.remove(eid);
        lastEnderSyncTick.remove(eid);
        EmbeddedChannel ch = channelsByEid.remove(eid);
        if (player == null) {
            if (ch != null) {
                try {
                    ch.runPendingTasks();
                    ch.finishAndReleaseAll();
                    ch.close();
                } catch (Throwable ignored) {}
            }
            return null;
        }
        // Dismount before host-sync guard so seat plugins (e.g. GSit) receive EntityDismountEvent cleanly.
        if (player.isPassenger()) {
            try {
                player.stopRiding();
            } catch (Throwable ignored) {}
        }
        byUuid.remove(player.getUUID());
        if (player.connection != null) {
            if (chatMessageChainField != null) {
                try {
                    Object chain = chatMessageChainField.get(player.connection);
                    if (chain instanceof AutoCloseable ac) {
                        ac.close();
                    }
                } catch (Throwable ignored) {}
            }
            Connection conn = player.connection.connection;
            connectionToEid.remove(conn);
            if (conn != null) {
                try {
                    conn.clearPacketQueue();
                } catch (Throwable ignored) {}
            }
            if (server.getConnection() != null && conn != null) {
                try {
                    List<Connection> conns = server.getConnection().getConnections();
                    if (conns != null) {
                        conns.remove(conn);
                    }
                } catch (Throwable ignored) {}
            }
        }
        BridgeHooks.enterHostSync();
        try {
            player.disconnect();
            player.retireScheduler();
            player.valid = false;
            removeFromLevelPlayers(player.level(), player);
            PlayerList plist = server.getPlayerList();
            if (playersListField != null) {
                ((List<ServerPlayer>) playersListField.get(plist)).remove(player);
            }
            if (playersByUuidField != null) {
                ((Map<UUID, ServerPlayer>) playersByUuidField.get(plist)).remove(player.getUUID());
            }
            if (playersByNameField != null) {
                ((Map<String, ServerPlayer>) playersByNameField.get(plist))
                    .remove(player.getGameProfile().name().toLowerCase(java.util.Locale.ROOT));
            }
        } catch (Throwable ignored) {
        } finally {
            BridgeHooks.exitHostSync();
        }
        if (ch != null) {
            try {
                ch.runPendingTasks();
                ch.finishAndReleaseAll();
                ch.close();
            } catch (Throwable ignored) {}
        }
        try {
            com.mojang.logging.LogQueues.getOrCreateQueue("ServerGuiConsole").clear();
        } catch (Throwable ignored) {}
        return player;
    }

    public void disconnectAll() {
        for (Integer eid : new java.util.ArrayList<>(byEid.keySet())) {
            try {
                handleQuit(eid);
            } catch (Throwable ignored) {}
        }
        openMenusByEid.clear();
        dirtyInventories.clear();
        lastInvSyncTick.clear();
        dirtyEnderChests.clear();
        lastEnderSyncTick.clear();
    }

    /**
     * Synchronizes volatile player kinematics and vitals from a BeichenMC {@code PlayerDto}
     * or {@code PlayerTickDto}, change-gating every setter to avoid redundant NMS/Bukkit work.
     */
    public void syncStateFromDto(ServerPlayer player, JsonObject dto) {
        BridgeHooks.enterHostSync();
        try {
            if (dto.has("world")) {
                ServerLevel target = resolveLevel(NativeHost.str(dto, "world"));
                if (target != null && player.level() != target) {
                    movePlayerLevel(player, target);
                }
            }
            if (dto.has("x") && dto.has("y") && dto.has("z")) {
                double x = dto.get("x").getAsDouble();
                double y = dto.get("y").getAsDouble();
                double z = dto.get("z").getAsDouble();
                if (player.getX() != x || player.getY() != y || player.getZ() != z) {
                    player.setPosRaw(x, y, z);
                }
            }
            if (dto.has("yaw")) {
                float yaw = dto.get("yaw").getAsFloat();
                if (player.getYRot() != yaw) {
                    player.setYRot(yaw);
                    player.setYHeadRot(yaw);
                }
            }
            if (dto.has("pitch")) {
                float pitch = dto.get("pitch").getAsFloat();
                if (player.getXRot() != pitch) {
                    player.setXRot(pitch);
                }
            }
            if (dto.has("vx") && dto.has("vy") && dto.has("vz")) {
                double vx = dto.get("vx").getAsDouble();
                double vy = dto.get("vy").getAsDouble();
                double vz = dto.get("vz").getAsDouble();
                var curV = player.getDeltaMovement();
                if (curV.x != vx || curV.y != vy || curV.z != vz) {
                    player.setDeltaMovement(vx, vy, vz);
                }
            }
            if (dto.has("on_ground")) {
                boolean og = dto.get("on_ground").getAsBoolean();
                if (player.onGround() != og) {
                    player.setOnGround(og);
                }
            }
            if (dto.has("gamemode")) {
                GameType gt = gameTypeFromId(dto.get("gamemode").getAsInt());
                if (player.gameMode.getGameModeForPlayer() != gt) {
                    player.gameMode.changeGameModeForPlayer(gt);
                }
            }
            if (dto.has("max_health")) {
                double mhVal = dto.get("max_health").getAsDouble();
                AttributeInstance mh = player.getAttribute(Attributes.MAX_HEALTH);
                if (mh != null && mh.getBaseValue() != mhVal) {
                    mh.setBaseValue(mhVal);
                }
            }
            if (dto.has("health")) {
                float h = dto.get("health").getAsFloat();
                if (player.getHealth() != h) {
                    player.setHealth(h);
                }
            }
            if (dto.has("absorption")) {
                float abs = dto.get("absorption").getAsFloat();
                if (player.getAbsorptionAmount() != abs) {
                    player.setAbsorptionAmount(abs);
                }
            }
            if (dto.has("food")) {
                int food = dto.get("food").getAsInt();
                if (player.getFoodData().getFoodLevel() != food) {
                    player.getFoodData().setFoodLevel(food);
                }
            }
            if (dto.has("saturation")) {
                float sat = dto.get("saturation").getAsFloat();
                if (player.getFoodData().getSaturationLevel() != sat) {
                    player.getFoodData().setSaturation(sat);
                }
            }
            if (dto.has("xp_level")) {
                player.experienceLevel = dto.get("xp_level").getAsInt();
            }
            if (dto.has("xp_progress")) {
                player.experienceProgress = dto.get("xp_progress").getAsFloat();
            }
            if (dto.has("fire_ticks")) {
                int ft = dto.get("fire_ticks").getAsInt();
                if (player.getRemainingFireTicks() != ft) {
                    player.setRemainingFireTicks(ft);
                }
            }
            if (dto.has("fall_distance")) {
                player.fallDistance = dto.get("fall_distance").getAsDouble();
            }
            if (dto.has("sneaking")) {
                boolean sn = dto.get("sneaking").getAsBoolean();
                if (player.isShiftKeyDown() != sn) {
                    player.setShiftKeyDown(sn);
                }
            }
            if (dto.has("sprinting")) {
                boolean sp = dto.get("sprinting").getAsBoolean();
                if (player.isSprinting() != sp) {
                    player.setSprinting(sp);
                }
            }
            if (dto.has("allow_flight")) {
                player.getAbilities().mayfly = dto.get("allow_flight").getAsBoolean();
            }
            if (dto.has("flying")) {
                player.getAbilities().flying = dto.get("flying").getAsBoolean();
            }
            if (dto.has("held_slot")) {
                int slot = Math.max(0, Math.min(8, dto.get("held_slot").getAsInt()));
                if (player.getInventory().getSelectedSlot() != slot) {
                    player.getInventory().setSelectedSlot(slot);
                }
            }
            if (dto.has("op_level")) {
                boolean op = dto.get("op_level").getAsInt() >= 1;
                if (player.getBukkitEntity().isOp() != op) {
                    player.getBukkitEntity().setOp(op);
                }
            }
            String brand = NativeHost.str(dto, "brand");
            if (brand != null && !brand.isEmpty() && player.connection != null && !brand.equals(player.connection.clientBrand)) {
                player.connection.clientBrand = brand;
            }
        } catch (Throwable t) {
            NativeHost.warn("syncStateFromDto error: " + t);
        } finally {
            BridgeHooks.exitHostSync();
        }
    }

    /**
     * Refreshes changed online virtual players' positions/vitals from BeichenMC once per tick
     * using delta snapshots (zero JSON / setter overhead for idle players).
     */
    public void syncAllFromHost() {
        if (byEid.isEmpty()) return;
        JsonObject req = new JsonObject();
        req.addProperty("op", "online_player_deltas");
        JsonObject resp = NativeHost.call(req);
        if (!resp.has("players") || !resp.get("players").isJsonArray()) {
            // Backwards compatibility with older hosts lacking `online_player_deltas`.
            JsonObject fallbackReq = new JsonObject();
            fallbackReq.addProperty("op", "online_players");
            resp = NativeHost.call(fallbackReq);
            if (!resp.has("players") || !resp.get("players").isJsonArray()) return;
        }
        JsonArray arr = resp.getAsJsonArray("players");
        for (JsonElement el : arr) {
            if (!el.isJsonObject()) continue;
            JsonObject dto = el.getAsJsonObject();
            if (!dto.has("eid") || dto.get("eid").isJsonNull()) continue;
            int eid = dto.get("eid").getAsInt();
            ServerPlayer sp = byEid.get(eid);
            if (sp != null) {
                syncStateFromDto(sp, dto);
            }
        }
    }

    /**
     * Applies an incremental push-based inventory slot delta from BeichenMC's {@code InventoryChanged} event.
     */
    public void applyHostInventoryDelta(int eid, JsonArray changes) {
        if (changes == null || changes.isEmpty()) return;
        ServerPlayer player = byEid.get(eid);
        if (player == null) return;
        BridgeHooks.enterHostSync();
        try {
            PlayerInventory inv = player.getBukkitEntity().getInventory();
            for (JsonElement el : changes) {
                if (!el.isJsonArray()) continue;
                JsonArray pair = el.getAsJsonArray();
                if (pair.size() < 2) continue;
                int hostSlot = pair.get(0).getAsInt();
                String b64 = pair.get(1).isJsonNull() ? "" : pair.get(1).getAsString();
                ItemStack stack = passthrough.decodeBukkitStack(b64);
                if (hostSlot == 5) inv.setHelmet(stack);
                else if (hostSlot == 6) inv.setChestplate(stack);
                else if (hostSlot == 7) inv.setLeggings(stack);
                else if (hostSlot == 8) inv.setBoots(stack);
                else if (hostSlot >= 9 && hostSlot <= 35) inv.setItem(hostSlot, stack);
                else if (hostSlot >= 36 && hostSlot <= 44) inv.setItem(hostSlot - 36, stack);
                else if (hostSlot == 45) inv.setItemInOffHand(stack);
            }
            lastInvSyncTick.put(eid, (long) server.getTickCount());
        } finally {
            BridgeHooks.exitHostSync();
        }
    }

    /**
     * Pulls a player's 46-slot container-0 inventory from BeichenMC into their Bukkit {@link PlayerInventory}.
     */
    public void pullInventoryFromHost(ServerPlayer player) {
        syncInventoryFromHost(player, server.getTickCount(), true);
    }

    /**
     * Rate-limited inventory pull from BeichenMC (at most once per tick per player unless {@code force} is set).
     */
    public void syncInventoryFromHost(ServerPlayer player, long tick, boolean force) {
        if (player == null || !NativeHost.isOnTickThread()) return;
        int eid = player.getId();
        if (!force) {
            if (dirtyInventories.contains(eid)) return;
            Long prev = lastInvSyncTick.get(eid);
            if (prev != null && prev == tick) return;
        }
        JsonObject req = new JsonObject();
        req.addProperty("op", "get_inventory_contents");
        req.addProperty("eid", eid);
        JsonObject resp = NativeHost.call(req);
        if (!resp.has("values") || !resp.get("values").isJsonArray()) return;
        JsonArray vals = resp.getAsJsonArray("values");
        if (vals.size() < 46) return;

        BridgeHooks.enterHostSync();
        try {
            PlayerInventory inv = player.getBukkitEntity().getInventory();
            // Container-0 wire layout: 5=helmet, 6=chest, 7=legs, 8=boots, 9..35=storage(9..35), 36..44=hotbar(0..8), 45=offhand
            inv.setHelmet(passthrough.decodeBukkitStack(vals.get(5).getAsString()));
            inv.setChestplate(passthrough.decodeBukkitStack(vals.get(6).getAsString()));
            inv.setLeggings(passthrough.decodeBukkitStack(vals.get(7).getAsString()));
            inv.setBoots(passthrough.decodeBukkitStack(vals.get(8).getAsString()));
            for (int i = 9; i <= 35; i++) {
                inv.setItem(i, passthrough.decodeBukkitStack(vals.get(i).getAsString()));
            }
            for (int i = 0; i <= 8; i++) {
                inv.setItem(i, passthrough.decodeBukkitStack(vals.get(36 + i).getAsString()));
            }
            inv.setItemInOffHand(passthrough.decodeBukkitStack(vals.get(45).getAsString()));
            lastInvSyncTick.put(eid, tick);
        } finally {
            BridgeHooks.exitHostSync();
        }
    }

    /**
     * Refreshes inventories ONLY for players actively viewing or backing an open menu (viewer/target-scoped),
     * avoiding O(all online players) 46-slot polls when any single player opens a GUI.
     */
    public void syncOpenMenuInventoriesFromHost(long tick) {
        flushDirtyInventories();
        if (openMenusByEid.isEmpty()) return;
        java.util.Set<ServerPlayer> targets = new java.util.HashSet<>();
        for (Map.Entry<Integer, Inventory> entry : openMenusByEid.entrySet()) {
            ServerPlayer viewer = byEid.get(entry.getKey());
            if (viewer != null) {
                targets.add(viewer);
            }
            Inventory top = entry.getValue();
            if (top != null) {
                try {
                    if (top.getHolder() instanceof CraftPlayer holderCp) {
                        targets.add(holderCp.getHandle());
                    }
                } catch (Throwable ignored) {}
            }
        }
        for (ServerPlayer sp : targets) {
            syncInventoryFromHost(sp, tick, false);
            syncEnderChestFromHost(sp, tick, false);
        }
    }

    /**
     * Refreshes inventories from BeichenMC for all online players (rate-limited to once per tick per player).
     */
    public void syncAllInventoriesFromHost(long tick) {
        flushDirtyInventories();
        for (ServerPlayer sp : byEid.values()) {
            syncInventoryFromHost(sp, tick, false);
        }
    }

    /**
     * Refreshes inventories before plugin command execution (e.g. {@code /invsee <target>}):
     * syncs all players when player count is small, or sender + any named target at scale.
     */
    public void syncInventoriesForCommand(String rawLine, Integer senderEid, long tick) {
        flushDirtyInventories();
        if (byEid.isEmpty()) return;
        if (byEid.size() <= 16) {
            for (ServerPlayer sp : byEid.values()) {
                syncInventoryFromHost(sp, tick, false);
                syncEnderChestFromHost(sp, tick, false);
            }
            return;
        }
        if (senderEid != null) {
            ServerPlayer sender = byEid.get(senderEid);
            if (sender != null) {
                syncInventoryFromHost(sender, tick, false);
                syncEnderChestFromHost(sender, tick, false);
            }
        }
        if (rawLine != null && !rawLine.isEmpty()) {
            String lower = rawLine.toLowerCase(java.util.Locale.ROOT);
            for (ServerPlayer sp : byEid.values()) {
                String nm = sp.getGameProfile().name();
                if (nm != null && !nm.isEmpty() && lower.contains(nm.toLowerCase(java.util.Locale.ROOT))) {
                    syncInventoryFromHost(sp, tick, false);
                    syncEnderChestFromHost(sp, tick, false);
                }
            }
        }
    }

    /**
     * Pushes a player's Bukkit {@link PlayerInventory} back to BeichenMC's authoritative 46-slot inventory.
     */
    public void pushInventoryToHost(CraftPlayer cp) {
        PlayerInventory inv = cp.getInventory();
        JsonArray slots = new JsonArray();
        for (int i = 0; i < 46; i++) {
            slots.add("");
        }
        slots.set(5, new com.google.gson.JsonPrimitive(passthrough.encodeBukkitStack(inv.getHelmet())));
        slots.set(6, new com.google.gson.JsonPrimitive(passthrough.encodeBukkitStack(inv.getChestplate())));
        slots.set(7, new com.google.gson.JsonPrimitive(passthrough.encodeBukkitStack(inv.getLeggings())));
        slots.set(8, new com.google.gson.JsonPrimitive(passthrough.encodeBukkitStack(inv.getBoots())));
        for (int i = 9; i <= 35; i++) {
            slots.set(i, new com.google.gson.JsonPrimitive(passthrough.encodeBukkitStack(inv.getItem(i))));
        }
        for (int i = 0; i <= 8; i++) {
            slots.set(36 + i, new com.google.gson.JsonPrimitive(passthrough.encodeBukkitStack(inv.getItem(i))));
        }
        slots.set(45, new com.google.gson.JsonPrimitive(passthrough.encodeBukkitStack(inv.getItemInOffHand())));

        JsonObject req = new JsonObject();
        req.addProperty("op", "set_inventory_contents");
        req.addProperty("eid", cp.getEntityId());
        req.add("slots_b64", slots);
        NativeHost.call(req);
    }

    /**
     * Rate-limited ender chest pull from BeichenMC (at most once per tick per player unless {@code force} is set).
     */
    public void syncEnderChestFromHost(ServerPlayer player, long tick, boolean force) {
        if (player == null || !NativeHost.isOnTickThread()) return;
        int eid = player.getId();
        if (!force) {
            if (dirtyEnderChests.contains(eid)) return;
            Long prev = lastEnderSyncTick.get(eid);
            if (prev != null && prev == tick) return;
        }
        JsonObject req = new JsonObject();
        req.addProperty("op", "get_ender_chest");
        req.addProperty("eid", eid);
        JsonObject resp = NativeHost.call(req);
        if (!resp.has("values") || !resp.get("values").isJsonArray()) return;
        JsonArray vals = resp.getAsJsonArray("values");
        if (vals.isEmpty()) return;

        BridgeHooks.enterHostSync();
        try {
            net.minecraft.world.inventory.PlayerEnderChestContainer ec = player.getEnderChestInventory();
            int size = Math.min(ec.getContainerSize(), vals.size());
            for (int i = 0; i < size; i++) {
                String b64 = vals.get(i).isJsonNull() ? "" : vals.get(i).getAsString();
                ItemStack bukkit = passthrough.decodeBukkitStack(b64);
                ec.setItem(i, org.bukkit.craftbukkit.inventory.CraftItemStack.asNMSCopy(bukkit));
            }
            lastEnderSyncTick.put(eid, tick);
        } finally {
            BridgeHooks.exitHostSync();
        }
    }

    /**
     * Pushes a player's 27-slot {@code PlayerEnderChestContainer} back to BeichenMC via {@code set_ender_chest}.
     */
    public void pushEnderChestToHost(ServerPlayer player) {
        if (player == null) return;
        net.minecraft.world.inventory.PlayerEnderChestContainer ec = player.getEnderChestInventory();
        JsonArray slots = new JsonArray();
        int size = ec.getContainerSize();
        for (int i = 0; i < size; i++) {
            slots.add(passthrough.encodeNmsStack(ec.getItem(i)));
        }
        JsonObject req = new JsonObject();
        req.addProperty("op", "set_ender_chest");
        req.addProperty("eid", player.getId());
        req.add("slots_b64", slots);
        NativeHost.call(req);
    }

    /**
     * Injects a synthetic serverbound play packet into the player's {@link EmbeddedChannel}
     * so ProtocolLib {@code PacketAdapter}s (e.g. combat packet timers) observe it natively.
     */
    public void injectInboundCombatPacket(int eid, String kind) {
        EmbeddedChannel ch = channelsByEid.get(eid);
        ServerPlayer sp = byEid.get(eid);
        if (ch == null || !ch.isOpen() || sp == null) return;
        Packet<?> pkt = switch (kind) {
            case "hotbar" -> new ServerboundSetCarriedItemPacket(sp.getInventory().getSelectedSlot());
            case "client_tick_end" -> ServerboundClientTickEndPacket.INSTANCE;
            case "attack" -> new ServerboundAttackPacket(0);
            default -> null;
        };
        if (pkt != null) {
            try {
                ch.writeInbound(pkt);
                ch.inboundMessages().clear();
            } catch (Throwable ignored) {}
        }
    }

    public static GameType gameTypeFromId(int id) {
        return switch (id) {
            case 1 -> GameType.CREATIVE;
            case 2 -> GameType.ADVENTURE;
            case 3 -> GameType.SPECTATOR;
            default -> GameType.SURVIVAL;
        };
    }

    public static int gameModeToId(org.bukkit.GameMode gm) {
        if (gm == null) return 0;
        return switch (gm) {
            case CREATIVE -> 1;
            case ADVENTURE -> 2;
            case SPECTATOR -> 3;
            default -> 0;
        };
    }

    /**
     * Named subclass of {@link EmbeddedChannel} so Netty channel injectors do not misclassify
     * the unwrapped channel vs ProtocolLib's {@code NettyChannelProxy}.
     */
    private static final class VirtualChannel extends EmbeddedChannel {}

    /**
     * Populates ViaVersion's {@code UserConnection} protocol info on synthetic channels that
     * bypassed TCP handshake bytes (preventing {@code Could not find UserConnection} warnings
     * and {@code UpdateUtil} NPEs while keeping {@code /viaver list} accurate).
     */
    private static void initViaVersionChannelIfPresent(EmbeddedChannel ch, UUID uuid, String name, int protoVer) {
        try {
            io.netty.channel.ChannelHandler viaEnc = ch.pipeline().get("via-encoder");
            if (viaEnc == null) {
                for (Map.Entry<String, io.netty.channel.ChannelHandler> e : ch.pipeline()) {
                    String cn = e.getValue().getClass().getName();
                    if (cn.contains("ViaEncodeHandler") || cn.contains("BukkitEncodeHandler")) {
                        viaEnc = e.getValue();
                        break;
                    }
                }
            }
            if (viaEnc == null) return;
            Object uc = null;
            try {
                uc = viaEnc.getClass().getMethod("connection").invoke(viaEnc);
            } catch (NoSuchMethodException ignored) {
                Field f = findField(viaEnc.getClass(), "connection");
                if (f != null) uc = f.get(viaEnc);
            }
            if (uc == null) return;

            ClassLoader cl = uc.getClass().getClassLoader();
            Object info = uc.getClass().getMethod("getProtocolInfo").invoke(uc);
            if (info == null) return;

            Class<?> pvCls = Class.forName("com.viaversion.viaversion.api.protocol.version.ProtocolVersion", false, cl);
            var getProtocol = pvCls.getMethod("getProtocol", int.class);
            Object clientPv = getProtocol.invoke(null, protoVer > 0 ? protoVer : 777);
            Object serverPv = getProtocol.invoke(null, 777);

            Class<?> stateCls = Class.forName("com.viaversion.viaversion.api.protocol.packet.State", false, cl);
            @SuppressWarnings({"unchecked", "rawtypes"})
            Object playState = Enum.valueOf((Class<? extends Enum>) stateCls, "PLAY");

            info.getClass().getMethod("setProtocolVersion", pvCls).invoke(info, clientPv);
            info.getClass().getMethod("setServerProtocolVersion", pvCls).invoke(info, serverPv);
            info.getClass().getMethod("setState", stateCls).invoke(info, playState);
            info.getClass().getMethod("setUuid", UUID.class).invoke(info, uuid);
            info.getClass().getMethod("setUsername", String.class).invoke(info, name);
        } catch (Throwable t) {
            NativeHost.warn("initViaVersionChannelIfPresent skipped: " + t);
        }
    }

    /**
     * Registers our synthetic Netty channel with PacketEvents (if loaded) using {@code HANDSHAKING}
     * on channel init (preventing PacketEvents' {@code Late injection detected} warning) and then
     * transitioning the {@code User} to {@code PLAY} with the exact client protocol version and profile.
     */
    private static void initPacketEventsChannelIfPresent(EmbeddedChannel ch, UUID uuid, String name, int protoVer) {
        try {
            org.bukkit.plugin.Plugin pePlugin = Bukkit.getPluginManager().getPlugin("packetevents");
            if (pePlugin == null || !pePlugin.isEnabled()) {
                for (org.bukkit.plugin.Plugin p : Bukkit.getPluginManager().getPlugins()) {
                    if (p.isEnabled() && "packetevents".equalsIgnoreCase(p.getName())) {
                        pePlugin = p;
                        break;
                    }
                }
            }
            if (pePlugin == null || !pePlugin.isEnabled()) return;

            ClassLoader cl = pePlugin.getClass().getClassLoader();
            Class<?> initCls = Class.forName(
                "io.github.retrooper.packetevents.injector.connection.ServerConnectionInitializer",
                false,
                cl
            );
            Class<?> stateCls = Class.forName(
                "com.github.retrooper.packetevents.protocol.ConnectionState",
                false,
                cl
            );
            @SuppressWarnings({"unchecked", "rawtypes"})
            Object handshakingState = Enum.valueOf((Class<? extends Enum>) stateCls, "HANDSHAKING");
            @SuppressWarnings({"unchecked", "rawtypes"})
            Object playState = Enum.valueOf((Class<? extends Enum>) stateCls, "PLAY");
            Class<?> peCls = Class.forName("com.github.retrooper.packetevents.PacketEvents", false, cl);
            Class<?> apiCls = Class.forName("com.github.retrooper.packetevents.PacketEventsAPI", false, cl);
            Class<?> pmCls = Class.forName("com.github.retrooper.packetevents.manager.protocol.ProtocolManager", false, cl);
            Class<?> userCls = Class.forName("com.github.retrooper.packetevents.protocol.player.User", false, cl);
            Class<?> profileCls = Class.forName("com.github.retrooper.packetevents.protocol.player.UserProfile", false, cl);
            Class<?> cvCls = Class.forName("com.github.retrooper.packetevents.protocol.player.ClientVersion", false, cl);

            Object api = peCls.getMethod("getAPI").invoke(null);
            Object pm = api != null ? apiCls.getMethod("getProtocolManager").invoke(api) : null;

            // Only invoke ServerConnectionInitializer.initChannel if Paper's ChannelInitializeListenerHolder
            // has not already injected PacketEvents onto this channel. Always pass HANDSHAKING so
            // ServerConnectionInitializer does not emit "Late injection detected".
            Object existingUser = pm != null ? pmCls.getMethod("getUser", Object.class).invoke(pm, ch) : null;
            if (existingUser == null) {
                initCls.getMethod("initChannel", Object.class, stateCls).invoke(null, ch, handshakingState);
            }

            if (pm != null) {
                Object user = pmCls.getMethod("getUser", Object.class).invoke(pm, ch);
                if (user != null) {
                    userCls.getMethod("setConnectionState", stateCls).invoke(user, playState);
                    Object cv = cvCls.getMethod("getById", int.class).invoke(null, protoVer > 0 ? protoVer : 777);
                    if (cv == null || "UNKNOWN".equals(cv.toString())) {
                        try {
                            @SuppressWarnings({"unchecked", "rawtypes"})
                            Object v263 = Enum.valueOf((Class<? extends Enum>) cvCls, "V_26_3");
                            cv = v263;
                        } catch (Throwable ignored) {
                            try {
                                cv = cvCls.getMethod("getLatest").invoke(null);
                            } catch (Throwable ignored2) {}
                        }
                    }
                    if (cv != null) {
                        userCls.getMethod("setClientVersion", cvCls).invoke(user, cv);
                    }
                    Object profile = userCls.getMethod("getProfile").invoke(user);
                    if (profile != null) {
                        profileCls.getMethod("setUUID", UUID.class).invoke(profile, uuid);
                        profileCls.getMethod("setName", String.class).invoke(profile, name);
                    }
                }
                pmCls.getMethod("setChannel", UUID.class, Object.class).invoke(pm, uuid, ch);
            }
        } catch (Throwable t) {
            NativeHost.warn("initPacketEventsChannelIfPresent skipped: " + t);
        }
    }

    /**
     * Virtual {@link Connection} attached to an {@link EmbeddedChannel}.
     * Routes outbound packets through the Netty pipeline (so ProtocolLib sees them)
     * and absorbs synthetic inbound packets after ProtocolLib's inbound interceptors run.
     */
    public static final class VirtualConnection extends Connection {
        private final int eid;
        private final PacketPassthrough passthrough;

        public VirtualConnection(int eid, PacketPassthrough passthrough) {
            super(PacketFlow.SERVERBOUND);
            this.eid = eid;
            this.passthrough = passthrough;
        }

        @Override
        public boolean isConnected() {
            return this.channel != null && this.channel.isOpen();
        }

        @Override
        public void send(Packet<?> packet, ChannelFutureListener listener, boolean flush) {
            if (!NativeHost.isOnTickThread()) {
                PaperBridgeRuntime rt = PaperBridgeRuntime.get();
                if (rt != null && rt.isOnActiveAsyncPumpThread()) {
                    rt.callViaHostPump(() -> {
                        send(packet, listener, flush);
                        return Boolean.TRUE;
                    }, Boolean.FALSE);
                    return;
                }
                if (rt != null) {
                    boolean queued = rt.enqueueMainThread(() -> send(packet, listener, flush));
                    if (!queued && listener != null && this.channel != null) {
                        try {
                            listener.operationComplete(
                                this.channel.newFailedFuture(new IllegalStateException("mainThreadQueue full"))
                            );
                        } catch (Throwable ignored) {}
                    }
                    return;
                }
            }
            if (this.channel != null && this.channel.isOpen()) {
                io.netty.channel.ChannelFuture fut = flush
                    ? this.channel.writeAndFlush(packet)
                    : this.channel.write(packet);
                if (listener != null) {
                    fut.addListener(listener);
                }
            } else {
                boolean ok = passthrough.forwardPacket(eid, packet);
                if (listener != null && this.channel != null) {
                    try {
                        listener.operationComplete(ok
                            ? this.channel.newSucceededFuture()
                            : this.channel.newFailedFuture(new IllegalStateException("packet dropped")));
                    } catch (Throwable ignored) {}
                }
            }
        }

        @Override
        protected void channelRead0(ChannelHandlerContext ctx, Packet<?> packet) {
            // Synthetic inbound packets have already traversed ProtocolLib's inbound pipeline;
            // absorb them here so Paper's gameplay handlers do not double-process BeichenMC inputs.
        }
    }
}
