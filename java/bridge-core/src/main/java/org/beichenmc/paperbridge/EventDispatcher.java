package org.beichenmc.paperbridge;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.papermc.paper.adventure.PaperAdventure;
import io.papermc.paper.event.player.AsyncChatEvent;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.gson.GsonComponentSerializer;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.Tag;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.common.ServerboundCustomClickActionPacket;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.item.ItemEntity;
import org.beichenmc.paperbridge.agent.BridgeHooks;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.PortalType;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.BlockState;
import org.bukkit.block.data.BlockData;
import org.bukkit.craftbukkit.CraftServer;
import org.bukkit.craftbukkit.block.CraftBlockStates;
import org.bukkit.craftbukkit.block.data.CraftBlockData;
import org.bukkit.craftbukkit.damage.CraftDamageSource;
import org.bukkit.craftbukkit.entity.CraftItem;
import org.bukkit.craftbukkit.entity.CraftPlayer;
import org.bukkit.craftbukkit.inventory.CraftInventoryAnvil;
import org.bukkit.craftbukkit.inventory.CraftInventoryView;
import org.bukkit.craftbukkit.inventory.CraftItemStack;
import org.bukkit.craftbukkit.inventory.view.CraftAnvilView;
import org.bukkit.damage.DamageSource;
import org.bukkit.damage.DamageType;
import org.bukkit.entity.Item;
import org.bukkit.entity.Player;
import org.bukkit.event.Cancellable;
import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockDropItemEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.block.LeavesDecayEvent;
import org.bukkit.event.enchantment.EnchantItemEvent;
import org.bukkit.event.entity.CreatureSpawnEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.entity.EntityPickupItemEvent;
import org.bukkit.event.entity.EntityPortalEvent;
import org.bukkit.event.entity.EntityPotionEffectEvent;
import org.bukkit.event.entity.EntityRegainHealthEvent;
import org.bukkit.event.entity.EntityRemoveEvent;
import org.bukkit.event.entity.ExplosionPrimeEvent;
import org.bukkit.event.entity.FoodLevelChangeEvent;
import org.bukkit.event.entity.ItemSpawnEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.entity.PotionSplashEvent;
import org.bukkit.event.entity.ProjectileHitEvent;
import org.bukkit.event.entity.ProjectileLaunchEvent;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.CraftItemEvent;
import org.bukkit.event.inventory.InventoryAction;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.event.inventory.PrepareAnvilEvent;
import org.bukkit.event.inventory.PrepareItemCraftEvent;
import org.bukkit.event.player.AsyncPlayerChatEvent;
import org.bukkit.event.player.AsyncPlayerPreLoginEvent;
import org.bukkit.event.player.PlayerAdvancementDoneEvent;
import org.bukkit.event.player.PlayerAnimationEvent;
import org.bukkit.event.player.PlayerAnimationType;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.player.PlayerFishEvent;
import org.bukkit.event.player.PlayerGameModeChangeEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerItemConsumeEvent;
import org.bukkit.event.player.PlayerItemDamageEvent;
import org.bukkit.event.player.PlayerItemHeldEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerLoginEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerPortalEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerResourcePackStatusEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.event.player.PlayerToggleSneakEvent;
import org.bukkit.event.weather.ThunderChangeEvent;
import org.bukkit.event.weather.WeatherChangeEvent;
import org.bukkit.event.world.LootGenerateEvent;
import org.bukkit.event.world.WorldLoadEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryView;
import org.bukkit.inventory.ItemStack;
import org.bukkit.loot.LootContext;
import org.bukkit.loot.LootTable;
import org.bukkit.plugin.PluginManager;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.lang.reflect.Field;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Translates BeichenMC {@code NativeEvent} envelopes into Bukkit/Paper events,
 * invokes Paper's {@link PluginManager#callEvent(Event)}, and serializes any
 * cancellation/mutation back into {@code NativeEventOutcome} JSON.
 */
public final class EventDispatcher {

    // Bit positions matching beichen_native_abi::protocol::event_mask
    private static final long BIT_JOIN = 1L << 0;
    private static final long BIT_QUIT = 1L << 1;
    private static final long BIT_CHAT = 1L << 2;
    private static final long BIT_COMMAND_PREPROCESS = 1L << 3;
    private static final long BIT_BLOCK_BREAK = 1L << 4;
    private static final long BIT_BLOCK_PLACE = 1L << 5;
    private static final long BIT_BLOCK_DROP_ITEM = 1L << 6;
    private static final long BIT_BLOCK_INTERACT = 1L << 7;
    private static final long BIT_EXPLODE = 1L << 8;
    private static final long BIT_DAMAGE_PLAYER = 1L << 9;
    private static final long BIT_DAMAGE_ENTITY = 1L << 10;
    private static final long BIT_DEATH_PLAYER = 1L << 11;
    private static final long BIT_DEATH_MOB = 1L << 12;
    private static final long BIT_RESPAWN = 1L << 13;
    private static final long BIT_MOVE = 1L << 14;
    private static final long BIT_TELEPORT = 1L << 15;
    private static final long BIT_PORTAL = 1L << 16;
    private static final long BIT_ENTITY_PORTAL = 1L << 17;
    private static final long BIT_DIMENSION_CHANGE = 1L << 18;
    private static final long BIT_GAMEMODE_CHANGE = 1L << 19;
    private static final long BIT_ITEM_USE = 1L << 20;
    private static final long BIT_ITEM_CONSUME = 1L << 21;
    private static final long BIT_ITEM_DAMAGE = 1L << 22;
    private static final long BIT_ITEM_HELD = 1L << 23;
    private static final long BIT_DROP_ITEM = 1L << 24;
    private static final long BIT_PICKUP_ITEM = 1L << 25;
    private static final long BIT_INVENTORY_CLICK = 1L << 26;
    private static final long BIT_INVENTORY_DRAG = 1L << 27;
    private static final long BIT_GUI_CLICK = 1L << 28;
    private static final long BIT_MENU_CLOSE = 1L << 29;
    private static final long BIT_CRAFT_ITEM = 1L << 30;
    private static final long BIT_PREPARE_CRAFT = 1L << 31;
    private static final long BIT_PREPARE_ANVIL = 1L << 32;
    private static final long BIT_ENCHANT_ITEM = 1L << 33;
    private static final long BIT_FOOD_LEVEL_CHANGE = 1L << 34;
    private static final long BIT_REGAIN_HEALTH = 1L << 35;
    private static final long BIT_POTION_EFFECT = 1L << 36;
    private static final long BIT_POTION_SPLASH = 1L << 37;
    private static final long BIT_PROJECTILE_LAUNCH = 1L << 38;
    private static final long BIT_PROJECTILE_IMPACT = 1L << 39;
    private static final long BIT_EXPLOSION_PRIME = 1L << 40;
    private static final long BIT_CREATURE_SPAWN = 1L << 41;
    private static final long BIT_ENTITY_REMOVE = 1L << 42;
    private static final long BIT_ENTITY_INTERACT = 1L << 43;
    private static final long BIT_VILLAGER_INTERACT = 1L << 44;
    private static final long BIT_LEAVES_DECAY = 1L << 47;
    private static final long BIT_ITEM_SPAWN = 1L << 48;
    private static final long BIT_ADVANCEMENT = 1L << 49;
    private static final long BIT_RESOURCE_PACK_STATUS = 1L << 50;
    private static final long BIT_PLUGIN_MESSAGE = 1L << 51;
    private static final long BIT_CUSTOM_CLICK = 1L << 52;
    private static final long BIT_SPECTATE_START = 1L << 53;
    private static final long BIT_FISH = 1L << 54;
    private static final long BIT_WEATHER_CHANGE = 1L << 55;
    private static final long BIT_WORLD_LOAD = 1L << 56;
    private static final long BIT_SNEAK = 1L << 57;
    private static final long BIT_SWING = 1L << 58;
    private static final long BIT_COMBAT_PACKETS = 1L << 59;
    private static final long BIT_LOOT_GENERATE = 1L << 61;
    private static final long BIT_INVENTORY_CHANGED = 1L << 62;

    private final MinecraftServer server;
    private final VirtualPlayerManager players;
    private final PacketPassthrough passthrough;
    private final Field anvilRenameTextField;

    public EventDispatcher(
        MinecraftServer server,
        VirtualPlayerManager players,
        PacketPassthrough passthrough
    ) {
        this.server = server;
        this.players = players;
        this.passthrough = passthrough;
        Field f = null;
        try {
            f = CraftInventoryAnvil.class.getDeclaredField("renameText");
            f.setAccessible(true);
        } catch (Throwable ignored) {}
        this.anvilRenameTextField = f;
    }

    /**
     * Computes the exact bitmask of BeichenMC events that have at least one active
     * Bukkit/Paper listener registered (plus mandatory session, sneak-dismount & GUI lifecycle bits).
     */
    public long computeListenedMask() {
        // Always subscribe to Join, Quit, GUI click/close, Dialog custom clicks, sneak (for passenger dismount),
        // combat packets, and push-based inventory deltas.
        long mask = BIT_JOIN | BIT_QUIT | BIT_GUI_CLICK | BIT_MENU_CLOSE | BIT_CUSTOM_CLICK
            | BIT_PLUGIN_MESSAGE | BIT_SNEAK | BIT_COMBAT_PACKETS | BIT_INVENTORY_CHANGED;
        if (hasListeners(AsyncChatEvent.getHandlerList()) || hasListeners(AsyncPlayerChatEvent.getHandlerList())) {
            mask |= BIT_CHAT;
        }
        if (hasListeners(PrepareAnvilEvent.getHandlerList())) {
            mask |= BIT_PREPARE_ANVIL;
        }
        if (hasListeners(PlayerCommandPreprocessEvent.getHandlerList())) mask |= BIT_COMMAND_PREPROCESS;
        if (hasListeners(BlockBreakEvent.getHandlerList())) mask |= BIT_BLOCK_BREAK;
        if (hasListeners(BlockPlaceEvent.getHandlerList())) mask |= BIT_BLOCK_PLACE;
        if (hasListeners(BlockDropItemEvent.getHandlerList())) mask |= BIT_BLOCK_DROP_ITEM;
        if (hasListeners(EntityExplodeEvent.getHandlerList()) || hasListeners(BlockExplodeEvent.getHandlerList())) {
            mask |= BIT_EXPLODE;
        }
        if (hasListeners(LootGenerateEvent.getHandlerList())) mask |= BIT_LOOT_GENERATE;
        if (hasListeners(PlayerInteractEvent.getHandlerList())) mask |= BIT_BLOCK_INTERACT | BIT_ITEM_USE;
        if (hasListeners(PlayerInteractEntityEvent.getHandlerList())) {
            mask |= BIT_ENTITY_INTERACT | BIT_VILLAGER_INTERACT;
        }
        if (hasListeners(EntityDamageEvent.getHandlerList()) || hasListeners(EntityDamageByEntityEvent.getHandlerList())) {
            mask |= BIT_DAMAGE_PLAYER | BIT_DAMAGE_ENTITY;
        }
        if (hasListeners(PlayerDeathEvent.getHandlerList())) mask |= BIT_DEATH_PLAYER;
        if (hasListeners(EntityDeathEvent.getHandlerList())) mask |= BIT_DEATH_MOB;
        if (hasListeners(PlayerRespawnEvent.getHandlerList())) mask |= BIT_RESPAWN;
        if (hasListeners(PlayerMoveEvent.getHandlerList())) mask |= BIT_MOVE;
        if (hasListeners(PlayerTeleportEvent.getHandlerList())) mask |= BIT_TELEPORT;
        if (hasListeners(PlayerPortalEvent.getHandlerList())) mask |= BIT_PORTAL;
        if (hasListeners(EntityPortalEvent.getHandlerList())) mask |= BIT_ENTITY_PORTAL;
        if (hasListeners(PlayerChangedWorldEvent.getHandlerList())) mask |= BIT_DIMENSION_CHANGE;
        if (hasListeners(PlayerGameModeChangeEvent.getHandlerList())) mask |= BIT_GAMEMODE_CHANGE;
        if (hasListeners(PlayerItemConsumeEvent.getHandlerList())) mask |= BIT_ITEM_CONSUME;
        if (hasListeners(PlayerItemDamageEvent.getHandlerList())) mask |= BIT_ITEM_DAMAGE;
        if (hasListeners(PlayerItemHeldEvent.getHandlerList())) mask |= BIT_ITEM_HELD;
        if (hasListeners(PlayerDropItemEvent.getHandlerList())) mask |= BIT_DROP_ITEM;
        if (hasListeners(EntityPickupItemEvent.getHandlerList())) mask |= BIT_PICKUP_ITEM;
        if (hasListeners(InventoryClickEvent.getHandlerList())) mask |= BIT_INVENTORY_CLICK;
        if (hasListeners(InventoryDragEvent.getHandlerList())) mask |= BIT_INVENTORY_DRAG;
        if (hasListeners(CraftItemEvent.getHandlerList())) mask |= BIT_CRAFT_ITEM;
        if (hasListeners(PrepareItemCraftEvent.getHandlerList())) mask |= BIT_PREPARE_CRAFT;
        if (hasListeners(EnchantItemEvent.getHandlerList())) mask |= BIT_ENCHANT_ITEM;
        if (hasListeners(FoodLevelChangeEvent.getHandlerList())) mask |= BIT_FOOD_LEVEL_CHANGE;
        if (hasListeners(EntityRegainHealthEvent.getHandlerList())) mask |= BIT_REGAIN_HEALTH;
        if (hasListeners(EntityPotionEffectEvent.getHandlerList())) mask |= BIT_POTION_EFFECT;
        if (hasListeners(PotionSplashEvent.getHandlerList())) mask |= BIT_POTION_SPLASH;
        if (hasListeners(ProjectileLaunchEvent.getHandlerList())) mask |= BIT_PROJECTILE_LAUNCH;
        if (hasListeners(ProjectileHitEvent.getHandlerList())) mask |= BIT_PROJECTILE_IMPACT;
        if (hasListeners(ExplosionPrimeEvent.getHandlerList())) mask |= BIT_EXPLOSION_PRIME;
        if (hasListeners(CreatureSpawnEvent.getHandlerList())) mask |= BIT_CREATURE_SPAWN;
        if (hasListeners(EntityRemoveEvent.getHandlerList())
            || hasListeners(com.destroystokyo.paper.event.entity.EntityRemoveFromWorldEvent.getHandlerList())) {
            mask |= BIT_ENTITY_REMOVE;
        }
        if (hasListeners(LeavesDecayEvent.getHandlerList())) mask |= BIT_LEAVES_DECAY;
        if (hasListeners(ItemSpawnEvent.getHandlerList())) mask |= BIT_ITEM_SPAWN;
        if (hasListeners(PlayerAdvancementDoneEvent.getHandlerList())) mask |= BIT_ADVANCEMENT;
        if (hasListeners(com.destroystokyo.paper.event.player.PlayerStartSpectatingEntityEvent.getHandlerList())) {
            mask |= BIT_SPECTATE_START;
        }
        if (hasListeners(PlayerFishEvent.getHandlerList())) mask |= BIT_FISH;
        if (hasListeners(PlayerResourcePackStatusEvent.getHandlerList())) mask |= BIT_RESOURCE_PACK_STATUS;
        if (hasListeners(WeatherChangeEvent.getHandlerList()) || hasListeners(ThunderChangeEvent.getHandlerList())) {
            mask |= BIT_WEATHER_CHANGE;
        }
        if (hasListeners(WorldLoadEvent.getHandlerList())) mask |= BIT_WORLD_LOAD;
        if (hasListeners(PlayerToggleSneakEvent.getHandlerList())) mask |= BIT_SNEAK;
        if (hasListeners(PlayerAnimationEvent.getHandlerList())) mask |= BIT_SWING;
        return mask;
    }

    private static boolean hasListeners(HandlerList list) {
        return list != null && list.getRegisteredListeners().length > 0;
    }

    public byte[] dispatch(int kind, byte[] eventJson) {
        JsonObject outcome = new JsonObject();
        outcome.addProperty("cancelled", false);
        outcome.addProperty("suppress_drops", false);
        outcome.addProperty("suppress_death_message", false);
        outcome.addProperty("clear_result", false);
        outcome.addProperty("respawn_spectator", false);

        if (eventJson == null || eventJson.length == 0) {
            return NativeHost.GSON.toJson(outcome).getBytes(StandardCharsets.UTF_8);
        }

        String type = null;
        try {
            JsonObject ev = JsonParser.parseString(new String(eventJson, StandardCharsets.UTF_8)).getAsJsonObject();
            type = NativeHost.str(ev, "event");
            if (type == null) {
                return NativeHost.GSON.toJson(outcome).getBytes(StandardCharsets.UTF_8);
            }
            PluginManager pm = Bukkit.getPluginManager();
            switch (type) {
                case "join" -> handleJoin(pm, ev);
                case "quit" -> handleQuit(pm, ev);
                case "chat" -> handleChat(pm, ev, outcome);
                case "command_preprocess" -> handleCommandPreprocess(pm, ev, outcome);
                case "block_break" -> handleBlockBreak(pm, ev, outcome);
                case "block_place" -> handleBlockPlace(pm, ev, outcome);
                case "block_drop_item" -> handleBlockDropItem(pm, ev, outcome);
                case "explode" -> handleExplode(pm, ev, outcome);
                case "loot_generate" -> handleLootGenerate(pm, ev, outcome);
                case "block_interact" -> handleBlockInteract(pm, ev, outcome);
                case "entity_interact" -> handleEntityInteract(pm, ev, outcome);
                case "villager_interact" -> handleVillagerInteract(pm, ev, outcome);
                case "damage_player" -> handleDamagePlayer(pm, ev, outcome);
                case "damage_entity" -> handleDamageEntity(pm, ev, outcome);
                case "death_player" -> handleDeathPlayer(pm, ev, outcome);
                case "death_mob" -> handleDeathMob(pm, ev, outcome);
                case "respawn" -> handleRespawn(pm, ev, outcome);
                case "move" -> handleMove(pm, ev, outcome);
                case "teleport" -> handleTeleport(pm, ev, outcome);
                case "portal" -> handlePortal(pm, ev, outcome);
                case "entity_portal" -> handleEntityPortal(pm, ev, outcome);
                case "dimension_change" -> handleDimensionChange(pm, ev);
                case "game_mode_change" -> handleGameModeChange(pm, ev);
                case "item_use" -> handleItemUse(pm, ev, outcome);
                case "item_consume" -> handleItemConsume(pm, ev, outcome);
                case "item_damage" -> handleItemDamage(pm, ev, outcome);
                case "item_held" -> handleItemHeld(pm, ev, outcome);
                case "drop_item" -> handleDropItem(pm, ev, outcome);
                case "pickup_item" -> handlePickupItem(pm, ev, outcome);
                case "inventory_click" -> handleInventoryClick(pm, ev, outcome);
                case "inventory_drag" -> handleInventoryDrag(pm, ev, outcome);
                case "inventory_changed" -> handleInventoryChanged(ev);
                case "gui_click" -> handleGuiClick(pm, ev, outcome);
                case "menu_close" -> handleMenuClose(pm, ev);
                case "craft_item" -> handleCraftItem(pm, ev, outcome);
                case "prepare_item_craft" -> handlePrepareItemCraft(pm, ev, outcome);
                case "prepare_anvil" -> handlePrepareAnvil(pm, ev, outcome);
                case "enchant_item" -> handleEnchantItem(pm, ev, outcome);
                case "food_level_change" -> handleFoodLevelChange(pm, ev, outcome);
                case "regain_health" -> handleRegainHealth(pm, ev, outcome);
                case "potion_effect" -> handlePotionEffect(pm, ev, outcome);
                case "potion_splash" -> handlePotionSplash(pm, ev, outcome);
                case "projectile_launch" -> handleProjectileLaunch(pm, ev, outcome);
                case "projectile_impact" -> handleProjectileImpact(pm, ev, outcome);
                case "explosion_prime" -> handleExplosionPrime(pm, ev, outcome);
                case "creature_spawn" -> handleCreatureSpawn(pm, ev, outcome);
                case "entity_remove" -> handleEntityRemove(pm, ev);
                case "leaves_decay" -> handleLeavesDecay(pm, ev, outcome);
                case "item_spawn" -> handleItemSpawn(pm, ev, outcome);
                case "advancement" -> handleAdvancement(pm, ev);
                case "spectate_start" -> handleSpectateStart(pm, ev, outcome);
                case "fish" -> handleFish(pm, ev, outcome);
                case "resource_pack_status" -> handleResourcePackStatus(pm, ev);
                case "plugin_message" -> handlePluginMessage(ev);
                case "custom_click" -> handleCustomClick(pm, ev);
                case "weather_change" -> handleWeatherChange(pm, ev, outcome);
                case "world_load" -> handleWorldLoad(pm, ev);
                case "sneak" -> handleSneak(pm, ev);
                case "swing" -> handleSwing(pm, ev);
                case "hotbar_packet" -> players.injectInboundCombatPacket(ev.get("eid").getAsInt(), "hotbar");
                case "client_tick_end" -> players.injectInboundCombatPacket(ev.get("eid").getAsInt(), "client_tick_end");
                case "attack_packet" -> players.injectInboundCombatPacket(ev.get("eid").getAsInt(), "attack");
                default -> {
                    // Other event kinds have no active Bukkit translation required yet.
                }
            }
        } catch (Throwable t) {
            NativeHost.warn("Exception dispatching Paper event '" + type + "': " + t);
            t.printStackTrace();
            if (isFailClosedEventType(type)) {
                outcome.addProperty("cancelled", true);
            }
        }

        return NativeHost.GSON.toJson(outcome).getBytes(StandardCharsets.UTF_8);
    }

    private static boolean isFailClosedEventType(String type) {
        if (type == null) return false;
        return switch (type) {
            case "chat", "command_preprocess", "block_break", "block_place",
                 "block_interact", "damage_player", "inventory_click", "gui_click" -> true;
            default -> false;
        };
    }

    private void handleInventoryChanged(JsonObject ev) {
        if (!ev.has("eid") || !ev.has("changes") || !ev.get("changes").isJsonArray()) return;
        players.applyHostInventoryDelta(ev.get("eid").getAsInt(), ev.getAsJsonArray("changes"));
    }

    private void handleJoin(PluginManager pm, JsonObject ev) {
        JsonObject dto = ev.getAsJsonObject("player");
        if (dto == null) return;
        UUID uuid = UUID.fromString(dto.get("uuid").getAsString());
        String name = dto.get("name").getAsString();
        InetAddress inetAddr = InetAddress.getLoopbackAddress();
        String ipStr = NativeHost.str(dto, "remote_ip");
        if (ipStr != null && !ipStr.isEmpty()) {
            try {
                inetAddr = InetAddress.getByName(ipStr);
            } catch (Throwable ignored) {}
        }

        // Step 1: Initialize the virtual Netty channel & run ChannelInitializeListenerHolder /
        // ViaVersion / PacketEvents injection BEFORE AsyncPlayerPreLoginEvent / PlayerLoginEvent
        // so PacketEvents injects cleanly on channel init without logging "Late injection detected".
        VirtualPlayerManager.PreparedChannel prep = players.prepareChannel(dto);

        // Step 2: Dispatch AsyncPlayerPreLoginEvent off the primary tick thread (required by LuckPerms
        // and other storage-backed plugins that preload player data before PlayerLoginEvent), using
        // Paper's 8-arg constructor so getHostname() and getPlayerProfile() are accurately populated.
        final AtomicBoolean preLoginDenied = new AtomicBoolean(false);
        final AtomicReference<Component> preLoginKickComp = new AtomicReference<>(null);
        if (hasListeners(AsyncPlayerPreLoginEvent.getHandlerList())) {
            final InetAddress preAddr = inetAddr;
            final com.destroystokyo.paper.profile.PlayerProfile bukkitProfile =
                com.destroystokyo.paper.profile.CraftPlayerProfile.asBukkitCopy(prep.profile());
            final InetSocketAddress rawSockAddr = new InetSocketAddress(preAddr, prep.port());
            final String preHostname = prep.hostname();
            PaperBridgeRuntime rt = PaperBridgeRuntime.get();
            if (rt != null) {
                boolean completed = rt.runAsyncWithHostPump(stillActive -> {
                    try {
                        AsyncPlayerPreLoginEvent pre = new AsyncPlayerPreLoginEvent(
                            name,
                            preAddr,
                            rawSockAddr,
                            uuid,
                            false,
                            bukkitProfile,
                            preHostname,
                            null
                        );
                        pm.callEvent(pre);
                        if (stillActive.getAsBoolean()
                            && pre.getLoginResult() != AsyncPlayerPreLoginEvent.Result.ALLOWED) {
                            preLoginDenied.set(true);
                            preLoginKickComp.set(pre.kickMessage());
                        }
                    } catch (Throwable t) {
                        NativeHost.warn("AsyncPlayerPreLoginEvent error for " + name + ": " + t);
                    }
                }, 500L);
                if (!completed) {
                    NativeHost.warn("AsyncPlayerPreLoginEvent timed out for " + name);
                }
            } else {
                try {
                    CompletableFuture.runAsync(() -> {
                        AsyncPlayerPreLoginEvent pre = new AsyncPlayerPreLoginEvent(
                            name, preAddr, rawSockAddr, uuid, false, bukkitProfile, preHostname, null
                        );
                        pm.callEvent(pre);
                        if (pre.getLoginResult() != AsyncPlayerPreLoginEvent.Result.ALLOWED) {
                            preLoginDenied.set(true);
                            preLoginKickComp.set(pre.kickMessage());
                        }
                    }).get(500, TimeUnit.MILLISECONDS);
                } catch (Throwable t) {
                    NativeHost.warn("AsyncPlayerPreLoginEvent wait warning for " + name + ": " + t);
                }
            }
        }
        if (preLoginDenied.get()) {
            Component kickComp = preLoginKickComp.get();
            String kickJson = kickComp != null
                ? GsonComponentSerializer.gson().serialize(kickComp)
                : "{\"text\":\"Disconnected\"}";
            int eid = dto.get("eid").getAsInt();
            NativeHost.kickPlayer(eid, kickJson);
            players.handleQuit(eid);
            return;
        }

        // Step 3: Register the virtual ServerPlayer on the pre-initialized channel.
        ServerPlayer sp = players.finishJoin(dto, prep);
        if (sp == null) return;
        CraftPlayer cp = sp.getBukkitEntity();

        // Step 4: Dispatch PlayerLoginEvent before SpawnLocation / Join so LuckPerms (Permissible injection),
        // PacketEvents (User <-> Player binding), and SuperVanish initialize cleanly.
        if (hasListeners(PlayerLoginEvent.getHandlerList())) {
            try {
                PlayerLoginEvent loginEvent = new PlayerLoginEvent(cp, prep.hostname(), inetAddr, inetAddr);
                pm.callEvent(loginEvent);
                if (loginEvent.getResult() != PlayerLoginEvent.Result.ALLOWED) {
                    Component kickComp = loginEvent.kickMessage();
                    String kickJson = kickComp != null
                        ? GsonComponentSerializer.gson().serialize(kickComp)
                        : "{\"text\":\"Disconnected\"}";
                    NativeHost.kickPlayer(sp.getId(), kickJson);
                    players.handleQuit(sp.getId());
                    return;
                }
            } catch (Throwable t) {
                NativeHost.warn("PlayerLoginEvent error for " + name + ": " + t);
            }
        }

        Location initial = cp.getLocation();
        Location spawnLoc = firePlayerSpawnLocationEvent(pm, cp, initial);
        if (spawnLoc != null && spawnLoc.getWorld() != null
            && (spawnLoc.getWorld() != initial.getWorld() || spawnLoc.distanceSquared(initial) > 0.01)) {
            PaperBridgeRuntime rt = PaperBridgeRuntime.get();
            if (rt != null) {
                rt.onPlayerTeleport(cp, spawnLoc);
            }
        }
        PlayerJoinEvent event = new PlayerJoinEvent(cp, (Component) null);
        pm.callEvent(event);
    }

    @SuppressWarnings("removal")
    private static Location firePlayerSpawnLocationEvent(PluginManager pm, CraftPlayer cp, Location initial) {
        org.spigotmc.event.player.PlayerSpawnLocationEvent spawnEvent =
            new org.spigotmc.event.player.PlayerSpawnLocationEvent(cp, initial);
        pm.callEvent(spawnEvent);
        return spawnEvent.getSpawnLocation();
    }

    private void handleQuit(PluginManager pm, JsonObject ev) {
        int eid = ev.get("eid").getAsInt();
        ServerPlayer sp = players.byEid(eid);
        if (sp != null) {
            PlayerQuitEvent event = new PlayerQuitEvent(
                sp.getBukkitEntity(),
                (Component) null,
                PlayerQuitEvent.QuitReason.DISCONNECTED
            );
            pm.callEvent(event);
        }
        players.handleQuit(eid);
    }

    @SuppressWarnings("deprecation")
    private void handleChat(PluginManager pm, JsonObject ev, JsonObject outcome) {
        CraftPlayer cp = players.craftByEid(ev.get("eid").getAsInt());
        if (cp == null) return;
        String origMsg = ev.get("message").getAsString();
        boolean fireModern = hasListeners(AsyncChatEvent.getHandlerList());
        boolean fireLegacy = hasListeners(AsyncPlayerChatEvent.getHandlerList());
        if (!fireModern && !fireLegacy) return;

        // Snapshot audience/recipient collections on the tick thread before handing off to the async worker.
        final Set<net.kyori.adventure.audience.Audience> viewers = fireModern
            ? new HashSet<>(Bukkit.getOnlinePlayers())
            : null;
        if (viewers != null) {
            viewers.add(Bukkit.getConsoleSender());
        }
        final Set<Player> recipients = fireLegacy ? new HashSet<>(Bukkit.getOnlinePlayers()) : null;

        final AtomicReference<String> currentMsgRef = new AtomicReference<>(origMsg);
        final AtomicBoolean cancelledRef = new AtomicBoolean(false);

        PaperBridgeRuntime rt = PaperBridgeRuntime.get();
        boolean completed;
        if (rt != null) {
            completed = rt.runAsyncWithHostPump(stillActive -> {
                String msg = origMsg;
                boolean cancelled = false;
                if (fireModern) {
                    Component initialComp = Component.text(msg);
                    AsyncChatEvent event = new AsyncChatEvent(
                        true,
                        cp,
                        viewers,
                        io.papermc.paper.chat.ChatRenderer.defaultRenderer(),
                        initialComp,
                        initialComp,
                        null
                    );
                    pm.callEvent(event);
                    if (event.isCancelled()) {
                        cancelled = true;
                    } else if (event.message() != null && !event.message().equals(initialComp)) {
                        String formatted = LegacyComponentSerializer.legacySection().serialize(event.message());
                        if (formatted != null) {
                            msg = formatted;
                        }
                    }
                }

                if (!cancelled && fireLegacy && stillActive.getAsBoolean()) {
                    AsyncPlayerChatEvent legacy = new AsyncPlayerChatEvent(true, cp, msg, recipients);
                    pm.callEvent(legacy);
                    if (legacy.isCancelled()) {
                        cancelled = true;
                    } else if (legacy.getMessage() != null) {
                        msg = legacy.getMessage();
                    }
                }

                if (stillActive.getAsBoolean()) {
                    cancelledRef.set(cancelled);
                    currentMsgRef.set(msg);
                }
            }, 500L);
            if (!completed) {
                NativeHost.warn("Async chat event timed out for " + cp.getName() + "; failing closed (cancelling message)");
                outcome.addProperty("cancelled", true);
                return;
            }
        } else {
            try {
                CompletableFuture.runAsync(() -> {
                    String msg = origMsg;
                    boolean cancelled = false;
                    if (fireModern) {
                        Component initialComp = Component.text(msg);
                        AsyncChatEvent event = new AsyncChatEvent(
                            true, cp, viewers, io.papermc.paper.chat.ChatRenderer.defaultRenderer(), initialComp, initialComp, null
                        );
                        pm.callEvent(event);
                        if (event.isCancelled()) cancelled = true;
                        else if (event.message() != null && !event.message().equals(initialComp)) {
                            String formatted = LegacyComponentSerializer.legacySection().serialize(event.message());
                            if (formatted != null) msg = formatted;
                        }
                    }
                    if (!cancelled && fireLegacy) {
                        AsyncPlayerChatEvent legacy = new AsyncPlayerChatEvent(true, cp, msg, recipients);
                        pm.callEvent(legacy);
                        if (legacy.isCancelled()) cancelled = true;
                        else if (legacy.getMessage() != null) msg = legacy.getMessage();
                    }
                    cancelledRef.set(cancelled);
                    currentMsgRef.set(msg);
                }).get(500, TimeUnit.MILLISECONDS);
            } catch (Throwable t) {
                NativeHost.warn("Async chat event failed/timed out for " + cp.getName() + "; failing closed: " + t);
                outcome.addProperty("cancelled", true);
                return;
            }
        }

        if (cancelledRef.get()) {
            outcome.addProperty("cancelled", true);
        } else {
            String finalMsg = currentMsgRef.get();
            if (finalMsg != null && !finalMsg.equals(origMsg)) {
                outcome.addProperty("message", finalMsg);
            }
        }
    }

    private void handleCommandPreprocess(PluginManager pm, JsonObject ev, JsonObject outcome) {
        if (!ev.has("player_eid") || ev.get("player_eid").isJsonNull()) return;
        CraftPlayer cp = players.craftByEid(ev.get("player_eid").getAsInt());
        if (cp == null) return;
        String name = ev.get("name").getAsString();
        List<String> args = new ArrayList<>();
        if (ev.has("args") && ev.get("args").isJsonArray()) {
            for (JsonElement a : ev.getAsJsonArray("args")) {
                args.add(a.getAsString());
            }
        }
        String line = "/" + name + (args.isEmpty() ? "" : " " + String.join(" ", args));
        PlayerCommandPreprocessEvent event = new PlayerCommandPreprocessEvent(cp, line);
        pm.callEvent(event);
        if (event.isCancelled()) {
            outcome.addProperty("cancelled", true);
        } else if (!event.getMessage().equals(line)) {
            String updated = event.getMessage().startsWith("/") ? event.getMessage().substring(1) : event.getMessage();
            String[] parts = updated.split(" ", -1);
            if (parts.length > 0) {
                outcome.addProperty("command_name", parts[0]);
                JsonArray newArgs = new JsonArray();
                for (int i = 1; i < parts.length; i++) newArgs.add(parts[i]);
                outcome.add("command_args", newArgs);
            }
        }
    }

    private void handleBlockBreak(PluginManager pm, JsonObject ev, JsonObject outcome) {
        CraftPlayer cp = players.craftByEid(ev.get("eid").getAsInt());
        if (cp == null) return;
        Block block = resolveBlock(ev);
        if (block == null) return;
        BlockBreakEvent event = new BlockBreakEvent(block, cp);
        int initialExp = event.getExpToDrop();
        pm.callEvent(event);
        if (event.isCancelled()) {
            outcome.addProperty("cancelled", true);
        } else {
            if (!event.isDropItems()) {
                outcome.addProperty("suppress_drops", true);
            }
            if (event.getExpToDrop() != initialExp) {
                outcome.addProperty("dropped_xp", event.getExpToDrop());
            }
        }
    }

    private void handleBlockPlace(PluginManager pm, JsonObject ev, JsonObject outcome) {
        CraftPlayer cp = players.craftByEid(ev.get("eid").getAsInt());
        if (cp == null) return;
        players.syncInventoryFromHost(cp.getHandle(), server.getTickCount(), false);
        Block block = resolveBlock(ev);
        if (block == null) return;
        // Capture the existing (replaced) block state BEFORE applying the placed-state override.
        BlockState replacedState = block.getState();
        net.minecraft.world.level.block.state.BlockState placedNms = resolveEventBlockState(ev);
        PaperBridgeRuntime rt = PaperBridgeRuntime.get();
        if (rt != null && placedNms != null) {
            rt.setTempBlockOverride(block.getWorld().getName(), block.getX(), block.getY(), block.getZ(), placedNms);
        }
        try {
            BlockPlaceEvent event = new BlockPlaceEvent(
                block,
                replacedState,
                block,
                cp.getInventory().getItemInMainHand(),
                cp,
                true,
                EquipmentSlot.HAND
            );
            pm.callEvent(event);
            if (event.isCancelled()) outcome.addProperty("cancelled", true);
        } finally {
            if (rt != null) {
                rt.clearTempBlockOverride();
            }
        }
    }

    private void handleBlockDropItem(PluginManager pm, JsonObject ev, JsonObject outcome) {
        CraftPlayer cp = players.craftByEid(ev.get("eid").getAsInt());
        if (cp == null) return;
        ServerLevel lvl = players.resolveLevel(NativeHost.str(ev, "world"));
        JsonObject pos = ev.getAsJsonObject("pos");
        if (lvl == null || pos == null) return;
        int x = pos.get("x").getAsInt();
        int y = pos.get("y").getAsInt();
        int z = pos.get("z").getAsInt();
        BlockPos bp = new BlockPos(x, y, z);
        Block block = lvl.getWorld().getBlockAt(x, y, z);

        net.minecraft.world.level.block.state.BlockState brokenNms = resolveEventBlockState(ev);
        BlockState blockState = (brokenNms != null)
            ? CraftBlockStates.getBlockState(lvl.getWorld(), bp, brokenNms, null)
            : block.getState();

        List<Item> items = new ArrayList<>();
        CraftServer cs = (CraftServer) Bukkit.getServer();
        boolean hadInitialDrops = false;
        if (ev.has("drops_b64") && ev.get("drops_b64").isJsonArray()) {
            for (JsonElement el : ev.getAsJsonArray("drops_b64")) {
                net.minecraft.world.item.ItemStack nmsStack = passthrough.decodeNmsStack(el.getAsString());
                if (!nmsStack.isEmpty()) {
                    hadInitialDrops = true;
                    ItemEntity ie = new ItemEntity(lvl, x + 0.5, y + 0.5, z + 0.5, nmsStack);
                    items.add(new CraftItem(cs, ie));
                }
            }
        }

        BlockDropItemEvent event = new BlockDropItemEvent(block, blockState, cp, items);
        pm.callEvent(event);
        if (event.isCancelled()) {
            outcome.addProperty("cancelled", true);
            outcome.addProperty("suppress_drops", true);
        } else {
            JsonArray outDrops = new JsonArray();
            for (Item it : event.getItems()) {
                if (it == null || it.isDead()) continue;
                String b64 = passthrough.encodeBukkitStack(it.getItemStack());
                if (!b64.isEmpty()) {
                    outDrops.add(b64);
                }
            }
            outcome.add("drops_b64", outDrops);
            if (outDrops.isEmpty() && hadInitialDrops) {
                outcome.addProperty("suppress_drops", true);
            }
        }
    }

    private void handleLootGenerate(PluginManager pm, JsonObject ev, JsonObject outcome) {
        CraftPlayer killer = null;
        if (ev.has("killer_eid") && !ev.get("killer_eid").isJsonNull()) {
            killer = players.craftByEid(ev.get("killer_eid").getAsInt());
        }
        World world = (killer != null) ? killer.getWorld() : server.overworld().getWorld();
        Location loc = (killer != null) ? killer.getLocation() : world.getSpawnLocation();

        String tableStr = NativeHost.str(ev, "table");
        NamespacedKey tableKey = (tableStr != null && !tableStr.isEmpty())
            ? NamespacedKey.fromString(tableStr)
            : NamespacedKey.minecraft("empty");
        if (tableKey == null) {
            tableKey = NamespacedKey.minecraft("empty");
        }
        LootTable resolvedTable = Bukkit.getLootTable(tableKey);
        if (resolvedTable == null) {
            final NamespacedKey fallbackKey = tableKey;
            resolvedTable = new LootTable() {
                @Override
                public Collection<ItemStack> populateLoot(Random random, LootContext context) {
                    return List.of();
                }

                @Override
                public void fillInventory(Inventory inventory, Random random, LootContext context) {}

                @Override
                public NamespacedKey getKey() {
                    return fallbackKey;
                }
            };
        }

        LootContext.Builder ctxBuilder = new LootContext.Builder(loc);
        if (killer != null) {
            ctxBuilder.killer(killer);
        }
        LootContext ctx = ctxBuilder.build();

        List<ItemStack> loot = new ArrayList<>();
        boolean hadInitialDrops = false;
        if (ev.has("drops_b64") && ev.get("drops_b64").isJsonArray()) {
            for (JsonElement el : ev.getAsJsonArray("drops_b64")) {
                ItemStack st = passthrough.decodeBukkitStack(el.getAsString());
                if (st != null && !st.getType().isAir()) {
                    hadInitialDrops = true;
                    loot.add(st);
                }
            }
        }

        LootGenerateEvent event = new LootGenerateEvent(world, killer, null, resolvedTable, ctx, loot, false);
        pm.callEvent(event);
        if (event.isCancelled()) {
            outcome.addProperty("cancelled", true);
            outcome.addProperty("suppress_drops", true);
        } else {
            JsonArray outDrops = new JsonArray();
            for (ItemStack st : event.getLoot()) {
                String b64 = passthrough.encodeBukkitStack(st);
                if (!b64.isEmpty()) {
                    outDrops.add(b64);
                }
            }
            outcome.add("drops_b64", outDrops);
            if (outDrops.isEmpty() && hadInitialDrops) {
                outcome.addProperty("suppress_drops", true);
            }
        }
    }

    private static net.minecraft.world.level.block.state.BlockState resolveEventBlockState(JsonObject ev) {
        if (ev.has("state_id") && !ev.get("state_id").isJsonNull()) {
            int stateId = ev.get("state_id").getAsInt();
            if (stateId >= 0) {
                return net.minecraft.world.level.block.Block.stateById(stateId);
            }
        }
        String stateStr = NativeHost.str(ev, "state");
        if (stateStr != null && !stateStr.isEmpty()) {
            try {
                BlockData bd = Bukkit.createBlockData(stateStr);
                if (bd instanceof CraftBlockData cbd) {
                    return cbd.getState();
                }
            } catch (Throwable ignored) {}
        }
        return null;
    }

    private void handleBlockInteract(PluginManager pm, JsonObject ev, JsonObject outcome) {
        CraftPlayer cp = players.craftByEid(ev.get("eid").getAsInt());
        if (cp == null) return;
        players.syncInventoryFromHost(cp.getHandle(), server.getTickCount(), false);
        Block block = resolveBlock(ev);
        if (block == null) return;
        EquipmentSlot hand = ev.get("hand").getAsInt() == 1 ? EquipmentSlot.OFF_HAND : EquipmentSlot.HAND;
        ItemStack item = hand == EquipmentSlot.OFF_HAND
            ? cp.getInventory().getItemInOffHand()
            : cp.getInventory().getItemInMainHand();
        BlockFace face = blockFaceFromOrdinal(ev.get("face").getAsInt());
        PlayerInteractEvent event = new PlayerInteractEvent(cp, Action.RIGHT_CLICK_BLOCK, item, block, face, hand);
        pm.callEvent(event);
        if (event.useInteractedBlock() == Event.Result.DENY || event.useItemInHand() == Event.Result.DENY) {
            outcome.addProperty("cancelled", true);
        }
    }

    private void handleDamagePlayer(PluginManager pm, JsonObject ev, JsonObject outcome) {
        CraftPlayer victim = players.craftByEid(ev.get("victim_eid").getAsInt());
        if (victim == null) return;
        double amount = ev.get("amount").getAsDouble();
        EntityDamageEvent.DamageCause cause = mapDamageCause(NativeHost.str(ev, "cause"));
        DamageSource source = DamageSource.builder(DamageType.GENERIC).build();

        EntityDamageEvent event;
        if (ev.has("damager_eid") && !ev.get("damager_eid").isJsonNull()) {
            CraftPlayer damager = players.craftByEid(ev.get("damager_eid").getAsInt());
            if (damager != null) {
                DamageSource pvpSource = DamageSource.builder(DamageType.PLAYER_ATTACK)
                    .withCausingEntity(damager)
                    .withDirectEntity(damager)
                    .build();
                event = createDamageByEntityEvent(damager, victim, cause, pvpSource, amount);
            } else {
                event = createDamageEvent(victim, cause, source, amount);
            }
        } else {
            event = createDamageEvent(victim, cause, source, amount);
        }
        pm.callEvent(event);
        if (event.isCancelled()) {
            outcome.addProperty("cancelled", true);
        } else if (Math.abs(event.getDamage() - amount) > 1e-4) {
            outcome.addProperty("amount", (float) event.getDamage());
        }
    }

    private void handleDeathPlayer(PluginManager pm, JsonObject ev, JsonObject outcome) {
        CraftPlayer victim = players.craftByEid(ev.get("victim_eid").getAsInt());
        if (victim == null) return;
        ServerPlayer victimSp = victim.getHandle();
        players.syncInventoryFromHost(victimSp, server.getTickCount(), false);

        ServerPlayer killerSp = null;
        if (ev.has("killer_eid") && !ev.get("killer_eid").isJsonNull()) {
            killerSp = players.byEid(ev.get("killer_eid").getAsInt());
        }

        // Attribute killer on LivingEntity so event.getEntity().getKiller() returns killer's CraftPlayer.
        BridgeHooks.enterHostSync();
        try {
            if (killerSp != null) {
                victimSp.setLastHurtByPlayer(killerSp, 100);
            } else {
                victimSp.lastHurtByPlayer = null;
                victimSp.lastHurtByPlayerMemoryTime = 0;
            }
        } finally {
            BridgeHooks.exitHostSync();
        }

        List<ItemStack> drops = new ArrayList<>();
        List<String> origDropsB64 = new ArrayList<>();
        if (ev.has("drops_b64") && ev.get("drops_b64").isJsonArray()) {
            for (JsonElement el : ev.getAsJsonArray("drops_b64")) {
                String b64 = el.getAsString();
                ItemStack st = passthrough.decodeBukkitStack(b64);
                if (st != null && !st.getType().isAir()) {
                    drops.add(st);
                    origDropsB64.add(b64);
                }
            }
        }
        Component deathMsg = Component.empty();
        String msgJson = NativeHost.str(ev, "death_message_json");
        if (msgJson != null && !msgJson.isEmpty()) {
            try {
                deathMsg = GsonComponentSerializer.gson().deserialize(msgJson);
            } catch (Throwable ignored) {}
        }
        String origDeathJson = GsonComponentSerializer.gson().serialize(deathMsg);
        int initialXp = ev.has("dropped_xp") && !ev.get("dropped_xp").isJsonNull()
            ? ev.get("dropped_xp").getAsInt()
            : 0;

        DamageSource source = (killerSp != null)
            ? new CraftDamageSource(victimSp.damageSources().playerAttack(killerSp))
            : new CraftDamageSource(victimSp.damageSources().generic());
        PlayerDeathEvent event = new PlayerDeathEvent(
            victim,
            source,
            drops,
            initialXp,
            deathMsg,
            true
        );
        pm.callEvent(event);

        if (event.getKeepInventory()) {
            outcome.addProperty("suppress_drops", true);
        } else {
            List<String> finalDropsB64 = new ArrayList<>();
            for (ItemStack st : event.getDrops()) {
                String b64 = passthrough.encodeBukkitStack(st);
                if (!b64.isEmpty()) {
                    finalDropsB64.add(b64);
                }
            }
            if (finalDropsB64.isEmpty() && !origDropsB64.isEmpty()) {
                outcome.addProperty("suppress_drops", true);
            } else if (!finalDropsB64.equals(origDropsB64)) {
                JsonArray arr = new JsonArray();
                for (String b64 : finalDropsB64) arr.add(b64);
                outcome.add("drops_b64", arr);
            }
        }
        if (!event.shouldDropExperience() || event.getKeepLevel()) {
            outcome.addProperty("dropped_xp", 0);
        } else if (event.getDroppedExp() != initialXp) {
            outcome.addProperty("dropped_xp", event.getDroppedExp());
        }
        if (event.deathMessage() == null || !event.getShowDeathMessages()) {
            outcome.addProperty("suppress_death_message", true);
        } else {
            String updatedJson = GsonComponentSerializer.gson().serialize(event.deathMessage());
            if (!updatedJson.equals(origDeathJson)) {
                outcome.addProperty("death_message_json", updatedJson);
            }
        }
    }

    private void handleRespawn(PluginManager pm, JsonObject ev, JsonObject outcome) {
        CraftPlayer cp = players.craftByEid(ev.get("eid").getAsInt());
        if (cp == null) return;
        Location initial = cp.getWorld().getSpawnLocation();
        PlayerRespawnEvent event = new PlayerRespawnEvent(cp, initial, false, false, false, PlayerRespawnEvent.RespawnReason.DEATH);
        pm.callEvent(event);
        Location dest = event.getRespawnLocation();
        if (dest != null && dest.getWorld() != null) {
            JsonObject loc = new JsonObject();
            loc.addProperty("world", dest.getWorld().getName());
            loc.addProperty("x", dest.getX());
            loc.addProperty("y", dest.getY());
            loc.addProperty("z", dest.getZ());
            loc.addProperty("yaw", dest.getYaw());
            loc.addProperty("pitch", dest.getPitch());
            outcome.add("respawn_location", loc);
        }
        if (cp.getGameMode() == GameMode.SPECTATOR) {
            outcome.addProperty("respawn_spectator", true);
        }
    }

    private void handleMove(PluginManager pm, JsonObject ev, JsonObject outcome) {
        CraftPlayer cp = players.craftByEid(ev.get("eid").getAsInt());
        if (cp == null) return;
        Location from = cp.getLocation();
        JsonObject toObj = ev.getAsJsonObject("to");
        Location to = new Location(
            cp.getWorld(),
            toObj.get("x").getAsDouble(),
            toObj.get("y").getAsDouble(),
            toObj.get("z").getAsDouble(),
            from.getYaw(),
            from.getPitch()
        );
        PlayerMoveEvent event = new PlayerMoveEvent(cp, from, to);
        pm.callEvent(event);
        if (event.isCancelled()) outcome.addProperty("cancelled", true);
    }

    private void handleTeleport(PluginManager pm, JsonObject ev, JsonObject outcome) {
        CraftPlayer cp = players.craftByEid(ev.get("eid").getAsInt());
        if (cp == null) return;
        Location from = cp.getLocation();
        JsonObject toObj = ev.getAsJsonObject("to");
        Location to = new Location(
            cp.getWorld(),
            toObj.get("x").getAsDouble(),
            toObj.get("y").getAsDouble(),
            toObj.get("z").getAsDouble(),
            from.getYaw(),
            from.getPitch()
        );
        PlayerTeleportEvent event = new PlayerTeleportEvent(cp, from, to, PlayerTeleportEvent.TeleportCause.PLUGIN);
        pm.callEvent(event);
        if (event.isCancelled()) outcome.addProperty("cancelled", true);
    }

    private void handlePortal(PluginManager pm, JsonObject ev, JsonObject outcome) {
        CraftPlayer cp = players.craftByEid(ev.get("eid").getAsInt());
        if (cp == null) return;
        Location from = cp.getLocation();
        PlayerPortalEvent event = new PlayerPortalEvent(cp, from, from, PlayerTeleportEvent.TeleportCause.NETHER_PORTAL, 0, true, 16);
        pm.callEvent(event);
        if (event.isCancelled()) outcome.addProperty("cancelled", true);
    }

    private void handleDimensionChange(PluginManager pm, JsonObject ev) {
        CraftPlayer cp = players.craftByEid(ev.get("eid").getAsInt());
        if (cp == null) return;
        ServerLevel fromLvl = players.resolveLevel(NativeHost.str(ev, "from_world"));
        ServerLevel toLvl = players.resolveLevel(NativeHost.str(ev, "to_world"));
        BridgeHooks.enterHostSync();
        try {
            players.movePlayerLevel(cp.getHandle(), toLvl);
        } finally {
            BridgeHooks.exitHostSync();
        }
        pm.callEvent(new PlayerChangedWorldEvent(cp, fromLvl.getWorld()));
    }

    private void handleGameModeChange(PluginManager pm, JsonObject ev) {
        CraftPlayer cp = players.craftByEid(ev.get("eid").getAsInt());
        if (cp == null) return;
        int mode = ev.get("mode").getAsInt();
        GameMode gm = switch (mode) {
            case 1 -> GameMode.CREATIVE;
            case 2 -> GameMode.ADVENTURE;
            case 3 -> GameMode.SPECTATOR;
            default -> GameMode.SURVIVAL;
        };
        BridgeHooks.enterHostSync();
        try {
            cp.getHandle().gameMode.changeGameModeForPlayer(VirtualPlayerManager.gameTypeFromId(mode));
        } finally {
            BridgeHooks.exitHostSync();
        }
        pm.callEvent(new PlayerGameModeChangeEvent(cp, gm, PlayerGameModeChangeEvent.Cause.PLUGIN, null));
    }

    private void handleItemUse(PluginManager pm, JsonObject ev, JsonObject outcome) {
        CraftPlayer cp = players.craftByEid(ev.get("eid").getAsInt());
        if (cp == null) return;
        players.syncInventoryFromHost(cp.getHandle(), server.getTickCount(), false);
        ItemStack stack = passthrough.decodeBukkitStack(NativeHost.str(ev, "stack_b64"));
        EquipmentSlot hand = ev.get("hand").getAsInt() == 1 ? EquipmentSlot.OFF_HAND : EquipmentSlot.HAND;
        PlayerInteractEvent event = new PlayerInteractEvent(cp, Action.RIGHT_CLICK_AIR, stack, null, BlockFace.SELF, hand);
        pm.callEvent(event);
        if (event.useItemInHand() == Event.Result.DENY) {
            outcome.addProperty("cancelled", true);
        }
    }

    private void handleItemConsume(PluginManager pm, JsonObject ev, JsonObject outcome) {
        CraftPlayer cp = players.craftByEid(ev.get("eid").getAsInt());
        if (cp == null) return;
        ItemStack stack = passthrough.decodeBukkitStack(NativeHost.str(ev, "stack_b64"));
        if (stack == null) return;
        PlayerItemConsumeEvent event = new PlayerItemConsumeEvent(cp, stack, EquipmentSlot.HAND);
        pm.callEvent(event);
        if (event.isCancelled()) outcome.addProperty("cancelled", true);
    }

    private void handleItemDamage(PluginManager pm, JsonObject ev, JsonObject outcome) {
        CraftPlayer cp = players.craftByEid(ev.get("eid").getAsInt());
        if (cp == null) return;
        players.syncInventoryFromHost(cp.getHandle(), server.getTickCount(), false);
        ItemStack stack = cp.getInventory().getItemInMainHand();
        int dmg = ev.get("amount").getAsInt();
        PlayerItemDamageEvent event = new PlayerItemDamageEvent(cp, stack, dmg, dmg);
        pm.callEvent(event);
        if (event.isCancelled()) outcome.addProperty("cancelled", true);
    }

    private void handleItemHeld(PluginManager pm, JsonObject ev, JsonObject outcome) {
        CraftPlayer cp = players.craftByEid(ev.get("eid").getAsInt());
        if (cp == null) return;
        int from = ev.get("from_slot").getAsInt();
        int to = ev.get("to_slot").getAsInt();
        PlayerItemHeldEvent event = new PlayerItemHeldEvent(cp, from, to);
        pm.callEvent(event);
        if (event.isCancelled()) {
            outcome.addProperty("cancelled", true);
        } else {
            BridgeHooks.enterHostSync();
            try {
                cp.getHandle().getInventory().setSelectedSlot(Math.max(0, Math.min(8, to)));
            } finally {
                BridgeHooks.exitHostSync();
            }
        }
    }

    static InventoryType.SlotType mapSlotType(int rawSlot, boolean playerInventory, int topSize) {
        if (rawSlot < 0) {
            return InventoryType.SlotType.OUTSIDE;
        }
        if (playerInventory) {
            if (rawSlot == 0) return InventoryType.SlotType.RESULT;
            if (rawSlot >= 1 && rawSlot <= 4) return InventoryType.SlotType.CRAFTING;
            if (rawSlot >= 5 && rawSlot <= 8) return InventoryType.SlotType.ARMOR;
            if (rawSlot >= 36 && rawSlot <= 44) return InventoryType.SlotType.QUICKBAR;
            return InventoryType.SlotType.CONTAINER;
        }
        if (rawSlot < topSize) {
            return InventoryType.SlotType.CONTAINER;
        }
        if (rawSlot >= topSize + 27) {
            return InventoryType.SlotType.QUICKBAR;
        }
        return InventoryType.SlotType.CONTAINER;
    }

    private void handleDropItem(PluginManager pm, JsonObject ev, JsonObject outcome) {
        CraftPlayer cp = players.craftByEid(ev.get("eid").getAsInt());
        if (cp == null) return;
        ServerPlayer sp = cp.getHandle();
        players.syncInventoryFromHost(sp, server.getTickCount(), false);
        net.minecraft.world.item.ItemStack held = sp.getMainHandItem().copy();
        if (held.isEmpty()) {
            held = new net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.AIR);
        }
        ItemEntity ie = new ItemEntity(sp.level(), sp.getX(), sp.getEyeY() - 0.3, sp.getZ(), held);
        CraftItem drop = new CraftItem((CraftServer) Bukkit.getServer(), ie);
        PlayerDropItemEvent event = new PlayerDropItemEvent(cp, drop);
        pm.callEvent(event);
        if (event.isCancelled()) {
            outcome.addProperty("cancelled", true);
        }
    }

    private void handlePickupItem(PluginManager pm, JsonObject ev, JsonObject outcome) {
        CraftPlayer cp = players.craftByEid(ev.get("eid").getAsInt());
        if (cp == null) return;
        ServerPlayer sp = cp.getHandle();
        String origB64 = NativeHost.str(ev, "stack_b64");
        net.minecraft.world.item.ItemStack nmsStack = passthrough.decodeNmsStack(origB64);
        if (nmsStack.isEmpty()) return;
        ItemEntity ie = new ItemEntity(sp.level(), sp.getX(), sp.getY(), sp.getZ(), nmsStack.copy());
        if (ev.has("item_eid") && !ev.get("item_eid").isJsonNull()) {
            ie.setId(ev.get("item_eid").getAsInt());
        }
        CraftItem item = new CraftItem((CraftServer) Bukkit.getServer(), ie);
        EntityPickupItemEvent event = new EntityPickupItemEvent(cp, item, 0);
        pm.callEvent(event);
        if (event.isCancelled()) {
            outcome.addProperty("cancelled", true);
        } else {
            String afterB64 = passthrough.encodeBukkitStack(item.getItemStack());
            if (!afterB64.isEmpty() && !afterB64.equals(origB64)) {
                outcome.addProperty("stack_b64", afterB64);
            }
        }
    }

    private void handleInventoryClick(PluginManager pm, JsonObject ev, JsonObject outcome) {
        CraftPlayer cp = players.craftByEid(ev.get("eid").getAsInt());
        if (cp == null) return;
        ServerPlayer sp = cp.getHandle();
        players.syncInventoryFromHost(sp, server.getTickCount(), false);

        int rawSlot = ev.get("slot").getAsInt();
        boolean playerInventory = ev.has("player_inventory")
            && !ev.get("player_inventory").isJsonNull()
            && ev.get("player_inventory").getAsBoolean();
        int input = ev.has("input") && !ev.get("input").isJsonNull() ? ev.get("input").getAsInt() : 0;
        int button = ev.has("button") && !ev.get("button").isJsonNull() ? ev.get("button").getAsInt() : 0;

        String origCurrentB64 = NativeHost.str(ev, "current_b64");
        String origCursorB64 = NativeHost.str(ev, "cursor_b64");
        net.minecraft.world.item.ItemStack beforeCurrentNms = passthrough.decodeNmsStack(origCurrentB64);
        net.minecraft.world.item.ItemStack beforeCursorNms = passthrough.decodeNmsStack(origCursorB64);

        net.minecraft.world.inventory.AbstractContainerMenu menu = sp.containerMenu;
        if (menu != null) {
            BridgeHooks.enterHostSync();
            try {
                menu.setCarried(beforeCursorNms.copy());
            } finally {
                BridgeHooks.exitHostSync();
            }
        }

        InventoryView view = cp.getOpenInventory();
        int topSize = (view != null && view.getTopInventory() != null) ? view.getTopInventory().getSize() : 0;
        InventoryType.SlotType slotType = mapSlotType(rawSlot, playerInventory, topSize);
        ClickType clickType = mapClickType(input, button, rawSlot);
        InventoryAction action = mapInventoryAction(
            input,
            button,
            rawSlot,
            beforeCursorNms.isEmpty(),
            beforeCurrentNms.isEmpty()
        );

        net.minecraft.world.item.ItemStack beforeViewCurrent = net.minecraft.world.item.ItemStack.EMPTY;
        if (view != null && rawSlot >= 0 && rawSlot < view.countSlots()) {
            try {
                ItemStack cur = view.getItem(rawSlot);
                if (cur != null && !cur.getType().isAir()) {
                    beforeViewCurrent = CraftItemStack.asNMSCopy(cur);
                }
            } catch (Throwable ignored) {}
        }

        InventoryClickEvent event = (clickType == ClickType.NUMBER_KEY && button >= 0 && button <= 8)
            ? new InventoryClickEvent(view, slotType, rawSlot, clickType, action, button)
            : new InventoryClickEvent(view, slotType, rawSlot, clickType, action);
        pm.callEvent(event);

        if (event.isCancelled()) {
            outcome.addProperty("cancelled", true);
        }
        if (view != null && rawSlot >= 0 && rawSlot < view.countSlots()) {
            try {
                ItemStack afterCur = event.getCurrentItem();
                net.minecraft.world.item.ItemStack afterCurNms = (afterCur != null && !afterCur.getType().isAir())
                    ? CraftItemStack.asNMSCopy(afterCur)
                    : net.minecraft.world.item.ItemStack.EMPTY;
                if (!net.minecraft.world.item.ItemStack.matches(beforeViewCurrent, afterCurNms)) {
                    outcome.addProperty("current_b64", passthrough.encodeNmsStack(afterCurNms));
                }
            } catch (Throwable ignored) {}
        }
        if (menu != null) {
            net.minecraft.world.item.ItemStack afterCursor = menu.getCarried();
            if (!net.minecraft.world.item.ItemStack.matches(beforeCursorNms, afterCursor)) {
                outcome.addProperty("cursor_b64", passthrough.encodeNmsStack(afterCursor));
            }
        }
    }

    private void handleInventoryDrag(PluginManager pm, JsonObject ev, JsonObject outcome) {
        CraftPlayer cp = players.craftByEid(ev.get("eid").getAsInt());
        if (cp == null) return;
        ServerPlayer sp = cp.getHandle();
        players.syncInventoryFromHost(sp, server.getTickCount(), false);

        ItemStack oldCursor = passthrough.decodeBukkitStack(NativeHost.str(ev, "old_cursor_b64"));
        if (oldCursor == null) {
            oldCursor = new ItemStack(org.bukkit.Material.AIR);
        }
        Map<Integer, ItemStack> newItems = new HashMap<>();
        int placedTotal = 0;
        if (ev.has("new_items") && ev.get("new_items").isJsonArray()) {
            for (JsonElement el : ev.getAsJsonArray("new_items")) {
                if (!el.isJsonArray()) continue;
                JsonArray pair = el.getAsJsonArray();
                if (pair.size() < 2) continue;
                int slot = pair.get(0).getAsInt();
                ItemStack st = passthrough.decodeBukkitStack(pair.get(1).getAsString());
                if (st != null && !st.getType().isAir()) {
                    newItems.put(slot, st);
                    placedTotal += st.getAmount();
                }
            }
        }
        ItemStack newCursor = null;
        if (!oldCursor.getType().isAir()) {
            int rem = oldCursor.getAmount() - placedTotal;
            if (rem > 0) {
                newCursor = oldCursor.clone();
                newCursor.setAmount(rem);
            }
        }
        InventoryView view = cp.getOpenInventory();
        InventoryDragEvent event = new InventoryDragEvent(view, newCursor, oldCursor, false, newItems);
        pm.callEvent(event);
        if (event.isCancelled()) {
            outcome.addProperty("cancelled", true);
        }
    }

    static net.minecraft.world.inventory.ContainerInput mapContainerInput(int input) {
        return switch (input) {
            case 0 -> net.minecraft.world.inventory.ContainerInput.PICKUP;
            case 1 -> net.minecraft.world.inventory.ContainerInput.QUICK_MOVE;
            case 2 -> net.minecraft.world.inventory.ContainerInput.SWAP;
            case 3 -> net.minecraft.world.inventory.ContainerInput.CLONE;
            case 4 -> net.minecraft.world.inventory.ContainerInput.THROW;
            case 5 -> net.minecraft.world.inventory.ContainerInput.QUICK_CRAFT;
            case 6 -> net.minecraft.world.inventory.ContainerInput.PICKUP_ALL;
            default -> net.minecraft.world.inventory.ContainerInput.PICKUP;
        };
    }

    static ClickType mapClickType(int input, int button, int rawSlot) {
        return switch (input) {
            case 0 -> {
                if (rawSlot == net.minecraft.world.inventory.AbstractContainerMenu.SLOT_CLICKED_OUTSIDE) {
                    yield button == 1 ? ClickType.WINDOW_BORDER_RIGHT : ClickType.WINDOW_BORDER_LEFT;
                }
                yield button == 1 ? ClickType.RIGHT : ClickType.LEFT;
            }
            case 1 -> button == 1 ? ClickType.SHIFT_RIGHT : ClickType.SHIFT_LEFT;
            case 2 -> button == 40 ? ClickType.SWAP_OFFHAND : ClickType.NUMBER_KEY;
            case 3 -> ClickType.MIDDLE;
            case 4 -> button == 1 ? ClickType.CONTROL_DROP : ClickType.DROP;
            case 6 -> ClickType.DOUBLE_CLICK;
            default -> ClickType.UNKNOWN;
        };
    }

    static InventoryAction mapInventoryAction(
        int input,
        int button,
        int rawSlot,
        boolean cursorEmpty,
        boolean slotEmpty
    ) {
        return switch (input) {
            case 0 -> {
                if (rawSlot == net.minecraft.world.inventory.AbstractContainerMenu.SLOT_CLICKED_OUTSIDE) {
                    if (cursorEmpty) yield InventoryAction.NOTHING;
                    yield button == 1 ? InventoryAction.DROP_ONE_CURSOR : InventoryAction.DROP_ALL_CURSOR;
                }
                if (cursorEmpty) {
                    if (slotEmpty) yield InventoryAction.NOTHING;
                    yield button == 1 ? InventoryAction.PICKUP_HALF : InventoryAction.PICKUP_ALL;
                }
                if (slotEmpty) {
                    yield button == 1 ? InventoryAction.PLACE_ONE : InventoryAction.PLACE_ALL;
                }
                yield InventoryAction.SWAP_WITH_CURSOR;
            }
            case 1 -> slotEmpty ? InventoryAction.NOTHING : InventoryAction.MOVE_TO_OTHER_INVENTORY;
            case 2 -> InventoryAction.HOTBAR_SWAP;
            case 3 -> InventoryAction.CLONE_STACK;
            case 4 -> slotEmpty
                ? InventoryAction.NOTHING
                : (button == 1 ? InventoryAction.DROP_ALL_SLOT : InventoryAction.DROP_ONE_SLOT);
            case 6 -> InventoryAction.COLLECT_TO_CURSOR;
            default -> InventoryAction.UNKNOWN;
        };
    }

    private void handleGuiClick(PluginManager pm, JsonObject ev, JsonObject outcome) {
        int eid = ev.get("eid").getAsInt();
        CraftPlayer cp = players.craftByEid(eid);
        if (cp == null) return;
        ServerPlayer sp = cp.getHandle();
        long tick = server.getTickCount();
        players.syncInventoryFromHost(sp, tick, false);

        Inventory top = players.openMenuOf(eid);
        net.minecraft.world.inventory.AbstractContainerMenu menu = sp.containerMenu;
        if (top == null && menu != null && menu != sp.inventoryMenu) {
            try {
                InventoryView bv = menu.getBukkitView();
                if (bv != null) {
                    top = bv.getTopInventory();
                }
            } catch (Throwable ignored) {}
        }
        if (top == null) return;

        // Refresh inspected target player inventories before click handling so edits apply to live items.
        Collection<ServerPlayer> online = players.all();
        if (online.size() <= 16) {
            players.syncAllInventoriesFromHost(tick);
        } else {
            try {
                if (top.getHolder() instanceof CraftPlayer targetCp && targetCp != cp) {
                    players.syncInventoryFromHost(targetCp.getHandle(), tick, false);
                }
            } catch (Throwable ignored) {}
            if (menu != null) {
                for (net.minecraft.world.inventory.Slot s : menu.slots) {
                    if (s.container instanceof net.minecraft.world.entity.player.Inventory inv
                        && inv.player instanceof ServerPlayer owner
                        && owner != sp) {
                        players.syncInventoryFromHost(owner, tick, false);
                    }
                }
            }
        }

        // Sync viewer's live cursor stack from BeichenMC into the NMS container menu.
        String beforeCursorB64 = NativeHost.getCursorStack(eid);
        net.minecraft.world.item.ItemStack beforeCursorNms = passthrough.decodeNmsStack(beforeCursorB64);
        if (menu != null) {
            BridgeHooks.enterHostSync();
            try {
                menu.setCarried(beforeCursorNms.copy());
            } finally {
                BridgeHooks.exitHostSync();
            }
        }

        int rawSlot = ev.get("slot").getAsInt();
        int input = ev.has("input") && !ev.get("input").isJsonNull() ? ev.get("input").getAsInt() : 0;
        int button = ev.has("button") && !ev.get("button").isJsonNull() ? ev.get("button").getAsInt() : 0;

        InventoryView existing = cp.getOpenInventory();
        InventoryView view = (existing != null && existing.getTopInventory() == top)
            ? existing
            : new CraftInventoryView<>(cp, top, menu);

        boolean cursorEmpty = beforeCursorNms.isEmpty();
        boolean slotEmpty = true;
        if (menu != null && rawSlot >= 0 && rawSlot < menu.slots.size()) {
            slotEmpty = menu.getSlot(rawSlot).getItem().isEmpty();
        } else if (rawSlot >= 0 && rawSlot < top.getSize()) {
            ItemStack st = top.getItem(rawSlot);
            slotEmpty = st == null || st.getType().isAir();
        }

        InventoryType.SlotType slotType;
        if (rawSlot < 0) {
            slotType = InventoryType.SlotType.OUTSIDE;
        } else if (rawSlot < top.getSize()) {
            slotType = InventoryType.SlotType.CONTAINER;
        } else if (rawSlot >= top.getSize() + 27) {
            slotType = InventoryType.SlotType.QUICKBAR;
        } else {
            slotType = InventoryType.SlotType.CONTAINER;
        }

        ClickType clickType = mapClickType(input, button, rawSlot);
        InventoryAction action = mapInventoryAction(input, button, rawSlot, cursorEmpty, slotEmpty);

        // Snapshot top slots & player inventories prior to event + containerMenu.clicked so even
        // plugins that mutate underlying NonNullLists or stack counts in-place (e.g. InvSee++) sync cleanly.
        int topSlotCount = (menu != null) ? Math.min(top.getSize(), menu.slots.size()) : 0;
        net.minecraft.world.item.ItemStack[] beforeTop = new net.minecraft.world.item.ItemStack[topSlotCount];
        for (int i = 0; i < topSlotCount; i++) {
            beforeTop[i] = menu.getSlot(i).getItem().copy();
        }

        // Targeted owner snapshot (clicker + holder + slot-backing players) — O(1) instead of O(all players).
        Map<ServerPlayer, net.minecraft.world.item.ItemStack[]> beforePlayerSlots = new HashMap<>();
        beforePlayerSlots.put(sp, snapshotNmsInventory(sp));
        try {
            if (top.getHolder() instanceof CraftPlayer targetCp) {
                beforePlayerSlots.put(targetCp.getHandle(), snapshotNmsInventory(targetCp.getHandle()));
            }
        } catch (Throwable ignored) {}
        if (menu != null) {
            for (net.minecraft.world.inventory.Slot s : menu.slots) {
                if (s.container instanceof net.minecraft.world.entity.player.Inventory inv
                    && inv.player instanceof ServerPlayer owner) {
                    beforePlayerSlots.computeIfAbsent(owner, EventDispatcher::snapshotNmsInventory);
                }
            }
        }

        InventoryClickEvent event = (clickType == ClickType.NUMBER_KEY && button >= 0 && button <= 8)
            ? new InventoryClickEvent(view, slotType, rawSlot, clickType, action, button)
            : new InventoryClickEvent(view, slotType, rawSlot, clickType, action);
        pm.callEvent(event);

        if (event.isCancelled()) {
            outcome.addProperty("cancelled", true);
        } else if (menu != null && menu != sp.inventoryMenu && sp.containerMenu == menu) {
            boolean validSlot = rawSlot == net.minecraft.world.inventory.AbstractContainerMenu.SLOT_CLICKED_OUTSIDE
                || (rawSlot >= 0 && rawSlot < menu.slots.size());
            if (validSlot) {
                try {
                    menu.clicked(rawSlot, button, mapContainerInput(input), sp);
                } catch (Throwable t) {
                    NativeHost.warn("containerMenu.clicked error (slot=" + rawSlot + ", input=" + input + "): " + t);
                }
            }
        }

        if (menu != null) {
            net.minecraft.world.item.ItemStack afterCursor = menu.getCarried();
            if (!net.minecraft.world.item.ItemStack.matches(beforeCursorNms, afterCursor)) {
                NativeHost.setCursorStack(eid, passthrough.encodeNmsStack(afterCursor));
            }
            List<Integer> viewers = players.eidsViewingMenu(top);
            for (int i = 0; i < topSlotCount; i++) {
                net.minecraft.world.item.ItemStack afterSlot = menu.getSlot(i).getItem();
                if (!net.minecraft.world.item.ItemStack.matches(beforeTop[i], afterSlot)) {
                    String encoded = passthrough.encodeNmsStack(afterSlot);
                    if (viewers.isEmpty()) {
                        NativeHost.setOpenGuiSlot(eid, i, encoded);
                    } else {
                        for (int viewerEid : viewers) {
                            NativeHost.setOpenGuiSlot(viewerEid, i, encoded);
                        }
                    }
                }
            }
        }

        for (Map.Entry<ServerPlayer, net.minecraft.world.item.ItemStack[]> entry : beforePlayerSlots.entrySet()) {
            ServerPlayer owner = entry.getKey();
            net.minecraft.world.item.ItemStack[] before = entry.getValue();
            net.minecraft.world.entity.player.Inventory inv = owner.getInventory();
            for (int nmsSlot = 0; nmsSlot < before.length; nmsSlot++) {
                net.minecraft.world.item.ItemStack after = inv.getItem(nmsSlot);
                if (!net.minecraft.world.item.ItemStack.matches(before[nmsSlot], after)) {
                    int hostSlot = VirtualPlayerManager.nmsSlotToHostSlot(nmsSlot);
                    if (hostSlot >= 0) {
                        NativeHost.setInventorySlot(owner.getId(), hostSlot, passthrough.encodeNmsStack(after));
                    }
                }
            }
        }
        players.flushDirtyInventories();
    }

    private static net.minecraft.world.item.ItemStack[] snapshotNmsInventory(ServerPlayer player) {
        net.minecraft.world.entity.player.Inventory inv = player.getInventory();
        int count = Math.min(41, inv.getContainerSize());
        net.minecraft.world.item.ItemStack[] snap = new net.minecraft.world.item.ItemStack[count];
        for (int i = 0; i < count; i++) {
            snap[i] = inv.getItem(i).copy();
        }
        return snap;
    }

    private void handleMenuClose(PluginManager pm, JsonObject ev) {
        int eid = ev.get("eid").getAsInt();
        CraftPlayer cp = players.craftByEid(eid);
        Inventory top = players.openMenuOf(eid);
        players.setOpenMenu(eid, null);
        if (cp == null || top == null) return;
        InventoryView existing = cp.getOpenInventory();
        InventoryView view = (existing != null && existing.getTopInventory() == top)
            ? existing
            : new CraftInventoryView<>(cp, top, cp.getHandle().containerMenu);
        pm.callEvent(new InventoryCloseEvent(view, InventoryCloseEvent.Reason.PLAYER));
    }

    private void handlePrepareItemCraft(PluginManager pm, JsonObject ev, JsonObject outcome) {
        CraftPlayer cp = players.craftByEid(ev.get("eid").getAsInt());
        if (cp == null) return;
        ServerPlayer sp = cp.getHandle();
        String resB64 = NativeHost.str(ev, "result_b64");
        ItemStack initial = passthrough.decodeBukkitStack(resB64);

        List<ItemStack> matrixList = new ArrayList<>();
        if (ev.has("matrix_b64") && ev.get("matrix_b64").isJsonArray()) {
            for (JsonElement el : ev.getAsJsonArray("matrix_b64")) {
                matrixList.add(passthrough.decodeBukkitStack(el.getAsString()));
            }
        }
        int dim = matrixList.size() > 4 ? 3 : 2;
        net.minecraft.world.inventory.TransientCraftingContainer craftMatrix =
            new net.minecraft.world.inventory.TransientCraftingContainer(sp.inventoryMenu, dim, dim);
        net.minecraft.world.inventory.ResultContainer resultContainer =
            new net.minecraft.world.inventory.ResultContainer();
        BridgeHooks.enterHostSync();
        try {
            for (int i = 0; i < Math.min(matrixList.size(), craftMatrix.getContainerSize()); i++) {
                ItemStack st = matrixList.get(i);
                if (st != null && !st.getType().isAir()) {
                    craftMatrix.setItem(i, CraftItemStack.asNMSCopy(st));
                }
            }
            if (initial != null && !initial.getType().isAir()) {
                resultContainer.setItem(0, CraftItemStack.asNMSCopy(initial));
            }
        } finally {
            BridgeHooks.exitHostSync();
        }
        org.bukkit.craftbukkit.inventory.CraftInventoryCrafting craftInv =
            new org.bukkit.craftbukkit.inventory.CraftInventoryCrafting(craftMatrix, resultContainer);
        InventoryView view = new CraftInventoryView<>(cp, craftInv, sp.inventoryMenu);
        PrepareItemCraftEvent event = new PrepareItemCraftEvent(craftInv, view, false);
        pm.callEvent(event);

        ItemStack updated = craftInv.getResult();
        if (updated == null || updated.getType().isAir()) {
            if (initial != null && !initial.getType().isAir()) {
                outcome.addProperty("clear_result", true);
            }
        } else {
            String encoded = passthrough.encodeBukkitStack(updated);
            if (!encoded.isEmpty() && !encoded.equals(resB64)) {
                outcome.addProperty("stack_b64", encoded);
            }
        }
    }

    private void handlePrepareAnvil(PluginManager pm, JsonObject ev, JsonObject outcome) {
        CraftPlayer cp = players.craftByEid(ev.get("eid").getAsInt());
        if (cp == null) return;
        String resB64 = NativeHost.str(ev, "result_b64");
        net.minecraft.world.item.ItemStack initialNms = passthrough.decodeNmsStack(resB64);
        ItemStack initial = initialNms.isEmpty() ? null : CraftItemStack.asBukkitCopy(initialNms);

        String renameText = NativeHost.str(ev, "rename_text");
        if (renameText == null && !initialNms.isEmpty()) {
            net.minecraft.network.chat.Component customName = initialNms.get(DataComponents.CUSTOM_NAME);
            if (customName != null) {
                renameText = customName.getString();
            }
        }

        ServerPlayer sp = cp.getHandle();
        net.minecraft.world.inventory.AnvilMenu menu =
            new net.minecraft.world.inventory.AnvilMenu(0, sp.getInventory());
        menu.itemName = renameText;
        if (!initialNms.isEmpty()) {
            BridgeHooks.enterHostSync();
            try {
                menu.getSlot(2).set(initialNms.copy());
            } finally {
                BridgeHooks.exitHostSync();
            }
        }
        CraftAnvilView view = menu.getBukkitView();
        CraftInventoryAnvil cia = (view.getTopInventory() instanceof CraftInventoryAnvil a) ? a : null;
        // Populate CraftInventoryAnvil.renameText directly and attach cp as both viewer (getViewers().size() == 1)
        // and active containerMenu so plugins like AnvilColors read getViewers() and getRenameText() natively.
        if (anvilRenameTextField != null && cia != null) {
            try {
                anvilRenameTextField.set(cia, renameText);
            } catch (Throwable ignored) {}
        }

        net.minecraft.world.inventory.AbstractContainerMenu prevMenu = sp.containerMenu;
        BridgeHooks.enterHostSync();
        try {
            sp.containerMenu = menu;
            if (cia != null) {
                cia.getInventory().onOpen(cp);
            }
        } finally {
            BridgeHooks.exitHostSync();
        }

        int initialRepairCost = view.getRepairCost();
        PrepareAnvilEvent event = new PrepareAnvilEvent(view, initial);
        try {
            pm.callEvent(event);
        } finally {
            BridgeHooks.enterHostSync();
            try {
                if (cia != null) {
                    cia.getInventory().onClose(cp);
                }
                // Only restore prevMenu if a listener did not intentionally open a different menu.
                if (sp.containerMenu == menu) {
                    sp.containerMenu = prevMenu;
                }
            } finally {
                BridgeHooks.exitHostSync();
            }
        }

        if (cia != null) {
            view.updateFromLegacy(cia);
        }
        int finalRepairCost = view.getRepairCost();
        if (finalRepairCost != initialRepairCost && finalRepairCost >= 0) {
            outcome.addProperty("anvil_cost", finalRepairCost);
        }

        ItemStack updated = event.getResult();
        if (updated == initial) {
            ItemStack invResult = event.getInventory().getResult();
            if (invResult != null && !invResult.equals(initial)) {
                updated = invResult;
            }
        }
        if (updated == null || updated.getType().isAir()) {
            if (initial != null && !initial.getType().isAir()) {
                outcome.addProperty("clear_result", true);
            }
        } else {
            String encoded = passthrough.encodeBukkitStack(updated);
            if (!encoded.isEmpty() && !encoded.equals(resB64)) {
                outcome.addProperty("stack_b64", encoded);
            }
        }
    }

    private void handleFoodLevelChange(PluginManager pm, JsonObject ev, JsonObject outcome) {
        CraftPlayer cp = players.craftByEid(ev.get("eid").getAsInt());
        if (cp == null) return;
        int lvl = ev.get("level").getAsInt();
        FoodLevelChangeEvent event = new FoodLevelChangeEvent(cp, lvl, null);
        pm.callEvent(event);
        if (event.isCancelled()) {
            outcome.addProperty("cancelled", true);
        } else if (event.getFoodLevel() != lvl) {
            outcome.addProperty("food_level", event.getFoodLevel());
        }
    }

    private void handleRegainHealth(PluginManager pm, JsonObject ev, JsonObject outcome) {
        CraftPlayer cp = players.craftByEid(ev.get("eid").getAsInt());
        if (cp == null) return;
        double amt = ev.get("amount").getAsDouble();
        EntityRegainHealthEvent event = new EntityRegainHealthEvent(cp, amt, EntityRegainHealthEvent.RegainReason.SATIATED);
        pm.callEvent(event);
        if (event.isCancelled()) outcome.addProperty("cancelled", true);
    }

    private void handleItemSpawn(PluginManager pm, JsonObject ev, JsonObject outcome) {
        ServerLevel lvl = players.resolveLevel(NativeHost.str(ev, "world"));
        JsonObject pos = ev.getAsJsonObject("pos");
        if (lvl == null || pos == null) return;
        String origB64 = NativeHost.str(ev, "stack_b64");
        net.minecraft.world.item.ItemStack nmsStack = passthrough.decodeNmsStack(origB64);
        if (nmsStack.isEmpty()) return;
        double x = pos.get("x").getAsDouble();
        double y = pos.get("y").getAsDouble();
        double z = pos.get("z").getAsDouble();
        ItemEntity ie = new ItemEntity(lvl, x, y, z, nmsStack.copy());
        CraftItem item = new CraftItem((CraftServer) Bukkit.getServer(), ie);
        ItemSpawnEvent event = new ItemSpawnEvent(item);
        pm.callEvent(event);
        if (event.isCancelled()) {
            outcome.addProperty("cancelled", true);
        } else {
            String afterB64 = passthrough.encodeBukkitStack(item.getItemStack());
            if (!afterB64.isEmpty() && !afterB64.equals(origB64)) {
                outcome.addProperty("stack_b64", afterB64);
            }
        }
    }

    private void handleResourcePackStatus(PluginManager pm, JsonObject ev) {
        CraftPlayer cp = players.craftByEid(ev.get("eid").getAsInt());
        if (cp == null) return;
        UUID packId = UUID.fromString(ev.get("pack_id").getAsString());
        int action = ev.get("action").getAsInt();
        PlayerResourcePackStatusEvent.Status status = switch (action) {
            case 0 -> PlayerResourcePackStatusEvent.Status.SUCCESSFULLY_LOADED;
            case 1 -> PlayerResourcePackStatusEvent.Status.DECLINED;
            case 2 -> PlayerResourcePackStatusEvent.Status.FAILED_DOWNLOAD;
            case 3 -> PlayerResourcePackStatusEvent.Status.ACCEPTED;
            case 4 -> PlayerResourcePackStatusEvent.Status.DOWNLOADED;
            case 5 -> PlayerResourcePackStatusEvent.Status.INVALID_URL;
            case 6 -> PlayerResourcePackStatusEvent.Status.FAILED_RELOAD;
            default -> PlayerResourcePackStatusEvent.Status.DISCARDED;
        };
        pm.callEvent(new PlayerResourcePackStatusEvent(cp, packId, status));
    }

    private void handlePluginMessage(JsonObject ev) {
        CraftPlayer cp = players.craftByEid(ev.get("eid").getAsInt());
        if (cp == null) return;
        String channel = NativeHost.str(ev, "channel");
        String b64 = NativeHost.str(ev, "data_b64");
        if (channel == null || b64 == null) return;
        byte[] data = Base64.getDecoder().decode(b64);
        ((org.bukkit.craftbukkit.CraftServer) Bukkit.getServer())
            .getMessenger()
            .dispatchIncomingMessage(cp, channel, data);
    }

    private void handleCustomClick(PluginManager pm, JsonObject ev) {
        ServerPlayer sp = players.byEid(ev.get("eid").getAsInt());
        if (sp == null || sp.connection == null) return;
        String id = NativeHost.str(ev, "id");
        if (id == null) return;
        Identifier ident = Identifier.parse(id.contains(":") ? id : "minecraft:" + id);
        Tag tag = null;
        String nbtB64 = NativeHost.str(ev, "payload_nbt_b64");
        if (nbtB64 != null && !nbtB64.isEmpty()) {
            byte[] bytes = null;
            try {
                bytes = Base64.getDecoder().decode(nbtB64);
            } catch (Throwable t) {
                NativeHost.warn("CustomClickAction base64 decode failed for " + id + ": " + t);
            }
            if (bytes != null && bytes.length > 0) {
                // BeichenMC encodes payload_nbt_b64 with mc_nbt::write_network (MC 1.20.2+/26.3 unnamed network NBT).
                ByteBuf buf = Unpooled.wrappedBuffer(bytes);
                try {
                    tag = FriendlyByteBuf.readNbt(buf, NbtAccounter.create(2_097_152L));
                } catch (Throwable firstErr) {
                    // Fallback to named NBT reader if a legacy named root tag was supplied.
                    try {
                        tag = NbtIo.readUnnamedTag(new DataInputStream(new ByteArrayInputStream(bytes)), NbtAccounter.create(2_097_152L));
                    } catch (Throwable secondErr) {
                        NativeHost.warn("CustomClickAction NBT decode failed for " + id
                            + " (len=" + bytes.length + "): " + firstErr + " / fallback: " + secondErr);
                    }
                } finally {
                    buf.release();
                }
            }
        }
        // Flush pending Paper Dialog / Adventure click callbacks queued on this tick before dispatching.
        try {
            int tick = server.getTickCount();
            io.papermc.paper.adventure.providers.ClickCallbackProviderImpl.DIALOG_CLICK_MANAGER.handleQueue(tick);
            io.papermc.paper.adventure.providers.ClickCallbackProviderImpl.ADVENTURE_CLICK_MANAGER.handleQueue(tick);
        } catch (Throwable t) {
            NativeHost.warn("ClickCallback handleQueue warning: " + t);
        }
        try {
            sp.connection.handleCustomClickAction(new ServerboundCustomClickActionPacket(ident, Optional.ofNullable(tag)));
        } catch (Throwable t) {
            NativeHost.warn("CustomClickAction dispatch failed for " + id + ": " + t);
        }
    }

    private void handleWeatherChange(PluginManager pm, JsonObject ev, JsonObject outcome) {
        ServerLevel lvl = players.resolveLevel(NativeHost.str(ev, "world"));
        boolean thunder = ev.get("thunder").getAsBoolean();
        boolean to = ev.get("to").getAsBoolean();
        Event event = thunder
            ? new ThunderChangeEvent(lvl.getWorld(), to, ThunderChangeEvent.Cause.NATURAL)
            : new WeatherChangeEvent(lvl.getWorld(), to, WeatherChangeEvent.Cause.NATURAL);
        pm.callEvent(event);
        if (event instanceof Cancellable c && c.isCancelled()) {
            outcome.addProperty("cancelled", true);
        }
    }

    private void handleWorldLoad(PluginManager pm, JsonObject ev) {
        ServerLevel lvl = players.resolveLevel(NativeHost.str(ev, "world"));
        pm.callEvent(new WorldLoadEvent(lvl.getWorld()));
    }

    private void handleSneak(PluginManager pm, JsonObject ev) {
        CraftPlayer cp = players.craftByEid(ev.get("eid").getAsInt());
        if (cp == null) return;
        boolean sneaking = ev.get("sneaking").getAsBoolean();
        ServerPlayer sp = cp.getHandle();
        BridgeHooks.enterHostSync();
        try {
            sp.setShiftKeyDown(sneaking);
        } finally {
            BridgeHooks.exitHostSync();
        }
        if (sneaking && sp.isPassenger()) {
            // Fire Paper's passenger dismount path cleanly so seat plugins (e.g. GSit) remove seat entities.
            sp.stopRiding();
        }
        pm.callEvent(new PlayerToggleSneakEvent(cp, sneaking));
    }

    private void handleSwing(PluginManager pm, JsonObject ev) {
        CraftPlayer cp = players.craftByEid(ev.get("eid").getAsInt());
        if (cp == null) return;
        pm.callEvent(new PlayerAnimationEvent(cp, PlayerAnimationType.ARM_SWING));
    }

    private void handleExplode(PluginManager pm, JsonObject ev, JsonObject outcome) {
        ServerLevel lvl = players.resolveLevel(NativeHost.str(ev, "world"));
        JsonObject center = ev.getAsJsonObject("center");
        if (lvl == null || center == null) return;
        World world = lvl.getWorld();
        Location loc = new Location(
            world,
            center.get("x").getAsDouble(),
            center.get("y").getAsDouble(),
            center.get("z").getAsDouble()
        );
        List<Block> blockList = new ArrayList<>();
        if (ev.has("blocks") && ev.get("blocks").isJsonArray()) {
            for (JsonElement el : ev.getAsJsonArray("blocks")) {
                if (!el.isJsonObject()) continue;
                JsonObject b = el.getAsJsonObject();
                blockList.add(world.getBlockAt(
                    b.get("x").getAsInt(),
                    b.get("y").getAsInt(),
                    b.get("z").getAsInt()
                ));
            }
        }
        int initialCount = blockList.size();

        org.bukkit.entity.Entity source = null;
        if (ev.has("source_eid") && !ev.get("source_eid").isJsonNull()) {
            int sourceEid = ev.get("source_eid").getAsInt();
            PaperBridgeRuntime rt = PaperBridgeRuntime.get();
            source = rt != null ? rt.resolveHostEntity(sourceEid) : players.craftByEid(sourceEid);
        }

        boolean cancelled = false;
        if (source != null && hasListeners(EntityExplodeEvent.getHandlerList())) {
            EntityExplodeEvent event = new EntityExplodeEvent(
                source, loc, blockList, 1.0f, org.bukkit.ExplosionResult.DESTROY
            );
            pm.callEvent(event);
            cancelled = event.isCancelled();
        } else if (hasListeners(BlockExplodeEvent.getHandlerList())) {
            Block originBlock = loc.getBlock();
            BlockExplodeEvent event = new BlockExplodeEvent(
                originBlock, originBlock.getState(), blockList, 1.0f, org.bukkit.ExplosionResult.DESTROY
            );
            pm.callEvent(event);
            cancelled = event.isCancelled();
        } else {
            return;
        }

        if (cancelled) {
            outcome.addProperty("cancelled", true);
        } else if (blockList.size() != initialCount) {
            JsonArray outBlocks = new JsonArray();
            for (Block b : blockList) {
                JsonObject pos = new JsonObject();
                pos.addProperty("x", b.getX());
                pos.addProperty("y", b.getY());
                pos.addProperty("z", b.getZ());
                outBlocks.add(pos);
            }
            outcome.add("blocks", outBlocks);
        }
    }

    private void handleEntityInteract(PluginManager pm, JsonObject ev, JsonObject outcome) {
        CraftPlayer cp = players.craftByEid(ev.get("eid").getAsInt());
        if (cp == null || !ev.has("target_eid") || ev.get("target_eid").isJsonNull()) return;
        int targetEid = ev.get("target_eid").getAsInt();
        PaperBridgeRuntime rt = PaperBridgeRuntime.get();
        org.bukkit.entity.Entity target = rt != null
            ? rt.resolveHostEntity(targetEid)
            : players.craftByEid(targetEid);
        if (target == null) return;
        int hand = ev.has("hand") && !ev.get("hand").isJsonNull() ? ev.get("hand").getAsInt() : 0;
        EquipmentSlot slot = hand == 1 ? EquipmentSlot.OFF_HAND : EquipmentSlot.HAND;
        PlayerInteractEntityEvent event = new PlayerInteractEntityEvent(cp, target, slot);
        pm.callEvent(event);
        if (event.isCancelled()) {
            outcome.addProperty("cancelled", true);
        }
    }

    private void handleCraftItem(PluginManager pm, JsonObject ev, JsonObject outcome) {
        CraftPlayer cp = players.craftByEid(ev.get("eid").getAsInt());
        if (cp == null) return;
        ServerPlayer sp = cp.getHandle();
        String resB64 = NativeHost.str(ev, "result_b64");
        ItemStack initial = passthrough.decodeBukkitStack(resB64);

        net.minecraft.world.inventory.TransientCraftingContainer craftMatrix =
            new net.minecraft.world.inventory.TransientCraftingContainer(sp.inventoryMenu, 3, 3);
        net.minecraft.world.inventory.ResultContainer resultContainer =
            new net.minecraft.world.inventory.ResultContainer();
        BridgeHooks.enterHostSync();
        try {
            if (initial != null && !initial.getType().isAir()) {
                resultContainer.setItem(0, CraftItemStack.asNMSCopy(initial));
            }
        } finally {
            BridgeHooks.exitHostSync();
        }
        org.bukkit.craftbukkit.inventory.CraftInventoryCrafting craftInv =
            new org.bukkit.craftbukkit.inventory.CraftInventoryCrafting(craftMatrix, resultContainer);
        InventoryView view = new CraftInventoryView<>(cp, craftInv, sp.inventoryMenu);
        org.bukkit.inventory.Recipe recipe = () -> initial != null ? initial.clone() : ItemStack.empty();
        CraftItemEvent event = new CraftItemEvent(
            recipe,
            view,
            InventoryType.SlotType.RESULT,
            0,
            ClickType.LEFT,
            InventoryAction.PICKUP_ALL
        );
        pm.callEvent(event);
        if (event.isCancelled()) {
            outcome.addProperty("cancelled", true);
            return;
        }
        ItemStack updated = event.getCurrentItem();
        if (updated == null || updated.getType().isAir()) {
            updated = craftInv.getResult();
        }
        if (updated != null && !updated.getType().isAir()) {
            String encoded = passthrough.encodeBukkitStack(updated);
            if (!encoded.isEmpty() && !encoded.equals(resB64)) {
                outcome.addProperty("stack_b64", encoded);
            }
        }
    }

    private void handleFish(PluginManager pm, JsonObject ev, JsonObject outcome) {
        CraftPlayer cp = players.craftByEid(ev.get("eid").getAsInt());
        if (cp == null) return;
        ServerPlayer sp = cp.getHandle();
        PlayerFishEvent.State state = mapFishState(NativeHost.str(ev, "state"));
        org.bukkit.entity.Entity caught = null;
        String caughtB64 = NativeHost.str(ev, "caught_b64");
        if (caughtB64 != null && !caughtB64.isEmpty()) {
            net.minecraft.world.item.ItemStack nmsStack = passthrough.decodeNmsStack(caughtB64);
            if (!nmsStack.isEmpty()) {
                ItemEntity ie = new ItemEntity(sp.level(), sp.getX(), sp.getY(), sp.getZ(), nmsStack.copy());
                caught = new CraftItem((CraftServer) Bukkit.getServer(), ie);
            }
        }
        net.minecraft.world.entity.projectile.FishingHook nmsHook =
            new net.minecraft.world.entity.projectile.FishingHook(sp, sp.level(), 0, 0);
        org.bukkit.entity.FishHook hook = (org.bukkit.entity.FishHook) nmsHook.getBukkitEntity();
        PlayerFishEvent event = new PlayerFishEvent(cp, caught, hook, EquipmentSlot.HAND, state);
        pm.callEvent(event);
        if (event.isCancelled()) {
            outcome.addProperty("cancelled", true);
        }
    }

    private void handlePotionEffect(PluginManager pm, JsonObject ev, JsonObject outcome) {
        CraftPlayer cp = players.craftByEid(ev.get("eid").getAsInt());
        if (cp == null) return;
        EntityPotionEffectEvent.Action action = mapPotionEffectAction(NativeHost.str(ev, "action"));
        org.bukkit.potion.PotionEffect parsed = null;
        if (ev.has("effect") && ev.get("effect").isJsonObject()) {
            JsonObject effObj = ev.getAsJsonObject("effect");
            String keyStr = NativeHost.str(effObj, "effect");
            NamespacedKey key = keyStr != null ? NamespacedKey.fromString(keyStr) : null;
            org.bukkit.potion.PotionEffectType pet = key != null
                ? org.bukkit.Registry.POTION_EFFECT_TYPE.get(key)
                : null;
            if (pet != null) {
                int amp = effObj.has("amplifier") && !effObj.get("amplifier").isJsonNull()
                    ? effObj.get("amplifier").getAsInt() : 0;
                int dur = effObj.has("duration_ticks") && !effObj.get("duration_ticks").isJsonNull()
                    ? effObj.get("duration_ticks").getAsInt() : 0;
                boolean ambient = effObj.has("ambient") && !effObj.get("ambient").isJsonNull()
                    && effObj.get("ambient").getAsBoolean();
                boolean particles = !effObj.has("show_particles") || effObj.get("show_particles").isJsonNull()
                    || effObj.get("show_particles").getAsBoolean();
                boolean icon = !effObj.has("show_icon") || effObj.get("show_icon").isJsonNull()
                    || effObj.get("show_icon").getAsBoolean();
                parsed = new org.bukkit.potion.PotionEffect(pet, dur, amp, ambient, particles, icon);
            }
        }
        org.bukkit.potion.PotionEffect oldEffect = null;
        org.bukkit.potion.PotionEffect newEffect = null;
        if (action == EntityPotionEffectEvent.Action.ADDED || action == EntityPotionEffectEvent.Action.CHANGED) {
            newEffect = parsed;
            if (parsed != null) {
                oldEffect = cp.getPotionEffect(parsed.getType());
            }
        } else {
            oldEffect = parsed;
        }
        EntityPotionEffectEvent event = new EntityPotionEffectEvent(
            cp,
            oldEffect,
            newEffect,
            null,
            EntityPotionEffectEvent.Cause.UNKNOWN,
            action,
            true
        );
        pm.callEvent(event);
        if (event.isCancelled()) {
            outcome.addProperty("cancelled", true);
        }
    }

    static PlayerFishEvent.State mapFishState(String raw) {
        if (raw == null || raw.isEmpty()) return PlayerFishEvent.State.FISHING;
        return switch (raw.toUpperCase(Locale.ROOT)) {
            case "CAUGHT_FISH" -> PlayerFishEvent.State.CAUGHT_FISH;
            case "CAUGHT_ENTITY" -> PlayerFishEvent.State.CAUGHT_ENTITY;
            case "IN_GROUND" -> PlayerFishEvent.State.IN_GROUND;
            case "FAILED_ATTEMPT" -> PlayerFishEvent.State.FAILED_ATTEMPT;
            case "REEL_IN" -> PlayerFishEvent.State.REEL_IN;
            case "BITE" -> PlayerFishEvent.State.BITE;
            case "LURED" -> PlayerFishEvent.State.LURED;
            default -> PlayerFishEvent.State.FISHING;
        };
    }

    static EntityPotionEffectEvent.Action mapPotionEffectAction(String raw) {
        if (raw == null || raw.isEmpty()) return EntityPotionEffectEvent.Action.ADDED;
        String upper = raw.toUpperCase(Locale.ROOT);
        if (upper.startsWith("CHANG")) return EntityPotionEffectEvent.Action.CHANGED;
        if (upper.startsWith("CLEAR")) return EntityPotionEffectEvent.Action.CLEARED;
        if (upper.startsWith("REMOV")) return EntityPotionEffectEvent.Action.REMOVED;
        return EntityPotionEffectEvent.Action.ADDED;
    }

    private void handleDamageEntity(PluginManager pm, JsonObject ev, JsonObject outcome) {
        if (!ev.has("eid") || ev.get("eid").isJsonNull()) return;
        int eid = ev.get("eid").getAsInt();
        PaperBridgeRuntime rt = PaperBridgeRuntime.get();
        org.bukkit.entity.Entity victim = rt != null ? rt.resolveHostEntity(eid) : players.craftByEid(eid);
        if (victim == null) return;
        double amount = ev.get("amount").getAsDouble();
        EntityDamageEvent.DamageCause cause = mapDamageCause(NativeHost.str(ev, "cause"));
        DamageSource source = DamageSource.builder(DamageType.GENERIC).build();

        EntityDamageEvent event;
        org.bukkit.entity.Entity damager = null;
        if (ev.has("damager_eid") && !ev.get("damager_eid").isJsonNull()) {
            int damagerEid = ev.get("damager_eid").getAsInt();
            damager = rt != null ? rt.resolveHostEntity(damagerEid) : players.craftByEid(damagerEid);
        }
        if (damager != null) {
            org.bukkit.entity.Entity direct = damager;
            if (ev.has("direct_eid") && !ev.get("direct_eid").isJsonNull()) {
                int directEid = ev.get("direct_eid").getAsInt();
                org.bukkit.entity.Entity resolvedDirect = rt != null
                    ? rt.resolveHostEntity(directEid)
                    : players.craftByEid(directEid);
                if (resolvedDirect != null) {
                    direct = resolvedDirect;
                }
            }
            DamageType dt = (damager instanceof Player) ? DamageType.PLAYER_ATTACK : DamageType.MOB_ATTACK;
            DamageSource attackSource = DamageSource.builder(dt)
                .withCausingEntity(damager)
                .withDirectEntity(direct)
                .build();
            event = createDamageByEntityEvent(direct, victim, cause, attackSource, amount);
        } else {
            event = createDamageEvent(victim, cause, source, amount);
        }
        pm.callEvent(event);
        if (event.isCancelled()) {
            outcome.addProperty("cancelled", true);
        } else if (Math.abs(event.getDamage() - amount) > 1e-4) {
            outcome.addProperty("amount", (float) event.getDamage());
        }
    }

    private void handleDeathMob(PluginManager pm, JsonObject ev, JsonObject outcome) {
        if (!ev.has("eid") || ev.get("eid").isJsonNull()) return;
        int eid = ev.get("eid").getAsInt();
        PaperBridgeRuntime rt = PaperBridgeRuntime.get();
        org.bukkit.entity.Entity entity = rt != null ? rt.resolveHostEntity(eid) : null;
        if (!(entity instanceof org.bukkit.entity.LivingEntity living)) return;

        List<ItemStack> drops = new ArrayList<>();
        List<String> origDropsB64 = new ArrayList<>();
        if (ev.has("drops_b64") && ev.get("drops_b64").isJsonArray()) {
            for (JsonElement el : ev.getAsJsonArray("drops_b64")) {
                String b64 = el.getAsString();
                ItemStack st = passthrough.decodeBukkitStack(b64);
                if (st != null && !st.getType().isAir()) {
                    drops.add(st);
                    origDropsB64.add(b64);
                }
            }
        }

        org.bukkit.entity.Entity killer = null;
        if (ev.has("killer_eid") && !ev.get("killer_eid").isJsonNull()) {
            int killerEid = ev.get("killer_eid").getAsInt();
            killer = rt != null ? rt.resolveHostEntity(killerEid) : players.craftByEid(killerEid);
        }
        DamageSource source;
        if (killer != null) {
            DamageType dt = (killer instanceof Player) ? DamageType.PLAYER_ATTACK : DamageType.MOB_ATTACK;
            source = DamageSource.builder(dt).withCausingEntity(killer).withDirectEntity(killer).build();
        } else {
            source = DamageSource.builder(DamageType.GENERIC).build();
        }

        EntityDeathEvent event = new EntityDeathEvent(living, source, drops);
        int initialXp = event.getDroppedExp();
        pm.callEvent(event);
        if (event.isCancelled()) {
            outcome.addProperty("cancelled", true);
            return;
        }
        List<String> finalDropsB64 = new ArrayList<>();
        for (ItemStack st : event.getDrops()) {
            String b64 = passthrough.encodeBukkitStack(st);
            if (!b64.isEmpty()) {
                finalDropsB64.add(b64);
            }
        }
        if (!finalDropsB64.equals(origDropsB64)) {
            if (finalDropsB64.isEmpty()) {
                outcome.addProperty("suppress_drops", true);
            } else {
                JsonArray arr = new JsonArray();
                for (String b64 : finalDropsB64) {
                    arr.add(b64);
                }
                outcome.add("drops_b64", arr);
            }
        }
        if (event.getDroppedExp() != initialXp && event.getDroppedExp() >= 0) {
            outcome.addProperty("dropped_xp", event.getDroppedExp());
        }
    }

    private void handleEnchantItem(PluginManager pm, JsonObject ev, JsonObject outcome) {
        CraftPlayer cp = players.craftByEid(ev.get("eid").getAsInt());
        if (cp == null) return;
        JsonObject tablePos = ev.getAsJsonObject("table");
        if (tablePos == null) return;
        Block table = cp.getWorld().getBlockAt(
            tablePos.get("x").getAsInt(),
            tablePos.get("y").getAsInt(),
            tablePos.get("z").getAsInt()
        );
        int cost = ev.has("cost") && !ev.get("cost").isJsonNull() ? ev.get("cost").getAsInt() : 1;
        int button = ev.has("button") && !ev.get("button").isJsonNull() ? ev.get("button").getAsInt() : 0;

        org.bukkit.Registry<org.bukkit.enchantments.Enchantment> enchReg =
            io.papermc.paper.registry.RegistryAccess.registryAccess()
                .getRegistry(io.papermc.paper.registry.RegistryKey.ENCHANTMENT);
        Map<org.bukkit.enchantments.Enchantment, Integer> enchants = new java.util.LinkedHashMap<>();
        Map<String, Integer> idByKey = new HashMap<>();
        if (ev.has("enchants") && ev.get("enchants").isJsonArray()) {
            for (JsonElement el : ev.getAsJsonArray("enchants")) {
                if (!el.isJsonObject()) continue;
                JsonObject eo = el.getAsJsonObject();
                String name = NativeHost.str(eo, "name");
                int lvl = eo.has("level") && !eo.get("level").isJsonNull() ? eo.get("level").getAsInt() : 1;
                int id = eo.has("id") && !eo.get("id").isJsonNull() ? eo.get("id").getAsInt() : 0;
                if (name == null || name.isEmpty()) continue;
                NamespacedKey nk = NamespacedKey.fromString(name);
                if (nk == null) continue;
                org.bukkit.enchantments.Enchantment ench = enchReg.get(nk);
                if (ench != null) {
                    enchants.put(ench, lvl);
                    idByKey.put(nk.asString(), id);
                }
            }
        }
        Map<org.bukkit.enchantments.Enchantment, Integer> initialSnapshot = new java.util.LinkedHashMap<>(enchants);
        org.bukkit.enchantments.Enchantment hintEnch = enchants.isEmpty() ? null : enchants.keySet().iterator().next();
        int hintLvl = hintEnch != null ? enchants.get(hintEnch) : 0;
        ItemStack item = cp.getInventory().getItemInMainHand();
        EnchantItemEvent event = new EnchantItemEvent(
            cp,
            cp.getOpenInventory(),
            table,
            item,
            cost,
            enchants,
            hintEnch,
            hintLvl,
            button
        );
        pm.callEvent(event);
        if (event.isCancelled()) {
            outcome.addProperty("cancelled", true);
        } else if (!event.getEnchantsToAdd().equals(initialSnapshot)) {
            JsonArray out = new JsonArray();
            for (Map.Entry<org.bukkit.enchantments.Enchantment, Integer> entry : event.getEnchantsToAdd().entrySet()) {
                if (entry.getKey() == null || entry.getValue() == null) continue;
                String keyStr = entry.getKey().getKey().asString();
                JsonObject obj = new JsonObject();
                obj.addProperty("id", idByKey.getOrDefault(keyStr, 0));
                obj.addProperty("name", keyStr);
                obj.addProperty("level", entry.getValue());
                out.add(obj);
            }
            outcome.add("enchants", out);
        }
    }

    private void handleExplosionPrime(PluginManager pm, JsonObject ev, JsonObject outcome) {
        if (!ev.has("eid") || ev.get("eid").isJsonNull()) return;
        int eid = ev.get("eid").getAsInt();
        PaperBridgeRuntime rt = PaperBridgeRuntime.get();
        org.bukkit.entity.Entity entity = rt != null ? rt.resolveHostEntity(eid) : players.craftByEid(eid);
        if (entity == null) return;
        float radius = ev.has("radius") && !ev.get("radius").isJsonNull() ? ev.get("radius").getAsFloat() : 4.0f;
        boolean fire = ev.has("fire") && !ev.get("fire").isJsonNull() && ev.get("fire").getAsBoolean();
        ExplosionPrimeEvent event = new ExplosionPrimeEvent(entity, radius, fire);
        pm.callEvent(event);
        if (event.isCancelled()) {
            outcome.addProperty("cancelled", true);
        } else {
            if (Math.abs(event.getRadius() - radius) > 1e-4f) {
                outcome.addProperty("explosion_radius", event.getRadius());
            }
            if (event.getFire() != fire) {
                outcome.addProperty("explosion_fire", event.getFire());
            }
        }
    }

    private void handleCreatureSpawn(PluginManager pm, JsonObject ev, JsonObject outcome) {
        ServerLevel lvl = players.resolveLevel(NativeHost.str(ev, "world"));
        JsonObject pos = ev.getAsJsonObject("pos");
        String mob = NativeHost.str(ev, "mob");
        if (lvl == null || pos == null || mob == null || mob.isEmpty()) return;
        Identifier ident = Identifier.tryParse(mob.contains(":") ? mob : "minecraft:" + mob);
        if (ident == null) return;
        net.minecraft.world.entity.EntityType<?> entityType =
            net.minecraft.core.registries.BuiltInRegistries.ENTITY_TYPE.getValue(ident);
        if (entityType == null) return;
        net.minecraft.world.entity.Entity nmsEntity = entityType.create(
            lvl, net.minecraft.world.entity.EntitySpawnReason.COMMAND
        );
        if (nmsEntity == null) return;
        nmsEntity.setPos(pos.get("x").getAsDouble(), pos.get("y").getAsDouble(), pos.get("z").getAsDouble());
        org.bukkit.entity.Entity bukkitEntity = nmsEntity.getBukkitEntity();
        if (!(bukkitEntity instanceof org.bukkit.entity.LivingEntity living)) return;
        CreatureSpawnEvent.SpawnReason reason = mapSpawnReason(NativeHost.str(ev, "reason"));
        CreatureSpawnEvent event = new CreatureSpawnEvent(living, reason);
        pm.callEvent(event);
        if (event.isCancelled()) {
            outcome.addProperty("cancelled", true);
        }
    }

    private void handleLeavesDecay(PluginManager pm, JsonObject ev, JsonObject outcome) {
        Block block = resolveBlock(ev);
        if (block == null) return;
        LeavesDecayEvent event = new LeavesDecayEvent(block);
        pm.callEvent(event);
        if (event.isCancelled()) {
            outcome.addProperty("cancelled", true);
        }
    }

    private void handleAdvancement(PluginManager pm, JsonObject ev) {
        CraftPlayer cp = players.craftByEid(ev.get("eid").getAsInt());
        if (cp == null) return;
        String advStr = NativeHost.str(ev, "advancement");
        if (advStr == null || advStr.isEmpty()) return;
        NamespacedKey key = NamespacedKey.fromString(advStr);
        if (key == null) return;
        org.bukkit.advancement.Advancement adv = Bukkit.getAdvancement(key);
        if (adv == null) return;
        pm.callEvent(new PlayerAdvancementDoneEvent(cp, adv, null));
    }

    private void handleSpectateStart(PluginManager pm, JsonObject ev, JsonObject outcome) {
        CraftPlayer cp = players.craftByEid(ev.get("eid").getAsInt());
        if (cp == null || !ev.has("target_eid") || ev.get("target_eid").isJsonNull()) return;
        int targetEid = ev.get("target_eid").getAsInt();
        PaperBridgeRuntime rt = PaperBridgeRuntime.get();
        org.bukkit.entity.Entity target = rt != null ? rt.resolveHostEntity(targetEid) : players.craftByEid(targetEid);
        if (target == null) return;
        org.bukkit.entity.Entity current = cp.getSpectatorTarget() != null ? cp.getSpectatorTarget() : cp;
        com.destroystokyo.paper.event.player.PlayerStartSpectatingEntityEvent event =
            new com.destroystokyo.paper.event.player.PlayerStartSpectatingEntityEvent(cp, current, target);
        pm.callEvent(event);
        if (event.isCancelled()) {
            outcome.addProperty("cancelled", true);
        }
    }

    static CreatureSpawnEvent.SpawnReason mapSpawnReason(String raw) {
        if (raw == null || raw.isEmpty()) return CreatureSpawnEvent.SpawnReason.NATURAL;
        String upper = raw.toUpperCase(Locale.ROOT);
        for (CreatureSpawnEvent.SpawnReason r : CreatureSpawnEvent.SpawnReason.values()) {
            if (r.name().equals(upper)) {
                return r;
            }
        }
        return CreatureSpawnEvent.SpawnReason.CUSTOM;
    }

    private void handleEntityPortal(PluginManager pm, JsonObject ev, JsonObject outcome) {
        if (!ev.has("eid") || ev.get("eid").isJsonNull()) return;
        int eid = ev.get("eid").getAsInt();
        PaperBridgeRuntime rt = PaperBridgeRuntime.get();
        org.bukkit.entity.Entity entity = rt != null ? rt.resolveHostEntity(eid) : players.craftByEid(eid);
        if (entity == null) return;
        Location from = entity.getLocation();
        PortalType portalType = mapPortalType(NativeHost.str(ev, "portal_kind"));
        EntityPortalEvent event = new EntityPortalEvent(entity, from, null, 128, true, 16, portalType);
        pm.callEvent(event);
        if (event.isCancelled()) {
            outcome.addProperty("cancelled", true);
        }
    }

    private void handlePotionSplash(PluginManager pm, JsonObject ev, JsonObject outcome) {
        PaperBridgeRuntime rt = PaperBridgeRuntime.get();
        org.bukkit.entity.Entity thrower = null;
        if (ev.has("thrower_eid") && !ev.get("thrower_eid").isJsonNull()) {
            int throwerEid = ev.get("thrower_eid").getAsInt();
            thrower = rt != null ? rt.resolveHostEntity(throwerEid) : players.craftByEid(throwerEid);
        }
        ServerLevel lvl = thrower != null
            ? players.resolveLevel(thrower.getWorld().getName())
            : players.resolveLevel("world");
        if (lvl == null) return;
        net.minecraft.world.entity.EntityType<?> potionType =
            net.minecraft.core.registries.BuiltInRegistries.ENTITY_TYPE.getValue(
                Identifier.withDefaultNamespace("splash_potion")
            );
        if (potionType == null) return;
        net.minecraft.world.entity.Entity nmsEntity = potionType.create(
            lvl, net.minecraft.world.entity.EntitySpawnReason.COMMAND
        );
        if (nmsEntity == null) return;
        JsonObject pos = ev.getAsJsonObject("pos");
        if (pos != null) {
            nmsEntity.setPos(pos.get("x").getAsDouble(), pos.get("y").getAsDouble(), pos.get("z").getAsDouble());
        }
        org.bukkit.entity.Entity bukkitEntity = nmsEntity.getBukkitEntity();
        if (!(bukkitEntity instanceof org.bukkit.entity.ThrownPotion potion)) return;
        if (thrower instanceof org.bukkit.projectiles.ProjectileSource src) {
            potion.setShooter(src);
        }
        PotionSplashEvent event = new PotionSplashEvent(potion, null, null, null, new HashMap<>());
        pm.callEvent(event);
        if (event.isCancelled()) {
            outcome.addProperty("cancelled", true);
        }
    }

    private void handleProjectileLaunch(PluginManager pm, JsonObject ev, JsonObject outcome) {
        if (!ev.has("projectile_eid") || ev.get("projectile_eid").isJsonNull()) return;
        int projEid = ev.get("projectile_eid").getAsInt();
        PaperBridgeRuntime rt = PaperBridgeRuntime.get();
        org.bukkit.entity.Entity shooter = null;
        if (ev.has("shooter_eid") && !ev.get("shooter_eid").isJsonNull()) {
            int shooterEid = ev.get("shooter_eid").getAsInt();
            shooter = rt != null ? rt.resolveHostEntity(shooterEid) : players.craftByEid(shooterEid);
        }
        org.bukkit.entity.Entity projEntity = rt != null ? rt.resolveHostEntity(projEid) : null;
        if (!(projEntity instanceof org.bukkit.entity.Projectile)) {
            String kind = NativeHost.str(ev, "kind");
            ServerLevel lvl = shooter != null
                ? players.resolveLevel(shooter.getWorld().getName())
                : players.resolveLevel("world");
            projEntity = createTransientProjectile(lvl, kind, shooter);
        }
        if (!(projEntity instanceof org.bukkit.entity.Projectile proj)) return;
        if (shooter instanceof org.bukkit.projectiles.ProjectileSource src && proj.getShooter() == null) {
            proj.setShooter(src);
        }
        ProjectileLaunchEvent event = new ProjectileLaunchEvent(proj);
        pm.callEvent(event);
        if (event.isCancelled()) {
            outcome.addProperty("cancelled", true);
        }
    }

    private void handleProjectileImpact(PluginManager pm, JsonObject ev, JsonObject outcome) {
        if (!ev.has("projectile_eid") || ev.get("projectile_eid").isJsonNull()) return;
        int projEid = ev.get("projectile_eid").getAsInt();
        PaperBridgeRuntime rt = PaperBridgeRuntime.get();
        org.bukkit.entity.Entity shooter = null;
        if (ev.has("shooter_eid") && !ev.get("shooter_eid").isJsonNull()) {
            int shooterEid = ev.get("shooter_eid").getAsInt();
            shooter = rt != null ? rt.resolveHostEntity(shooterEid) : players.craftByEid(shooterEid);
        }
        org.bukkit.entity.Entity hitEntity = null;
        if (ev.has("hit_entity") && !ev.get("hit_entity").isJsonNull()) {
            int hitEid = ev.get("hit_entity").getAsInt();
            hitEntity = rt != null ? rt.resolveHostEntity(hitEid) : players.craftByEid(hitEid);
        }
        org.bukkit.entity.Entity projEntity = rt != null ? rt.resolveHostEntity(projEid) : null;
        if (!(projEntity instanceof org.bukkit.entity.Projectile)) {
            World w = hitEntity != null ? hitEntity.getWorld()
                : (shooter != null ? shooter.getWorld() : null);
            ServerLevel lvl = players.resolveLevel(w != null ? w.getName() : "world");
            projEntity = createTransientProjectile(lvl, "arrow", shooter);
        }
        if (!(projEntity instanceof org.bukkit.entity.Projectile proj)) return;
        if (shooter instanceof org.bukkit.projectiles.ProjectileSource src && proj.getShooter() == null) {
            proj.setShooter(src);
        }
        Block hitBlock = null;
        if (ev.has("hit_block") && ev.get("hit_block").isJsonObject()) {
            JsonObject bp = ev.getAsJsonObject("hit_block");
            hitBlock = proj.getWorld().getBlockAt(
                bp.get("x").getAsInt(),
                bp.get("y").getAsInt(),
                bp.get("z").getAsInt()
            );
        }
        ProjectileHitEvent event = new ProjectileHitEvent(proj, hitEntity, hitBlock, null);
        pm.callEvent(event);
        if (event.isCancelled()) {
            outcome.addProperty("cancelled", true);
        }
    }

    private org.bukkit.entity.Entity createTransientProjectile(
        ServerLevel lvl,
        String kind,
        org.bukkit.entity.Entity shooter
    ) {
        if (lvl == null) return null;
        String id = (kind != null && !kind.isEmpty())
            ? (kind.contains(":") ? kind : "minecraft:" + kind)
            : "minecraft:arrow";
        Identifier ident = Identifier.tryParse(id);
        if (ident == null) {
            ident = Identifier.withDefaultNamespace("arrow");
        }
        net.minecraft.world.entity.EntityType<?> entityType =
            net.minecraft.core.registries.BuiltInRegistries.ENTITY_TYPE.getValue(ident);
        if (entityType == null) return null;
        net.minecraft.world.entity.Entity nms = entityType.create(
            lvl, net.minecraft.world.entity.EntitySpawnReason.COMMAND
        );
        if (nms == null) return null;
        if (shooter != null) {
            Location loc = shooter.getLocation();
            nms.setPos(loc.getX(), loc.getY(), loc.getZ());
        }
        return nms.getBukkitEntity();
    }

    private void handleEntityRemove(PluginManager pm, JsonObject ev) {
        if (!ev.has("eid") || ev.get("eid").isJsonNull()) return;
        int eid = ev.get("eid").getAsInt();
        PaperBridgeRuntime rt = PaperBridgeRuntime.get();
        org.bukkit.entity.Entity entity = rt != null ? rt.resolveHostEntity(eid) : null;
        if (entity == null) return;
        if (hasListeners(EntityRemoveEvent.getHandlerList())) {
            EntityRemoveEvent.Cause cause = mapEntityRemoveCause(NativeHost.str(ev, "cause"));
            pm.callEvent(new EntityRemoveEvent(entity, cause));
        }
        if (hasListeners(com.destroystokyo.paper.event.entity.EntityRemoveFromWorldEvent.getHandlerList())) {
            pm.callEvent(new com.destroystokyo.paper.event.entity.EntityRemoveFromWorldEvent(entity, entity.getWorld()));
        }
    }

    private void handleVillagerInteract(PluginManager pm, JsonObject ev, JsonObject outcome) {
        CraftPlayer cp = players.craftByEid(ev.get("eid").getAsInt());
        if (cp == null || !ev.has("villager_eid") || ev.get("villager_eid").isJsonNull()) return;
        int villagerEid = ev.get("villager_eid").getAsInt();
        PaperBridgeRuntime rt = PaperBridgeRuntime.get();
        org.bukkit.entity.Entity villager = rt != null ? rt.resolveHostEntity(villagerEid) : null;
        if (villager == null) return;
        PlayerInteractEntityEvent event = new PlayerInteractEntityEvent(cp, villager, EquipmentSlot.HAND);
        pm.callEvent(event);
        if (event.isCancelled()) {
            outcome.addProperty("cancelled", true);
        }
    }

    static PortalType mapPortalType(String raw) {
        if (raw == null || raw.isEmpty()) return PortalType.CUSTOM;
        return switch (raw.toLowerCase(Locale.ROOT)) {
            case "nether", "nether_portal" -> PortalType.NETHER;
            case "end", "ender", "end_portal" -> PortalType.ENDER;
            case "end_gateway", "gateway" -> PortalType.END_GATEWAY;
            default -> PortalType.CUSTOM;
        };
    }

    static EntityRemoveEvent.Cause mapEntityRemoveCause(String raw) {
        if (raw == null || raw.isEmpty()) return EntityRemoveEvent.Cause.DISCARD;
        String upper = raw.toUpperCase(Locale.ROOT);
        for (EntityRemoveEvent.Cause c : EntityRemoveEvent.Cause.values()) {
            if (c.name().equals(upper)) {
                return c;
            }
        }
        if (upper.contains("KILL") || upper.contains("DEAD")) return EntityRemoveEvent.Cause.DEATH;
        if (upper.contains("UNLOAD")) return EntityRemoveEvent.Cause.UNLOAD;
        if (upper.contains("QUIT")) return EntityRemoveEvent.Cause.PLAYER_QUIT;
        return EntityRemoveEvent.Cause.DISCARD;
    }

    private Block resolveBlock(JsonObject ev) {
        ServerLevel lvl = players.resolveLevel(NativeHost.str(ev, "world"));
        JsonObject pos = ev.getAsJsonObject("pos");
        if (lvl == null || pos == null) return null;
        return lvl.getWorld().getBlockAt(
            pos.get("x").getAsInt(),
            pos.get("y").getAsInt(),
            pos.get("z").getAsInt()
        );
    }

    private static BlockFace blockFaceFromOrdinal(int face) {
        return switch (face) {
            case 0 -> BlockFace.DOWN;
            case 1 -> BlockFace.UP;
            case 2 -> BlockFace.NORTH;
            case 3 -> BlockFace.SOUTH;
            case 4 -> BlockFace.WEST;
            case 5 -> BlockFace.EAST;
            default -> BlockFace.SELF;
        };
    }

    private static EntityDamageEvent.DamageCause mapDamageCause(String cause) {
        if (cause == null) return EntityDamageEvent.DamageCause.CUSTOM;
        String c = cause.toLowerCase(Locale.ROOT);
        if (c.contains("player_attack") || c.contains("mob_attack")) return EntityDamageEvent.DamageCause.ENTITY_ATTACK;
        if (c.contains("arrow") || c.contains("trident") || c.contains("thrown")) return EntityDamageEvent.DamageCause.PROJECTILE;
        if (c.contains("fall")) return EntityDamageEvent.DamageCause.FALL;
        if (c.contains("lava")) return EntityDamageEvent.DamageCause.LAVA;
        if (c.contains("fire") || c.contains("burn")) return EntityDamageEvent.DamageCause.FIRE;
        if (c.contains("drown")) return EntityDamageEvent.DamageCause.DROWNING;
        if (c.contains("explosion")) return EntityDamageEvent.DamageCause.ENTITY_EXPLOSION;
        if (c.contains("magic") || c.contains("wither") || c.contains("poison")) return EntityDamageEvent.DamageCause.MAGIC;
        if (c.contains("starve")) return EntityDamageEvent.DamageCause.STARVATION;
        if (c.contains("void") || c.contains("out_of_world")) return EntityDamageEvent.DamageCause.VOID;
        if (c.contains("outside_border")) return EntityDamageEvent.DamageCause.WORLD_BORDER;
        return EntityDamageEvent.DamageCause.CUSTOM;
    }

    @SuppressWarnings("deprecation")
    private static EntityDamageEvent createDamageEvent(
        org.bukkit.entity.Entity victim,
        EntityDamageEvent.DamageCause cause,
        DamageSource source,
        double amount
    ) {
        java.util.EnumMap<EntityDamageEvent.DamageModifier, Double> modifiers =
            new java.util.EnumMap<>(EntityDamageEvent.DamageModifier.class);
        modifiers.put(EntityDamageEvent.DamageModifier.BASE, amount);
        java.util.EnumMap<EntityDamageEvent.DamageModifier, com.google.common.base.Function<? super Double, Double>> functions =
            new java.util.EnumMap<>(EntityDamageEvent.DamageModifier.class);
        functions.put(EntityDamageEvent.DamageModifier.BASE, com.google.common.base.Functions.constant(0.0));
        return new EntityDamageEvent(victim, cause, source, modifiers, functions);
    }

    @SuppressWarnings("deprecation")
    private static EntityDamageByEntityEvent createDamageByEntityEvent(
        org.bukkit.entity.Entity damager,
        org.bukkit.entity.Entity victim,
        EntityDamageEvent.DamageCause cause,
        DamageSource source,
        double amount
    ) {
        java.util.EnumMap<EntityDamageEvent.DamageModifier, Double> modifiers =
            new java.util.EnumMap<>(EntityDamageEvent.DamageModifier.class);
        modifiers.put(EntityDamageEvent.DamageModifier.BASE, amount);
        java.util.EnumMap<EntityDamageEvent.DamageModifier, com.google.common.base.Function<? super Double, Double>> functions =
            new java.util.EnumMap<>(EntityDamageEvent.DamageModifier.class);
        functions.put(EntityDamageEvent.DamageModifier.BASE, com.google.common.base.Functions.constant(0.0));
        return new EntityDamageByEntityEvent(damager, victim, cause, source, modifiers, functions, false);
    }
}
