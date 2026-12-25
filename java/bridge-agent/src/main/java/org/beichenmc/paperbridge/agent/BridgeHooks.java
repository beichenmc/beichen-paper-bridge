package org.beichenmc.paperbridge.agent;

import java.util.concurrent.CompletableFuture;

/**
 * Zero-dependency static hook dispatcher living in {@code paper-bridge-agent.jar}.
 * JDK 25 {@code java.lang.classfile} hooks woven into Paper/CraftBukkit/NMS classes call these static methods,
 * which delegate to the active {@link Handler} installed by {@code paper-bridge.jar}.
 */
public final class BridgeHooks {

    public interface Handler {
        /** Called instead of Paper's normal {@code MinecraftServer.runServer()} tick loop. */
        void onRunServer(Object minecraftServer);

        /** Called when {@code ServerConnectionListener.startTcpServerListener} is skipped in headless mode. */
        void onStartTcpListener(Object serverConnectionListener);

        /** Mirrors messages written to console senders / {@code MinecraftServer.sendSystemMessage} during RCON execution. */
        void onConsoleMessage(Object sender, Object message);

        /** Intercepts outbound packets sent on bridged virtual {@code Connection}s. Returns true if consumed. */
        boolean onOutboundPacket(Object connection, Object packet);

        /** Returns a non-null {@code net.minecraft.world.level.block.state.BlockState} override, or null to fall back. */
        Object onGetBlockState(Object level, Object blockPos);

        /**
         * Non-loading variant for {@code Level.getBlockStateIfLoaded(BlockPos)}.
         * Returns a {@code BlockState}, {@link #UNLOADED_SENTINEL} if the chunk is unloaded in BeichenMC,
         * or {@code null} to fall back to Paper's native implementation.
         */
        Object onGetBlockStateIfLoaded(Object level, Object blockPos);

        /** Returns the authoritative highest solid block Y from BeichenMC, or null to fall back. */
        Integer onGetHighestBlockY(Object craftWorld, int x, int z, Object heightMap);

        /** Returns the authoritative NMS {@code Level.getHeight} (air above highest block), or null to fall back. */
        Integer onLevelGetHeight(Object level, Object heightmapTypes, int x, int z);

        /** Returns BeichenMC chunk-loaded status, or null to fall back. */
        Boolean onIsChunkLoaded(Object craftWorld, int cx, int cz);

        /** Forwards chunk load requests to BeichenMC without stalling headless Paper generation. */
        Boolean onLoadChunk(Object craftWorld, int cx, int cz, boolean generate);

        /** Mirrors a block write from Paper/CraftBukkit into BeichenMC. Returns true if BeichenMC mutated the block. */
        boolean onSetBlock(Object level, Object blockPos, Object blockState, int flags);

        /** Mirrors {@code CraftWorld.setPVP(boolean)} into BeichenMC's {@code pvp} gamerule. */
        void onWorldSetPvp(Object craftWorld, boolean pvp);

        /** Mirrors {@code CraftWorld} time, weather, difficulty, and spawn location mutations into BeichenMC. */
        void onWorldSetTime(Object craftWorld, long time);
        void onWorldWeatherChanged(Object craftWorld);
        void onWorldDifficultyChanged(Object craftWorld, Object difficulty);
        void onWorldSpawnLocationChanged(Object craftWorld, int x, int y, int z, float yaw);
        Boolean onWorldCreateExplosion(Object craftWorld, double x, double y, double z, float power, boolean setFire, boolean breakBlocks);
        void onWorldPlayEffect(Object craftWorld, Object location, Object effect, int data);
        Object onGetBiome(Object regionAccessor, int x, int y, int z);
        Double onGetTemperature(Object craftWorld, int x, int y, int z);
        String onGetGameRuleString(Object craftWorld, String rule);
        Boolean onBlockBreakNaturally(Object craftBlock, Object toolItemStack);

        /** Mirrors {@code GameRules.set(GameRule, T, ServerLevel)} into BeichenMC's gamerule store. */
        void onGameRuleSet(Object gameRule, Object value, Object serverLevel);

        /**
         * Permission lookup override for {@code PermissibleBase.hasPermission(String)}.
         * Returns {@code Boolean.TRUE} / {@code Boolean.FALSE} if BeichenMC has an explicit verdict,
         * or {@code null} to fall back to Bukkit's own permission attachment / default tree.
         */
        Boolean checkPermission(Object permissibleBase, String node);

        /**
         * Intercepts {@code CraftPlayer.teleport0} / {@code teleportAsync} so Paper does not stall
         * loading headless chunks while BeichenMC performs the authoritative teleport.
         * Returns {@code true} if handled.
         */
        boolean onPlayerTeleport(Object craftPlayer, Object location);

        void onPlayerGameMode(Object craftPlayer, Object gameMode);
        void onPlayerHealth(Object craftPlayer, double health);
        void onPlayerMaxHealth(Object craftPlayer, double maxHealth);
        void onPlayerFood(Object craftPlayer, int food);
        void onPlayerSaturation(Object craftPlayer, float saturation);
        void onPlayerAbsorption(Object craftPlayer, double amount);
        void onPlayerXp(Object craftPlayer, int level, float progress);
        void onPlayerFireTicks(Object craftPlayer, int ticks);
        void onPlayerFallDistance(Object craftPlayer, float distance);
        void onPlayerInvulnerable(Object craftPlayer, boolean invulnerable);
        void onPlayerSpectatorTarget(Object craftPlayer, Object targetEntity);
        void onPlayerTabListName(Object craftPlayer, Object name);
        void onPlayerTabListHeaderFooter(Object craftPlayer);
        void onPlayerTransfer(Object craftPlayer, String host, int port);
        void onPlayerSwingHand(Object entity, boolean offhand);
        Integer onPlayerGetCooldown(Object craftHuman, Object keyOrMaterial);
        void onPlayerRespawnLocation(Object craftPlayer, Object location, boolean force);
        void onPlayerSendBlockChange(Object craftPlayer, Object location, Object blockData);
        void onPlayerEnderChestAccess(Object craftPlayer);
        void onSimpleContainerMutated(Object simpleContainer);
        void onPlayerItemCooldown(Object serverItemCooldowns, Object identifier, int ticks);
        void onPlayerFlight(Object craftPlayer, boolean allowFlight, boolean flying);
        void onPlayerVelocity(Object craftPlayer, Object vector);
        void onPlayerKick(Object craftPlayer, Object reasonComponent);
        void onPlayerOpenInventory(Object craftPlayer, Object inventory);
        void onPlayerInitMenu(Object serverPlayer, Object containerMenu);
        void onPlayerCloseInventory(Object craftPlayer);
        void onPlayerInventoryMutated(Object craftPlayer);
        void onNmsInventorySlotChanged(Object nmsInventory, int nmsSlot, Object nmsItemStack);
        void onNmsInventorySlotDirty(Object nmsInventory, int nmsSlot);
        void onNmsInventoryCleared(Object nmsInventory);
        void onPlayerHeldSlot(Object craftPlayer, int slot);
        void onOpenInventorySlotMutated(Object inventory, int slot, Object itemStack);
        void onPlayerPotionChanged(Object craftPlayer, Object effect, boolean added);
        void onPlayerClearPotions(Object craftPlayer);
        void onPlayerHideShowEntity(Object craftPlayer, Object entity, boolean hide);

        /** Mirrors non-player entity spawns, removals, riding, and forced poses into BeichenMC. */
        void onEntityAdded(Object serverLevel, Object entity);
        void onExperienceOrbSetValue(Object craftExperienceOrb, int value);
        void onEntityRemoved(Object entity);
        void onEntityStartRiding(Object passenger, Object vehicle);
        Object onEntityBeforeRemoveVehicle(Object entity);
        void onEntityAfterRemoveVehicle(Object entity, Object prevVehicle);
        void onEntitySetPose(Object entity, Object pose);
        void onEntityCustomName(Object craftEntity);
        void onEntityFlags(Object craftEntity);
        boolean onEntityTeleport(Object craftEntity, Object location);
        void onMobSetTarget(Object craftMob, Object target);
        void onTameableSetOwner(Object craftTameable, Object owner);
        void onAttributeModified(Object attributeMap, Object attributeInstance);

        /** Mirrors {@code CraftWorldBorder} mutations into BeichenMC. */
        void onWorldBorderSync(Object craftWorldBorder);
        void onWorldBorderLerp(Object craftWorldBorder, double targetSize, long ticks);

        /** Mirrors {@code CraftServer} recipe & world lifecycle calls into BeichenMC. */
        void onAddRecipe(Object recipe);
        void onRemoveRecipe(Object namespacedKey);
        void onRemoveRecipes(Object namespacedKeysIterable);
        void onClearRecipes();
        void onCreateWorld(Object worldCreator, Object createdWorld);
        void onUnloadWorld(Object world);
    }

    /** Sentinel returned by {@link #getBlockStateIfLoadedHook} to short-circuit {@code getBlockStateIfLoaded} to {@code null}. */
    public static final Object UNLOADED_SENTINEL = new Object();

    public static volatile Handler HANDLER;
    public static volatile boolean ACTIVE = false;

    /**
     * BeichenMC's single tick thread bound via JNI. Woven {@code TickThread.isTickThread()} advice
     * checks this thread so Paper's main-thread guards ({@code CraftServer.isPrimaryThread},
     * {@code PaperEventManager}, {@code AsyncCatcher}, Moonrise {@code TickThread.ensureTickThread})
     * recognize BeichenMC's JNI-attached thread as the primary server thread.
     */
    private static volatile Thread TICK_THREAD;

    /** Re-entrancy guard: suppresses host write-backs while BeichenMC is syncing state INTO Paper. */
    private static final ThreadLocal<Integer> SYNC_DEPTH = ThreadLocal.withInitial(() -> 0);

    /** Dedicated re-entrancy guard for live world/heightmap/block queries so Paper internals never recurse. */
    private static final ThreadLocal<Integer> WORLD_QUERY_DEPTH = ThreadLocal.withInitial(() -> 0);

    /** Tracks whether a nested {@code GameRules.set} already synced {@code pvp} during {@code CraftWorld.setPVP}. */
    private static final ThreadLocal<Boolean> PVP_SYNCED_IN_CALL = ThreadLocal.withInitial(() -> Boolean.FALSE);

    private BridgeHooks() {}

    public static void bindTickThread(Thread thread) {
        TICK_THREAD = thread;
    }

    public static boolean isOnTickThread() {
        Thread t = TICK_THREAD;
        return t != null && Thread.currentThread() == t;
    }

    public static boolean isSyncingFromHost() {
        return SYNC_DEPTH.get() > 0;
    }

    public static void enterHostSync() {
        SYNC_DEPTH.set(SYNC_DEPTH.get() + 1);
    }

    public static void exitHostSync() {
        int d = SYNC_DEPTH.get() - 1;
        SYNC_DEPTH.set(Math.max(0, d));
    }

    public static boolean isQueryingWorld() {
        return WORLD_QUERY_DEPTH.get() > 0;
    }

    public static void enterWorldQuery() {
        WORLD_QUERY_DEPTH.set(WORLD_QUERY_DEPTH.get() + 1);
    }

    public static void exitWorldQuery() {
        int d = WORLD_QUERY_DEPTH.get() - 1;
        WORLD_QUERY_DEPTH.set(Math.max(0, d));
    }

    public static void markPvpSyncedInCall() {
        PVP_SYNCED_IN_CALL.set(Boolean.TRUE);
    }

    public static boolean runServerHook(Object server) {
        Handler h = HANDLER;
        if (h != null) {
            h.onRunServer(server);
            return true;
        }
        return false;
    }

    public static void startTcpListenerHook(Object serverConnectionListener) {
        Handler h = HANDLER;
        if (h != null) {
            h.onStartTcpListener(serverConnectionListener);
        }
    }

    public static void consoleMessageHook(Object sender, Object message) {
        Handler h = HANDLER;
        if (ACTIVE && h != null && message != null) {
            h.onConsoleMessage(sender, message);
        }
    }

    public static boolean outboundPacketHook(Object connection, Object packet) {
        Handler h = HANDLER;
        return ACTIVE && h != null && h.onOutboundPacket(connection, packet);
    }

    public static Object getBlockStateHook(Object level, Object blockPos) {
        Handler h = HANDLER;
        if (!ACTIVE || h == null || isSyncingFromHost() || isQueryingWorld()) {
            return null;
        }
        return h.onGetBlockState(level, blockPos);
    }

    public static Object getBlockStateIfLoadedHook(Object level, Object blockPos) {
        Handler h = HANDLER;
        if (!ACTIVE || h == null || isSyncingFromHost() || isQueryingWorld()) {
            return null;
        }
        return h.onGetBlockStateIfLoaded(level, blockPos);
    }

    public static Integer highestBlockYHook(Object craftWorld, int x, int z, Object heightMap) {
        Handler h = HANDLER;
        if (!ACTIVE || h == null || isSyncingFromHost() || isQueryingWorld()) {
            return null;
        }
        return h.onGetHighestBlockY(craftWorld, x, z, heightMap);
    }

    public static Integer levelGetHeightHook(Object level, Object heightmapTypes, int x, int z) {
        Handler h = HANDLER;
        if (!ACTIVE || h == null || isSyncingFromHost() || isQueryingWorld()) {
            return null;
        }
        return h.onLevelGetHeight(level, heightmapTypes, x, z);
    }

    public static Boolean isChunkLoadedHook(Object craftWorld, int cx, int cz) {
        Handler h = HANDLER;
        if (!ACTIVE || h == null || isSyncingFromHost() || isQueryingWorld()) {
            return null;
        }
        return h.onIsChunkLoaded(craftWorld, cx, cz);
    }

    public static Boolean loadChunkHook(Object craftWorld, int cx, int cz, boolean generate) {
        Handler h = HANDLER;
        if (!ACTIVE || h == null || isSyncingFromHost() || isQueryingWorld()) {
            return null;
        }
        return h.onLoadChunk(craftWorld, cx, cz, generate);
    }

    public static boolean setBlockHook(Object level, Object blockPos, Object blockState, int flags) {
        Handler h = HANDLER;
        if (ACTIVE && h != null && !isSyncingFromHost()) {
            return h.onSetBlock(level, blockPos, blockState, flags);
        }
        return false;
    }

    public static void worldSetPvpEnterHook() {
        PVP_SYNCED_IN_CALL.set(Boolean.FALSE);
    }

    public static void worldSetPvpExitHook(Object craftWorld, boolean pvp) {
        boolean alreadySynced = Boolean.TRUE.equals(PVP_SYNCED_IN_CALL.get());
        PVP_SYNCED_IN_CALL.set(Boolean.FALSE);
        Handler h = HANDLER;
        if (!alreadySynced && ACTIVE && h != null && !isSyncingFromHost()) {
            h.onWorldSetPvp(craftWorld, pvp);
        }
    }

    public static void worldSetTimeHook(Object craftWorld, long time) {
        Handler h = HANDLER;
        if (ACTIVE && h != null && !isSyncingFromHost()) {
            h.onWorldSetTime(craftWorld, time);
        }
    }

    public static void worldWeatherHook(Object craftWorld) {
        Handler h = HANDLER;
        if (ACTIVE && h != null && !isSyncingFromHost()) {
            h.onWorldWeatherChanged(craftWorld);
        }
    }

    public static void worldDifficultyHook(Object craftWorld, Object difficulty) {
        Handler h = HANDLER;
        if (ACTIVE && h != null && !isSyncingFromHost()) {
            h.onWorldDifficultyChanged(craftWorld, difficulty);
        }
    }

    public static void worldSpawnLocationHook(Object craftWorld, int x, int y, int z, float yaw) {
        Handler h = HANDLER;
        if (ACTIVE && h != null && !isSyncingFromHost()) {
            h.onWorldSpawnLocationChanged(craftWorld, x, y, z, yaw);
        }
    }

    public static Boolean worldCreateExplosionHook(
        Object craftWorld,
        double x,
        double y,
        double z,
        float power,
        boolean setFire,
        boolean breakBlocks
    ) {
        Handler h = HANDLER;
        if (ACTIVE && h != null && !isSyncingFromHost()) {
            return h.onWorldCreateExplosion(craftWorld, x, y, z, power, setFire, breakBlocks);
        }
        return null;
    }

    public static void worldPlayEffectHook(Object craftWorld, Object location, Object effect, int data) {
        Handler h = HANDLER;
        if (ACTIVE && h != null && !isSyncingFromHost()) {
            h.onWorldPlayEffect(craftWorld, location, effect, data);
        }
    }

    public static Object regionGetBiomeHook(Object regionAccessor, int x, int y, int z) {
        Handler h = HANDLER;
        if (!ACTIVE || h == null || isSyncingFromHost() || isQueryingWorld()) {
            return null;
        }
        return h.onGetBiome(regionAccessor, x, y, z);
    }

    public static Double worldGetTemperatureHook(Object craftWorld, int x, int y, int z) {
        Handler h = HANDLER;
        if (!ACTIVE || h == null || isSyncingFromHost() || isQueryingWorld()) {
            return null;
        }
        return h.onGetTemperature(craftWorld, x, y, z);
    }

    public static String worldGetGameRuleStringHook(Object craftWorld, String rule) {
        Handler h = HANDLER;
        if (!ACTIVE || h == null || isSyncingFromHost() || isQueryingWorld()) {
            return null;
        }
        return h.onGetGameRuleString(craftWorld, rule);
    }

    public static Boolean blockBreakNaturallyHook(Object craftBlock, Object toolItemStack) {
        Handler h = HANDLER;
        if (ACTIVE && h != null && !isSyncingFromHost()) {
            return h.onBlockBreakNaturally(craftBlock, toolItemStack);
        }
        return null;
    }

    public static void gameRuleSetHook(Object gameRule, Object value, Object serverLevel) {
        Handler h = HANDLER;
        if (ACTIVE && h != null && !isSyncingFromHost()) {
            h.onGameRuleSet(gameRule, value, serverLevel);
        }
    }

    public static Boolean checkPermissionHook(Object permissibleBase, String node) {
        Handler h = HANDLER;
        if (!ACTIVE || h == null || node == null) {
            return null;
        }
        return h.checkPermission(permissibleBase, node);
    }

    public static boolean playerTeleportHook(Object player, Object loc) {
        Handler h = HANDLER;
        if (ACTIVE && h != null && !isSyncingFromHost()) {
            return h.onPlayerTeleport(player, loc);
        }
        return false;
    }

    public static CompletableFuture<Boolean> playerTeleportAsyncHook(Object entity, Object loc) {
        Handler h = HANDLER;
        if (ACTIVE && h != null && !isSyncingFromHost() && h.onPlayerTeleport(entity, loc)) {
            return CompletableFuture.completedFuture(Boolean.TRUE);
        }
        return null;
    }

    public static void playerGameModeHook(Object player, Object gm) {
        Handler h = HANDLER;
        if (ACTIVE && h != null && !isSyncingFromHost()) h.onPlayerGameMode(player, gm);
    }

    public static void playerHealthHook(Object player, double health) {
        Handler h = HANDLER;
        if (ACTIVE && h != null && !isSyncingFromHost()) h.onPlayerHealth(player, health);
    }

    public static void playerMaxHealthHook(Object player, double maxHealth) {
        Handler h = HANDLER;
        if (ACTIVE && h != null && !isSyncingFromHost()) h.onPlayerMaxHealth(player, maxHealth);
    }

    public static void playerFoodHook(Object player, int food) {
        Handler h = HANDLER;
        if (ACTIVE && h != null && !isSyncingFromHost()) h.onPlayerFood(player, food);
    }

    public static void playerSaturationHook(Object player, float sat) {
        Handler h = HANDLER;
        if (ACTIVE && h != null && !isSyncingFromHost()) h.onPlayerSaturation(player, sat);
    }

    public static void playerAbsorptionHook(Object player, double amt) {
        Handler h = HANDLER;
        if (ACTIVE && h != null && !isSyncingFromHost()) h.onPlayerAbsorption(player, amt);
    }

    public static void playerXpHook(Object player, int level, float progress) {
        Handler h = HANDLER;
        if (ACTIVE && h != null && !isSyncingFromHost()) h.onPlayerXp(player, level, progress);
    }

    public static void playerFireTicksHook(Object player, int ticks) {
        Handler h = HANDLER;
        if (ACTIVE && h != null && !isSyncingFromHost()) h.onPlayerFireTicks(player, ticks);
    }

    public static void playerFallDistanceHook(Object entity, float distance) {
        Handler h = HANDLER;
        if (ACTIVE && h != null && !isSyncingFromHost()) h.onPlayerFallDistance(entity, distance);
    }

    public static void playerInvulnerableHook(Object entity, boolean invulnerable) {
        Handler h = HANDLER;
        if (ACTIVE && h != null && !isSyncingFromHost()) h.onPlayerInvulnerable(entity, invulnerable);
    }

    public static void playerSpectatorTargetHook(Object player, Object targetEntity) {
        Handler h = HANDLER;
        if (ACTIVE && h != null && !isSyncingFromHost()) h.onPlayerSpectatorTarget(player, targetEntity);
    }

    public static void playerFlightHook(Object player, boolean allow, boolean flying) {
        Handler h = HANDLER;
        if (ACTIVE && h != null && !isSyncingFromHost()) h.onPlayerFlight(player, allow, flying);
    }

    public static void playerVelocityHook(Object player, Object vel) {
        Handler h = HANDLER;
        if (ACTIVE && h != null && !isSyncingFromHost()) h.onPlayerVelocity(player, vel);
    }

    public static void playerKickHook(Object player, Object reason) {
        Handler h = HANDLER;
        if (ACTIVE && h != null && !isSyncingFromHost()) h.onPlayerKick(player, reason);
    }

    public static void playerOpenInventoryHook(Object player, Object inv) {
        Handler h = HANDLER;
        if (ACTIVE && h != null && !isSyncingFromHost()) h.onPlayerOpenInventory(player, inv);
    }

    public static void playerInitMenuHook(Object serverPlayer, Object containerMenu) {
        Handler h = HANDLER;
        if (ACTIVE && h != null && !isSyncingFromHost()) h.onPlayerInitMenu(serverPlayer, containerMenu);
    }

    public static void playerCloseInventoryHook(Object player) {
        Handler h = HANDLER;
        if (ACTIVE && h != null && !isSyncingFromHost()) h.onPlayerCloseInventory(player);
    }

    public static void playerInventoryMutatedHook(Object player) {
        Handler h = HANDLER;
        if (ACTIVE && h != null && !isSyncingFromHost()) h.onPlayerInventoryMutated(player);
    }

    public static void nmsInventorySetItemHook(Object nmsInventory, int slot, Object nmsItemStack) {
        Handler h = HANDLER;
        if (ACTIVE && h != null && !isSyncingFromHost()) h.onNmsInventorySlotChanged(nmsInventory, slot, nmsItemStack);
    }

    public static void nmsInventorySlotDirtyHook(Object nmsInventory, int slot) {
        Handler h = HANDLER;
        if (ACTIVE && h != null && !isSyncingFromHost()) h.onNmsInventorySlotDirty(nmsInventory, slot);
    }

    public static void nmsInventoryClearHook(Object nmsInventory) {
        Handler h = HANDLER;
        if (ACTIVE && h != null && !isSyncingFromHost()) h.onNmsInventoryCleared(nmsInventory);
    }

    public static void playerHeldSlotHook(Object player, int slot) {
        Handler h = HANDLER;
        if (ACTIVE && h != null && !isSyncingFromHost()) h.onPlayerHeldSlot(player, slot);
    }

    public static void openInventorySlotHook(Object inventory, int slot, Object itemStack) {
        Handler h = HANDLER;
        if (ACTIVE && h != null && !isSyncingFromHost()) h.onOpenInventorySlotMutated(inventory, slot, itemStack);
    }

    public static void playerPotionHook(Object player, Object effect, boolean added) {
        Handler h = HANDLER;
        if (ACTIVE && h != null && !isSyncingFromHost()) h.onPlayerPotionChanged(player, effect, added);
    }

    public static void playerClearPotionsHook(Object player) {
        Handler h = HANDLER;
        if (ACTIVE && h != null && !isSyncingFromHost()) h.onPlayerClearPotions(player);
    }

    public static void playerHideShowHook(Object player, Object entity, boolean hide) {
        Handler h = HANDLER;
        if (ACTIVE && h != null && !isSyncingFromHost()) h.onPlayerHideShowEntity(player, entity, hide);
    }

    public static void playerTabListNameHook(Object player, Object name) {
        Handler h = HANDLER;
        if (ACTIVE && h != null && !isSyncingFromHost()) h.onPlayerTabListName(player, name);
    }

    public static void playerTabListHeaderFooterHook(Object player) {
        Handler h = HANDLER;
        if (ACTIVE && h != null && !isSyncingFromHost()) h.onPlayerTabListHeaderFooter(player);
    }

    public static void playerTransferHook(Object player, String host, int port) {
        Handler h = HANDLER;
        if (ACTIVE && h != null && !isSyncingFromHost()) h.onPlayerTransfer(player, host, port);
    }

    public static void playerSwingHandHook(Object entity, boolean offhand) {
        Handler h = HANDLER;
        if (ACTIVE && h != null && !isSyncingFromHost()) h.onPlayerSwingHand(entity, offhand);
    }

    public static Integer playerGetCooldownHook(Object craftHuman, Object keyOrMaterial) {
        Handler h = HANDLER;
        if (!ACTIVE || h == null || isSyncingFromHost()) {
            return null;
        }
        return h.onPlayerGetCooldown(craftHuman, keyOrMaterial);
    }

    public static void playerRespawnLocationHook(Object player, Object location, boolean force) {
        Handler h = HANDLER;
        if (ACTIVE && h != null && !isSyncingFromHost()) h.onPlayerRespawnLocation(player, location, force);
    }

    public static void playerSendBlockChangeHook(Object player, Object location, Object blockData) {
        Handler h = HANDLER;
        if (ACTIVE && h != null && !isSyncingFromHost()) h.onPlayerSendBlockChange(player, location, blockData);
    }

    public static void playerEnderChestAccessHook(Object player) {
        Handler h = HANDLER;
        if (ACTIVE && h != null && !isSyncingFromHost()) h.onPlayerEnderChestAccess(player);
    }

    public static void simpleContainerMutatedHook(Object simpleContainer) {
        Handler h = HANDLER;
        if (ACTIVE && h != null && !isSyncingFromHost()) h.onSimpleContainerMutated(simpleContainer);
    }

    public static void playerItemCooldownHook(Object serverItemCooldowns, Object identifier, int ticks) {
        Handler h = HANDLER;
        if (ACTIVE && h != null && !isSyncingFromHost()) h.onPlayerItemCooldown(serverItemCooldowns, identifier, ticks);
    }

    public static void entityAddedHook(Object serverLevel, Object entity) {
        Handler h = HANDLER;
        if (ACTIVE && h != null && !isSyncingFromHost()) h.onEntityAdded(serverLevel, entity);
    }

    public static void experienceOrbSetValueHook(Object craftOrb, int value) {
        Handler h = HANDLER;
        if (ACTIVE && h != null && !isSyncingFromHost()) h.onExperienceOrbSetValue(craftOrb, value);
    }

    public static void entityRemovedHook(Object entity) {
        Handler h = HANDLER;
        if (ACTIVE && h != null && !isSyncingFromHost()) h.onEntityRemoved(entity);
    }

    public static void entityStartRidingHook(Object passenger, Object vehicle) {
        Handler h = HANDLER;
        if (ACTIVE && h != null && !isSyncingFromHost()) h.onEntityStartRiding(passenger, vehicle);
    }

    public static Object entityBeforeRemoveVehicleHook(Object entity) {
        Handler h = HANDLER;
        if (ACTIVE && h != null && !isSyncingFromHost()) return h.onEntityBeforeRemoveVehicle(entity);
        return null;
    }

    public static void entityAfterRemoveVehicleHook(Object entity, Object prevVehicle) {
        Handler h = HANDLER;
        if (ACTIVE && h != null && !isSyncingFromHost() && prevVehicle != null) {
            h.onEntityAfterRemoveVehicle(entity, prevVehicle);
        }
    }

    public static void entitySetPoseHook(Object entity, Object pose) {
        Handler h = HANDLER;
        if (ACTIVE && h != null && !isSyncingFromHost()) h.onEntitySetPose(entity, pose);
    }

    public static void entityCustomNameHook(Object craftEntity) {
        Handler h = HANDLER;
        if (ACTIVE && h != null && !isSyncingFromHost()) h.onEntityCustomName(craftEntity);
    }

    public static void entityFlagsHook(Object craftEntity) {
        Handler h = HANDLER;
        if (ACTIVE && h != null && !isSyncingFromHost()) h.onEntityFlags(craftEntity);
    }

    public static boolean entityTeleportHook(Object craftEntity, Object location) {
        Handler h = HANDLER;
        if (ACTIVE && h != null && !isSyncingFromHost()) {
            return h.onEntityTeleport(craftEntity, location);
        }
        return false;
    }

    public static void mobSetTargetHook(Object craftMob, Object target) {
        Handler h = HANDLER;
        if (ACTIVE && h != null && !isSyncingFromHost()) h.onMobSetTarget(craftMob, target);
    }

    public static void tameableSetOwnerHook(Object craftTameable, Object owner) {
        Handler h = HANDLER;
        if (ACTIVE && h != null && !isSyncingFromHost()) h.onTameableSetOwner(craftTameable, owner);
    }

    public static void attributeModifiedHook(Object attributeMap, Object attributeInstance) {
        Handler h = HANDLER;
        if (ACTIVE && h != null && !isSyncingFromHost()) h.onAttributeModified(attributeMap, attributeInstance);
    }

    public static void worldBorderSyncHook(Object border) {
        Handler h = HANDLER;
        if (ACTIVE && h != null && !isSyncingFromHost()) h.onWorldBorderSync(border);
    }

    public static void worldBorderLerpHook(Object border, double targetSize, long ticks) {
        Handler h = HANDLER;
        if (ACTIVE && h != null && !isSyncingFromHost()) h.onWorldBorderLerp(border, targetSize, ticks);
    }

    public static void addRecipeHook(Object recipe) {
        Handler h = HANDLER;
        if (ACTIVE && h != null && !isSyncingFromHost()) h.onAddRecipe(recipe);
    }

    public static void removeRecipeHook(Object key) {
        Handler h = HANDLER;
        if (ACTIVE && h != null && !isSyncingFromHost()) h.onRemoveRecipe(key);
    }

    public static void removeRecipesHook(Object keysIterable) {
        Handler h = HANDLER;
        if (ACTIVE && h != null && !isSyncingFromHost()) h.onRemoveRecipes(keysIterable);
    }

    public static void clearRecipesHook() {
        Handler h = HANDLER;
        if (ACTIVE && h != null && !isSyncingFromHost()) h.onClearRecipes();
    }

    public static void createWorldHook(Object creator, Object created) {
        Handler h = HANDLER;
        if (ACTIVE && h != null && !isSyncingFromHost()) h.onCreateWorld(creator, created);
    }

    public static void unloadWorldHook(Object world) {
        Handler h = HANDLER;
        if (ACTIVE && h != null && !isSyncingFromHost()) h.onUnloadWorld(world);
    }

    // ---- Reflective convenience helpers invoked by woven ClassFile hooks ----

    public static void playerXpReflectHook(Object player) {
        Handler h = HANDLER;
        if (!ACTIVE || h == null || isSyncingFromHost()) {
            return;
        }
        try {
            int level = (Integer) player.getClass().getMethod("getLevel").invoke(player);
            float exp = (Float) player.getClass().getMethod("getExp").invoke(player);
            h.onPlayerXp(player, level, exp);
        } catch (Throwable ignored) {}
    }

    public static void playerFlightReflectHook(Object player) {
        Handler h = HANDLER;
        if (!ACTIVE || h == null || isSyncingFromHost()) {
            return;
        }
        try {
            boolean allow = (Boolean) player.getClass().getMethod("getAllowFlight").invoke(player);
            boolean flying = (Boolean) player.getClass().getMethod("isFlying").invoke(player);
            h.onPlayerFlight(player, allow, flying);
        } catch (Throwable ignored) {}
    }

    public static void inventorySetItemReflectHook(Object inv, int slot, Object item) {
        Handler h = HANDLER;
        if (!ACTIVE || h == null || isSyncingFromHost()) {
            return;
        }
        h.onOpenInventorySlotMutated(inv, slot, item);
        inventoryMutatedReflectHook(inv);
    }

    public static void inventoryMutatedReflectHook(Object inv) {
        Handler h = HANDLER;
        if (!ACTIVE || h == null || isSyncingFromHost()) {
            return;
        }
        try {
            Object holder = inv.getClass().getMethod("getHolder").invoke(inv);
            if (holder != null) {
                h.onPlayerInventoryMutated(holder);
            }
        } catch (Throwable ignored) {}
    }

    public static void playerHeldSlotReflectHook(Object inv, int slot) {
        Handler h = HANDLER;
        if (!ACTIVE || h == null || isSyncingFromHost()) {
            return;
        }
        try {
            Object holder = inv.getClass().getMethod("getHolder").invoke(inv);
            if (holder != null) {
                h.onPlayerHeldSlot(holder, slot);
            }
        } catch (Throwable ignored) {}
    }
}
