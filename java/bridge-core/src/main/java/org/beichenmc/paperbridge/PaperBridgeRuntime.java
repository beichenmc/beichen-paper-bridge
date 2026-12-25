package org.beichenmc.paperbridge;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.suggestion.Suggestions;
import io.papermc.paper.adventure.PaperAdventure;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.gson.GsonComponentSerializer;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.Connection;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.ExperienceOrb;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.storage.TagValueOutput;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import org.beichenmc.paperbridge.agent.BridgeHooks;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Keyed;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.WorldBorder;
import org.bukkit.WorldCreator;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.PluginIdentifiableCommand;
import org.bukkit.craftbukkit.CraftServer;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.craftbukkit.CraftWorldBorder;
import org.bukkit.craftbukkit.entity.CraftEntity;
import org.bukkit.craftbukkit.entity.CraftPlayer;
import org.bukkit.craftbukkit.scheduler.CraftScheduler;
import org.bukkit.generator.ChunkGenerator;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryView;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.Recipe;
import org.bukkit.inventory.RecipeChoice;
import org.bukkit.inventory.ShapedRecipe;
import org.bukkit.inventory.ShapelessRecipe;
import org.bukkit.permissions.PermissibleBase;
import org.bukkit.permissions.ServerOperator;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.util.Vector;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * Core headless Paper 26.3 runtime controller driving Bukkit/Paper plugins on BeichenMC's tick thread.
 */
public final class PaperBridgeRuntime implements BridgeHooks.Handler {

    private static final Set<String> BUILTIN_NAMESPACES = Set.of("minecraft", "bukkit", "spigot", "paper");
    private static final Set<String> DEFAULT_WORLDS = Set.of("world", "world_nether", "world_the_end");

    private static final ChunkGenerator VOID_GENERATOR = new ChunkGenerator() {
        @Override
        public boolean shouldGenerateNoise() { return false; }
        @Override
        public boolean shouldGenerateSurface() { return false; }
        @Override
        public boolean shouldGenerateCaves() { return false; }
        @Override
        public boolean shouldGenerateDecorations() { return false; }
        @Override
        public boolean shouldGenerateMobs() { return false; }
        @Override
        public boolean shouldGenerateStructures() { return false; }
    };

    private static volatile PaperBridgeRuntime INSTANCE;

    private static final int MAX_MAIN_THREAD_QUEUE = 8192;
    private static final int MAIN_THREAD_TICK_BUDGET = 256;

    private static final Field ENDER_CHEST_OWNER_FIELD = findDeclaredField(
        net.minecraft.world.inventory.PlayerEnderChestContainer.class, "owner"
    );
    private static final Field COOLDOWNS_PLAYER_FIELD = findDeclaredField(
        net.minecraft.world.item.ServerItemCooldowns.class, "player"
    );

    private static Field findDeclaredField(Class<?> cls, String name) {
        try {
            Field f = cls.getDeclaredField(name);
            f.setAccessible(true);
            return f;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private final CountDownLatch readyLatch = new CountDownLatch(1);
    private final ConcurrentLinkedQueue<Runnable> mainThreadQueue = new ConcurrentLinkedQueue<>();
    private final AtomicInteger mainThreadQueueSize = new AtomicInteger(0);
    private final AtomicInteger droppedQueueWarnCount = new AtomicInteger(0);
    private final Set<String> ownedCommands = ConcurrentHashMap.newKeySet();
    private final Set<String> syncedCustomWorlds = ConcurrentHashMap.newKeySet();
    private final Set<String> registeredCustomRecipes = ConcurrentHashMap.newKeySet();
    private final Map<String, String> lastBorderSignature = new ConcurrentHashMap<>();
    private final Map<Integer, Integer> paperToHostEntityId = new ConcurrentHashMap<>();
    private final Map<Integer, Integer> hostToPaperEntityId = new ConcurrentHashMap<>();
    private final Set<Integer> pendingZeroXpOrbs = ConcurrentHashMap.newKeySet();
    private final Object tcpListenerLock = new Object();

    // Bounded executor (capacity 16) so slow/stalled async listeners cannot grow unboundedly.
    private final ExecutorService asyncEventExecutor = new ThreadPoolExecutor(
        1,
        1,
        0L,
        TimeUnit.MILLISECONDS,
        new ArrayBlockingQueue<>(16),
        r -> {
            Thread t = new Thread(r, "paper-bridge-async-events");
            t.setDaemon(true);
            return t;
        },
        new ThreadPoolExecutor.AbortPolicy()
    );

    private static final class HostPumpCall {
        final Supplier<Object> task;
        final CompletableFuture<Object> result = new CompletableFuture<>();

        HostPumpCall(Supplier<Object> task) {
            this.task = task;
        }
    }

    private static final class ActiveHostPump {
        volatile Thread worker;
        final LinkedBlockingQueue<HostPumpCall> queue = new LinkedBlockingQueue<>();
        final AtomicBoolean open = new AtomicBoolean(true);
    }

    private volatile ActiveHostPump activeHostPump;

    private static final class TempBlockOverride {
        final String world;
        final int x;
        final int y;
        final int z;
        final BlockState state;

        TempBlockOverride(String world, int x, int y, int z, BlockState state) {
            this.world = world;
            this.x = x;
            this.y = y;
            this.z = z;
            this.state = state;
        }
    }

    private final ThreadLocal<Deque<TempBlockOverride>> tempBlockOverrides =
        ThreadLocal.withInitial(ArrayDeque::new);

    private volatile MinecraftServer mcServer;
    private volatile Throwable bootError;
    private volatile PacketPassthrough passthrough;
    private volatile VirtualPlayerManager players;
    private volatile EventDispatcher events;
    private volatile Path hostWorldDir;
    private volatile Path headlessRunDir;
    private volatile ConsoleCaptureBuffer activeConsoleCapture;
    private boolean memoryChannelStarted = false;

    private Field serverThreadField;
    private Field packetProcessorThreadField;
    private Field tickCountField;
    private Field permissibleParentField;
    private Method pollTaskMethod;
    private final ThreadLocal<Inventory> lastInitMenuInv = new ThreadLocal<>();
    private long lastMaskSyncTick = -100;
    private long cachedMask = 0L;
    private boolean commandsSyncedPostBoot = false;

    private PaperBridgeRuntime() {}

    public static PaperBridgeRuntime get() {
        return INSTANCE;
    }

    public static synchronized void start(
        String initConfigJson,
        String bridgeConfigJson,
        String cacheDir,
        String pluginsDir
    ) throws Exception {
        if (INSTANCE != null) {
            throw new IllegalStateException("PaperBridgeRuntime is already started");
        }
        PaperBridgeRuntime rt = new PaperBridgeRuntime();
        BridgeHooks.HANDLER = rt;
        try {
            rt.boot(initConfigJson, bridgeConfigJson, Path.of(cacheDir), Path.of(pluginsDir));
            INSTANCE = rt;
        } catch (Throwable t) {
            rt.abortFailedBoot();
            INSTANCE = null;
            if (BridgeHooks.HANDLER == rt) {
                BridgeHooks.HANDLER = null;
            }
            if (t instanceof Exception e) {
                throw e;
            }
            throw new RuntimeException("PaperBridgeRuntime boot failed", t);
        }
    }

    private void abortFailedBoot() {
        BridgeHooks.ACTIVE = false;
        asyncEventExecutor.shutdownNow();
        MinecraftServer srv = this.mcServer;
        if (srv != null) {
            try {
                srv.halt(false);
            } catch (Throwable ignored) {}
            try {
                if (srv.getConnection() != null) {
                    srv.getConnection().stop();
                }
            } catch (Throwable ignored) {}
        }
        synchronized (this) {
            this.mcServer = null;
            this.notifyAll();
        }
    }

    private static int readClasspathJarProtocolVersion() {
        try (InputStream is = PaperBridgeRuntime.class.getClassLoader().getResourceAsStream("version.json")) {
            if (is == null) {
                return -1;
            }
            try (InputStreamReader reader = new InputStreamReader(is, StandardCharsets.UTF_8)) {
                JsonObject obj = JsonParser.parseReader(reader).getAsJsonObject();
                if (obj.has("protocol_version") && !obj.get("protocol_version").isJsonNull()) {
                    return obj.get("protocol_version").getAsInt();
                }
            }
        } catch (Throwable ignored) {}
        return -1;
    }

    private void boot(
        String initConfigJson,
        String bridgeConfigJson,
        Path cacheDir,
        Path pluginsDir
    ) throws Exception {
        JsonObject initCfg = JsonParser.parseString(initConfigJson).getAsJsonObject();
        boolean eulaAccepted = initCfg.has("eula_accepted") && initCfg.get("eula_accepted").getAsBoolean();
        if (!eulaAccepted) {
            throw new IllegalStateException("Minecraft EULA must be accepted before booting Paper bridge");
        }

        JsonObject bridgeCfg = (bridgeConfigJson != null && !bridgeConfigJson.isBlank())
            ? JsonParser.parseString(bridgeConfigJson).getAsJsonObject()
            : new JsonObject();
        boolean viaTranslated = bridgeCfg.has("via_translated")
            && bridgeCfg.get("via_translated").getAsBoolean();
        boolean allowProtoMismatch = bridgeCfg.has("allow_protocol_mismatch")
            && bridgeCfg.get("allow_protocol_mismatch").getAsBoolean();
        int hostProto = initCfg.has("protocol_version") ? initCfg.get("protocol_version").getAsInt() : -1;
        int expectedPaperProto = bridgeCfg.has("expected_protocol_version")
            ? bridgeCfg.get("expected_protocol_version").getAsInt()
            : -1;

        // Pre-boot jar protocol verification (BEFORE Main.main or any plugin loads).
        int jarProto = readClasspathJarProtocolVersion();
        if (jarProto > 0) {
            if (expectedPaperProto > 0 && jarProto != expectedPaperProto && !allowProtoMismatch) {
                throw new IllegalStateException(
                    "Patched Paper JAR protocol (" + jarProto + ") does not match configured expected_protocol_version ("
                        + expectedPaperProto + "); aborting before Paper boot"
                );
            }
            if (hostProto > 0 && jarProto != hostProto && !viaTranslated && !allowProtoMismatch) {
                throw new IllegalStateException(
                    "Paper JAR protocol (" + jarProto + ") <-> BeichenMC host protocol (" + hostProto
                        + ") mismatch with beichen-via inactive; aborting before Paper boot"
                );
            }
        }

        Files.createDirectories(pluginsDir);
        Path runDir = cacheDir.resolve("headless-run");
        this.headlessRunDir = runDir.toAbsolutePath();
        String worldDirStr = NativeHost.str(initCfg, "world_dir");
        if (worldDirStr != null && !worldDirStr.isEmpty()) {
            this.hostWorldDir = Path.of(worldDirStr).toAbsolutePath();
        }
        Path worldsDir = runDir.resolve("worlds");
        Files.createDirectories(worldsDir);
        prepareHeadlessConfigs(runDir);

        // Configure system properties expected by Paper 26.3 in headless mode.
        System.setProperty("paper.disableChannelLimit", "true");
        System.setProperty("com.mojang.eula.agree", "true");
        System.setProperty("IReallyKnowWhatIAmDoingISwear", "true");
        System.setProperty("user.dir", runDir.toAbsolutePath().toString());

        NativeHost.info("Booting headless Paper 26.3 (plugins=" + pluginsDir.toAbsolutePath() + ")");

        String[] args = new String[] {
            "--nogui",
            "--noconsole",
            "--universe", worldsDir.toAbsolutePath().toString(),
            "--plugins", pluginsDir.toAbsolutePath().toString(),
            "--bukkit-settings", runDir.resolve("bukkit.yml").toAbsolutePath().toString(),
            "--spigot-settings", runDir.resolve("spigot.yml").toAbsolutePath().toString(),
            "--paper-dir", runDir.resolve("config").toAbsolutePath().toString(),
            "--config", runDir.resolve("server.properties").toAbsolutePath().toString(),
            "--commands-settings", runDir.resolve("commands.yml").toAbsolutePath().toString(),
            "--port", "0"
        };

        Thread bootThread = new Thread(() -> {
            try {
                Class<?> mainCls = Class.forName("org.bukkit.craftbukkit.Main");
                Method mainMethod = mainCls.getMethod("main", String[].class);
                mainMethod.invoke(null, (Object) args);
            } catch (Throwable t) {
                bootError = t;
                readyLatch.countDown();
            }
        }, "paper-bridge-boot");
        bootThread.setDaemon(true);
        bootThread.start();

        boolean ready = readyLatch.await(180, TimeUnit.SECONDS);
        if (bootError != null) {
            throw new RuntimeException("Paper headless boot failed", bootError);
        }
        if (!ready || mcServer == null) {
            throw new IllegalStateException("Timed out waiting for headless Paper server to initialize");
        }

        int paperProto = net.minecraft.SharedConstants.getProtocolVersion();
        if (hostProto > 0 && paperProto > 0 && hostProto != paperProto) {
            String msg = "Paper protocol (" + paperProto + ") <-> BeichenMC host protocol (" + hostProto + ")";
            if (viaTranslated) {
                NativeHost.info("Cross-protocol bridge active via beichen-via: " + msg);
            } else if (allowProtoMismatch) {
                NativeHost.warn(msg + " mismatch; continuing only because allow_protocol_mismatch = true");
            } else {
                throw new IllegalStateException(msg + " mismatch; aborting to prevent wire/ItemStack/BlockState corruption");
            }
        }

        // Rebind Paper's serverThread & PacketProcessor.runningThread references to BeichenMC's tick thread.
        serverThreadField = findField(MinecraftServer.class, "serverThread");
        if (mcServer.packetProcessor() != null) {
            packetProcessorThreadField = findField(mcServer.packetProcessor().getClass(), "runningThread");
        }
        tickCountField = findField(MinecraftServer.class, "tickCount");
        permissibleParentField = findField(PermissibleBase.class, "parent");
        pollTaskMethod = findMethod(mcServer.getClass(), "pollTask");
        if (pollTaskMethod != null) {
            pollTaskMethod.setAccessible(true);
        }
        rebindServerThread(Thread.currentThread());

        this.passthrough = new PacketPassthrough(mcServer);
        if (bridgeCfg.has("extra_passthrough_packet_ids") && bridgeCfg.get("extra_passthrough_packet_ids").isJsonArray()) {
            List<Integer> extraIds = new ArrayList<>();
            for (var el : bridgeCfg.getAsJsonArray("extra_passthrough_packet_ids")) {
                if (el.isJsonPrimitive() && el.getAsJsonPrimitive().isNumber()) {
                    extraIds.add(el.getAsInt());
                }
            }
            this.passthrough.setExtraAllowedPacketIds(extraIds);
        }
        this.players = new VirtualPlayerManager(mcServer, passthrough);
        this.passthrough.setPlayers(this.players);
        this.events = new EventDispatcher(mcServer, players, passthrough);

        BridgeHooks.ACTIVE = true;

        syncExistingWorldsToHost();
        syncHostWorldsFromBeichen();
        syncExistingRecipesToHost();
        exportPluginCommands();
        cachedMask = events.computeListenedMask();

        int pluginCount = Bukkit.getPluginManager().getPlugins().length;
        NativeHost.info("Headless Paper 26.3 ready: " + pluginCount + " Java plugin(s) loaded, "
            + ownedCommands.size() + " command(s) exported, "
            + syncedCustomWorlds.size() + " custom world(s) synced");
    }

    private void syncExistingWorldsToHost() {
        try {
            for (World w : Bukkit.getWorlds()) {
                String name = w.getName();
                if (!DEFAULT_WORLDS.contains(name.toLowerCase(Locale.ROOT))) {
                    syncWorldToHost(w, false);
                }
            }
        } catch (Throwable t) {
            NativeHost.warn("syncExistingWorldsToHost error: " + t);
        }
    }

    /**
     * Mirrors non-default BeichenMC worlds (e.g. WASM-created lobby/game dimensions) as lightweight
     * void {@link CraftWorld}s inside Paper so Java plugins see accurate world names and block queries.
     */
    private void syncHostWorldsFromBeichen() {
        try {
            JsonObject req = new JsonObject();
            req.addProperty("op", "list_worlds");
            JsonObject resp = NativeHost.call(req);
            if (!resp.has("worlds") || !resp.get("worlds").isJsonArray()) return;
            for (var el : resp.getAsJsonArray("worlds")) {
                if (!el.isJsonObject()) continue;
                JsonObject wObj = el.getAsJsonObject();
                String rawName = NativeHost.str(wObj, "name");
                if (rawName == null || rawName.isEmpty()) rawName = NativeHost.str(wObj, "id");
                String dimType = NativeHost.str(wObj, "dimension_type");
                if (rawName != null && !rawName.isEmpty()) {
                    createHeadlessWorldMirror(rawName, dimType);
                }
            }
        } catch (Throwable t) {
            NativeHost.warn("syncHostWorldsFromBeichen error: " + t);
        }
    }

    /**
     * Lazily mirrors a BeichenMC host world into Paper if it exists on the host but not yet in Bukkit.
     */
    public World ensureHostWorld(String worldName) {
        if (worldName == null || worldName.isEmpty()) return null;
        String clean = worldName.startsWith("minecraft:") ? worldName.substring("minecraft:".length()) : worldName;
        World existing = Bukkit.getWorld(clean);
        if (existing != null) return existing;
        if (!NativeHost.isOnTickThread()) return null;
        try {
            JsonObject req = new JsonObject();
            req.addProperty("op", "get_world_info");
            req.addProperty("world", clean);
            JsonObject resp = NativeHost.call(req);
            if (resp.has("world") && resp.get("world").isJsonObject()) {
                JsonObject wObj = resp.getAsJsonObject("world");
                String dimType = NativeHost.str(wObj, "dimension_type");
                return createHeadlessWorldMirror(clean, dimType);
            }
        } catch (Throwable t) {
            NativeHost.warn("ensureHostWorld(" + clean + ") error: " + t);
        }
        return null;
    }

    private World createHeadlessWorldMirror(String rawName, String dimensionType) {
        String clean = rawName.startsWith("minecraft:") ? rawName.substring("minecraft:".length()) : rawName;
        String lower = clean.toLowerCase(Locale.ROOT);
        if (DEFAULT_WORLDS.contains(lower)) {
            return Bukkit.getWorld(clean);
        }
        World existing = Bukkit.getWorld(clean);
        if (existing != null) {
            syncedCustomWorlds.add(lower);
            return existing;
        }
        World.Environment env = World.Environment.NORMAL;
        if (dimensionType != null) {
            if (dimensionType.contains("nether")) env = World.Environment.NETHER;
            else if (dimensionType.contains("end")) env = World.Environment.THE_END;
        }
        syncedCustomWorlds.add(lower);
        BridgeHooks.enterHostSync();
        try {
            WorldCreator wc = new WorldCreator(clean);
            wc.environment(env);
            wc.generateStructures(false);
            wc.generator(VOID_GENERATOR);
            World created = wc.createWorld();
            if (created != null) {
                NativeHost.info("Mirrored BeichenMC host world '" + clean + "' (env=" + env + ") into headless Paper");
            }
            return created;
        } catch (Throwable t) {
            NativeHost.warn("createHeadlessWorldMirror(" + clean + ") failed: " + t);
            return null;
        } finally {
            BridgeHooks.exitHostSync();
        }
    }

    private void syncExistingRecipesToHost() {
        int synced = 0;
        try {
            Iterator<Recipe> it = Bukkit.recipeIterator();
            while (it.hasNext()) {
                Recipe r = it.next();
                if (r instanceof Keyed k && !"minecraft".equalsIgnoreCase(k.getKey().getNamespace())) {
                    if (r instanceof ShapedRecipe || r instanceof ShapelessRecipe) {
                        onAddRecipe(r);
                        synced++;
                    }
                }
            }
            if (synced > 0) {
                NativeHost.info("Synced " + synced + " custom Java recipe(s) to BeichenMC");
            }
        } catch (Throwable t) {
            NativeHost.warn("syncExistingRecipesToHost error: " + t);
        }
    }

    private void syncWorldToHost(World w, boolean explicitVoid) {
        if (w == null) return;
        String name = w.getName();
        String lower = name.toLowerCase(Locale.ROOT);
        if (DEFAULT_WORLDS.contains(lower)) return;
        if (!syncedCustomWorlds.add(lower)) return;

        boolean hasCopiedRegions = copyDimensionRegionsToHost(w);
        String env = switch (w.getEnvironment()) {
            case NETHER -> "minecraft:the_nether";
            case THE_END -> "minecraft:the_end";
            default -> "minecraft:overworld";
        };
        JsonObject req = new JsonObject();
        req.addProperty("op", "create_level");
        req.addProperty("key", name);
        req.addProperty("dimension_type", env);
        req.addProperty("void_world", explicitVoid || hasCopiedRegions);
        JsonObject resp = NativeHost.call(req);
        boolean ok = resp.has("world") && !resp.get("world").isJsonNull();
        NativeHost.info("Synced custom Paper world '" + name + "' (env=" + env + ", regionsCopied=" + hasCopiedRegions + ", hostCreated=" + ok + ")");
    }

    private boolean copyDimensionRegionsToHost(World w) {
        if (hostWorldDir == null || headlessRunDir == null) return false;
        String name = w.getName();
        Path srcBase = headlessRunDir.resolve("worlds/world/dimensions/minecraft").resolve(name);
        if (!Files.isDirectory(srcBase.resolve("region"))) {
            Path alt = w.getWorldFolder().toPath();
            if (Files.isDirectory(alt.resolve("region"))) {
                srcBase = alt;
            } else if (Files.isDirectory(alt.resolve("DIM1/region"))) {
                srcBase = alt.resolve("DIM1");
            } else if (Files.isDirectory(alt.resolve("DIM-1/region"))) {
                srcBase = alt.resolve("DIM-1");
            } else {
                return false;
            }
        }
        try {
            w.save();
        } catch (Throwable ignored) {}
        Path dstBase = hostWorldDir.resolve("dimensions/minecraft").resolve(name);
        boolean copiedAny = false;
        for (String sub : List.of("region", "entities", "poi")) {
            Path srcDir = srcBase.resolve(sub);
            if (!Files.isDirectory(srcDir)) continue;
            Path dstDir = dstBase.resolve(sub);
            try {
                Files.createDirectories(dstDir);
                try (Stream<Path> files = Files.list(srcDir)) {
                    for (Path srcFile : files.toList()) {
                        if (Files.isRegularFile(srcFile)) {
                            Path dstFile = dstDir.resolve(srcFile.getFileName());
                            if (!Files.exists(dstFile)) {
                                Files.copy(srcFile, dstFile, StandardCopyOption.REPLACE_EXISTING);
                            }
                            if ("region".equals(sub) && srcFile.getFileName().toString().endsWith(".mca")) {
                                copiedAny = true;
                            }
                        }
                    }
                }
            } catch (IOException e) {
                NativeHost.warn("Failed copying " + sub + " for world " + name + ": " + e);
            }
        }
        return copiedAny;
    }

    private static void prepareHeadlessConfigs(Path runDir) throws IOException {
        Path eula = runDir.resolve("eula.txt");
        if (!Files.exists(eula)) {
            Files.writeString(eula, "eula=true\n", StandardCharsets.UTF_8);
        }
        Path props = runDir.resolve("server.properties");
        if (!Files.exists(props)) {
            Files.writeString(props, """
                online-mode=false
                enforce-secure-profile=false
                enable-rcon=false
                enable-query=false
                server-port=0
                view-distance=2
                simulation-distance=2
                spawn-protection=0
                max-tick-time=-1
                pause-when-empty-seconds=0
                level-name=world
                level-type=minecraft\\:flat
                generate-structures=false
                allow-nether=true
                motd=BeichenMC Headless Paper Bridge
                """, StandardCharsets.UTF_8);
        }
        Path bukkitYml = runDir.resolve("bukkit.yml");
        if (!Files.exists(bukkitYml)) {
            Files.writeString(bukkitYml, """
                settings:
                  allow-end: true
                  warn-on-overload: false
                  permissions-file: permissions.yml
                  update-folder: update
                  plugin-profiling: false
                  connection-throttle: -1
                  query-plugins: false
                spawn-limits:
                  monsters: 0
                  animals: 0
                  water-animals: 0
                  water-ambient: 0
                  water-underground-creature: 0
                  axolotls: 0
                  ambient: 0
                ticks-per:
                  animal-spawns: 0
                  monster-spawns: 0
                  autosave: 0
                """, StandardCharsets.UTF_8);
        }
    }

    @Override
    public void onStartTcpListener(Object serverConnectionListener) {
        if (!(serverConnectionListener instanceof net.minecraft.server.network.ServerConnectionListener scl)) {
            return;
        }
        synchronized (tcpListenerLock) {
            if (memoryChannelStarted) return;
            memoryChannelStarted = true;
        }
        try {
            scl.startMemoryChannel();
        } catch (Throwable t) {
            NativeHost.warn("startMemoryChannel failed: " + t);
        }
    }

    @Override
    public void onConsoleMessage(Object sender, Object message) {
        ConsoleCaptureBuffer cap = this.activeConsoleCapture;
        if (cap == null || message == null) return;
        if (message instanceof Component comp) {
            cap.appendPlain(PlainTextComponentSerializer.plainText().serialize(comp));
        } else if (message instanceof net.minecraft.network.chat.Component nmsComp) {
            cap.appendPlain(PlainTextComponentSerializer.plainText().serialize(PaperAdventure.asAdventure(nmsComp)));
        } else if (message instanceof String s) {
            cap.appendRaw(s);
        }
    }

    /**
     * Called by {@code BridgeAgent.RunServerAdvice} in place of {@code MinecraftServer.runServer()}.
     * Runs {@code DedicatedServer.initServer()} synchronously, then yields control to BeichenMC's tick thread.
     */
    @Override
    public void onRunServer(Object serverObj) {
        try {
            MinecraftServer srv = (MinecraftServer) serverObj;
            this.mcServer = srv;
            Method initMethod = findMethod(srv.getClass(), "initServer");
            if (initMethod == null) {
                throw new NoSuchMethodException("MinecraftServer.initServer()");
            }
            initMethod.setAccessible(true);
            Object ok = initMethod.invoke(srv);
            if (!Boolean.TRUE.equals(ok)) {
                throw new IllegalStateException("DedicatedServer.initServer() returned false");
            }
            readyLatch.countDown();
            // Park this Paper bootstrap thread quietly until shutdown so MinecraftServer.spin
            // never exits into halt()/stopServer() prematurely.
            synchronized (this) {
                while (mcServer != null) {
                    try {
                        this.wait(1000L);
                    } catch (InterruptedException ignored) {
                        break;
                    }
                }
            }
        } catch (Throwable t) {
            this.bootError = t;
            readyLatch.countDown();
        }
    }

    public boolean enqueueMainThread(Runnable r) {
        if (r == null) return false;
        int cur = mainThreadQueueSize.get();
        if (cur >= MAX_MAIN_THREAD_QUEUE) {
            int dropped = droppedQueueWarnCount.incrementAndGet();
            if (dropped == 1 || (dropped & 255) == 0) {
                System.err.println("[paper-bridge] mainThreadQueue full (" + MAX_MAIN_THREAD_QUEUE + "), dropped " + dropped + " task(s)");
            }
            return false;
        }
        mainThreadQueueSize.incrementAndGet();
        mainThreadQueue.add(r);
        return true;
    }

    /**
     * Returns true when the current thread is the active async event worker currently being
     * synchronously awaited by the tick thread inside {@link #runAsyncWithHostPump(Consumer, long)}.
     */
    public boolean isOnActiveAsyncPumpThread() {
        ActiveHostPump pump = this.activeHostPump;
        return pump != null && pump.open.get() && pump.worker == Thread.currentThread();
    }

    /**
     * Synchronously executes a tick-thread-only JNI host call on behalf of the active async event
     * worker while the tick thread is parked in {@link #runAsyncWithHostPump(Consumer, long)}.
     */
    @SuppressWarnings("unchecked")
    public <T> T callViaHostPump(Supplier<T> task, T fallback) {
        ActiveHostPump pump = this.activeHostPump;
        if (pump == null || !pump.open.get() || pump.worker != Thread.currentThread()) {
            return fallback;
        }
        HostPumpCall call = new HostPumpCall((Supplier<Object>) task);
        pump.queue.offer(call);
        if (!pump.open.get()) {
            call.result.cancel(false);
            return fallback;
        }
        try {
            return (T) call.result.get(200, TimeUnit.MILLISECONDS);
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    public boolean runAsyncWithHostPump(Runnable task, long timeoutMs) {
        if (task == null) return true;
        return runAsyncWithHostPump(stillActive -> task.run(), timeoutMs);
    }

    /**
     * Dispatches an async Bukkit/Paper event on a bounded daemon non-tick thread so Paper's
     * {@code !Bukkit.isPrimaryThread()} checks succeed, while pumping synchronous host calls
     * back onto the parked tick thread. Saves/restores any enclosing pump, cancels late calls
     * on timeout, and interrupts a timed-out worker so stale results cannot corrupt state.
     */
    public boolean runAsyncWithHostPump(Consumer<BooleanSupplier> task, long timeoutMs) {
        if (task == null) return true;
        if (!NativeHost.isOnTickThread()) {
            task.accept(() -> true);
            return true;
        }
        final ActiveHostPump pump = new ActiveHostPump();
        final ActiveHostPump prevPump = this.activeHostPump;
        final AtomicBoolean done = new AtomicBoolean(false);
        final AtomicReference<Throwable> workerErr = new AtomicReference<>();
        this.activeHostPump = pump;

        try {
            asyncEventExecutor.execute(() -> {
                pump.worker = Thread.currentThread();
                try {
                    if (pump.open.get()) {
                        task.accept(pump.open::get);
                    }
                } catch (Throwable t) {
                    workerErr.set(t);
                } finally {
                    pump.open.set(false);
                    pump.worker = null;
                    done.set(true);
                    pump.queue.offer(new HostPumpCall(null));
                }
            });
        } catch (RejectedExecutionException rej) {
            pump.open.set(false);
            this.activeHostPump = prevPump;
            NativeHost.warn("Async event executor saturated; rejecting async event: " + rej.getMessage());
            return false;
        }

        long deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(10L, timeoutMs));
        try {
            while (!done.get()) {
                long remNs = deadlineNs - System.nanoTime();
                if (remNs <= 0L) {
                    break;
                }
                try {
                    HostPumpCall call = pump.queue.poll(
                        Math.min(remNs, TimeUnit.MILLISECONDS.toNanos(25L)),
                        TimeUnit.NANOSECONDS
                    );
                    if (call != null && call.task != null) {
                        try {
                            call.result.complete(call.task.get());
                        } catch (Throwable t) {
                            call.result.completeExceptionally(t);
                        }
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        } finally {
            boolean completed = done.get();
            pump.open.set(false);
            if (!completed) {
                Thread w = pump.worker;
                if (w != null) {
                    w.interrupt();
                }
            }
            if (this.activeHostPump == pump) {
                this.activeHostPump = prevPump;
            }
            // Fail any unserved calls queued right at timeout so the worker never blocks on result.get().
            HostPumpCall leftover;
            while ((leftover = pump.queue.poll()) != null) {
                if (leftover.task != null) {
                    if (completed) {
                        try {
                            leftover.result.complete(leftover.task.get());
                        } catch (Throwable t) {
                            leftover.result.completeExceptionally(t);
                        }
                    } else {
                        leftover.result.completeExceptionally(new CancellationException("async host pump timed out"));
                    }
                }
            }
        }
        if (workerErr.get() != null) {
            NativeHost.warn("Async event worker error: " + workerErr.get());
        }
        return done.get();
    }

    private void rebindServerThread(Thread t) {
        if (mcServer == null) return;
        if (serverThreadField != null) {
            try {
                if (serverThreadField.get(mcServer) != t) {
                    serverThreadField.set(mcServer, t);
                }
            } catch (Throwable ignored) {}
        }
        if (packetProcessorThreadField != null && mcServer.packetProcessor() != null) {
            try {
                Object proc = mcServer.packetProcessor();
                if (packetProcessorThreadField.get(proc) != t) {
                    packetProcessorThreadField.set(proc, t);
                }
            } catch (Throwable ignored) {}
        }
    }

    public void onTick(long tick) {
        if (mcServer == null) return;
        rebindServerThread(Thread.currentThread());

        // Drain queued host calls posted from async plugin threads (strictly budgeted per tick).
        int mainBudget = Math.min(MAIN_THREAD_TICK_BUDGET, Math.max(16, mainThreadQueueSize.get()));
        for (int i = 0; i < mainBudget; i++) {
            Runnable r = mainThreadQueue.poll();
            if (r == null) break;
            mainThreadQueueSize.updateAndGet(v -> Math.max(0, v - 1));
            try {
                r.run();
            } catch (Throwable t) {
                NativeHost.warn("Queued main-thread task error: " + t);
            }
        }

        // Keep Paper's tick counter and virtual players coherent with BeichenMC.
        MinecraftServer.currentTick = (int) tick;
        if (tickCountField != null) {
            try {
                tickCountField.setInt(mcServer, (int) tick);
            } catch (Throwable ignored) {}
        }

        try {
            players.syncAllFromHost();
        } catch (Throwable t) {
            NativeHost.warn("syncAllFromHost error: " + t);
        }
        if (tick % 10 == 0 && players.hasOpenMenus()) {
            try {
                players.syncOpenMenuInventoriesFromHost(tick);
            } catch (Throwable t) {
                NativeHost.warn("syncOpenMenuInventoriesFromHost error: " + t);
            }
        }

        // Pump CraftScheduler (runs BukkitRunnable & scheduled plugin tasks).
        try {
            CraftServer cs = (CraftServer) Bukkit.getServer();
            CraftScheduler scheduler = cs.getScheduler();
            scheduler.mainThreadHeartbeat();
        } catch (Throwable t) {
            NativeHost.warn("CraftScheduler heartbeat error: " + t);
        }

        // Pump Paper's GlobalRegionScheduler (used by voicechat-bukkit, GSit, PacketEvents, modern Paper plugins).
        try {
            if (Bukkit.getGlobalRegionScheduler() instanceof io.papermc.paper.threadedregions.scheduler.FoliaGlobalRegionScheduler grs) {
                grs.tick();
            }
        } catch (Throwable t) {
            NativeHost.warn("GlobalRegionScheduler tick error: " + t);
        }

        // Pump Paper's per-entity schedulers (Entity.getScheduler()).
        try {
            for (io.papermc.paper.threadedregions.EntityScheduler es : mcServer.entitySchedulerTickList.getAllSchedulers()) {
                if (es != null && !es.isRetired()) {
                    es.executeTick();
                }
            }
        } catch (Throwable t) {
            NativeHost.warn("EntityScheduler tick error: " + t);
        }

        // Pump Paper's Adventure / Dialog click callback managers.
        try {
            io.papermc.paper.adventure.providers.ClickCallbackProviderImpl.ADVENTURE_CLICK_MANAGER.handleQueue((int) tick);
            io.papermc.paper.adventure.providers.ClickCallbackProviderImpl.DIALOG_CLICK_MANAGER.handleQueue((int) tick);
        } catch (Throwable ignored) {}

        // Drain CraftBukkit's processQueue (bounded per tick so a self-requeuing task can never spin).
        try {
            int pqBudget = Math.min(256, Math.max(16, mcServer.processQueue.size()));
            for (int i = 0; i < pqBudget; i++) {
                Runnable pq = mcServer.processQueue.poll();
                if (pq == null) break;
                pq.run();
            }
        } catch (Throwable t) {
            NativeHost.warn("MinecraftServer processQueue error: " + t);
        }

        // Drain any packets queued on MC 26.3's PacketProcessor (bounded per tick).
        try {
            var proc = mcServer.packetProcessor();
            if (proc != null) {
                for (int i = 0; i < 64 && proc.executeSinglePacket(); i++) {
                    // drained one
                }
            }
        } catch (Throwable t) {
            NativeHost.warn("PacketProcessor drain error: " + t);
        }

        // Pump any tasks scheduled directly on MinecraftServer's executor (bounded per tick).
        if (pollTaskMethod != null) {
            try {
                for (int i = 0; i < 256 && Boolean.TRUE.equals(pollTaskMethod.invoke(mcServer)); i++) {
                    // drain
                }
            } catch (Throwable ignored) {}
        }

        // Re-export commands once after plugins run their 1-tick post-boot tasks.
        if (!commandsSyncedPostBoot && tick >= 5) {
            commandsSyncedPostBoot = true;
            exportPluginCommands();
        }

        // Refresh listened event bitmask every 20 ticks (1s) in case plugins register listeners dynamically,
        // and drain Paper's unused ServerGuiConsole LinkedBlockingQueue (--nogui never consumes it).
        if (tick - lastMaskSyncTick >= 20) {
            lastMaskSyncTick = tick;
            cachedMask = events.computeListenedMask();
            try {
                com.mojang.logging.LogQueues.getOrCreateQueue("ServerGuiConsole").clear();
            } catch (Throwable ignored) {}
        }

        try {
            players.flushDirtyInventories();
        } catch (Throwable t) {
            NativeHost.warn("flushDirtyInventories error: " + t);
        } finally {
            NativeHost.flushTickRing();
        }
    }

    public byte[] onEvent(int kind, byte[] eventJson) {
        if (events == null) return null;
        rebindServerThread(Thread.currentThread());
        try {
            return events.dispatch(kind, eventJson);
        } finally {
            lastInitMenuInv.remove();
            players.flushDirtyInventories();
        }
    }

    public long listenedEventsMask() {
        return cachedMask;
    }

    public boolean ownsCommand(String label) {
        return label != null && ownedCommands.contains(label.toLowerCase(Locale.ROOT));
    }

    private void exportPluginCommands() {
        try {
            CraftServer cs = (CraftServer) Bukkit.getServer();
            Map<String, Command> known = cs.getCommandMap().getKnownCommands();
            Set<String> pluginNames = new HashSet<>();
            for (var p : Bukkit.getPluginManager().getPlugins()) {
                pluginNames.add(p.getName().toLowerCase(Locale.ROOT));
            }

            Set<String> newlyRegistered = new HashSet<>();
            for (Map.Entry<String, Command> entry : known.entrySet()) {
                String key = entry.getKey().toLowerCase(Locale.ROOT);
                Command cmd = entry.getValue();
                if (key.isEmpty()) continue;

                boolean isPluginCmd = cmd instanceof PluginIdentifiableCommand;
                if (!isPluginCmd && key.contains(":")) {
                    String ns = key.substring(0, key.indexOf(':'));
                    if (!BUILTIN_NAMESPACES.contains(ns) && (pluginNames.contains(ns) || !ns.isEmpty())) {
                        isPluginCmd = true;
                    }
                }
                if (!isPluginCmd) {
                    // Check if any plugin-namespaced twin points to this same Command instance.
                    for (String pName : pluginNames) {
                        if (known.get(pName + ":" + key) == cmd) {
                            isPluginCmd = true;
                            break;
                        }
                    }
                }
                if (!isPluginCmd) continue;

                String bare = key.contains(":") ? key.substring(key.indexOf(':') + 1) : key;
                if (ownedCommands.add(key)) newlyRegistered.add(key);
                if (ownedCommands.add(bare)) newlyRegistered.add(bare);
            }

            if (!newlyRegistered.isEmpty()) {
                for (String name : newlyRegistered) {
                    // Default opLevel 0 so players can invoke commands; Paper/LuckPerms checks permissions inside execution.
                    NativeHost.registerCommand(name, 0, true);
                }
                NativeHost.broadcastCommandTrees();
            }
        } catch (Throwable t) {
            NativeHost.warn("exportPluginCommands failed: " + t);
        }
    }

    public byte[] onCommand(byte[] cmdReqJson) {
        rebindServerThread(Thread.currentThread());
        JsonObject resp = new JsonObject();
        resp.addProperty("handled", false);
        resp.addProperty("output", "");
        if (cmdReqJson == null || cmdReqJson.length == 0) {
            return NativeHost.GSON.toJson(resp).getBytes(StandardCharsets.UTF_8);
        }
        try {
            JsonObject req = JsonParser.parseString(new String(cmdReqJson, StandardCharsets.UTF_8)).getAsJsonObject();
            String rawLine = NativeHost.str(req, "raw_line");
            String label = NativeHost.str(req, "label");
            if (rawLine == null || label == null || !ownsCommand(label)) {
                return NativeHost.GSON.toJson(resp).getBytes(StandardCharsets.UTF_8);
            }

            CommandSender sender;
            ConsoleCaptureBuffer captured = null;
            Integer senderEid = null;
            if (req.has("player_eid") && !req.get("player_eid").isJsonNull()) {
                senderEid = req.get("player_eid").getAsInt();
                CraftPlayer cp = players.craftByEid(senderEid);
                if (cp == null) {
                    return NativeHost.GSON.toJson(resp).getBytes(StandardCharsets.UTF_8);
                }
                sender = cp;
            } else {
                captured = new ConsoleCaptureBuffer();
                sender = Bukkit.getConsoleSender();
            }

            // Ensure target/sender inventories are freshly pulled from BeichenMC before commands (e.g. /invsee) run.
            if (players != null && mcServer != null) {
                players.syncInventoriesForCommand(rawLine, senderEid, mcServer.getTickCount());
            }

            boolean ok;
            if (captured != null) {
                this.activeConsoleCapture = captured;
                try {
                    ok = Bukkit.dispatchCommand(sender, rawLine);
                    // Many plugins (LuckPerms, CoreProtect, ViaVersion dump) execute console commands
                    // on async worker threads and send output shortly after dispatchCommand returns.
                    if (captured.isEmpty()) {
                        captured.awaitAsyncOutput(450L, 45L, 700L);
                    }
                } finally {
                    this.activeConsoleCapture = null;
                }
            } else {
                ok = Bukkit.dispatchCommand(sender, rawLine);
            }
            resp.addProperty("handled", ok || ownsCommand(label));
            if (captured != null && !captured.isEmpty()) {
                resp.addProperty("output", captured.getText());
            }
        } catch (Throwable t) {
            Throwable root = t.getCause() != null ? t.getCause() : t;
            String msg = root.getMessage() != null ? root.getMessage() : root.toString();
            if (!(root instanceof com.mojang.brigadier.exceptions.CommandSyntaxException)) {
                t.printStackTrace();
                NativeHost.warn("Paper command dispatch error: " + t);
            }
            resp.addProperty("handled", true);
            resp.addProperty("output", msg);
        } finally {
            lastInitMenuInv.remove();
            if (players != null) {
                players.flushDirtyInventories();
            }
        }
        return NativeHost.GSON.toJson(resp).getBytes(StandardCharsets.UTF_8);
    }

    public byte[] onTabComplete(byte[] tabReqJson) {
        rebindServerThread(Thread.currentThread());
        JsonObject resp = new JsonObject();
        try {
            JsonObject req = JsonParser.parseString(new String(tabReqJson, StandardCharsets.UTF_8)).getAsJsonObject();
            String line = NativeHost.str(req, "command_line");
            if (line == null || line.isEmpty()) {
                return NativeHost.GSON.toJson(resp).getBytes(StandardCharsets.UTF_8);
            }
            if (line.startsWith("/")) line = line.substring(1);

            CommandSourceStack source;
            if (req.has("player_eid") && !req.get("player_eid").isJsonNull()) {
                var sp = players.byEid(req.get("player_eid").getAsInt());
                source = sp != null ? sp.createCommandSourceStack() : mcServer.createCommandSourceStack();
            } else {
                source = mcServer.createCommandSourceStack();
            }

            CommandDispatcher<CommandSourceStack> disp = mcServer.getCommands().getDispatcher();
            var parsed = disp.parse(line, source);
            Suggestions sugg = disp.getCompletionSuggestions(parsed).getNow(Suggestions.empty().join());
            JsonArray arr = new JsonArray();
            for (var s : sugg.getList()) {
                arr.add(s.getText());
            }
            resp.add("suggestions", arr);
        } catch (Throwable ignored) {}
        return NativeHost.GSON.toJson(resp).getBytes(StandardCharsets.UTF_8);
    }

    public void shutdown() {
        MinecraftServer srv = this.mcServer;
        if (srv != null) {
            rebindServerThread(Thread.currentThread());
            // Keep BridgeHooks.ACTIVE = true during plugin disable so plugin onDisable host write-backs succeed.
            try {
                Bukkit.getPluginManager().disablePlugins();
            } catch (Throwable t) {
                NativeHost.warn("Error disabling Paper plugins: " + t);
            }
            try {
                if (players != null) {
                    players.flushDirtyInventories();
                    players.disconnectAll();
                }
            } catch (Throwable ignored) {}
        }
        BridgeHooks.ACTIVE = false;
        asyncEventExecutor.shutdownNow();
        if (srv != null) {
            try {
                if (srv.getConnection() != null) {
                    srv.getConnection().stop();
                }
            } catch (Throwable ignored) {}
            try {
                srv.halt(false);
            } catch (Throwable ignored) {}
        }
        synchronized (this) {
            this.mcServer = null;
            this.notifyAll();
        }
        if (BridgeHooks.HANDLER == this) {
            BridgeHooks.HANDLER = null;
        }
        if (INSTANCE == this) {
            INSTANCE = null;
        }
    }

    // =========================================================================
    // BridgeHooks.Handler — live write-backs & reads from Paper -> BeichenMC
    // =========================================================================

    @Override
    public boolean onOutboundPacket(Object connObj, Object packet) {
        if (!(connObj instanceof Connection conn) || players == null || passthrough == null) {
            return false;
        }
        Integer eid = players.eidForConnection(conn);
        if (eid == null) {
            return false;
        }
        // VirtualConnection already routes through the Netty pipeline (so ProtocolLib sees it);
        // only handle non-VirtualConnection fallback here.
        if (conn instanceof VirtualPlayerManager.VirtualConnection) {
            return false;
        }
        passthrough.forwardPacket(eid, packet);
        return true;
    }

    public void setTempBlockOverride(String world, int x, int y, int z, BlockState state) {
        if (world != null && state != null) {
            tempBlockOverrides.get().push(new TempBlockOverride(world, x, y, z, state));
        }
    }

    public void clearTempBlockOverride() {
        Deque<TempBlockOverride> stack = tempBlockOverrides.get();
        if (!stack.isEmpty()) {
            stack.pop();
        }
        if (stack.isEmpty()) {
            tempBlockOverrides.remove();
        }
    }

    private BlockState lookupTempBlockOverride(String world, int x, int y, int z) {
        Deque<TempBlockOverride> stack = tempBlockOverrides.get();
        if (stack.isEmpty()) return null;
        for (TempBlockOverride ov : stack) {
            if (x == ov.x && y == ov.y && z == ov.z && ov.world.equalsIgnoreCase(world)) {
                return ov.state;
            }
        }
        return null;
    }

    @Override
    public Object onGetBlockState(Object levelObj, Object posObj) {
        if (!(levelObj instanceof Level lvl) || !(posObj instanceof BlockPos bp)) {
            return null;
        }
        if (!NativeHost.isOnTickThread()) {
            return null;
        }
        BridgeHooks.enterWorldQuery();
        try {
            String world = worldNameOf(lvl);
            BlockState ov = lookupTempBlockOverride(world, bp.getX(), bp.getY(), bp.getZ());
            if (ov != null) {
                return ov;
            }
            int stateId = NativeHost.fastGetBlockStateId(world, bp.getX(), bp.getY(), bp.getZ());
            if (stateId < 0) {
                return null;
            }
            return Block.stateById(stateId);
        } finally {
            BridgeHooks.exitWorldQuery();
        }
    }

    @Override
    public Object onGetBlockStateIfLoaded(Object levelObj, Object posObj) {
        if (!(levelObj instanceof Level lvl) || !(posObj instanceof BlockPos bp)) {
            return null;
        }
        if (!NativeHost.isOnTickThread()) {
            return null;
        }
        BridgeHooks.enterWorldQuery();
        try {
            String world = worldNameOf(lvl);
            BlockState ov = lookupTempBlockOverride(world, bp.getX(), bp.getY(), bp.getZ());
            if (ov != null) {
                return ov;
            }
            int stateId = NativeHost.fastGetBlockStateIdIfLoaded(world, bp.getX(), bp.getY(), bp.getZ());
            if (stateId < 0) {
                return BridgeHooks.UNLOADED_SENTINEL;
            }
            return Block.stateById(stateId);
        } finally {
            BridgeHooks.exitWorldQuery();
        }
    }

    @Override
    public Integer onGetHighestBlockY(Object craftWorldObj, int x, int z, Object heightMapObj) {
        if (!(craftWorldObj instanceof CraftWorld cw) || !NativeHost.isOnTickThread()) {
            return null;
        }
        BridgeHooks.enterWorldQuery();
        try {
            String hm = heightMapObj != null ? heightMapObj.toString() : "MOTION_BLOCKING";
            return NativeHost.highestBlockY(cw.getName(), x, z, hm);
        } finally {
            BridgeHooks.exitWorldQuery();
        }
    }

    @Override
    public Integer onLevelGetHeight(Object levelObj, Object heightmapTypesObj, int x, int z) {
        if (!(levelObj instanceof Level lvl) || !NativeHost.isOnTickThread()) {
            return null;
        }
        BridgeHooks.enterWorldQuery();
        try {
            String hm = heightmapTypesObj != null ? heightmapTypesObj.toString() : "MOTION_BLOCKING";
            Integer topBlockY = NativeHost.highestBlockY(worldNameOf(lvl), x, z, hm);
            // NMS Level.getHeight returns (highestBlockY + 1), matching vanilla LevelChunk.getHeight + 1.
            return topBlockY != null ? topBlockY + 1 : null;
        } finally {
            BridgeHooks.exitWorldQuery();
        }
    }

    @Override
    public Boolean onIsChunkLoaded(Object craftWorldObj, int cx, int cz) {
        if (!(craftWorldObj instanceof CraftWorld cw) || !NativeHost.isOnTickThread()) {
            return null;
        }
        BridgeHooks.enterWorldQuery();
        try {
            return NativeHost.isChunkLoaded(cw.getName(), cx, cz);
        } finally {
            BridgeHooks.exitWorldQuery();
        }
    }

    @Override
    public Boolean onLoadChunk(Object craftWorldObj, int cx, int cz, boolean generate) {
        if (!(craftWorldObj instanceof CraftWorld cw) || !NativeHost.isOnTickThread()) {
            return null;
        }
        BridgeHooks.enterWorldQuery();
        try {
            Boolean loaded = NativeHost.isChunkLoaded(cw.getName(), cx, cz);
            if (Boolean.TRUE.equals(loaded)) {
                return Boolean.TRUE;
            }
            if (!generate) {
                return Boolean.FALSE;
            }
            NativeHost.requestChunk(cw.getName(), cx, cz);
            Boolean loadedAfter = NativeHost.isChunkLoaded(cw.getName(), cx, cz);
            return Boolean.TRUE.equals(loadedAfter);
        } finally {
            BridgeHooks.exitWorldQuery();
        }
    }

    @Override
    public boolean onSetBlock(Object levelObj, Object posObj, Object stateObj, int flags) {
        if (!(levelObj instanceof Level lvl) || !(posObj instanceof BlockPos bp) || !(stateObj instanceof BlockState bs)) {
            return false;
        }
        String world = worldNameOf(lvl);
        int stateId = Block.getId(bs);
        if (NativeHost.isOnTickThread()) {
            return NativeHost.fastSetBlockStateId(world, bp.getX(), bp.getY(), bp.getZ(), stateId, flags);
        } else {
            enqueueMainThread(() -> NativeHost.fastSetBlockStateIdBatched(world, bp.getX(), bp.getY(), bp.getZ(), stateId, flags));
            return true;
        }
    }

    @Override
    public void onWorldSetPvp(Object craftWorldObj, boolean pvp) {
        if (!(craftWorldObj instanceof CraftWorld cw)) return;
        NativeHost.setGameRule(cw.getName(), "pvp", String.valueOf(pvp));
    }

    @Override
    public void onWorldSetTime(Object craftWorldObj, long time) {
        if (!(craftWorldObj instanceof CraftWorld cw)) return;
        JsonObject req = new JsonObject();
        req.addProperty("op", "set_time");
        req.addProperty("world", cw.getName());
        req.addProperty("time", time);
        NativeHost.call(req);
    }

    @Override
    public void onWorldWeatherChanged(Object craftWorldObj) {
        if (!(craftWorldObj instanceof CraftWorld cw)) return;
        JsonObject req = new JsonObject();
        req.addProperty("op", "set_weather");
        req.addProperty("world", cw.getName());
        req.addProperty("storm", cw.hasStorm());
        req.addProperty("thunder", cw.isThundering());
        NativeHost.call(req);
    }

    @Override
    public void onWorldDifficultyChanged(Object craftWorldObj, Object difficultyObj) {
        if (!(craftWorldObj instanceof CraftWorld cw) || difficultyObj == null) return;
        JsonObject req = new JsonObject();
        req.addProperty("op", "set_difficulty");
        req.addProperty("world", cw.getName());
        req.addProperty("difficulty", difficultyObj.toString().toLowerCase(Locale.ROOT));
        NativeHost.call(req);
    }

    @Override
    public void onWorldSpawnLocationChanged(Object craftWorldObj, int x, int y, int z, float yaw) {
        if (!(craftWorldObj instanceof CraftWorld cw)) return;
        JsonObject pos = new JsonObject();
        pos.addProperty("x", x);
        pos.addProperty("y", y);
        pos.addProperty("z", z);
        JsonObject req = new JsonObject();
        req.addProperty("op", "set_spawn_location");
        req.addProperty("world", cw.getName());
        req.add("pos", pos);
        req.addProperty("yaw", yaw);
        NativeHost.call(req);
    }

    @Override
    public Boolean onWorldCreateExplosion(
        Object craftWorldObj,
        double x,
        double y,
        double z,
        float power,
        boolean setFire,
        boolean breakBlocks
    ) {
        if (!(craftWorldObj instanceof CraftWorld cw)) return null;
        JsonObject pos = new JsonObject();
        pos.addProperty("x", x);
        pos.addProperty("y", y);
        pos.addProperty("z", z);
        JsonObject req = new JsonObject();
        req.addProperty("op", "spawn_explosion");
        req.addProperty("world", cw.getName());
        req.add("pos", pos);
        req.addProperty("radius", power);
        req.addProperty("fire", setFire);
        req.addProperty("break_blocks", breakBlocks);
        JsonObject resp = NativeHost.call(req);
        return !"err".equals(NativeHost.str(resp, "res"));
    }

    @Override
    public void onWorldPlayEffect(Object craftWorldObj, Object locObj, Object effectObj, int data) {
        if (!(craftWorldObj instanceof CraftWorld cw)
            || !(locObj instanceof Location loc)
            || !(effectObj instanceof org.bukkit.Effect effect)) {
            return;
        }
        JsonObject pos = new JsonObject();
        pos.addProperty("x", loc.getBlockX());
        pos.addProperty("y", loc.getBlockY());
        pos.addProperty("z", loc.getBlockZ());
        JsonObject req = new JsonObject();
        req.addProperty("op", "level_event");
        req.addProperty("world", cw.getName());
        req.addProperty("event_id", effect.getId());
        req.add("pos", pos);
        req.addProperty("data", data);
        NativeHost.call(req);
    }

    @Override
    public Object onGetBiome(Object regionAccessorObj, int x, int y, int z) {
        if (!(regionAccessorObj instanceof CraftWorld cw) || !NativeHost.isOnTickThread()) {
            return null;
        }
        BridgeHooks.enterWorldQuery();
        try {
            String biomeName = NativeHost.biomeAt(cw.getName(), x, y, z);
            if (biomeName == null || biomeName.isEmpty()) return null;
            NamespacedKey key = NamespacedKey.fromString(biomeName);
            if (key == null) return null;
            return io.papermc.paper.registry.RegistryAccess.registryAccess()
                .getRegistry(io.papermc.paper.registry.RegistryKey.BIOME)
                .get(key);
        } catch (Throwable ignored) {
            return null;
        } finally {
            BridgeHooks.exitWorldQuery();
        }
    }

    @Override
    public Double onGetTemperature(Object craftWorldObj, int x, int y, int z) {
        if (!(craftWorldObj instanceof CraftWorld cw) || !NativeHost.isOnTickThread()) {
            return null;
        }
        BridgeHooks.enterWorldQuery();
        try {
            return NativeHost.getTemperature(cw.getName(), x, y, z);
        } finally {
            BridgeHooks.exitWorldQuery();
        }
    }

    @Override
    public String onGetGameRuleString(Object craftWorldObj, String rule) {
        if (!(craftWorldObj instanceof CraftWorld cw) || rule == null || rule.isEmpty() || !NativeHost.isOnTickThread()) {
            return null;
        }
        BridgeHooks.enterWorldQuery();
        try {
            return NativeHost.getGameRule(cw.getName(), rule);
        } finally {
            BridgeHooks.exitWorldQuery();
        }
    }

    @Override
    public Boolean onBlockBreakNaturally(Object craftBlockObj, Object toolObj) {
        if (!(craftBlockObj instanceof org.bukkit.block.Block blk) || blk.getWorld() == null) {
            return null;
        }
        JsonObject pos = new JsonObject();
        pos.addProperty("x", blk.getX());
        pos.addProperty("y", blk.getY());
        pos.addProperty("z", blk.getZ());
        JsonObject req = new JsonObject();
        req.addProperty("op", "break_block_naturally");
        req.addProperty("world", blk.getWorld().getName());
        req.add("pos", pos);
        if (toolObj instanceof org.bukkit.inventory.ItemStack tool && !tool.getType().isAir() && passthrough != null) {
            String toolB64 = passthrough.encodeBukkitStack(tool);
            if (!toolB64.isEmpty()) {
                req.addProperty("tool_b64", toolB64);
            }
        }
        JsonObject resp = NativeHost.call(req);
        if ("bool".equals(NativeHost.str(resp, "res")) && resp.has("value") && !resp.get("value").isJsonNull()) {
            return resp.get("value").getAsBoolean();
        }
        return !"err".equals(NativeHost.str(resp, "res"));
    }

    @Override
    @SuppressWarnings("unchecked")
    public void onGameRuleSet(Object gameRuleObj, Object value, Object serverLevelObj) {
        if (!(gameRuleObj instanceof net.minecraft.world.level.gamerules.GameRule<?> rule) || value == null) {
            return;
        }
        String key = rule.getIdentifier().getPath();
        if (key == null || key.isEmpty()) return;
        if ("pvp".equals(key)) {
            BridgeHooks.markPvpSyncedInCall();
        }
        String world = (serverLevelObj instanceof ServerLevel sl) ? worldNameOf(sl) : "world";
        String serialized;
        try {
            serialized = ((net.minecraft.world.level.gamerules.GameRule<Object>) rule).serialize(value);
        } catch (Throwable ignored) {
            serialized = String.valueOf(value);
        }
        NativeHost.setGameRule(world, key, serialized);
    }

    @Override
    public Boolean checkPermission(Object permissibleBase, String node) {
        if (!(permissibleBase instanceof PermissibleBase pb) || permissibleParentField == null) {
            return null;
        }
        try {
            Object parent = permissibleParentField.get(pb);
            if (parent instanceof CraftPlayer cp) {
                return NativeHost.explicitPermission(cp.getUniqueId().toString(), node);
            }
        } catch (Throwable ignored) {}
        return null;
    }

    @Override
    public boolean onPlayerTeleport(Object playerObj, Object locObj) {
        if (playerObj instanceof CraftEntity ce && !(ce instanceof CraftPlayer)) {
            return onEntityTeleport(ce, locObj);
        }
        if (!(playerObj instanceof CraftPlayer cp) || !(locObj instanceof Location loc)) return false;
        World targetWorld = loc.getWorld() != null ? loc.getWorld() : cp.getWorld();
        if (targetWorld != null && !DEFAULT_WORLDS.contains(targetWorld.getName().toLowerCase(Locale.ROOT))) {
            syncWorldToHost(targetWorld, false);
        }
        ServerPlayer sp = cp.getHandle();
        BridgeHooks.enterHostSync();
        try {
            if (targetWorld instanceof CraftWorld cw && sp.level() != cw.getHandle()) {
                players.movePlayerLevel(sp, cw.getHandle());
            }
            sp.setPosRaw(loc.getX(), loc.getY(), loc.getZ());
            sp.setYRot(loc.getYaw());
            sp.setYHeadRot(loc.getYaw());
            sp.setXRot(loc.getPitch());
        } finally {
            BridgeHooks.exitHostSync();
        }
        JsonObject to = new JsonObject();
        to.addProperty("world", targetWorld != null ? targetWorld.getName() : "world");
        to.addProperty("x", loc.getX());
        to.addProperty("y", loc.getY());
        to.addProperty("z", loc.getZ());
        to.addProperty("yaw", loc.getYaw());
        to.addProperty("pitch", loc.getPitch());
        JsonObject req = new JsonObject();
        req.addProperty("op", "teleport_player");
        req.addProperty("eid", cp.getEntityId());
        req.add("to", to);
        NativeHost.call(req);
        return true;
    }

    @Override
    public void onPlayerGameMode(Object playerObj, Object gmObj) {
        if (!(playerObj instanceof CraftPlayer cp) || !(gmObj instanceof GameMode gm)) return;
        JsonObject req = new JsonObject();
        req.addProperty("op", "set_game_mode");
        req.addProperty("eid", cp.getEntityId());
        req.addProperty("mode", VirtualPlayerManager.gameModeToId(gm));
        NativeHost.call(req);
    }

    @Override
    public void onPlayerHealth(Object playerObj, double health) {
        if (playerObj instanceof CraftPlayer cp) {
            JsonObject req = new JsonObject();
            req.addProperty("op", "set_health");
            req.addProperty("eid", cp.getEntityId());
            req.addProperty("health", (float) health);
            NativeHost.call(req);
            return;
        }
        if (playerObj instanceof org.bukkit.craftbukkit.entity.CraftLivingEntity cle) {
            Integer hostEid = resolveHostEid(cle.getHandle());
            if (hostEid == null) return;
            JsonObject req = new JsonObject();
            req.addProperty("op", "set_entity_health");
            req.addProperty("eid", hostEid);
            req.addProperty("health", (float) health);
            NativeHost.call(req);
        }
    }

    @Override
    public void onPlayerMaxHealth(Object playerObj, double maxHealth) {
        if (!(playerObj instanceof CraftPlayer cp)) return;
        JsonObject req = new JsonObject();
        req.addProperty("op", "set_max_health");
        req.addProperty("eid", cp.getEntityId());
        req.addProperty("max_health", maxHealth);
        NativeHost.call(req);
    }

    @Override
    public void onPlayerFood(Object playerObj, int food) {
        if (!(playerObj instanceof CraftPlayer cp)) return;
        JsonObject req = new JsonObject();
        req.addProperty("op", "set_food");
        req.addProperty("eid", cp.getEntityId());
        req.addProperty("food", food);
        req.addProperty("saturation", cp.getSaturation());
        NativeHost.call(req);
    }

    @Override
    public void onPlayerSaturation(Object playerObj, float saturation) {
        if (!(playerObj instanceof CraftPlayer cp)) return;
        JsonObject req = new JsonObject();
        req.addProperty("op", "set_food");
        req.addProperty("eid", cp.getEntityId());
        req.addProperty("food", cp.getFoodLevel());
        req.addProperty("saturation", saturation);
        NativeHost.call(req);
    }

    @Override
    public void onPlayerAbsorption(Object playerObj, double amount) {
        if (!(playerObj instanceof CraftPlayer cp)) return;
        JsonObject req = new JsonObject();
        req.addProperty("op", "set_absorption");
        req.addProperty("eid", cp.getEntityId());
        req.addProperty("amount", (float) amount);
        NativeHost.call(req);
    }

    @Override
    public void onPlayerXp(Object playerObj, int level, float progress) {
        if (!(playerObj instanceof CraftPlayer cp)) return;
        JsonObject req = new JsonObject();
        req.addProperty("op", "set_xp");
        req.addProperty("eid", cp.getEntityId());
        req.addProperty("level", level);
        req.addProperty("progress", progress);
        NativeHost.call(req);
    }

    @Override
    public void onPlayerFireTicks(Object playerObj, int ticks) {
        if (!(playerObj instanceof CraftPlayer cp)) return;
        JsonObject req = new JsonObject();
        req.addProperty("op", "set_fire_ticks");
        req.addProperty("eid", cp.getEntityId());
        req.addProperty("ticks", ticks);
        NativeHost.call(req);
    }

    @Override
    public void onPlayerFallDistance(Object entityObj, float distance) {
        if (!(entityObj instanceof CraftPlayer cp)) return;
        JsonObject req = new JsonObject();
        req.addProperty("op", "set_fall_distance");
        req.addProperty("eid", cp.getEntityId());
        req.addProperty("distance", (double) Math.max(0.0f, distance));
        NativeHost.call(req);
    }

    @Override
    public void onPlayerInvulnerable(Object entityObj, boolean invulnerable) {
        if (entityObj instanceof CraftPlayer cp) {
            JsonObject req = new JsonObject();
            req.addProperty("op", "set_invulnerable");
            req.addProperty("eid", cp.getEntityId());
            req.addProperty("invulnerable", invulnerable);
            NativeHost.call(req);
            return;
        }
        if (entityObj instanceof CraftEntity ce) {
            onEntityFlags(ce);
        }
    }

    @Override
    public void onPlayerSpectatorTarget(Object playerObj, Object targetObj) {
        if (!(playerObj instanceof CraftPlayer cp)) return;
        JsonObject req = new JsonObject();
        req.addProperty("op", "set_spectator_target");
        req.addProperty("eid", cp.getEntityId());
        if (targetObj instanceof CraftEntity target) {
            Integer targetHostEid = resolveHostEid(target.getHandle());
            req.addProperty("target_eid", targetHostEid != null ? targetHostEid : target.getEntityId());
        }
        NativeHost.call(req);
    }

    @Override
    public void onPlayerTabListName(Object playerObj, Object nameObj) {
        if (!(playerObj instanceof CraftPlayer cp)) return;
        JsonObject req = new JsonObject();
        req.addProperty("op", "set_tab_list_name");
        req.addProperty("eid", cp.getEntityId());
        if (nameObj instanceof Component comp) {
            req.addProperty("name_json", GsonComponentSerializer.gson().serialize(comp));
        } else if (nameObj instanceof String s) {
            Component comp = net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer.legacySection().deserialize(s);
            req.addProperty("name_json", GsonComponentSerializer.gson().serialize(comp));
        }
        NativeHost.call(req);
    }

    @Override
    public void onPlayerTabListHeaderFooter(Object playerObj) {
        if (!(playerObj instanceof CraftPlayer cp)) return;
        Component header = cp.playerListHeader();
        Component footer = cp.playerListFooter();
        JsonObject req = new JsonObject();
        req.addProperty("op", "send_tab_list");
        req.addProperty("eid", cp.getEntityId());
        req.addProperty("header_json", GsonComponentSerializer.gson().serialize(header != null ? header : Component.empty()));
        req.addProperty("footer_json", GsonComponentSerializer.gson().serialize(footer != null ? footer : Component.empty()));
        NativeHost.call(req);
    }

    @Override
    public void onPlayerTransfer(Object playerObj, String host, int port) {
        if (!(playerObj instanceof CraftPlayer cp) || host == null || host.isEmpty()) return;
        int clampedPort = Math.max(0, Math.min(65535, port));
        JsonObject req = new JsonObject();
        req.addProperty("op", "transfer_player");
        req.addProperty("eid", cp.getEntityId());
        req.addProperty("host", host);
        req.addProperty("port", clampedPort);
        NativeHost.call(req);
    }

    @Override
    public void onPlayerSwingHand(Object entityObj, boolean offhand) {
        if (!(entityObj instanceof CraftPlayer cp)) return;
        JsonObject req = new JsonObject();
        req.addProperty("op", "swing_hand");
        req.addProperty("eid", cp.getEntityId());
        req.addProperty("offhand", offhand);
        NativeHost.call(req);
    }

    @Override
    public Integer onPlayerGetCooldown(Object humanObj, Object keyOrMaterial) {
        if (!(humanObj instanceof CraftPlayer cp) || keyOrMaterial == null) return null;
        String group = resolveCooldownGroup(keyOrMaterial);
        if (group == null || group.isEmpty()) return null;
        return NativeHost.getItemCooldown(cp.getEntityId(), group);
    }

    private static String resolveCooldownGroup(Object keyOrMaterial) {
        if (keyOrMaterial instanceof org.bukkit.Material mat) {
            return mat.getKey().asString();
        }
        if (keyOrMaterial instanceof net.kyori.adventure.key.Key key) {
            return key.asString();
        }
        if (keyOrMaterial instanceof org.bukkit.inventory.ItemStack stack && !stack.getType().isAir()) {
            return stack.getType().getKey().asString();
        }
        return null;
    }

    @Override
    public void onPlayerRespawnLocation(Object playerObj, Object locObj, boolean force) {
        if (!(playerObj instanceof CraftPlayer cp) || !(locObj instanceof Location loc) || loc.getWorld() == null) {
            return;
        }
        JsonObject pos = new JsonObject();
        pos.addProperty("x", loc.getBlockX());
        pos.addProperty("y", loc.getBlockY());
        pos.addProperty("z", loc.getBlockZ());
        JsonObject req = new JsonObject();
        req.addProperty("op", "set_respawn_location");
        req.addProperty("eid", cp.getEntityId());
        req.addProperty("world", loc.getWorld().getName());
        req.add("pos", pos);
        req.addProperty("forced", force);
        NativeHost.call(req);
    }

    @Override
    public void onPlayerSendBlockChange(Object playerObj, Object locObj, Object blockDataObj) {
        if (!(playerObj instanceof CraftPlayer cp)
            || !(locObj instanceof Location loc)
            || !(blockDataObj instanceof org.bukkit.block.data.BlockData bd)) {
            return;
        }
        JsonObject pos = new JsonObject();
        pos.addProperty("x", loc.getBlockX());
        pos.addProperty("y", loc.getBlockY());
        pos.addProperty("z", loc.getBlockZ());
        JsonObject req = new JsonObject();
        req.addProperty("op", "send_block_change");
        req.addProperty("eid", cp.getEntityId());
        req.add("pos", pos);
        req.addProperty("state", bd.getAsString());
        NativeHost.call(req);
    }

    @Override
    public void onPlayerEnderChestAccess(Object playerObj) {
        if (!(playerObj instanceof CraftPlayer cp) || players == null || mcServer == null) return;
        players.syncEnderChestFromHost(cp.getHandle(), mcServer.getTickCount(), false);
    }

    @Override
    public void onSimpleContainerMutated(Object containerObj) {
        if (!(containerObj instanceof net.minecraft.world.inventory.PlayerEnderChestContainer ec)
            || players == null
            || ENDER_CHEST_OWNER_FIELD == null) {
            return;
        }
        try {
            Object owner = ENDER_CHEST_OWNER_FIELD.get(ec);
            if (owner instanceof ServerPlayer sp && players.byEid(sp.getId()) != null) {
                players.markEnderChestDirty(sp.getId());
            }
        } catch (Throwable ignored) {}
    }

    @Override
    public void onPlayerItemCooldown(Object cooldownsObj, Object identifierObj, int ticks) {
        if (cooldownsObj == null || identifierObj == null || players == null || COOLDOWNS_PLAYER_FIELD == null) {
            return;
        }
        try {
            Object owner = COOLDOWNS_PLAYER_FIELD.get(cooldownsObj);
            if (!(owner instanceof ServerPlayer sp) || players.byEid(sp.getId()) == null) {
                return;
            }
            JsonObject req = new JsonObject();
            req.addProperty("op", "set_item_cooldown");
            req.addProperty("eid", sp.getId());
            req.addProperty("group", identifierObj.toString());
            req.addProperty("ticks", Math.max(0, ticks));
            NativeHost.call(req);
        } catch (Throwable ignored) {}
    }

    @Override
    public void onPlayerFlight(Object playerObj, boolean allowFlight, boolean flying) {
        if (!(playerObj instanceof CraftPlayer cp)) return;
        JsonObject req = new JsonObject();
        req.addProperty("op", "set_flight");
        req.addProperty("eid", cp.getEntityId());
        req.addProperty("allow", allowFlight);
        req.addProperty("flying", flying);
        req.addProperty("fly_speed", cp.getFlySpeed() / 2.0f);
        NativeHost.call(req);
    }

    @Override
    public void onPlayerVelocity(Object playerObj, Object vecObj) {
        if (!(vecObj instanceof Vector v)) return;
        JsonObject vel = new JsonObject();
        vel.addProperty("x", v.getX());
        vel.addProperty("y", v.getY());
        vel.addProperty("z", v.getZ());
        if (playerObj instanceof CraftPlayer cp) {
            JsonObject req = new JsonObject();
            req.addProperty("op", "set_player_velocity");
            req.addProperty("eid", cp.getEntityId());
            req.add("velocity", vel);
            NativeHost.call(req);
            return;
        }
        if (playerObj instanceof CraftEntity ce) {
            Integer hostEid = resolveHostEid(ce.getHandle());
            if (hostEid == null) return;
            JsonObject req = new JsonObject();
            req.addProperty("op", "set_entity_velocity");
            req.addProperty("eid", hostEid);
            req.add("velocity", vel);
            NativeHost.call(req);
        }
    }

    @Override
    public void onPlayerKick(Object playerObj, Object reasonObj) {
        if (!(playerObj instanceof CraftPlayer cp)) return;
        String json = "{\"text\":\"Disconnected\"}";
        if (reasonObj instanceof Component comp) {
            json = GsonComponentSerializer.gson().serialize(comp);
        } else if (reasonObj instanceof String s) {
            json = GsonComponentSerializer.gson().serialize(Component.text(s));
        }
        JsonObject req = new JsonObject();
        req.addProperty("op", "kick_player");
        req.addProperty("eid", cp.getEntityId());
        req.addProperty("reason_json", json);
        NativeHost.call(req);
    }

    @Override
    public void onPlayerInitMenu(Object serverPlayerObj, Object menuObj) {
        if (!(serverPlayerObj instanceof ServerPlayer sp)
            || !(menuObj instanceof net.minecraft.world.inventory.AbstractContainerMenu menu)) {
            return;
        }
        // Ignore the player's own default InventoryMenu (created during ServerPlayer construction).
        if (menu == sp.inventoryMenu) {
            return;
        }
        try {
            InventoryView view = menu.getBukkitView();
            if (view == null) return;
            Inventory top = view.getTopInventory();
            if (top == null) return;
            lastInitMenuInv.set(top);
            openGuiForPlayer(sp.getBukkitEntity(), top, safeTitleOf(view));
        } catch (Throwable t) {
            NativeHost.warn("onPlayerInitMenu error: " + t);
        }
    }

    @Override
    public void onPlayerOpenInventory(Object playerObj, Object invObj) {
        if (!(playerObj instanceof CraftPlayer cp) || invObj == null) return;
        Inventory inv;
        Component titleComp = null;
        if (invObj instanceof Inventory i) {
            inv = i;
        } else if (invObj instanceof InventoryView view) {
            inv = view.getTopInventory();
            titleComp = safeTitleOf(view);
        } else {
            return;
        }
        if (inv == null) return;
        // Avoid sending a duplicate open_gui when CraftHumanEntity.openInventory internally called ServerPlayer.initMenu.
        Inventory already = lastInitMenuInv.get();
        if (already == inv) {
            lastInitMenuInv.remove();
            return;
        }
        lastInitMenuInv.remove();
        if (titleComp == null) {
            try {
                titleComp = cp.getOpenInventory().title();
            } catch (Throwable ignored) {}
        }
        openGuiForPlayer(cp, inv, titleComp);
    }

    private static Component safeTitleOf(InventoryView view) {
        try {
            return view != null ? view.title() : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private void openGuiForPlayer(CraftPlayer cp, Inventory inv, Component titleComp) {
        players.flushDirtyInventories();
        if (mcServer != null) {
            players.syncInventoryFromHost(cp.getHandle(), mcServer.getTickCount(), false);
            try {
                if (inv.getHolder() instanceof CraftPlayer targetCp && targetCp != cp) {
                    players.syncInventoryFromHost(targetCp.getHandle(), mcServer.getTickCount(), false);
                }
            } catch (Throwable ignored) {}
        }
        int eid = cp.getEntityId();
        players.setOpenMenu(eid, inv);

        int rows = Math.max(1, Math.min(6, (inv.getSize() + 8) / 9));
        String titleJson = "{\"text\":\"Menu\"}";
        try {
            if (titleComp != null) {
                titleJson = GsonComponentSerializer.gson().serialize(titleComp);
            }
        } catch (Throwable ignored) {}

        JsonArray items = new JsonArray();
        for (int i = 0; i < Math.min(inv.getSize(), rows * 9); i++) {
            ItemStack st = inv.getItem(i);
            if (st != null && !st.getType().isAir()) {
                JsonObject slotItem = new JsonObject();
                slotItem.addProperty("slot", i);
                slotItem.addProperty("stack_b64", passthrough.encodeBukkitStack(st));
                items.add(slotItem);
            }
        }
        JsonObject req = new JsonObject();
        req.addProperty("op", "open_gui");
        req.addProperty("eid", eid);
        req.addProperty("title_json", titleJson);
        req.addProperty("rows", rows);
        req.addProperty("free", false);
        req.add("items", items);
        NativeHost.call(req);
    }

    @Override
    public void onPlayerCloseInventory(Object playerObj) {
        if (!(playerObj instanceof CraftPlayer cp)) return;
        lastInitMenuInv.remove();
        players.setOpenMenu(cp.getEntityId(), null);
        JsonObject req = new JsonObject();
        req.addProperty("op", "close_inventory");
        req.addProperty("eid", cp.getEntityId());
        NativeHost.call(req);
    }

    @Override
    public void onPlayerInventoryMutated(Object playerObj) {
        if (!(playerObj instanceof CraftPlayer cp) || players == null) return;
        players.markInventoryDirty(cp.getEntityId());
    }

    @Override
    public void onNmsInventorySlotChanged(Object nmsInvObj, int nmsSlot, Object nmsStackObj) {
        if (!(nmsInvObj instanceof net.minecraft.world.entity.player.Inventory inv)
            || players == null
            || passthrough == null) {
            return;
        }
        if (!(inv.player instanceof ServerPlayer sp) || players.byEid(sp.getId()) == null) {
            return;
        }
        int hostSlot = VirtualPlayerManager.nmsSlotToHostSlot(nmsSlot);
        if (hostSlot < 0) return;
        String stackB64 = (nmsStackObj instanceof net.minecraft.world.item.ItemStack st)
            ? passthrough.encodeNmsStack(st)
            : "";
        NativeHost.setInventorySlot(sp.getId(), hostSlot, stackB64);
    }

    @Override
    public void onNmsInventorySlotDirty(Object nmsInvObj, int nmsSlot) {
        if (!(nmsInvObj instanceof net.minecraft.world.entity.player.Inventory inv)) return;
        onNmsInventorySlotChanged(inv, nmsSlot, inv.getItem(nmsSlot));
    }

    @Override
    public void onNmsInventoryCleared(Object nmsInvObj) {
        if (!(nmsInvObj instanceof net.minecraft.world.entity.player.Inventory inv) || players == null) return;
        if (inv.player instanceof ServerPlayer sp && players.byEid(sp.getId()) != null) {
            players.markInventoryDirty(sp.getId());
        }
    }

    @Override
    public void onPlayerHeldSlot(Object playerObj, int slot) {
        if (!(playerObj instanceof CraftPlayer cp)) return;
        JsonObject req = new JsonObject();
        req.addProperty("op", "set_held_slot");
        req.addProperty("eid", cp.getEntityId());
        req.addProperty("slot", Math.max(0, Math.min(8, slot)));
        NativeHost.call(req);
    }

    @Override
    public void onOpenInventorySlotMutated(Object inventoryObj, int slot, Object itemObj) {
        if (!(inventoryObj instanceof Inventory inv) || players == null || passthrough == null) return;
        List<Integer> viewers = players.eidsViewingMenu(inv);
        if (viewers.isEmpty()) return;
        String stackB64 = (itemObj instanceof ItemStack st) ? passthrough.encodeBukkitStack(st) : "";
        for (int eid : viewers) {
            NativeHost.setOpenGuiSlot(eid, slot, stackB64);
        }
    }

    @Override
    public void onPlayerPotionChanged(Object playerObj, Object effectObj, boolean added) {
        if (!(playerObj instanceof CraftPlayer cp)) return;
        if (added && effectObj instanceof PotionEffect pe) {
            JsonObject dto = new JsonObject();
            dto.addProperty("effect", pe.getType().getKey().toString());
            dto.addProperty("amplifier", pe.getAmplifier());
            dto.addProperty("duration_ticks", pe.getDuration());
            dto.addProperty("ambient", pe.isAmbient());
            dto.addProperty("show_particles", pe.hasParticles());
            dto.addProperty("show_icon", pe.hasIcon());
            JsonObject req = new JsonObject();
            req.addProperty("op", "add_potion_effect");
            req.addProperty("eid", cp.getEntityId());
            req.add("effect", dto);
            NativeHost.call(req);
        } else if (!added && effectObj instanceof PotionEffectType pet) {
            JsonObject req = new JsonObject();
            req.addProperty("op", "remove_potion_effect");
            req.addProperty("eid", cp.getEntityId());
            req.addProperty("effect", pet.getKey().toString());
            NativeHost.call(req);
        }
    }

    @Override
    public void onPlayerClearPotions(Object playerObj) {
        if (!(playerObj instanceof CraftPlayer cp)) return;
        JsonObject req = new JsonObject();
        req.addProperty("op", "clear_potion_effects");
        req.addProperty("eid", cp.getEntityId());
        NativeHost.call(req);
    }

    public org.bukkit.entity.Entity resolveHostEntity(int hostEid) {
        if (players != null) {
            CraftPlayer cp = players.craftByEid(hostEid);
            if (cp != null) return cp;
        }
        Integer paperEid = hostToPaperEntityId.get(hostEid);
        if (paperEid == null || mcServer == null) return null;
        for (ServerLevel lvl : mcServer.getAllLevels()) {
            Entity e = lvl.getEntity(paperEid);
            if (e != null) {
                return e.getBukkitEntity();
            }
        }
        return null;
    }

    private Integer resolveHostEid(Entity entity) {
        if (entity == null) return null;
        if (entity instanceof ServerPlayer sp) {
            return (players != null && players.byEid(sp.getId()) != null) ? sp.getId() : null;
        }
        return paperToHostEntityId.get(entity.getId());
    }

    private String encodeEntityNetworkNbt(Entity entity) {
        if (entity == null || mcServer == null) return null;
        ByteBuf buf = Unpooled.buffer(128);
        try {
            TagValueOutput out = TagValueOutput.createWithContext(ProblemReporter.DISCARDING, mcServer.registryAccess());
            entity.saveWithoutId(out);
            CompoundTag tag = out.buildResult();
            FriendlyByteBuf.writeNbt(buf, tag);
            byte[] bytes = new byte[buf.readableBytes()];
            buf.readBytes(bytes);
            return java.util.Base64.getEncoder().encodeToString(bytes);
        } catch (Throwable t) {
            NativeHost.warn("encodeEntityNetworkNbt failed for " + entity.getType() + ": " + t);
            return null;
        } finally {
            buf.release();
        }
    }

    @Override
    public void onPlayerHideShowEntity(Object playerObj, Object entityObj, boolean hide) {
        if (!(playerObj instanceof CraftPlayer viewer) || !(entityObj instanceof CraftEntity target)) return;
        Integer targetHostEid = resolveHostEid(target.getHandle());
        int targetEid = targetHostEid != null ? targetHostEid : target.getEntityId();
        if (hide) {
            NativeHost.hideEntity(viewer.getEntityId(), targetEid);
        } else {
            NativeHost.showEntity(viewer.getEntityId(), targetEid);
        }
    }

    private Integer ensureBridgedNonPlayerEntity(Entity entity) {
        if (entity == null || entity instanceof ServerPlayer || passthrough == null) {
            return null;
        }
        int paperId = entity.getId();
        Integer existing = paperToHostEntityId.get(paperId);
        if (existing != null) {
            return existing;
        }

        String world = worldNameOf(entity.level());
        if (entity instanceof ItemEntity ie) {
            String stackB64 = passthrough.encodeNmsStack(ie.getItem());
            if (!stackB64.isEmpty()) {
                Integer hostEid = NativeHost.spawnItem(
                    world, ie.getX(), ie.getY(), ie.getZ(), stackB64, ie.pickupDelay
                );
                if (hostEid != null) {
                    paperToHostEntityId.put(paperId, hostEid);
                    hostToPaperEntityId.put(hostEid, paperId);
                    return hostEid;
                }
            }
            return null;
        }
        if (entity instanceof ExperienceOrb orb) {
            int val = orb.getValue();
            if (val > 0) {
                Integer hostEid = NativeHost.spawnXpOrb(world, orb.getX(), orb.getY(), orb.getZ(), val);
                if (hostEid != null) {
                    paperToHostEntityId.put(paperId, hostEid);
                    hostToPaperEntityId.put(hostEid, paperId);
                    return hostEid;
                }
            } else {
                pendingZeroXpOrbs.add(paperId);
            }
            return null;
        }
        String kind = BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType()).toString();
        String nbtB64 = encodeEntityNetworkNbt(entity);
        Integer hostEid = NativeHost.summonEntity(world, kind, entity.getX(), entity.getY(), entity.getZ(), nbtB64);
        if (hostEid != null) {
            paperToHostEntityId.put(paperId, hostEid);
            hostToPaperEntityId.put(hostEid, paperId);
            return hostEid;
        }
        return null;
    }

    @Override
    public void onEntityAdded(Object levelObj, Object entityObj) {
        if (!(levelObj instanceof ServerLevel) || !(entityObj instanceof Entity entity)) {
            return;
        }
        ensureBridgedNonPlayerEntity(entity);
    }

    @Override
    public void onExperienceOrbSetValue(Object craftOrbObj, int value) {
        if (!(craftOrbObj instanceof org.bukkit.craftbukkit.entity.CraftExperienceOrb craftOrb) || value <= 0) {
            return;
        }
        ExperienceOrb orb = craftOrb.getHandle();
        int paperId = orb.getId();
        if (pendingZeroXpOrbs.remove(paperId) && !paperToHostEntityId.containsKey(paperId)) {
            Integer hostEid = NativeHost.spawnXpOrb(worldNameOf(orb.level()), orb.getX(), orb.getY(), orb.getZ(), value);
            if (hostEid != null) {
                paperToHostEntityId.put(paperId, hostEid);
                hostToPaperEntityId.put(hostEid, paperId);
            }
        }
    }

    @Override
    public void onEntityRemoved(Object entityObj) {
        if (!(entityObj instanceof Entity entity) || entity instanceof ServerPlayer) return;
        int paperId = entity.getId();
        pendingZeroXpOrbs.remove(paperId);
        Integer hostEid = paperToHostEntityId.remove(paperId);
        if (hostEid != null) {
            hostToPaperEntityId.remove(hostEid);
            NativeHost.removeEntity(hostEid);
        }
    }

    @Override
    public void onEntityStartRiding(Object passengerObj, Object vehicleObj) {
        if (!(passengerObj instanceof Entity passenger) || !(vehicleObj instanceof Entity vehicle)) return;
        Integer passengerHostEid = resolveHostEid(passenger);
        if (passengerHostEid == null) return;
        Integer vehicleHostEid = resolveHostEid(vehicle);
        boolean freshlySummoned = false;
        if (vehicleHostEid == null && !(vehicle instanceof ServerPlayer)) {
            // Plugins like GSit may call startRiding() before ServerLevel.addEntity() completes
            // (or spawn seat entities via internal entity-manager paths); summon eagerly here.
            vehicleHostEid = ensureBridgedNonPlayerEntity(vehicle);
            freshlySummoned = vehicleHostEid != null;
        }
        if (vehicleHostEid == null) return;
        if (!(vehicle instanceof ServerPlayer)) {
            if (!freshlySummoned) {
                String nbtB64 = encodeEntityNetworkNbt(vehicle);
                if (nbtB64 != null) {
                    NativeHost.mergeEntityNbt(vehicleHostEid, nbtB64);
                }
            }
            NativeHost.teleportEntity(
                vehicleHostEid,
                worldNameOf(vehicle.level()),
                vehicle.getX(),
                vehicle.getY(),
                vehicle.getZ(),
                vehicle.getYRot(),
                vehicle.getXRot()
            );
        }
        NativeHost.mountEntity(passengerHostEid, vehicleHostEid);
    }

    @Override
    public Object onEntityBeforeRemoveVehicle(Object entityObj) {
        return (entityObj instanceof Entity e) ? e.getVehicle() : null;
    }

    @Override
    public void onEntityAfterRemoveVehicle(Object entityObj, Object prevVehicleObj) {
        if (!(entityObj instanceof Entity e)) return;
        if (e.getVehicle() != null) return;
        Integer hostEid = resolveHostEid(e);
        if (hostEid != null) {
            NativeHost.dismountEntity(hostEid);
        }
    }

    @Override
    public void onEntitySetPose(Object entityObj, Object poseObj) {
        if (!(poseObj instanceof Pose pose)) return;
        if (entityObj instanceof ServerPlayer sp) {
            if (players == null || players.byEid(sp.getId()) == null) return;
            String poseName = (pose == Pose.STANDING) ? null : pose.name().toLowerCase(Locale.ROOT);
            NativeHost.setForcedPose(sp.getId(), poseName);
            return;
        }
        if (entityObj instanceof Entity e) {
            Integer hostEid = resolveHostEid(e);
            if (hostEid == null) return;
            JsonObject req = new JsonObject();
            req.addProperty("op", "set_entity_flags");
            req.addProperty("eid", hostEid);
            req.addProperty("pose", pose.name().toLowerCase(Locale.ROOT));
            NativeHost.call(req);
        }
    }

    @Override
    public void onEntityCustomName(Object craftEntityObj) {
        if (!(craftEntityObj instanceof CraftEntity ce) || ce instanceof CraftPlayer) return;
        Integer hostEid = resolveHostEid(ce.getHandle());
        if (hostEid == null) return;
        Component name = ce.customName();
        JsonObject req = new JsonObject();
        req.addProperty("op", "set_entity_custom_name");
        req.addProperty("eid", hostEid);
        if (name != null) {
            req.addProperty("name_json", GsonComponentSerializer.gson().serialize(name));
        }
        req.addProperty("visible", ce.isCustomNameVisible());
        NativeHost.call(req);
    }

    @Override
    public void onEntityFlags(Object craftEntityObj) {
        if (!(craftEntityObj instanceof CraftEntity ce) || ce instanceof CraftPlayer) return;
        Integer hostEid = resolveHostEid(ce.getHandle());
        if (hostEid == null) return;
        JsonObject req = new JsonObject();
        req.addProperty("op", "set_entity_flags");
        req.addProperty("eid", hostEid);
        req.addProperty("invulnerable", ce.isInvulnerable());
        req.addProperty("gravity", ce.hasGravity());
        req.addProperty("silent", ce.isSilent());
        req.addProperty("glowing", ce.isGlowing());
        if (ce instanceof org.bukkit.craftbukkit.entity.CraftLivingEntity cle) {
            req.addProperty("ai", cle.hasAI());
            req.addProperty("collidable", cle.isCollidable());
        }
        NativeHost.call(req);
    }

    @Override
    public boolean onEntityTeleport(Object craftEntityObj, Object locObj) {
        if (!(craftEntityObj instanceof CraftEntity ce)
            || ce instanceof CraftPlayer
            || !(locObj instanceof Location loc)) {
            return false;
        }
        Integer hostEid = resolveHostEid(ce.getHandle());
        if (hostEid == null) return false;
        World targetWorld = loc.getWorld() != null ? loc.getWorld() : ce.getWorld();
        if (targetWorld != null && !DEFAULT_WORLDS.contains(targetWorld.getName().toLowerCase(Locale.ROOT))) {
            syncWorldToHost(targetWorld, false);
        }
        Entity handle = ce.getHandle();
        BridgeHooks.enterHostSync();
        try {
            handle.setPosRaw(loc.getX(), loc.getY(), loc.getZ());
            handle.setYRot(loc.getYaw());
            handle.setYHeadRot(loc.getYaw());
            handle.setXRot(loc.getPitch());
        } finally {
            BridgeHooks.exitHostSync();
        }
        JsonObject to = new JsonObject();
        to.addProperty("world", targetWorld != null ? targetWorld.getName() : "world");
        to.addProperty("x", loc.getX());
        to.addProperty("y", loc.getY());
        to.addProperty("z", loc.getZ());
        to.addProperty("yaw", loc.getYaw());
        to.addProperty("pitch", loc.getPitch());
        JsonObject req = new JsonObject();
        req.addProperty("op", "teleport_entity");
        req.addProperty("eid", hostEid);
        req.add("to", to);
        NativeHost.call(req);
        return true;
    }

    @Override
    public void onMobSetTarget(Object craftMobObj, Object targetObj) {
        if (!(craftMobObj instanceof org.bukkit.craftbukkit.entity.CraftMob cm)) return;
        Integer mobEid = resolveHostEid(cm.getHandle());
        if (mobEid == null) return;
        JsonObject req = new JsonObject();
        req.addProperty("op", "set_mob_target");
        req.addProperty("mob_eid", mobEid);
        if (targetObj instanceof CraftEntity target) {
            Integer targetEid = resolveHostEid(target.getHandle());
            req.addProperty("target_eid", targetEid != null ? targetEid : target.getEntityId());
        }
        NativeHost.call(req);
    }

    @Override
    public void onTameableSetOwner(Object craftTameableObj, Object ownerObj) {
        if (!(craftTameableObj instanceof org.bukkit.craftbukkit.entity.CraftTameableAnimal cta)
            || !(ownerObj instanceof CraftPlayer owner)) {
            return;
        }
        Integer mobEid = resolveHostEid(cta.getHandle());
        if (mobEid == null) return;
        JsonObject req = new JsonObject();
        req.addProperty("op", "tame_entity");
        req.addProperty("mob_eid", mobEid);
        req.addProperty("owner_eid", owner.getEntityId());
        NativeHost.call(req);
    }

    @Override
    public void onAttributeModified(Object attributeMapObj, Object attributeInstanceObj) {
        if (players == null
            || !(attributeMapObj instanceof net.minecraft.world.entity.ai.attributes.AttributeMap map)
            || !(attributeInstanceObj instanceof net.minecraft.world.entity.ai.attributes.AttributeInstance inst)) {
            return;
        }
        ServerPlayer owner = null;
        for (ServerPlayer sp : players.all()) {
            if (sp.getAttributes() == map) {
                owner = sp;
                break;
            }
        }
        if (owner == null) return;
        String attrName = inst.getAttribute().getRegisteredName();
        if (attrName == null || attrName.isEmpty() || "[unregistered]".equals(attrName)) return;
        JsonObject req = new JsonObject();
        req.addProperty("op", "set_attribute");
        req.addProperty("eid", owner.getId());
        req.addProperty("attribute", attrName);
        req.addProperty("base_value", inst.getBaseValue());
        NativeHost.call(req);
    }

    @Override
    public void onWorldBorderSync(Object borderObj) {
        if (!(borderObj instanceof WorldBorder wb)) return;
        World w = wb.getWorld();
        if (w == null) return;
        Location c = wb.getCenter();
        double cx = c.getX();
        double cz = c.getZ();
        double size = wb.getSize();
        double dmg = wb.getDamageAmount();
        double buf = wb.getDamageBuffer();
        int warnDist = wb.getWarningDistance();
        int warnTicks = wb.getWarningTimeTicks();
        String sig = cx + "|" + cz + "|" + size + "|" + dmg + "|" + buf + "|" + warnDist + "|" + warnTicks;
        if (sig.equals(lastBorderSignature.put(w.getName(), sig))) {
            return;
        }
        JsonObject dto = new JsonObject();
        dto.addProperty("center_x", cx);
        dto.addProperty("center_z", cz);
        dto.addProperty("size", size);
        dto.addProperty("damage_amount", dmg);
        dto.addProperty("damage_buffer", buf);
        dto.addProperty("warning_distance", warnDist);
        dto.addProperty("warning_time_ticks", warnTicks);
        JsonObject req = new JsonObject();
        req.addProperty("op", "set_world_border");
        req.addProperty("world", w.getName());
        req.add("border", dto);
        NativeHost.call(req);
    }

    @Override
    public void onWorldBorderLerp(Object borderObj, double targetSize, long ticks) {
        if (!(borderObj instanceof WorldBorder wb)) return;
        World w = wb.getWorld();
        if (w == null) return;
        lastBorderSignature.remove(w.getName());
        long seconds = Math.max(0L, ticks / 20L);
        JsonObject req = new JsonObject();
        req.addProperty("op", "move_world_border");
        req.addProperty("world", w.getName());
        req.addProperty("target_size", targetSize);
        req.addProperty("seconds", seconds);
        req.addProperty("damage_buffer", wb.getDamageBuffer());
        NativeHost.call(req);
    }

    @Override
    public void onAddRecipe(Object recipeObj) {
        if (!(recipeObj instanceof Recipe recipe) || passthrough == null) return;
        if (recipe instanceof ShapedRecipe sr) {
            String id = sr.getKey().toString();
            if (registeredCustomRecipes.contains(id)) {
                NativeHost.removeRecipe(id);
            }
            String[] shape = sr.getShape();
            if (shape.length == 0 || shape[0].isEmpty()) return;
            int height = shape.length;
            int width = shape[0].length();
            Map<Character, RecipeChoice> choices = sr.getChoiceMap();
            JsonArray ingredients = new JsonArray();
            for (String row : shape) {
                for (int c = 0; c < width; c++) {
                    char ch = c < row.length() ? row.charAt(c) : ' ';
                    ingredients.add(recipeChoiceToDto(choices.get(ch)));
                }
            }
            JsonObject req = new JsonObject();
            req.addProperty("op", "add_shaped_recipe");
            req.addProperty("id", id);
            req.addProperty("width", width);
            req.addProperty("height", height);
            req.add("ingredients", ingredients);
            req.addProperty("result_b64", passthrough.encodeBukkitStack(sr.getResult()));
            NativeHost.call(req);
            registeredCustomRecipes.add(id);
        } else if (recipe instanceof ShapelessRecipe sl) {
            String id = sl.getKey().toString();
            if (registeredCustomRecipes.contains(id)) {
                NativeHost.removeRecipe(id);
            }
            JsonArray ingredients = new JsonArray();
            for (RecipeChoice choice : sl.getChoiceList()) {
                ingredients.add(recipeChoiceToDto(choice));
            }
            JsonObject req = new JsonObject();
            req.addProperty("op", "add_shapeless_recipe");
            req.addProperty("id", id);
            req.add("ingredients", ingredients);
            req.addProperty("result_b64", passthrough.encodeBukkitStack(sl.getResult()));
            NativeHost.call(req);
            registeredCustomRecipes.add(id);
        }
    }

    private static JsonObject recipeChoiceToDto(RecipeChoice choice) {
        JsonObject dto = new JsonObject();
        JsonArray items = new JsonArray();
        if (choice instanceof RecipeChoice.MaterialChoice mc) {
            for (var mat : mc.getChoices()) {
                items.add(mat.getKey().toString());
            }
        } else if (choice instanceof RecipeChoice.ExactChoice ec) {
            for (var st : ec.getChoices()) {
                items.add(st.getType().getKey().toString());
            }
        }
        dto.add("items", items);
        return dto;
    }

    @Override
    public void onRemoveRecipe(Object keyObj) {
        if (!(keyObj instanceof NamespacedKey key)) return;
        String id = key.toString();
        registeredCustomRecipes.remove(id);
        NativeHost.removeRecipe(id);
    }

    @Override
    public void onRemoveRecipes(Object keysIterable) {
        if (!(keysIterable instanceof Iterable<?> it)) return;
        for (Object k : it) {
            if (k instanceof NamespacedKey nk) {
                onRemoveRecipe(nk);
            }
        }
    }

    @Override
    public void onClearRecipes() {
        for (String id : new ArrayList<>(registeredCustomRecipes)) {
            registeredCustomRecipes.remove(id);
            NativeHost.removeRecipe(id);
        }
    }

    @Override
    public void onCreateWorld(Object creatorObj, Object createdObj) {
        if (!(createdObj instanceof World w)) return;
        boolean explicitVoid = creatorObj instanceof WorldCreator wc && wc.generator() != null;
        syncWorldToHost(w, explicitVoid);
    }

    @Override
    public void onUnloadWorld(Object worldObj) {
        if (!(worldObj instanceof World w)) return;
        syncedCustomWorlds.remove(w.getName().toLowerCase(Locale.ROOT));
        JsonObject req = new JsonObject();
        req.addProperty("op", "unload_level");
        req.addProperty("world", w.getName());
        NativeHost.call(req);
    }

    private static String worldNameOf(Level lvl) {
        if (lvl instanceof ServerLevel sl) {
            return sl.getWorld().getName();
        }
        return lvl.dimension().identifier().getPath();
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

    private static Method findMethod(Class<?> cls, String name, Class<?>... paramTypes) {
        Class<?> c = cls;
        while (c != null) {
            try {
                return c.getDeclaredMethod(name, paramTypes);
            } catch (NoSuchMethodException ignored) {
                c = c.getSuperclass();
            }
        }
        return null;
    }

    /**
     * Thread-safe capture buffer fed by {@code BridgeAgent.ConsoleMessageAdvice} on Paper's
     * {@code TerminalConsoleCommandSender.sendMessage(Component)} and {@code MinecraftServer.sendSystemMessage},
     * supporting both synchronous and asynchronous console command replies.
     */
    private static final class ConsoleCaptureBuffer {
        private final Object lock = new Object();
        private final StringBuilder buf = new StringBuilder();
        private long lastWriteMs = 0L;

        void appendRaw(String raw) {
            if (raw == null || raw.isEmpty()) return;
            appendPlain(stripLegacyColors(raw));
        }

        void appendPlain(String plain) {
            if (plain == null || plain.isEmpty()) return;
            synchronized (lock) {
                if (!buf.isEmpty()) buf.append('\n');
                buf.append(plain);
                lastWriteMs = System.currentTimeMillis();
                lock.notifyAll();
            }
        }

        boolean isEmpty() {
            synchronized (lock) {
                return buf.isEmpty();
            }
        }

        String getText() {
            synchronized (lock) {
                return buf.toString();
            }
        }

        void awaitAsyncOutput(long initialTimeoutMs, long settleQuietMs, long maxTotalMs) {
            long start = System.currentTimeMillis();
            long deadline = start + maxTotalMs;
            synchronized (lock) {
                // Phase 1: wait for first async line up to initialTimeoutMs.
                long firstDeadline = Math.min(deadline, start + initialTimeoutMs);
                while (buf.isEmpty()) {
                    long rem = firstDeadline - System.currentTimeMillis();
                    if (rem <= 0) return;
                    try {
                        lock.wait(rem);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
                // Phase 2: coalesce remaining lines from multi-line async responses.
                while (true) {
                    long now = System.currentTimeMillis();
                    long quietRem = (lastWriteMs + settleQuietMs) - now;
                    long totalRem = deadline - now;
                    long waitMs = Math.min(quietRem, totalRem);
                    if (waitMs <= 0) return;
                    try {
                        lock.wait(waitMs);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
            }
        }

        private static String stripLegacyColors(String s) {
            StringBuilder out = new StringBuilder(s.length());
            int len = s.length();
            for (int i = 0; i < len; i++) {
                char c = s.charAt(i);
                if (c == '\u00A7' && i + 1 < len) {
                    i++;
                    continue;
                }
                out.append(c);
            }
            return out.toString();
        }
    }
}
