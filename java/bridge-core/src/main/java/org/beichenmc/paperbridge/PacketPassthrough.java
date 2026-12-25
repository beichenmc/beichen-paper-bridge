package org.beichenmc.paperbridge;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import it.unimi.dsi.fastutil.ints.IntList;
import net.minecraft.network.ProtocolInfo;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.VarInt;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundAddEntityPacket;
import net.minecraft.network.protocol.game.ClientboundAnimatePacket;
import net.minecraft.network.protocol.game.ClientboundMoveEntityPacket;
import net.minecraft.network.protocol.game.ClientboundPlayerInfoRemovePacket;
import net.minecraft.network.protocol.game.ClientboundPlayerInfoUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket;
import net.minecraft.network.protocol.game.ClientboundRotateHeadPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket;
import net.minecraft.network.protocol.game.ClientboundSetEquipmentPacket;
import net.minecraft.network.protocol.game.ClientboundSetPassengersPacket;
import net.minecraft.network.protocol.game.ClientboundTeleportEntityPacket;
import net.minecraft.network.protocol.game.ClientboundUpdateAttributesPacket;
import net.minecraft.network.protocol.game.GameProtocols;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.item.ItemStack;
import org.beichenmc.paperbridge.agent.BridgeHooks;
import org.bukkit.craftbukkit.inventory.CraftItemStack;

import java.lang.reflect.Field;
import java.util.Base64;
import java.util.Set;
import java.util.UUID;

/**
 * Encodes allowlisted Paper 26.3 clientbound play packets (protocol 777) into raw
 * {@code (packetId, body)} frames and forwards them through BeichenMC's
 * {@link NativeHost#sendRawPacket(int, int, byte[])}.
 *
 * Also provides lossless protocol-777 wire serialization between Bukkit/NMS
 * {@link ItemStack} and Base64 strings matching BeichenMC's {@code mc_protocol::item::ItemStack}.
 */
public final class PacketPassthrough {

    /**
     * Clientbound play packet simple class names safe to forward verbatim to clients.
     * BeichenMC retains exclusive ownership of chunks, login/respawn, entity tracking,
     * movement, keepalive, commands, recipes, health/xp/abilities, and vanilla container sync.
     */
    private static final Set<String> ALLOWED_PACKETS = Set.of(
        // Scoreboards & Teams
        "ClientboundSetObjectivePacket",
        "ClientboundSetDisplayObjectivePacket",
        "ClientboundSetScorePacket",
        "ClientboundResetScorePacket",
        "ClientboundSetPlayerTeamPacket",
        // BossBars
        "ClientboundBossEventPacket",
        // Chat, ActionBar, Titles, TabList
        "ClientboundSystemChatPacket",
        "ClientboundSetActionBarTextPacket",
        "ClientboundSetTitleTextPacket",
        "ClientboundSetSubtitleTextPacket",
        "ClientboundSetTitlesAnimationPacket",
        "ClientboundClearTitlesPacket",
        "ClientboundTabListPacket",
        // 26.3 Paper Dialogs
        "ClientboundShowDialogPacket",
        "ClientboundClearDialogPacket",
        // Sounds, Particles, Books
        "ClientboundSoundPacket",
        "ClientboundSoundEntityPacket",
        "ClientboundStopSoundPacket",
        "ClientboundLevelParticlesPacket",
        "ClientboundOpenBookPacket",
        // Plugin Channels, Resource Packs, Cookies, Transfers, Server Links
        "ClientboundCustomPayloadPacket",
        "ClientboundResourcePackPushPacket",
        "ClientboundResourcePackPopPacket",
        "ClientboundCookieRequestPacket",
        "ClientboundStoreCookiePacket",
        "ClientboundTransferPacket",
        "ClientboundServerLinksPacket",
        // Client-side visual packets & ProtocolLib debug/status packets
        "ClientboundEntityEventPacket",
        "ClientboundBlockUpdatePacket",
        "ClientboundSectionBlocksUpdatePacket",
        "ClientboundCooldownPacket",
        "ClientboundHurtAnimationPacket",
        "ClientboundDamageEventPacket",
        // World border packets
        "ClientboundInitializeBorderPacket",
        "ClientboundSetBorderCenterPacket",
        "ClientboundSetBorderLerpSizePacket",
        "ClientboundSetBorderSizePacket",
        "ClientboundSetBorderWarningDelayPacket",
        "ClientboundSetBorderWarningDistancePacket"
    );

    private static final Field MOVE_ENTITY_ID_FIELD = findField(ClientboundMoveEntityPacket.class, "entityId");
    private static final Field ROTATE_HEAD_ENTITY_ID_FIELD = findField(ClientboundRotateHeadPacket.class, "entityId");

    private final MinecraftServer server;
    private static final int MAX_RETAINED_ENCODE_BUF = 262_144;
    private static final ThreadLocal<ByteBuf> TICK_ENCODE_BUF =
        ThreadLocal.withInitial(() -> Unpooled.buffer(256));

    private final ProtocolInfo<ClientGamePacketListener> clientboundProtocol;
    private volatile VirtualPlayerManager players;
    private final Set<Integer> extraAllowedPacketIds = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final Set<Integer> trackedVisualEids = java.util.concurrent.ConcurrentHashMap.newKeySet();

    public PacketPassthrough(MinecraftServer server) {
        this.server = server;
        this.clientboundProtocol = GameProtocols.CLIENTBOUND_TEMPLATE.bind(
            RegistryFriendlyByteBuf.decorator(server.registryAccess())
        );
    }

    public void setExtraAllowedPacketIds(java.util.Collection<Integer> ids) {
        extraAllowedPacketIds.clear();
        if (ids != null) {
            extraAllowedPacketIds.addAll(ids);
        }
    }

    public void setPlayers(VirtualPlayerManager players) {
        this.players = players;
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

    private static int readIntField(Field f, Object target, int fallback) {
        if (f == null || target == null) return fallback;
        try {
            return f.getInt(target);
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    public boolean isAllowed(Object packet) {
        if (packet == null) return false;
        if (ALLOWED_PACKETS.contains(packet.getClass().getSimpleName())) {
            return true;
        }
        return isAllowedVisualEntityPacket(packet);
    }

    /**
     * Allows plugin-sent client-side visual/fake-entity packets (e.g. GSit {@code /lay}, {@code /crawl},
     * {@code /spin}, holograms, fake NPCs) when Paper is not syncing host state, while strictly blocking
     * any entity spawn/remove/teleport/move/attribute/tab-list packet that would collide with a real
     * online BeichenMC player entity or UUID.
     */
    private boolean isAllowedVisualEntityPacket(Object rawPacket) {
        if (BridgeHooks.isSyncingFromHost()) {
            return false;
        }
        VirtualPlayerManager pm = this.players;
        if (pm == null) {
            return false;
        }
        if (rawPacket instanceof ClientboundAddEntityPacket p) {
            UUID u = p.getUUID();
            boolean ok = pm.byEid(p.getId()) == null && (u == null || pm.byUuid(u) == null);
            if (ok) {
                if (trackedVisualEids.size() > 16384) {
                    trackedVisualEids.clear();
                }
                trackedVisualEids.add(p.getId());
            }
            return ok;
        }
        if (rawPacket instanceof ClientboundRemoveEntitiesPacket p) {
            IntList ids = p.entityIds();
            for (int i = 0; i < ids.size(); i++) {
                if (pm.byEid(ids.getInt(i)) != null) {
                    return false;
                }
            }
            for (int i = 0; i < ids.size(); i++) {
                trackedVisualEids.remove(ids.getInt(i));
            }
            return true;
        }
        if (rawPacket instanceof ClientboundSetEntityDataPacket p) {
            int id = p.id();
            return pm.byEid(id) != null || trackedVisualEids.contains(id);
        }
        if (rawPacket instanceof ClientboundSetPassengersPacket) {
            return true;
        }
        if (rawPacket instanceof ClientboundTeleportEntityPacket p) {
            return pm.byEid(p.id()) == null;
        }
        if (rawPacket instanceof ClientboundMoveEntityPacket p) {
            int id = readIntField(MOVE_ENTITY_ID_FIELD, p, -1);
            return id >= 0 && pm.byEid(id) == null;
        }
        if (rawPacket instanceof ClientboundRotateHeadPacket p) {
            int id = readIntField(ROTATE_HEAD_ENTITY_ID_FIELD, p, -1);
            return id >= 0 && pm.byEid(id) == null;
        }
        if (rawPacket instanceof ClientboundUpdateAttributesPacket p) {
            return pm.byEid(p.getEntityId()) == null;
        }
        if (rawPacket instanceof ClientboundSetEquipmentPacket p) {
            return pm.byEid(p.getEntity()) == null;
        }
        if (rawPacket instanceof ClientboundAnimatePacket p) {
            return pm.byEid(p.getId()) == null;
        }
        if (rawPacket instanceof ClientboundPlayerInfoUpdatePacket p) {
            for (ClientboundPlayerInfoUpdatePacket.Entry entry : p.entries()) {
                UUID u = entry.profileId();
                if (u != null && pm.byUuid(u) != null) {
                    return false;
                }
            }
            return true;
        }
        if (rawPacket instanceof ClientboundPlayerInfoRemovePacket p) {
            for (UUID u : p.profileIds()) {
                if (u != null && pm.byUuid(u) != null) {
                    return false;
                }
            }
            return true;
        }
        return false;
    }

    @SuppressWarnings("unchecked")
    public boolean forwardPacket(int eid, Object rawPacket) {
        if (rawPacket instanceof net.minecraft.network.protocol.game.ClientboundBundlePacket bundle) {
            boolean any = false;
            for (Packet<?> sub : bundle.subPackets()) {
                if (forwardPacket(eid, sub)) {
                    any = true;
                }
            }
            return any;
        }
        boolean staticallyAllowed = isAllowed(rawPacket);
        if (!staticallyAllowed && extraAllowedPacketIds.isEmpty()) {
            return false;
        }
        if (!(rawPacket instanceof Packet<?> packet)) {
            return false;
        }
        boolean onTick = NativeHost.isOnTickThread();
        boolean useFfmZeroCopy = onTick && FfmTransport.isAvailable();
        ByteBuf buf = useFfmZeroCopy ? TICK_ENCODE_BUF.get().clear() : Unpooled.buffer(128);
        try {
            clientboundProtocol.codec().encode(buf, (Packet<? super ClientGamePacketListener>) packet);
            int packetId = VarInt.read(buf);
            if (!staticallyAllowed && !extraAllowedPacketIds.contains(packetId)) {
                return false;
            }
            int bodyLen = buf.readableBytes();
            if (useFfmZeroCopy) {
                if (buf.nioBufferCount() == 1) {
                    return FfmTransport.enqueueSendPacketFromBuffer(
                        eid, packetId, buf.nioBuffer(buf.readerIndex(), bodyLen), bodyLen
                    );
                }
                byte[] body = new byte[bodyLen];
                buf.readBytes(body);
                return FfmTransport.enqueueSendPacket(eid, packetId, body);
            }
            byte[] body = new byte[bodyLen];
            buf.readBytes(body);
            if (onTick) {
                return NativeHost.fastSendRawPacket(eid, packetId, body);
            }
            PaperBridgeRuntime rt = PaperBridgeRuntime.get();
            if (rt != null && rt.isOnActiveAsyncPumpThread()) {
                return Boolean.TRUE.equals(rt.callViaHostPump(() -> NativeHost.fastSendRawPacket(eid, packetId, body), Boolean.FALSE));
            }
            if (rt != null) {
                return rt.enqueueMainThread(() -> NativeHost.fastSendRawPacket(eid, packetId, body));
            }
            return false;
        } catch (Throwable t) {
            NativeHost.warn("Failed to encode clientbound packet " + rawPacket.getClass().getSimpleName() + ": " + t);
            return false;
        } finally {
            if (useFfmZeroCopy) {
                buf.clear();
                if (buf.capacity() > MAX_RETAINED_ENCODE_BUF) {
                    TICK_ENCODE_BUF.remove();
                    buf.release();
                }
            } else {
                buf.release();
            }
        }
    }

    /**
     * Encodes a Bukkit {@link org.bukkit.inventory.ItemStack} into BeichenMC's exact
     * protocol-777 Base64 representation ({@code ""} for null/air/empty).
     */
    public String encodeBukkitStack(org.bukkit.inventory.ItemStack stack) {
        if (stack == null || stack.getType().isAir() || stack.getAmount() <= 0) {
            return "";
        }
        return encodeNmsStack(CraftItemStack.asNMSCopy(stack));
    }

    public String encodeNmsStack(ItemStack nms) {
        if (nms == null || nms.isEmpty()) {
            return "";
        }
        ByteBuf raw = Unpooled.buffer(64);
        try {
            RegistryFriendlyByteBuf regBuf = new RegistryFriendlyByteBuf(raw, server.registryAccess());
            ItemStack.STREAM_CODEC.encode(regBuf, nms);
            byte[] bytes = new byte[raw.readableBytes()];
            raw.readBytes(bytes);
            return Base64.getEncoder().encodeToString(bytes);
        } catch (Throwable t) {
            NativeHost.warn("Failed to encode ItemStack: " + t);
            return "";
        } finally {
            raw.release();
        }
    }

    /**
     * Decodes a BeichenMC protocol-777 Base64 {@code ItemStack} into a Bukkit stack
     * ({@code null} when empty/blank).
     */
    public org.bukkit.inventory.ItemStack decodeBukkitStack(String b64) {
        ItemStack nms = decodeNmsStack(b64);
        if (nms.isEmpty()) {
            return null;
        }
        return CraftItemStack.asBukkitCopy(nms);
    }

    public ItemStack decodeNmsStack(String b64) {
        if (b64 == null || b64.isEmpty()) {
            return ItemStack.EMPTY;
        }
        byte[] bytes;
        try {
            bytes = Base64.getDecoder().decode(b64);
        } catch (IllegalArgumentException e) {
            return ItemStack.EMPTY;
        }
        if (bytes.length == 0) {
            return ItemStack.EMPTY;
        }
        ByteBuf raw = Unpooled.wrappedBuffer(bytes);
        try {
            RegistryFriendlyByteBuf regBuf = new RegistryFriendlyByteBuf(raw, server.registryAccess());
            return ItemStack.OPTIONAL_STREAM_CODEC.decode(regBuf);
        } catch (Throwable t) {
            NativeHost.warn("Failed to decode ItemStack: " + t);
            return ItemStack.EMPTY;
        } finally {
            raw.release();
        }
    }
}
