package org.beichenmc.paperbridge;

import java.io.InputStream;
import java.lang.classfile.ClassFile;
import java.util.LinkedHashMap;
import java.util.Map;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ContainerInput;
import org.beichenmc.paperbridge.agent.BridgeAgent;
import org.beichenmc.paperbridge.agent.BridgeHooks;
import org.bukkit.craftbukkit.entity.CraftHumanEntity;
import org.bukkit.craftbukkit.inventory.CraftInventoryAnvil;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryAction;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.event.player.AsyncPlayerPreLoginEvent;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies pure bridge invariants and validates that every JDK 25 {@code java.lang.classfile}
 * hook rule in {@link BridgeAgent} matches, transforms, and verifies cleanly against Paper 26.3 bytecode.
 */
class BridgeLogicTest {

    @Test
    void nmsSlotMappingMatchesContainerZeroWireLayout() {
        // Hotbar 0..8 -> wire 36..44
        for (int i = 0; i <= 8; i++) {
            assertEquals(36 + i, VirtualPlayerManager.nmsSlotToHostSlot(i));
        }
        // Main storage 9..35 -> wire 9..35
        for (int i = 9; i <= 35; i++) {
            assertEquals(i, VirtualPlayerManager.nmsSlotToHostSlot(i));
        }
        // Armor & offhand
        assertEquals(8, VirtualPlayerManager.nmsSlotToHostSlot(36));  // boots
        assertEquals(7, VirtualPlayerManager.nmsSlotToHostSlot(37));  // leggings
        assertEquals(6, VirtualPlayerManager.nmsSlotToHostSlot(38));  // chestplate
        assertEquals(5, VirtualPlayerManager.nmsSlotToHostSlot(39));  // helmet
        assertEquals(45, VirtualPlayerManager.nmsSlotToHostSlot(40)); // offhand
        // Out-of-range
        assertEquals(-1, VirtualPlayerManager.nmsSlotToHostSlot(-1));
        assertEquals(-1, VirtualPlayerManager.nmsSlotToHostSlot(41));
        assertEquals(-1, VirtualPlayerManager.nmsSlotToHostSlot(45));
    }

    @Test
    void worldQueryAndSyncReentrancyGuardsAreNestedSafe() {
        assertFalse(BridgeHooks.isQueryingWorld());
        BridgeHooks.enterWorldQuery();
        assertTrue(BridgeHooks.isQueryingWorld());
        BridgeHooks.enterWorldQuery();
        assertTrue(BridgeHooks.isQueryingWorld());
        BridgeHooks.exitWorldQuery();
        assertTrue(BridgeHooks.isQueryingWorld());
        BridgeHooks.exitWorldQuery();
        assertFalse(BridgeHooks.isQueryingWorld());
        // Extra exit never goes negative
        BridgeHooks.exitWorldQuery();
        assertFalse(BridgeHooks.isQueryingWorld());

        assertFalse(BridgeHooks.isSyncingFromHost());
        BridgeHooks.enterHostSync();
        assertTrue(BridgeHooks.isSyncingFromHost());
        BridgeHooks.exitHostSync();
        assertFalse(BridgeHooks.isSyncingFromHost());
    }

    @Test
    void allClassFileHooksMatchTransformAndVerifyCleanlyAgainstPaper263() throws Exception {
        ClassLoader cl = getClass().getClassLoader();
        Assumptions.assumeTrue(
            cl.getResource("org/bukkit/craftbukkit/CraftWorld.class") != null,
            "Skipping Paper 26.3 ClassFile verification test without local paper-bridge-cache"
        );

        Map<String, Map<String, Integer>> expected = new LinkedHashMap<>();
        expected.put("ca/spottedleaf/moonrise/common/util/TickThread", Map.of("IsTickThread", 1));
        expected.put("net/minecraft/network/PacketProcessor", Map.of("IsTickThread", 1));
        expected.put("net/minecraft/server/network/ServerConnectionListener", Map.of("SkipTcpListener", 2));
        expected.put("com/destroystokyo/paper/console/TerminalConsoleCommandSender", Map.of("ConsoleMessage", 1));
        expected.put("org/bukkit/craftbukkit/command/CraftConsoleCommandSender", Map.of("ConsoleMessage", 1));
        expected.put("net/minecraft/server/MinecraftServer", Map.of("RunServer", 1, "ConsoleMessage", 1));
        expected.put("net/minecraft/network/Connection", Map.of("OutboundPacket", 1));
        expected.put("net/minecraft/world/level/Level", Map.of(
            "GetBlockState", 1, "GetBlockStateIfLoaded", 1, "LevelGetHeight", 1, "SetBlock", 1));
        expected.put("org/bukkit/craftbukkit/CraftWorld", Map.ofEntries(
            Map.entry("WorldHighestBlockY", 1),
            Map.entry("WorldIsChunkLoaded", 1),
            Map.entry("WorldLoadChunk", 1),
            Map.entry("WorldSetPvp", 1),
            Map.entry("WorldSetTime", 1),
            Map.entry("WorldWeather", 2),
            Map.entry("WorldDifficulty", 1),
            Map.entry("WorldSpawnLocation", 1),
            Map.entry("WorldCreateExplosion", 1),
            Map.entry("WorldPlayEffect", 1),
            Map.entry("WorldGetTemperature", 1),
            Map.entry("WorldGetGameRuleString", 1)));
        expected.put("org/bukkit/craftbukkit/CraftRegionAccessor", Map.of("RegionGetBiome", 1));
        expected.put("org/bukkit/craftbukkit/block/CraftBlock", Map.of("BlockBreakNaturally", 1));
        expected.put("net/minecraft/world/level/gamerules/GameRules", Map.of("GameRuleSet", 1));
        expected.put("org/bukkit/permissions/PermissibleBase", Map.of("HasPermission", 1));
        expected.put("org/bukkit/craftbukkit/entity/CraftEntity", Map.of(
            "PlayerVelocity", 1, "PlayerFireTicks", 1, "PlayerFallDistance", 1, "PlayerInvulnerable", 1,
            "PlayerTeleportAsync", 1, "EntityTeleport0", 1, "EntityCustomName", 3, "EntityFlags", 3));
        expected.put("net/minecraft/world/entity/ai/attributes/AttributeMap", Map.of("AttributeModified", 1));
        expected.put("org/bukkit/craftbukkit/entity/CraftLivingEntity", Map.of(
            "PlayerHealth", 1, "PlayerMaxHealth", 1, "PlayerAbsorption", 1,
            "PlayerAddPotion", 1, "PlayerRemovePotion", 1, "PlayerClearPotions", 1,
            "PlayerSwingMainHand", 1, "PlayerSwingOffHand", 1, "EntityFlags", 2));
        expected.put("org/bukkit/craftbukkit/entity/CraftMob", Map.of("MobSetTarget", 1));
        expected.put("org/bukkit/craftbukkit/entity/CraftTameableAnimal", Map.of("TameableSetOwner", 1));
        expected.put("org/bukkit/craftbukkit/entity/CraftHumanEntity", Map.of(
            "PlayerFood", 1, "PlayerSaturation", 1, "PlayerOpenInventory", 2,
            "PlayerCloseInventory", 1, "PlayerEnderChestAccess", 1, "PlayerGetCooldown", 3, "PlayerHasCooldown", 2));
        expected.put("org/bukkit/craftbukkit/entity/CraftPlayer", Map.ofEntries(
            Map.entry("PlayerTeleport0", 1),
            Map.entry("PlayerGameMode", 1),
            Map.entry("PlayerMaxHealth", 1),
            Map.entry("PlayerFlight", 2),
            Map.entry("PlayerXp", 5),
            Map.entry("PlayerKick", 2),
            Map.entry("PlayerHideEntity", 1),
            Map.entry("PlayerShowEntity", 1),
            Map.entry("PlayerSpectatorTarget", 1),
            Map.entry("PlayerTabListName", 2),
            Map.entry("PlayerTabListHeaderFooter", 2),
            Map.entry("PlayerTransfer", 1),
            Map.entry("PlayerRespawnLocation", 1),
            Map.entry("PlayerSendBlockChange", 1)));
        expected.put("net/minecraft/world/item/ServerItemCooldowns", Map.of(
            "PlayerItemCooldownStarted", 1, "PlayerItemCooldownEnded", 1));
        expected.put("net/minecraft/server/level/ServerPlayer", Map.of("PlayerInitMenu", 1));
        expected.put("org/bukkit/craftbukkit/inventory/CraftInventory", Map.of(
            "InventorySetItem", 1, "InventoryBulkMutate", 8));
        expected.put("org/bukkit/craftbukkit/inventory/CraftInventoryPlayer", Map.of(
            "PlayerInventoryMutate", 19, "PlayerHeldSlot", 1));
        expected.put("net/minecraft/world/entity/player/Inventory", Map.of(
            "NmsInventorySetItem", 1, "NmsInventoryRemoveSlot", 2, "NmsInventoryClear", 1));
        expected.put("net/minecraft/world/SimpleContainer", Map.of("SimpleContainerMutate", 4));
        expected.put("net/minecraft/server/level/ServerLevel", Map.of("ServerLevelAddEntity", 1));
        expected.put("org/bukkit/craftbukkit/entity/CraftExperienceOrb", Map.of("ExperienceOrbSetValue", 1));
        expected.put("net/minecraft/world/entity/Entity", Map.of(
            "EntityRemoved", 1, "EntityStartRiding", 1, "EntityRemoveVehicle", 1, "EntitySetPose", 1));
        expected.put("org/bukkit/craftbukkit/CraftWorldBorder", Map.of("WorldBorderSync", 7, "WorldBorderLerp", 1));
        expected.put("org/bukkit/craftbukkit/CraftServer", Map.of(
            "AddRecipe", 1, "RemoveRecipe", 1, "RemoveRecipes", 1,
            "ClearRecipes", 2, "CreateWorld", 1, "UnloadWorld", 2));

        assertEquals(expected.keySet(), BridgeAgent.targetClassNames(),
            "Expected test table to cover every BridgeAgent target class");

        ClassFile verifier = ClassFile.of(
            ClassFile.ClassHierarchyResolverOption.of(BridgeAgent.hierarchyResolver(cl))
        );
        int totalMethods = 0;
        for (var entry : expected.entrySet()) {
            String internalName = entry.getKey();
            byte[] raw;
            try (InputStream in = cl.getResourceAsStream(internalName + ".class")) {
                assertNotNull(in, "Missing class resource: " + internalName);
                raw = in.readAllBytes();
            }
            Map<String, Integer> actual = BridgeAgent.inspectMatches(internalName, raw);
            assertEquals(entry.getValue(), actual, "Hook match mismatch on " + internalName);
            for (int count : actual.values()) {
                totalMethods += count;
            }
            byte[] transformed = BridgeAgent.transformClass(internalName, raw, cl);
            assertNotNull(transformed, "transformClass returned null for " + internalName);
            assertTrue(transformed.length > 0);
            List<VerifyError> errors = verifier.verify(transformed);
            assertTrue(errors.isEmpty(), () -> "ClassFile verification failed for " + internalName + ": " + errors);
        }
        System.out.println("[ClassFileVerify] Verified " + expected.size() + " classes, "
            + totalMethods + " hooked method(s), 0 VerifyErrors.");
    }

    @Test
    void guiClickMappingCoversAllContainerInputs() {
        assertEquals(ContainerInput.PICKUP, EventDispatcher.mapContainerInput(0));
        assertEquals(ContainerInput.QUICK_MOVE, EventDispatcher.mapContainerInput(1));
        assertEquals(ContainerInput.SWAP, EventDispatcher.mapContainerInput(2));
        assertEquals(ContainerInput.CLONE, EventDispatcher.mapContainerInput(3));
        assertEquals(ContainerInput.THROW, EventDispatcher.mapContainerInput(4));
        assertEquals(ContainerInput.QUICK_CRAFT, EventDispatcher.mapContainerInput(5));
        assertEquals(ContainerInput.PICKUP_ALL, EventDispatcher.mapContainerInput(6));

        assertEquals(ClickType.LEFT, EventDispatcher.mapClickType(0, 0, 0));
        assertEquals(ClickType.RIGHT, EventDispatcher.mapClickType(0, 1, 0));
        assertEquals(ClickType.WINDOW_BORDER_LEFT, EventDispatcher.mapClickType(0, 0, AbstractContainerMenu.SLOT_CLICKED_OUTSIDE));
        assertEquals(ClickType.SHIFT_LEFT, EventDispatcher.mapClickType(1, 0, 0));
        assertEquals(ClickType.NUMBER_KEY, EventDispatcher.mapClickType(2, 3, 0));
        assertEquals(ClickType.SWAP_OFFHAND, EventDispatcher.mapClickType(2, 40, 0));
        assertEquals(ClickType.MIDDLE, EventDispatcher.mapClickType(3, 2, 0));
        assertEquals(ClickType.DROP, EventDispatcher.mapClickType(4, 0, 0));
        assertEquals(ClickType.CONTROL_DROP, EventDispatcher.mapClickType(4, 1, 0));
        assertEquals(ClickType.DOUBLE_CLICK, EventDispatcher.mapClickType(6, 0, 0));

        assertEquals(InventoryAction.PICKUP_ALL, EventDispatcher.mapInventoryAction(0, 0, 0, true, false));
        assertEquals(InventoryAction.PLACE_ALL, EventDispatcher.mapInventoryAction(0, 0, 0, false, true));
        assertEquals(InventoryAction.SWAP_WITH_CURSOR, EventDispatcher.mapInventoryAction(0, 0, 0, false, false));
        assertEquals(InventoryAction.MOVE_TO_OTHER_INVENTORY, EventDispatcher.mapInventoryAction(1, 0, 0, true, false));
        assertEquals(InventoryAction.DROP_ALL_CURSOR, EventDispatcher.mapInventoryAction(0, 0, AbstractContainerMenu.SLOT_CLICKED_OUTSIDE, false, true));

        // SlotType mapping for player inventory (container 0)
        assertEquals(InventoryType.SlotType.OUTSIDE, EventDispatcher.mapSlotType(-999, true, 5));
        assertEquals(InventoryType.SlotType.RESULT, EventDispatcher.mapSlotType(0, true, 5));
        assertEquals(InventoryType.SlotType.CRAFTING, EventDispatcher.mapSlotType(1, true, 5));
        assertEquals(InventoryType.SlotType.CRAFTING, EventDispatcher.mapSlotType(4, true, 5));
        assertEquals(InventoryType.SlotType.ARMOR, EventDispatcher.mapSlotType(5, true, 5));
        assertEquals(InventoryType.SlotType.ARMOR, EventDispatcher.mapSlotType(8, true, 5));
        assertEquals(InventoryType.SlotType.CONTAINER, EventDispatcher.mapSlotType(9, true, 5));
        assertEquals(InventoryType.SlotType.CONTAINER, EventDispatcher.mapSlotType(35, true, 5));
        assertEquals(InventoryType.SlotType.QUICKBAR, EventDispatcher.mapSlotType(36, true, 5));
        assertEquals(InventoryType.SlotType.QUICKBAR, EventDispatcher.mapSlotType(44, true, 5));
        assertEquals(InventoryType.SlotType.CONTAINER, EventDispatcher.mapSlotType(45, true, 5));

        // SlotType mapping for chest inventory (27-slot top)
        assertEquals(InventoryType.SlotType.OUTSIDE, EventDispatcher.mapSlotType(-999, false, 27));
        assertEquals(InventoryType.SlotType.CONTAINER, EventDispatcher.mapSlotType(0, false, 27));
        assertEquals(InventoryType.SlotType.CONTAINER, EventDispatcher.mapSlotType(26, false, 27));
        assertEquals(InventoryType.SlotType.CONTAINER, EventDispatcher.mapSlotType(27, false, 27));
        assertEquals(InventoryType.SlotType.QUICKBAR, EventDispatcher.mapSlotType(54, false, 27));
    }

    @Test
    void anvilInventoryViewerRegistrationMatchesAnvilColorsExpectation() throws Exception {
        ClassLoader cl = getClass().getClassLoader();
        Assumptions.assumeTrue(
            cl.getResource("org/bukkit/craftbukkit/inventory/CraftInventoryAnvil.class") != null,
            "Skipping Paper 26.3 CraftInventoryAnvil test without local paper-bridge-cache"
        );

        SimpleContainer inputSlots = new SimpleContainer(2);
        SimpleContainer resultSlots = new SimpleContainer(1);
        CraftInventoryAnvil inv = new CraftInventoryAnvil(null, inputSlots, resultSlots);
        assertEquals(0, inv.getViewers().size());

        // Allocate an uninitialized CraftHumanEntity stub (only object identity is stored in transaction list).
        java.lang.reflect.Field unsafeField = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        unsafeField.setAccessible(true);
        sun.misc.Unsafe unsafe = (sun.misc.Unsafe) unsafeField.get(null);
        CraftHumanEntity fakeViewer = (CraftHumanEntity) unsafe.allocateInstance(CraftHumanEntity.class);

        inv.getInventory().onOpen(fakeViewer);
        try {
            assertEquals(1, inv.getViewers().size());
            assertSame(fakeViewer, inv.getViewers().get(0));
        } finally {
            inv.getInventory().onClose(fakeViewer);
        }
        assertEquals(0, inv.getViewers().size());
    }

    @Test
    void preLoginEventEightArgConstructorPreservesHostname() throws Exception {
        InetAddress addr = InetAddress.getLoopbackAddress();
        UUID uuid = UUID.randomUUID();
        AsyncPlayerPreLoginEvent ev = new AsyncPlayerPreLoginEvent(
            "TestPlayer",
            addr,
            new InetSocketAddress(addr, 25565),
            uuid,
            false,
            null,
            "play.beichen.test:25565",
            null
        );
        assertEquals("play.beichen.test:25565", ev.getHostname());
        assertEquals(addr, ev.getAddress());
        assertNull(ev.getConnection());
    }

    @Test
    void fishAndPotionEffectMappingsCoverAllWireValues() {
        assertEquals(org.bukkit.event.player.PlayerFishEvent.State.FISHING, EventDispatcher.mapFishState(null));
        assertEquals(org.bukkit.event.player.PlayerFishEvent.State.FISHING, EventDispatcher.mapFishState("fishing"));
        assertEquals(org.bukkit.event.player.PlayerFishEvent.State.CAUGHT_FISH, EventDispatcher.mapFishState("caught_fish"));
        assertEquals(org.bukkit.event.player.PlayerFishEvent.State.CAUGHT_ENTITY, EventDispatcher.mapFishState("CAUGHT_ENTITY"));
        assertEquals(org.bukkit.event.player.PlayerFishEvent.State.IN_GROUND, EventDispatcher.mapFishState("in_ground"));
        assertEquals(org.bukkit.event.player.PlayerFishEvent.State.FAILED_ATTEMPT, EventDispatcher.mapFishState("failed_attempt"));
        assertEquals(org.bukkit.event.player.PlayerFishEvent.State.REEL_IN, EventDispatcher.mapFishState("reel_in"));
        assertEquals(org.bukkit.event.player.PlayerFishEvent.State.BITE, EventDispatcher.mapFishState("bite"));
        assertEquals(org.bukkit.event.player.PlayerFishEvent.State.LURED, EventDispatcher.mapFishState("lured"));

        assertEquals(org.bukkit.event.entity.EntityPotionEffectEvent.Action.ADDED, EventDispatcher.mapPotionEffectAction(null));
        assertEquals(org.bukkit.event.entity.EntityPotionEffectEvent.Action.ADDED, EventDispatcher.mapPotionEffectAction("Add"));
        assertEquals(org.bukkit.event.entity.EntityPotionEffectEvent.Action.CHANGED, EventDispatcher.mapPotionEffectAction("Changed"));
        assertEquals(org.bukkit.event.entity.EntityPotionEffectEvent.Action.CLEARED, EventDispatcher.mapPotionEffectAction("Cleared"));
        assertEquals(org.bukkit.event.entity.EntityPotionEffectEvent.Action.REMOVED, EventDispatcher.mapPotionEffectAction("Removed"));
    }

    @Test
    void spawnReasonMappingCoversStandardAndFallbackValues() {
        assertEquals(org.bukkit.event.entity.CreatureSpawnEvent.SpawnReason.NATURAL, EventDispatcher.mapSpawnReason(null));
        assertEquals(org.bukkit.event.entity.CreatureSpawnEvent.SpawnReason.NATURAL, EventDispatcher.mapSpawnReason("natural"));
        assertEquals(org.bukkit.event.entity.CreatureSpawnEvent.SpawnReason.SPAWNER, EventDispatcher.mapSpawnReason("SPAWNER"));
        assertEquals(org.bukkit.event.entity.CreatureSpawnEvent.SpawnReason.SPAWNER_EGG, EventDispatcher.mapSpawnReason("spawner_egg"));
        assertEquals(org.bukkit.event.entity.CreatureSpawnEvent.SpawnReason.COMMAND, EventDispatcher.mapSpawnReason("command"));
        assertEquals(org.bukkit.event.entity.CreatureSpawnEvent.SpawnReason.CUSTOM, EventDispatcher.mapSpawnReason("unknown_reason"));
    }

    @Test
    void portalTypeAndEntityRemoveCauseMappingsCoverWireValues() {
        assertEquals(org.bukkit.PortalType.NETHER, EventDispatcher.mapPortalType("nether"));
        assertEquals(org.bukkit.PortalType.NETHER, EventDispatcher.mapPortalType("nether_portal"));
        assertEquals(org.bukkit.PortalType.ENDER, EventDispatcher.mapPortalType("end"));
        assertEquals(org.bukkit.PortalType.ENDER, EventDispatcher.mapPortalType("end_portal"));
        assertEquals(org.bukkit.PortalType.END_GATEWAY, EventDispatcher.mapPortalType("end_gateway"));
        assertEquals(org.bukkit.PortalType.CUSTOM, EventDispatcher.mapPortalType("custom"));
        assertEquals(org.bukkit.PortalType.CUSTOM, EventDispatcher.mapPortalType(null));

        assertEquals(org.bukkit.event.entity.EntityRemoveEvent.Cause.DISCARD, EventDispatcher.mapEntityRemoveCause(null));
        assertEquals(org.bukkit.event.entity.EntityRemoveEvent.Cause.DEATH, EventDispatcher.mapEntityRemoveCause("death"));
        assertEquals(org.bukkit.event.entity.EntityRemoveEvent.Cause.DEATH, EventDispatcher.mapEntityRemoveCause("killed"));
        assertEquals(org.bukkit.event.entity.EntityRemoveEvent.Cause.DESPAWN, EventDispatcher.mapEntityRemoveCause("despawn"));
        assertEquals(org.bukkit.event.entity.EntityRemoveEvent.Cause.UNLOAD, EventDispatcher.mapEntityRemoveCause("unloaded_to_chunk"));
        assertEquals(org.bukkit.event.entity.EntityRemoveEvent.Cause.PLAYER_QUIT, EventDispatcher.mapEntityRemoveCause("player_quit"));
        assertEquals(org.bukkit.event.entity.EntityRemoveEvent.Cause.PLUGIN, EventDispatcher.mapEntityRemoveCause("plugin"));
        assertEquals(org.bukkit.event.entity.EntityRemoveEvent.Cause.DISCARD, EventDispatcher.mapEntityRemoveCause("other"));
    }

}
