package com.pixelmc.pixelmcmanager.bridge;

import static com.pixelmc.pixelmcmanager.api.ManagerBridgeApi.JSON;

import com.google.gson.*;
import com.pixelmc.pixelmcmanager.PixelMCManager;
import com.pixelmc.pixelmcmanager.api.ManagerBridgeApi;
import com.pixelmc.pixelmcmanager.api.PlayerHubApi;
import com.pixelmc.pixelmcmanager.api.PlayerHubUpdatesApi;
import com.pixelmc.pixelmcmanager.config.*;
import com.pixelmc.pixelmcmanager.maintenance.*;
import com.pixelmc.pixelmcmanager.restart.IdleRestartScheduler;
import com.pixelmc.pixelmcmanager.stats.*;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.*;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraftforge.common.util.FakePlayer;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.server.*;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.loading.FMLPaths;

import java.lang.management.*;
import java.net.*;
import java.net.http.*;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** Sampling is on the game thread; all HTTP, journal and disk work is on bounded daemon workers. */
public final class BridgeAgent {
    private final PlayerStatsStore stats;
    private MobileConsole mobileConsole = new MobileConsole();
    private final Map<UUID, String> mobileNames = new HashMap<>();
    private volatile long mobileHoldUntil;
    private volatile String mobileLease = "";
    private final WelcomeConfigManager config;
    private final MaintenanceScheduler maintenance;
    private final StopServerScheduler stop;
    private final IdleRestartScheduler restart;
    private volatile BridgeConfig bridge;
    private volatile PlayerHubScope playerHubScope;
    private volatile int platformStorage;
    private volatile int playerHubCapability;
    private volatile int communityCapability;
    private volatile int settlementCapability;
    private volatile int duoCapability;
    private volatile int newyearCapability;
    private volatile boolean newyearAvailable;
    private volatile int landmarksCapability;
    private volatile int rankingsPlusCapability;
    private volatile int chronicleCapability;
    private volatile String communityRevision = "";
    private volatile String duoRevision = "";
    private volatile String newyearRevision = "";
    private volatile String landmarksRevision = "";
    private volatile String rankingsPlusRevision = "";
    private volatile String chronicleRevision = "";
    private volatile String playerHubRevision = "";
    private volatile String whitelistRevision = "";
    private volatile com.pixelmc.pixelmcmanager.whitelist.WhitelistGate whitelistGate;
    private final ConcurrentLinkedQueue<JsonObject> blockedWhitelistQueue =
            new ConcurrentLinkedQueue<>();
    private static final long ONLINE_RANKING_BROADCAST_INTERVAL_NS = 15_000_000_000L;
    private final Map<String, String> rankingsTokens = new HashMap<>();
    private long lastOnlineRankingNotifyNs;
    private boolean onlineRankingNotifyPending;
    private volatile int rankingsCapability;

    private record RankingRead(
            UUID player,
            Long session,
            long generation,
            JsonObject data,
            CompletableFuture<String> future) {}

    private final ArrayDeque<RankingRead> rankingReads = new ArrayDeque<>();
    private boolean rankingDrainScheduled;
    private final com.pixelmc.pixelmcmanager.compat.FoodBookCompat foodBook =
            new com.pixelmc.pixelmcmanager.compat.FoodBookCompat(this::admitted);
    private final com.pixelmc.pixelmcmanager.compat.StarcatcherCompat starcatcher =
            new com.pixelmc.pixelmcmanager.compat.StarcatcherCompat(this::admitted);
    private final com.pixelmc.pixelmcmanager.compat.ShareABiteCompat shareABite =
            new com.pixelmc.pixelmcmanager.compat.ShareABiteCompat();
    private final ChronicleConfigManager chronicleConfig =
            new ChronicleConfigManager(PixelMCManager.LOGGER);
    private final com.pixelmc.pixelmcmanager.compat.FtbQuestsChronicleCompat chronicleCompat =
            new com.pixelmc.pixelmcmanager.compat.FtbQuestsChronicleCompat(
                    this::admitted, chronicleConfig);

    public com.pixelmc.pixelmcmanager.compat.FoodBookCompat foodBook() {
        return foodBook;
    }

    public com.pixelmc.pixelmcmanager.compat.StarcatcherCompat starcatcher() {
        return starcatcher;
    }

    private volatile MinecraftServer server;
    private volatile ScheduledExecutorService io = telemetryWorker();
    private volatile ThreadPoolExecutor rpc = rpcWorker();
    private volatile ExecutorService disk = diskWorker();
    private final HttpClient http =
            HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(2))
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .build();
    private final ArrayBlockingQueue<JsonObject> frames = new ArrayBlockingQueue<>(64);
    private final Map<String, Set<net.minecraft.world.level.ChunkPos>> loadedChunks =
            new ConcurrentHashMap<>();
    private long lostFrames;
    private final ArrayDeque<JsonObject> collections = new ArrayDeque<>();
    private final Map<String, Long> gcIds = new HashMap<>();
    private final AtomicReference<TelemetryFrame> latest = new AtomicReference<>();
    private final TelemetryFrame.Writer telemetry = new TelemetryFrame.Writer();
    private final ConcurrentLinkedQueue<JsonObject> loginQueue = new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<JsonObject> ackQueue = new ConcurrentLinkedQueue<>();
    private final Set<UUID> admitted = ConcurrentHashMap.newKeySet();
    private final Map<UUID, Long> sessions = new ConcurrentHashMap<>();
    private final Set<String> executing = ConcurrentHashMap.newKeySet();
    private final Map<String, JsonObject> completed = new ConcurrentHashMap<>();
    private final Map<String, Long> levelStarts = new HashMap<>();
    private final Map<String, ArrayDeque<Double>> dimensionSamples = new HashMap<>();
    private final Map<String, double[]> levelTimings = new HashMap<>();
    private final List<JsonObject> ticks = new ArrayList<>();
    private final ArrayDeque<JsonObject> pendingLogins = new ArrayDeque<>();
    private TelemetrySpool spool;
    private volatile Map<String, JsonObject> storage = Map.of();
    private volatile long saveBytes = -1, storageAt;
    private volatile String status = "disabled", url = "", archive = "", world = "";
    private String run = UUID.randomUUID().toString();
    private Path folder;
    private long startedAt,
            tickStart,
            tickIndex,
            lastSampleNano,
            lastSampleTick,
            nextDisk,
            seq,
            lastStatsSync;
    private double tickSum;
    private int tickCount;
    private JsonObject inflight;
    private boolean journalDirty, needHello = true;
    private volatile boolean stopping;
    private volatile long runtimeGeneration;
    private volatile boolean finalized;

    private static java.util.concurrent.ThreadFactory worker(String name) {
        return task -> {
            Thread t = new Thread(task, name);
            t.setDaemon(true);
            t.setPriority(Thread.MIN_PRIORITY);
            return t;
        };
    }

    /** Re-entering another save in the same JVM must start a fresh bridge generation. */
    synchronized void prepareRuntime() {
        if (io.isShutdown() || rpc.isShutdown() || disk.isShutdown()) {
            if (!awaitWorkers(1000))
                throw new IllegalStateException("Previous Manager bridge workers have not stopped");
            io = telemetryWorker();
            rpc = rpcWorker();
            disk = diskWorker();
        } else if (startedAt != 0 && !stopping)
            throw new IllegalStateException("Manager bridge runtime is already active");
        stopping = false;
        finalized = false;
        bridge = null;
        platformStorage = 0;
        playerHubScope = null;
        playerHubCapability = 0;
        playerHubRevision = "";
        communityCapability = 0;
        settlementCapability = 0;
        duoCapability = 0;
        newyearCapability = 0;
        newyearAvailable = false;
        landmarksCapability = 0;
        rankingsPlusCapability = 0;
        chronicleCapability = 0;
        communityRevision = "";
        duoRevision = "";
        newyearRevision = "";
        landmarksRevision = "";
        rankingsPlusRevision = "";
        chronicleRevision = "";
        whitelistRevision = "";
        blockedWhitelistQueue.clear();
        clearRankingReads();
        rankingsTokens.clear();
        lastOnlineRankingNotifyNs = 0;
        onlineRankingNotifyPending = false;
        rankingsCapability = 0;
        foodBook.clear();
        starcatcher.clear();
        shareABite.clear();
        chronicleCompat.clear();
        run = UUID.randomUUID().toString();
        status = "disabled";
        url = "";
        archive = "";
        world = "";
        server = null;
        folder = null;
        startedAt =
                tickStart =
                        tickIndex =
                                lastSampleNano =
                                        lastSampleTick = nextDisk = seq = lastStatsSync = 0;
        tickSum = 0;
        tickCount = 0;
        lostFrames = 0;
        saveBytes = -1;
        storageAt = 0;
        storage = Map.of();
        frames.clear();
        loadedChunks.clear();
        collections.clear();
        gcIds.clear();
        latest.set(null);
        telemetry.hello(new JsonObject());
        loginQueue.clear();
        ackQueue.clear();
        admitted.clear();
        sessions.clear();
        executing.clear();
        completed.clear();
        levelStarts.clear();
        dimensionSamples.clear();
        levelTimings.clear();
        ticks.clear();
        pendingLogins.clear();
        spool = null;
        inflight = null;
        current = null;
        freshPending = false;
        journalDirty = false;
        needHello = true;
        runtimeGeneration++;
        mobileConsole = new MobileConsole();
        mobileNames.clear();
        mobileHoldUntil = 0;
        mobileLease = "";
    }

    private static ScheduledExecutorService telemetryWorker() {
        return Executors.newSingleThreadScheduledExecutor(worker("Manager-Telemetry"));
    }

    private static ThreadPoolExecutor rpcWorker() {
        return new ThreadPoolExecutor(
                1,
                1,
                30,
                TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(64),
                worker("Manager-Extension"),
                new ThreadPoolExecutor.AbortPolicy());
    }

    private static ExecutorService diskWorker() {
        return Executors.newSingleThreadExecutor(worker("Manager-Disk"));
    }

    private boolean awaitWorkers(long millis) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);
        try {
            for (ExecutorService executor : List.of(io, rpc, disk))
                if (!executor.awaitTermination(
                        Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS))
                    return false;
            return true;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private boolean startRuntime() {
        try {
            prepareRuntime();
            return true;
        } catch (IllegalStateException unavailable) {
            PixelMCManager.LOGGER.error(
                    "Manager bridge runtime cannot be reused yet; gameplay continues", unavailable);
            return false;
        }
    }

    boolean runtimeCurrent(long generation) {
        return !stopping && runtimeGeneration == generation;
    }

    void stopWorkers() {
        stopping = true;
        clearRankingReads();
        io.shutdownNow();
        rpc.shutdownNow();
        disk.shutdownNow();
        if (!awaitWorkers(1000))
            PixelMCManager.LOGGER.warn(
                    "Manager bridge workers are still closing; next runtime will wait before"
                            + " reuse");
    }

    public BridgeAgent(
            PlayerStatsStore stats,
            WelcomeConfigManager config,
            MaintenanceScheduler maintenance,
            StopServerScheduler stop,
            IdleRestartScheduler restart) {
        this.stats = stats;
        this.config = config;
        this.maintenance = maintenance;
        this.stop = stop;
        this.restart = restart;
    }

    public static boolean fake(ServerPlayer p) {
        if (p instanceof FakePlayer) return true;
        for (Class<?> type = p.getClass(); type != null; type = type.getSuperclass())
            if (Set.of(
                            "dev.dubhe.curtain.features.player.patches.EntityPlayerMPFake",
                            "carpet.patches.EntityPlayerMPFake")
                    .contains(type.getName())) return true;
        return false;
    }

    public boolean admitted(UUID id) {
        return admitted.contains(id);
    }

    public String publicUrl() {
        return url;
    }

    public void attachWhitelistGate(com.pixelmc.pixelmcmanager.whitelist.WhitelistGate gate) {
        this.whitelistGate = gate;
        if (gate != null) {
            gate.setBlockedReporter(this::enqueueWhitelistBlocked);
        }
    }

    private void enqueueWhitelistBlocked(JsonObject entry) {
        if (entry == null) return;
        while (blockedWhitelistQueue.size() >= 64) {
            blockedWhitelistQueue.poll();
        }
        blockedWhitelistQueue.add(entry);
    }

    private void syncWhitelist(JsonObject response) {
        if (response == null) return;
        if (response.has("whitelistSync") && response.get("whitelistSync").isJsonObject()) {
            JsonObject sync = response.getAsJsonObject("whitelistSync");
            com.pixelmc.pixelmcmanager.whitelist.WhitelistGate gate = this.whitelistGate;
            if (gate != null) {
                MinecraftServer currentServer = this.server;
                Path serverDir =
                        currentServer != null ? currentServer.getServerDirectory().toPath() : null;
                gate.applySync(sync, serverDir, disk);
            }
            if (sync.has("revision") && sync.get("revision").isJsonPrimitive()) {
                whitelistRevision = sync.get("revision").getAsString();
            } else if (response.has("whitelistRevision")
                    && response.get("whitelistRevision").isJsonPrimitive()) {
                whitelistRevision = response.get("whitelistRevision").getAsString();
            }
        } else if (response.has("whitelistRevision")
                && response.get("whitelistRevision").isJsonPrimitive()) {
            whitelistRevision = response.get("whitelistRevision").getAsString();
        }
    }

    public net.minecraft.network.chat.Component checkMobileJoinRejection() {
        if (System.currentTimeMillis() >= mobileHoldUntil) return null;
        return net.minecraft.network.chat.Component.literal("服务器正在执行启停操作，请稍后重连。");
    }

    public boolean rejectMobileJoin(ServerPlayer player) {
        net.minecraft.network.chat.Component rejection = checkMobileJoinRejection();
        if (rejection == null) return false;
        player.connection.disconnect(rejection);
        return true;
    }

    public void mobileChat(ServerPlayer player, String message) {
        if (admitted(player.getUUID()))
            mobileConsole.add("chat", player.getScoreboardName() + "：" + message);
    }

    @SubscribeEvent(priority = net.minecraftforge.eventbus.api.EventPriority.LOWEST)
    public void mobileChat(net.minecraftforge.event.ServerChatEvent event) {
        mobileChat(event.getPlayer(), event.getMessage().getString());
    }

    public void login(ServerPlayer player, long at) {
        if (fake(player)) return;
        mobileNames.put(player.getUUID(), player.getGameProfile().getName());
        mobileConsole.add("join", player.getGameProfile().getName() + " 加入了服务器");
        admitted.add(player.getUUID());
        sessions.put(player.getUUID(), at);
        foodBook.login(player);
        starcatcher.login(player);
        if (bridge != null && !bridge.enabled) return;
        JsonObject event = new JsonObject();
        String eventId = UUID.randomUUID().toString();
        event.addProperty("id", eventId);
        event.addProperty("sessionId", eventId);
        event.addProperty("uuid", player.getUUID().toString());
        event.addProperty("name", player.getGameProfile().getName());
        event.addProperty("at", at);
        loginQueue.add(event);
    }

    public void logout(UUID id) {
        String name = mobileNames.remove(id);
        if (name != null) mobileConsole.add("leave", name + " 离开了服务器");
        admitted.remove(id);
        sessions.remove(id);
        PlayerHubApi.logout(id);
        PlayerHubUpdatesApi.logout(id);
        com.pixelmc.pixelmcmanager.api.PlayerHubCommunityApi.logout(id);
        com.pixelmc.pixelmcmanager.api.PlayerHubSettlementApi.logout(id);
        com.pixelmc.pixelmcmanager.api.PlayerHubDuoApi.logout(id);
        com.pixelmc.pixelmcmanager.api.PlayerHubNewYearApi.logout(id);
        com.pixelmc.pixelmcmanager.api.PlayerHubLandmarkApi.logout(id);
        com.pixelmc.pixelmcmanager.api.PlayerHubRankingsApi.logout(id);
        com.pixelmc.pixelmcmanager.api.PlayerHubRankingsPlusApi.logout(id);
        com.pixelmc.pixelmcmanager.api.PlayerHubChronicleApi.logout(id);
        chronicleCompat.logout(id);
        foodBook.logout(id);
        starcatcher.logout(id);
    }

    @SubscribeEvent
    public void started(ServerStartedEvent event) {
        if (!startRuntime()) return;
        server = event.getServer();
        foodBook.start(server);
        starcatcher.start(server);
        shareABite.start(server);
        chronicleConfig.loadOrCreate(FMLPaths.CONFIGDIR.get());
        chronicleCompat.start(server);
        startedAt = System.currentTimeMillis();
        lastSampleNano = System.nanoTime();
        folder = server.getWorldPath(LevelResource.ROOT).resolve("pixelmcmanager/bridge");
        ManagerBridgeApi.attach(this);
        com.pixelmc.pixelmcmanager.api.PlayerHubRankingsApi.attach(
                stats,
                id -> !stopping && admitted(id),
                () -> platformStorage == 1 && rankingsCapability == 1);
        PlayerHubUpdatesApi.attach(
                stats,
                id -> !stopping && admitted(id),
                () -> platformStorage == 1 && playerHubCapability == 1);
        com.pixelmc.pixelmcmanager.api.PlayerHubCommunityApi.attach(
                stats,
                id -> !stopping && admitted(id),
                () -> platformStorage == 1 && communityCapability == 1);
        com.pixelmc.pixelmcmanager.api.PlayerHubSettlementApi.attach(
                stats,
                id -> !stopping && admitted(id),
                () -> platformStorage == 1 && settlementCapability == 1);
        com.pixelmc.pixelmcmanager.api.PlayerHubDuoApi.attach(
                stats,
                id -> !stopping && admitted(id),
                () -> platformStorage == 1 && duoCapability == 1,
                () -> Set.copyOf(admitted));
        com.pixelmc.pixelmcmanager.api.PlayerHubNewYearApi.attach(
                stats,
                id -> !stopping && admitted(id),
                () -> platformStorage == 1 && newyearCapability == 1,
                () -> newyearAvailable);
        com.pixelmc.pixelmcmanager.api.PlayerHubLandmarkApi.attach(
                stats,
                id -> !stopping && admitted(id),
                () -> platformStorage == 1 && landmarksCapability == 1);
        com.pixelmc.pixelmcmanager.api.PlayerHubRankingsPlusApi.attach(
                stats,
                id -> !stopping && admitted(id),
                () -> platformStorage == 1 && rankingsPlusCapability == 1);
        com.pixelmc.pixelmcmanager.api.PlayerHubRankingsPlusApi.winScope(
                () -> {
                    BridgeConfig cfg = bridge;
                    return cfg != null && cfg.enabled ? cfg.instanceId : "";
                });
        com.pixelmc.pixelmcmanager.api.PlayerHubChronicleApi.attach(
                stats,
                id -> !stopping && admitted(id),
                () -> platformStorage == 1 && chronicleCapability == 1);
        PlayerHubApi.attach(
                stats,
                id -> !stopping && admitted(id),
                () -> {
                    PlayerHubScope scope = playerHubScope;
                    return scope == null ? null : scope.snapshot();
                });
        io.execute(
                () -> {
                    try {
                        Path configDirectory = FMLPaths.CONFIGDIR.get();
                        bridge =
                                BridgeConfig.load(
                                        configDirectory.resolve("pixelmcmanager-bridge.json"));
                        if (bridge.enabled) {
                            Files.createDirectories(folder);
                            Path identity = folder.resolve("world-id.txt");
                            world =
                                    Files.exists(identity)
                                            ? UUID.fromString(Files.readString(identity).strip())
                                                    .toString()
                                            : UUID.randomUUID().toString();
                            if (!Files.exists(identity)) atomic(identity, world);
                        }
                        try {
                            playerHubScope = PlayerHubScope.open(configDirectory, folder);
                            playerHubScope.managed(bridge.enabled);
                            if (world.isEmpty()) world = playerHubScope.worldId();
                        } catch (Exception scopeFailure) {
                            PixelMCManager.LOGGER.warn(
                                    "Manager player scope is unavailable: {}",
                                    scopeFailure.getClass().getSimpleName());
                        }
                        if (!bridge.enabled) return;
                        url = bridge.publicUrl;
                        Path journal = folder.resolve("pending-logins.json");
                        if (Files.exists(journal)) {
                            JsonArray values =
                                    JsonParser.parseString(Files.readString(journal))
                                            .getAsJsonArray();
                            if (values.size() > 100000)
                                throw new IllegalStateException(
                                        "Login journal limit exceeded; retain it and inspect"
                                                + " manually");
                            values.forEach(v -> pendingLogins.add(v.getAsJsonObject()));
                        }
                        spool = new TelemetrySpool(folder.resolve("telemetry"), run);
                        status = "connecting";
                        io.scheduleWithFixedDelay(this::pump, 0, 1, TimeUnit.SECONDS);
                    } catch (Exception error) {
                        status = "configuration-error";
                        PixelMCManager.LOGGER.error(
                                "Manager bridge unavailable; gameplay continues", error);
                    }
                });
    }

    @SubscribeEvent
    public void chunkLoaded(net.minecraftforge.event.level.ChunkEvent.Load event) {
        if (event.getLevel() instanceof ServerLevel level)
            loadedChunks
                    .computeIfAbsent(
                            level.dimension().location().toString(),
                            k -> ConcurrentHashMap.newKeySet())
                    .add(event.getChunk().getPos());
    }

    @SubscribeEvent
    public void chunkUnloaded(net.minecraftforge.event.level.ChunkEvent.Unload event) {
        if (event.getLevel() instanceof ServerLevel level) {
            var set = loadedChunks.get(level.dimension().location().toString());
            if (set != null) set.remove(event.getChunk().getPos());
        }
    }

    private int strong(ServerLevel level) {
        int n = 0;
        for (var pos : loadedChunks.getOrDefault(level.dimension().location().toString(), Set.of()))
            if (level.isPositionEntityTicking(
                    new net.minecraft.core.BlockPos(pos.x << 4, 0, pos.z << 4))) n++;
        return n;
    }

    private int entities(ServerLevel level) {
        int n = 0;
        for (var ignored : level.getAllEntities()) n++;
        return n;
    }

    private void collectGc(JsonObject snapshot) {
        for (var bean : ManagementFactory.getGarbageCollectorMXBeans())
            if (bean instanceof com.sun.management.GarbageCollectorMXBean gc) {
                var last = gc.getLastGcInfo();
                if (last != null && gcIds.getOrDefault(gc.getName(), -1L) != last.getId()) {
                    gcIds.put(gc.getName(), last.getId());
                    long before = 0, after = 0;
                    for (var name : ManagementFactory.getMemoryPoolMXBeans())
                        if (name.getType() == MemoryType.HEAP) {
                            var b = last.getMemoryUsageBeforeGc().get(name.getName());
                            var a = last.getMemoryUsageAfterGc().get(name.getName());
                            if (b != null) before += b.getUsed();
                            if (a != null) after += a.getUsed();
                        }
                    JsonObject item = new JsonObject();
                    item.addProperty(
                            "at",
                            ManagementFactory.getRuntimeMXBean().getStartTime()
                                    + last.getEndTime());
                    item.addProperty("before", before / 1073741824d);
                    item.addProperty("after", after / 1073741824d);
                    item.addProperty("duration", last.getDuration());
                    collections.add(item);
                    while (collections.size() > 128) collections.remove();
                }
            }
        snapshot.add("collections", JSON.toJsonTree(collections));
    }

    @SubscribeEvent(priority = net.minecraftforge.eventbus.api.EventPriority.HIGHEST)
    public void beginLevel(TickEvent.LevelTickEvent event) {
        if (event.phase == TickEvent.Phase.START) levelTick(event);
    }

    @SubscribeEvent(priority = net.minecraftforge.eventbus.api.EventPriority.LOWEST)
    public void endLevel(TickEvent.LevelTickEvent event) {
        if (event.phase == TickEvent.Phase.END) levelTick(event);
    }

    private void levelTick(TickEvent.LevelTickEvent event) {
        if (event.side.isClient() || bridge == null || !bridge.enabled) return;
        String key = event.level.dimension().location().toString();
        if (event.phase == TickEvent.Phase.START) levelStarts.put(key, System.nanoTime());
        else {
            Long begin = levelStarts.remove(key);
            if (begin != null) {
                double[] sum = levelTimings.computeIfAbsent(key, k -> new double[2]);
                sum[0] += (System.nanoTime() - begin) / 1e6;
                sum[1]++;
            }
        }
    }

    @SubscribeEvent(priority = net.minecraftforge.eventbus.api.EventPriority.HIGHEST)
    public void beginTick(TickEvent.ServerTickEvent event) {
        if (event.phase == TickEvent.Phase.START) tick(event);
    }

    @SubscribeEvent(priority = net.minecraftforge.eventbus.api.EventPriority.LOWEST)
    public void endTick(TickEvent.ServerTickEvent event) {
        if (event.phase == TickEvent.Phase.END) tick(event);
    }

    private void tick(TickEvent.ServerTickEvent event) {
        if (stopping || bridge == null || !bridge.enabled) return;
        long nano = System.nanoTime();
        if (event.phase == TickEvent.Phase.START) {
            tickStart = nano;
            return;
        }
        if (tickStart == 0) return;
        double ms = (nano - tickStart) / 1e6;
        tickSum += ms;
        tickCount++;
        tickIndex++;
        chronicleCompat.tick(tickIndex, chronicleRevision);
        if (ms > 50) {
            JsonObject t = new JsonObject();
            t.addProperty("at", System.currentTimeMillis());
            t.addProperty("duration", ms);
            t.addProperty("tickIndex", tickIndex);
            if (ticks.size() < 512) ticks.add(t);
        }
        if (nano - lastSampleNano >= 1_000_000_000L) {
            double tps = Math.min(20, (tickIndex - lastSampleTick) * 1e9 / (nano - lastSampleNano));
            capture(false, tps, tickCount == 0 ? 0 : tickSum / tickCount);
            lastSampleTick = tickIndex;
            lastSampleNano = nano;
            tickSum = 0;
            tickCount = 0;
            levelTimings.clear();
        }
    }

    private void capture(boolean stopped, double tps, double mspt) {
        long now = System.currentTimeMillis();
        JsonObject packet = new JsonObject();
        packet.addProperty("at", now);
        packet.addProperty("stopped", stopped);
        JsonArray people = new JsonArray();
        boolean full = stopped || now - lastStatsSync >= 30000;
        List<PlayerStatsEntry> entries =
                full
                        ? stats.listAll()
                        : admitted.stream()
                                .map(id -> new PlayerStatsEntry(id, stats.getStats(id)))
                                .filter(e -> e.stats() != null)
                                .toList();
        if (full) lastStatsSync = now;
        List<PlayerStatsEntry> offline = full ? new ArrayList<>() : null;
        shareABite.sampleIfDue(now);
        for (PlayerStatsEntry entry : entries) {
            ServerPlayer online = server.getPlayerList().getPlayer(entry.uuid());
            if (online == null || !admitted(online.getUUID())) {
                if (offline != null) offline.add(entry);
                continue;
            }
            JsonObject raw = TelemetryFrame.stats(entry);
            raw.addProperty(
                    "totalOnlineMillis",
                    entry.stats().totalOnlineMillis
                            + stats.uncheckpointedMillis(entry.uuid(), now));
            foodBook.append(online, raw);
            starcatcher.append(online, raw);
            shareABite.appendPlayer(online, raw);
            raw.addProperty("world", online.serverLevel().dimension().location().toString());
            raw.addProperty("dimensionId", online.serverLevel().dimension().location().toString());
            raw.addProperty("ping", online.latency);
            raw.addProperty(
                    "sessionMillis", Math.max(0, now - sessions.getOrDefault(entry.uuid(), now)));
            raw.addProperty("isOnline", true);
            people.add(raw);
        }
        for (ServerPlayer p : server.getPlayerList().getPlayers())
            if (fake(p)) {
                JsonObject raw = new JsonObject();
                raw.addProperty("id", p.getUUID().toString());
                raw.addProperty("name", p.getGameProfile().getName());
                raw.addProperty("fake", true);
                raw.addProperty("world", p.serverLevel().dimension().location().toString());
                people.add(raw);
            }
        packet.add("players", people);
        packet.add("longTicks", JSON.toJsonTree(ticks));
        ticks.clear();
        JsonObject snapshot = new JsonObject();
        snapshot.addProperty(
                "version",
                net.minecraftforge.fml.ModList.get()
                        .getModContainerById("pixelmcmanager")
                        .map(c -> c.getModInfo().getVersion().toString())
                        .orElse("unknown"));
        snapshot.addProperty("minecraft", "1.20.1");
        snapshot.addProperty("java", System.getProperty("java.version"));
        snapshot.addProperty("maxHeap", Runtime.getRuntime().maxMemory() / 1073741824d);
        snapshot.addProperty("heapCommitted", Runtime.getRuntime().totalMemory() / 1073741824d);
        snapshot.addProperty("limit", server.getMaxPlayers());
        snapshot.addProperty("saveBytes", saveBytes);
        snapshot.addProperty("storageAt", storageAt);
        snapshot.add("extensions", ManagerBridgeApi.extensions());
        snapshot.add("foodCompatibility", foodBook.capability());
        snapshot.add("fishingCompatibility", starcatcher.capability());
        snapshot.add("treatsCompatibility", shareABite.treatsCapability());
        snapshot.add("starlampCompatibility", shareABite.starlampCapability());
        snapshot.addProperty("bridgeStatus", status);
        snapshot.addProperty("tickIndex", tickIndex);
        JsonObject metric = new JsonObject();
        metric.addProperty("at", now);
        metric.addProperty("tps", tps);
        metric.addProperty("mspt", mspt);
        MemoryUsage memory = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
        metric.addProperty("heap", memory.getUsed() / 1073741824d);
        long gcCount = 0, gcMs = 0;
        for (GarbageCollectorMXBean gc : ManagementFactory.getGarbageCollectorMXBeans()) {
            gcCount += Math.max(0, gc.getCollectionCount());
            gcMs += Math.max(0, gc.getCollectionTime());
        }
        metric.addProperty("gcCount", gcCount);
        metric.addProperty("gcMillis", gcMs);
        packet.add("metric", metric);
        snapshot.add("metric", metric);
        snapshot.addProperty(
                "nonHeapMb",
                ManagementFactory.getMemoryMXBean().getNonHeapMemoryUsage().getUsed() / 1048576d);
        snapshot.add(
                "gcNames",
                JSON.toJsonTree(
                        ManagementFactory.getGarbageCollectorMXBeans().stream()
                                .map(GarbageCollectorMXBean::getName)
                                .toList()));
        JsonArray worlds = new JsonArray();
        Map<String, Path> paths = new LinkedHashMap<>();
        for (ServerLevel level : server.getAllLevels()) {
            String id = level.dimension().location().toString();
            JsonObject w = new JsonObject();
            w.addProperty("code", id);
            w.addProperty(
                    "name",
                    switch (id) {
                        case "minecraft:overworld" -> "主世界";
                        case "minecraft:the_nether" -> "下界";
                        case "minecraft:the_end" -> "末地";
                        default -> id;
                    });
            w.addProperty("chunks", level.getChunkSource().getLoadedChunksCount());
            int strong = strong(level);
            w.addProperty("strong", strong);
            w.addProperty(
                    "weak", Math.max(0, level.getChunkSource().getLoadedChunksCount() - strong));
            w.addProperty("forced", level.getForcedChunks().size());
            w.addProperty("players", level.players().size());
            w.addProperty("entities", entities(level));
            w.addProperty("gameTime", level.getDayTime());
            w.addProperty(
                    "time",
                    id.equals("minecraft:overworld")
                            ? "第 " + (level.getDayTime() / 24000) + " 天"
                            : "—");
            w.addProperty("weather", level.isThundering() ? "雷雨" : level.isRaining() ? "雨" : "晴朗");
            double[] timing = levelTimings.get(id);
            JsonObject performance = new JsonObject();
            if (timing != null && timing[1] > 0) {
                double avg = timing[0] / timing[1];
                performance.addProperty("tickMs", avg);
                performance.addProperty("share", mspt > 0 ? 100 * avg / mspt : 0);
                performance.addProperty("windowSeconds", 1);
                var samples = dimensionSamples.computeIfAbsent(id, k -> new ArrayDeque<>());
                samples.add(avg);
                while (samples.size() > 60) samples.remove();
                var sorted = samples.stream().mapToDouble(Double::doubleValue).sorted().toArray();
                performance.addProperty("sampleCount", sorted.length);
                performance.addProperty("mean60", Arrays.stream(sorted).average().orElse(0));
                performance.addProperty(
                        "p95Seconds60",
                        sorted[Math.max(0, (int) Math.ceil(sorted.length * .95) - 1)]);
                performance.addProperty("maxSeconds60", sorted[sorted.length - 1]);
            }
            w.add("performance", performance);
            JsonObject s = storage.get(id);
            w.add("storage", s == null ? new JsonObject() : s.deepCopy());
            worlds.add(w);
            paths.put(
                    id,
                    net.minecraft.world.level.dimension.DimensionType.getStorageFolder(
                            level.dimension(), server.getWorldPath(LevelResource.ROOT)));
        }
        snapshot.add("worlds", worlds);
        collectGc(snapshot);
        snapshot.addProperty("lostFrames", lostFrames);
        snapshot.addProperty("modCount", net.minecraftforge.fml.ModList.get().size());
        snapshot.addProperty("forge", net.minecraftforge.versions.forge.ForgeVersion.getVersion());
        snapshot.addProperty(
                "environment",
                System.getenv("MCSM_INSTANCE_UUID") != null
                        ? "MCSM"
                        : System.getenv("container") != null ? "Docker" : "独立游戏进程");
        snapshot.add("management", management());
        snapshot.add("mobileConsole", mobileConsole.snapshot());
        snapshot.addProperty("mobileApi", 1);
        JsonObject control = new JsonObject();
        control.addProperty("lease", mobileLease);
        control.addProperty("expiresAt", mobileHoldUntil);
        snapshot.add("mobileControl", control);
        packet.add("snapshot", snapshot);
        TelemetryFrame capture = new TelemetryFrame(packet, offline, shareABite.snapshotTotals());
        latest.accumulateAndGet(capture, TelemetryFrame::coalesce);
        if (!frames.offer(capture.sample())) lostFrames++;
        if (now >= nextDisk) {
            nextDisk = now + 1800000;
            Path root = server.getWorldPath(LevelResource.ROOT);
            disk.execute(() -> scan(paths, root));
        }
    }

    private JsonObject management() {
        JsonObject result = new JsonObject();
        result.add("welcome", JSON.toJsonTree(config.getConfig()));
        result.add("announcements", JSON.toJsonTree(config.getConfig().announcements));
        result.addProperty("autoRestart", config.getConfig().restart.restartOnModChange);
        result.addProperty("restartStatus", restart.status());
        result.add("restart", restart.mobileState());
        result.add("maintenance", JSON.toJsonTree(maintenance.getStatusSnapshot()));
        result.add("stop", JSON.toJsonTree(stop.getCurrentPlanSnapshot().orElse(null)));
        return result;
    }

    private void scan(Map<String, Path> paths, Path root) {
        try {
            Map<String, JsonObject> out = new LinkedHashMap<>();
            for (var entry : paths.entrySet()) {
                JsonObject s = new JsonObject();
                s.addProperty(
                        "path",
                        root.toAbsolutePath()
                                .normalize()
                                .relativize(entry.getValue().toAbsolutePath().normalize())
                                .toString());
                long total = 0;
                for (String name : List.of("region", "entities", "poi")) {
                    long[] values = bytes(entry.getValue().resolve(name));
                    s.addProperty(
                            name.equals("region")
                                    ? "terrainBytes"
                                    : name.equals("entities") ? "entityBytes" : "poiBytes",
                            values[0]);
                    if (name.equals("region")) s.addProperty("regionFileCount", values[1]);
                    total += values[0];
                }
                s.addProperty("otherBytes", 0);
                s.addProperty("totalBytes", total);
                s.addProperty("sampledAt", System.currentTimeMillis());
                out.put(entry.getKey(), s);
            }
            storage = Map.copyOf(out);
            saveBytes = bytes(root)[0];
            storageAt = System.currentTimeMillis();
        } catch (Exception e) {
            PixelMCManager.LOGGER.warn(
                    "Manager disk sample deferred: {}", e.getClass().getSimpleName());
        }
    }

    private static long[] bytes(Path path) throws Exception {
        long[] result = {0, 0};
        if (!Files.exists(path)) return result;
        Files.walkFileTree(
                path,
                new SimpleFileVisitor<>() {
                    int count;

                    @Override
                    public FileVisitResult visitFile(Path file, BasicFileAttributes a)
                            throws java.io.IOException {
                        if (Thread.currentThread().isInterrupted())
                            return FileVisitResult.TERMINATE;
                        if (a.isRegularFile()) {
                            result[0] += a.size();
                            result[1]++;
                        }
                        if (++count % 256 == 0)
                            try {
                                Thread.sleep(5);
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                                return FileVisitResult.TERMINATE;
                            }
                        return FileVisitResult.CONTINUE;
                    }
                });
        return result;
    }

    private static void atomic(Path path, String value) throws Exception {
        Path tmp = path.resolveSibling(path.getFileName() + ".tmp");
        Files.writeString(tmp, value);
        try {
            Files.move(
                    tmp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private synchronized void pump() {
        if (bridge == null || !bridge.enabled || world.isEmpty()) return;
        try {
            JsonObject login;
            while ((login = loginQueue.poll()) != null) {
                pendingLogins.add(login);
                journalDirty = true;
            }
            if (journalDirty) {
                atomic(folder.resolve("pending-logins.json"), JSON.toJson(pendingLogins));
                journalDirty = false;
            }
            JsonObject frame;
            while ((frame = frames.poll()) != null) spool.append(frame, System.currentTimeMillis());
            TelemetryFrame newest = latest.getAndSet(null);
            if (newest != null) {
                current = freshPending ? TelemetryFrame.coalesce(current, newest) : newest;
                freshPending = true;
            }
            if ((needHello && inflight == null) || archive.isEmpty()) {
                JsonObject hello = new JsonObject();
                hello.addProperty("runId", run);
                hello.addProperty("worldId", world);
                hello.addProperty("startedAt", startedAt);
                JsonObject info = current == null ? new JsonObject() : current.info();
                info.add("extensions", ManagerBridgeApi.extensions());
                hello.add("info", info);
                JsonObject response = request("hello", hello);
                playerHubCapability =
                        response.has("playerHubApi") ? response.get("playerHubApi").getAsInt() : 0;
                rankingsRevision(response);
                updatesRevision(response);
                communityRevision(response);
                duoRevision(response);
                newyearRevision(response);
                landmarksRevision(response);
                rankingsPlusRevision(response);
                chronicleRevision(response);
                syncWhitelist(response);
                try {
                    if (playerHubScope != null) playerHubScope.hello(response);
                } catch (Exception cacheFailure) {
                    PixelMCManager.LOGGER.warn(
                            "Manager player metadata cache is unavailable: {}",
                            cacheFailure.getClass().getSimpleName());
                }
                platformStorage =
                        response.has("platformStorage")
                                ? response.get("platformStorage").getAsInt()
                                : 0;
                telemetry.hello(response);
                needHello = false;
                url = response.get("publicUrl").getAsString();
                archive = response.has("archiveId") ? response.get("archiveId").getAsString() : "";
                if (archive.isEmpty()) {
                    status = "binding-required";
                    return;
                }
                chronicleCompat.onBridgeReady(archive);
            }
            if (inflight == null && current != null && freshPending) {
                freshPending = false;
                inflight = telemetry.encode(current);
                inflight.addProperty("runId", run);
                inflight.addProperty("archiveId", archive);
                inflight.addProperty("seq", ++seq);
                inflight.add("logins", head(pendingLogins, 512));
                JsonObject samples = spool.batch();
                inflight.add("longTicks", samples.get("longTicks"));
                inflight.add("metrics", samples.get("metrics"));
                JsonArray acks = new JsonArray();
                JsonObject ack;
                while ((ack = ackQueue.poll()) != null && acks.size() < 32) acks.add(ack);
                inflight.add("acks", acks);
                inflight.addProperty("whitelistRevision", whitelistRevision);
                JsonArray blocked = new JsonArray();
                JsonObject blockedItem;
                while ((blockedItem = blockedWhitelistQueue.poll()) != null
                        && blocked.size() < 32) {
                    blocked.add(blockedItem);
                }
                if (blocked.size() > 0) {
                    inflight.add("whitelistBlocked", blocked);
                }
            }
            if (inflight != null) {
                JsonObject response = request("snapshot", inflight);
                rankingsRevision(response);
                updatesRevision(response);
                communityRevision(response);
                duoRevision(response);
                newyearRevision(response);
                landmarksRevision(response);
                rankingsPlusRevision(response);
                chronicleRevision(response);
                syncWhitelist(response);
                if (!archive.isEmpty()) chronicleCompat.onBridgeReady(archive);
                if (response.get("ack").getAsLong() >= inflight.get("seq").getAsLong()) {
                    remove(pendingLogins, inflight.getAsJsonArray("logins").size());
                    spool.acknowledge();
                    atomic(folder.resolve("pending-logins.json"), JSON.toJson(pendingLogins));
                    if (inflight.has("stopped") && inflight.get("stopped").getAsBoolean())
                        finalized = true;
                    telemetry.acknowledge();
                    inflight = null;
                    status = "connected";
                }
                for (JsonElement v : response.getAsJsonArray("commands"))
                    dispatch(v.getAsJsonObject());
            }
        } catch (Exception e) {
            status = "disconnected";
            needHello = true;
            platformStorage = 0;
            playerHubCapability = 0;
            communityCapability = 0;
            settlementCapability = 0;
            duoCapability = 0;
            landmarksCapability = 0;
            rankingsPlusCapability = 0;
            chronicleCapability = 0;
            playerHubRevision = "";
            duoRevision = "";
            landmarksRevision = "";
            rankingsPlusRevision = "";
            chronicleRevision = "";
            whitelistRevision = "";
            rankingsCapability = 0;
            rankingsTokens.clear();
            if (playerHubScope != null) playerHubScope.disconnected();
        }
    }

    private TelemetryFrame current;
    private boolean freshPending;

    private static JsonArray head(ArrayDeque<JsonObject> queue, int max) {
        JsonArray out = new JsonArray();
        for (JsonObject v : queue) {
            if (out.size() >= max) break;
            out.add(v);
        }
        return out;
    }

    private static void remove(ArrayDeque<JsonObject> queue, int count) {
        for (int i = 0; i < count && !queue.isEmpty(); i++) queue.remove();
    }

    // Community patches use explicit JSON null to clear a selected object.
    static String requestBody(String op, JsonObject body) {
        return op.equals("rpc")
                        && body.has("extension")
                        && body.get("extension").getAsString().equals("playerhub")
                        && body.has("op")
                        && body.get("op").getAsString().equals("community")
                ? body.toString()
                : JSON.toJson(body);
    }

    private JsonObject request(String op, JsonObject body) throws Exception {
        HttpRequest req =
                HttpRequest.newBuilder(URI.create(bridge.baseUrl + "/bridge/" + op))
                        .timeout(Duration.ofSeconds(4))
                        .header("Content-Type", "application/json")
                        .header("X-PixelMC-Instance", bridge.instanceId)
                        .header("Authorization", "Bearer " + bridge.token)
                        .POST(HttpRequest.BodyPublishers.ofString(requestBody(op, body)))
                        .build();
        HttpResponse<String> response = http.send(req, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200 || response.body().length() > 8 * 1024 * 1024)
            throw new IllegalStateException("Bridge HTTP " + response.statusCode());
        return JsonParser.parseString(response.body()).getAsJsonObject();
    }

    /** A committed-change token rides the existing bridge response; no extra scan or timer. */
    private void rankingsRevision(JsonObject response) {
        if (response.has("leaderboardsApi"))
            rankingsCapability = response.get("leaderboardsApi").getAsInt();
        if (!response.has("leaderboardsRevisions")
                || !response.get("leaderboardsRevisions").isJsonObject()) return;
        JsonObject versions = response.getAsJsonObject("leaderboardsRevisions");
        List<String> boards = List.of("food", "fortunes", "online");
        int mask = 0;
        for (int index = 0; index < boards.size(); index++) {
            String board = boards.get(index);
            if (!versions.has(board) || !versions.get(board).isJsonPrimitive()) continue;
            String revision = versions.get(board).getAsString();
            if (revision.length() > 160 || revision.equals(rankingsTokens.get(board))) continue;
            rankingsTokens.put(board, revision);
            mask |= 1 << index;
        }
        if ((mask & 4) != 0) {
            onlineRankingNotifyPending = true;
            mask &= ~4;
        }
        long nowNs = System.nanoTime();
        if (onlineRankingNotifyPending
                && (mask != 0
                        || lastOnlineRankingNotifyNs == 0L
                        || nowNs - lastOnlineRankingNotifyNs
                                >= ONLINE_RANKING_BROADCAST_INTERVAL_NS)) {
            mask |= 4;
            onlineRankingNotifyPending = false;
            lastOnlineRankingNotifyNs = nowNs;
        }
        if (mask == 0) return;
        MinecraftServer target = server;
        long generation = runtimeGeneration;
        int changed = mask;
        if (target == null) return;
        target.execute(
                () -> {
                    if (!runtimeCurrent(generation) || server != target) return;
                    try {
                        Class.forName("com.pixelmc.hub.network.HubNetwork")
                                .getMethod("rankingsChanged", MinecraftServer.class, int.class)
                                .invoke(null, target, changed);
                    } catch (ClassNotFoundException absent) {
                        // Hub is optional.
                    } catch (ReflectiveOperationException | LinkageError incompatible) {
                        PixelMCManager.LOGGER.debug("Hub leaderboard notification is unavailable");
                    }
                });
    }

    private void communityRevision(JsonObject response) {
        if (response.has("communityApi"))
            communityCapability = response.get("communityApi").getAsInt();
        if (response.has("settlementApi"))
            settlementCapability = response.get("settlementApi").getAsInt();
        if (!response.has("communityRevision")
                || !response.get("communityRevision").isJsonPrimitive()) return;
        String revision = response.get("communityRevision").getAsString();
        if (revision.length() > 160 || revision.equals(communityRevision)) return;
        communityRevision = revision;
        MinecraftServer target = server;
        long generation = runtimeGeneration;
        if (target == null || stopping) return;
        target.execute(
                () -> {
                    if (!runtimeCurrent(generation) || server != target || stopping) return;
                    try {
                        Class.forName("com.pixelmc.hub.network.HubNetwork")
                                .getMethod("communityChanged", MinecraftServer.class)
                                .invoke(null, target);
                    } catch (ClassNotFoundException absent) {
                        /* Hub is optional. */
                    } catch (ReflectiveOperationException | LinkageError incompatible) {
                        PixelMCManager.LOGGER.debug("Optional community change hint unavailable");
                    }
                });
    }

    private void duoRevision(JsonObject response) {
        if (response.has("duoApi") && response.get("duoApi").isJsonPrimitive())
            duoCapability = response.get("duoApi").getAsInt();
        if (!response.has("duoRevision") || !response.get("duoRevision").isJsonPrimitive()) return;
        String revision = response.get("duoRevision").getAsString();
        if (revision.length() > 160 || revision.equals(duoRevision)) return;
        String previous = duoRevision;
        duoRevision = revision;
        if (previous.isEmpty()) return;
        MinecraftServer target = server;
        long generation = runtimeGeneration;
        if (target == null || stopping) return;
        target.execute(
                () -> {
                    if (!runtimeCurrent(generation) || server != target || stopping) return;
                    try {
                        Class<?> hubNetwork = Class.forName("com.pixelmc.hub.network.HubNetwork");
                        try {
                            hubNetwork
                                    .getMethod("duoChanged", MinecraftServer.class)
                                    .invoke(null, target);
                        } catch (NoSuchMethodException fallback) {
                            hubNetwork
                                    .getMethod("communityChanged", MinecraftServer.class)
                                    .invoke(null, target);
                        }
                    } catch (ClassNotFoundException absent) {
                        /* Hub is optional. */
                    } catch (ReflectiveOperationException | LinkageError incompatible) {
                        PixelMCManager.LOGGER.debug("Optional duo change hint unavailable");
                    }
                });
    }

    private void newyearRevision(JsonObject response) {
        if (response.has("newyearApi") && response.get("newyearApi").isJsonPrimitive())
            newyearCapability = response.get("newyearApi").getAsInt();
        boolean availabilityChanged = false;
        if (response.has("newyearAvailable")
                && response.get("newyearAvailable").isJsonPrimitive()
                && response.getAsJsonPrimitive("newyearAvailable").isBoolean()) {
            boolean nextAvail = response.get("newyearAvailable").getAsBoolean();
            if (nextAvail != newyearAvailable) {
                newyearAvailable = nextAvail;
                availabilityChanged = true;
            }
        }
        boolean revisionChanged = false;
        if (response.has("newyearRevision") && response.get("newyearRevision").isJsonPrimitive()) {
            String revision = response.get("newyearRevision").getAsString();
            if (revision.length() <= 160 && !revision.equals(newyearRevision)) {
                String previous = newyearRevision;
                newyearRevision = revision;
                if (!previous.isEmpty()) revisionChanged = true;
            }
        }
        if (!availabilityChanged && !revisionChanged) return;
        MinecraftServer target = server;
        long generation = runtimeGeneration;
        if (target == null || stopping) return;
        target.execute(
                () -> {
                    if (!runtimeCurrent(generation) || server != target || stopping) return;
                    try {
                        Class<?> hubNetwork = Class.forName("com.pixelmc.hub.network.HubNetwork");
                        hubNetwork
                                .getMethod("newYearChanged", MinecraftServer.class)
                                .invoke(null, target);
                    } catch (ClassNotFoundException | NoSuchMethodException absent) {
                        /* Hub or newYearChanged hook is optional. */
                    } catch (ReflectiveOperationException | LinkageError incompatible) {
                        PixelMCManager.LOGGER.debug("Optional newyear change hint unavailable");
                    }
                });
    }

    private void landmarksRevision(JsonObject response) {
        if (response.has("landmarksApi") && response.get("landmarksApi").isJsonPrimitive())
            landmarksCapability = response.get("landmarksApi").getAsInt();
        if (!response.has("landmarksRevision")
                || !response.get("landmarksRevision").isJsonPrimitive()) return;
        String revision = response.get("landmarksRevision").getAsString();
        if (revision.length() > 160 || revision.equals(landmarksRevision)) return;
        String previous = landmarksRevision;
        landmarksRevision = revision;
        if (previous.isEmpty()) return;
        MinecraftServer target = server;
        long generation = runtimeGeneration;
        if (target == null || stopping) return;
        target.execute(
                () -> {
                    if (!runtimeCurrent(generation) || server != target || stopping) return;
                    try {
                        Class<?> hubNetwork = Class.forName("com.pixelmc.hub.network.HubNetwork");
                        hubNetwork
                                .getMethod("landmarksChanged", MinecraftServer.class)
                                .invoke(null, target);
                    } catch (ClassNotFoundException | NoSuchMethodException absent) {
                        /* Hub or landmarksChanged hook is optional. */
                    } catch (ReflectiveOperationException | LinkageError incompatible) {
                        PixelMCManager.LOGGER.debug("Optional landmarks change hint unavailable");
                    }
                });
    }

    private void rankingsPlusRevision(JsonObject response) {
        if (response.has("rankingsPlusApi") && response.get("rankingsPlusApi").isJsonPrimitive())
            rankingsPlusCapability = response.get("rankingsPlusApi").getAsInt();
        if (!response.has("rankingsPlusRevision")
                || !response.get("rankingsPlusRevision").isJsonPrimitive()) return;
        String revision = response.get("rankingsPlusRevision").getAsString();
        if (revision.length() > 160 || revision.equals(rankingsPlusRevision)) return;
        String previous = rankingsPlusRevision;
        rankingsPlusRevision = revision;
        if (previous.isEmpty()) return;
        MinecraftServer target = server;
        long generation = runtimeGeneration;
        if (target == null || stopping) return;
        target.execute(
                () -> {
                    if (!runtimeCurrent(generation) || server != target || stopping) return;
                    try {
                        Class<?> hubNetwork = Class.forName("com.pixelmc.hub.network.HubNetwork");
                        hubNetwork
                                .getMethod("rankingsPlusChanged", MinecraftServer.class)
                                .invoke(null, target);
                    } catch (ClassNotFoundException | NoSuchMethodException absent) {
                        /* Hub or rankingsPlusChanged hook is optional. */
                    } catch (ReflectiveOperationException | LinkageError incompatible) {
                        PixelMCManager.LOGGER.debug(
                                "Optional rankingsPlus change hint unavailable");
                    }
                });
    }

    private void chronicleRevision(JsonObject response) {
        if (response.has("chronicleApi") && response.get("chronicleApi").isJsonPrimitive())
            chronicleCapability = response.get("chronicleApi").getAsInt();
        if (!response.has("chronicleRevision")
                || !response.get("chronicleRevision").isJsonPrimitive()) return;
        String revision = response.get("chronicleRevision").getAsString();
        if (revision.length() > 160 || revision.equals(chronicleRevision)) return;
        String previous = chronicleRevision;
        chronicleRevision = revision;
        if (previous.isEmpty()) return;
        MinecraftServer target = server;
        long generation = runtimeGeneration;
        if (target == null || stopping) return;
        target.execute(
                () -> {
                    if (!runtimeCurrent(generation) || server != target || stopping) return;
                    try {
                        Class<?> hubNetwork = Class.forName("com.pixelmc.hub.network.HubNetwork");
                        hubNetwork
                                .getMethod("chronicleChanged", MinecraftServer.class)
                                .invoke(null, target);
                    } catch (ClassNotFoundException | NoSuchMethodException absent) {
                        /* Hub or chronicleChanged hook is optional. */
                    } catch (ReflectiveOperationException | LinkageError incompatible) {
                        PixelMCManager.LOGGER.debug("Optional chronicle change hint unavailable");
                    }
                });
    }

    private void updatesRevision(JsonObject response) {
        if (!response.has("playerHubRevision")
                || !response.get("playerHubRevision").isJsonPrimitive()) return;
        String revision = response.get("playerHubRevision").getAsString();
        if (revision.length() > 160 || revision.equals(playerHubRevision)) return;
        playerHubRevision = revision;
        MinecraftServer target = server;
        long generation = runtimeGeneration;
        if (target == null || stopping) return;
        target.execute(
                () -> {
                    if (!runtimeCurrent(generation) || server != target || stopping) return;
                    try {
                        Class.forName("com.pixelmc.hub.network.HubNetwork")
                                .getMethod("updatesChanged", MinecraftServer.class)
                                .invoke(null, target);
                    } catch (ClassNotFoundException absent) {
                        /* Hub is optional; Manager remains server-only. */
                    } catch (ReflectiveOperationException | LinkageError incompatible) {
                        PixelMCManager.LOGGER.debug(
                                "Optional Hub changelog change hint unavailable: {}",
                                incompatible.getClass().getSimpleName());
                    }
                });
    }

    private synchronized CompletableFuture<String> queueRanking(RankingRead read) {
        if (stopping || rankingReads.size() >= 128) {
            read.future.completeExceptionally(new IllegalStateException("排行请求繁忙，请稍后重试"));
            return read.future;
        }
        rankingReads.addLast(read);
        scheduleRankingDrain();
        return read.future;
    }

    private synchronized void scheduleRankingDrain() {
        if (rankingDrainScheduled || rankingReads.isEmpty()) return;
        rankingDrainScheduled = true;
        try {
            io.schedule(
                    () -> {
                        try {
                            rpc.execute(this::drainRankings);
                        } catch (RejectedExecutionException busy) {
                            clearRankingReads();
                        }
                    },
                    160,
                    TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException stopped) {
            clearRankingReads();
        }
    }

    private synchronized void clearRankingReads() {
        while (!rankingReads.isEmpty())
            rankingReads
                    .removeFirst()
                    .future
                    .completeExceptionally(new IllegalStateException("排行连接已关闭，请重新打开页面"));
        rankingDrainScheduled = false;
    }

    private boolean currentRanking(RankingRead read) {
        return runtimeCurrent(read.generation)
                && read.session != null
                && admitted(read.player)
                && read.session.equals(playerHubSession(read.player));
    }

    /** Coalesce simultaneous viewers into one authenticated request, without polling. */
    private void drainRankings() {
        List<RankingRead> batch = new ArrayList<>();
        synchronized (this) {
            while (batch.size() < 32 && !rankingReads.isEmpty())
                batch.add(rankingReads.removeFirst());
        }
        List<RankingRead> active = new ArrayList<>();
        try {
            JsonArray requests = new JsonArray();
            for (RankingRead read : batch) {
                if (!currentRanking(read)) {
                    read.future.completeExceptionally(new IllegalStateException("玩家会话已失效，请重新连接"));
                    continue;
                }
                JsonObject item = new JsonObject();
                item.addProperty("playerProof", read.player.toString());
                item.add("data", read.data);
                requests.add(item);
                active.add(read);
            }
            if (active.isEmpty()) return;
            if (bridge == null
                    || !bridge.enabled
                    || platformStorage != 1
                    || rankingsCapability != 1) throw new IllegalStateException("排行服务暂不可用");
            JsonObject data = new JsonObject();
            data.add("requests", requests);
            JsonObject body = new JsonObject();
            body.addProperty("extension", "playerhub");
            body.addProperty("op", "rankingsBatch");
            body.add("data", data);
            JsonObject response = request("rpc", body);
            JsonArray results = response.getAsJsonArray("results");
            if (results == null || results.size() != active.size())
                throw new IllegalStateException("排行响应无效");
            for (int index = 0; index < active.size(); index++) {
                RankingRead read = active.get(index);
                if (currentRanking(read)) read.future.complete(results.get(index).toString());
                else read.future.completeExceptionally(new IllegalStateException("玩家会话已失效，请重新连接"));
            }
        } catch (Exception unavailable) {
            for (RankingRead read : batch) read.future.completeExceptionally(unavailable);
        } finally {
            synchronized (this) {
                rankingDrainScheduled = false;
                scheduleRankingDrain();
            }
        }
    }

    private Long playerHubSession(UUID player) {
        var snapshot = stats.hubSnapshot(player, System.currentTimeMillis());
        return snapshot == null ? null : snapshot.session();
    }

    public CompletableFuture<String> rpc(String extension, String method, String json) {
        CompletableFuture<String> future = new CompletableFuture<>();
        long generation = runtimeGeneration;
        final JsonObject data;
        final UUID hubPlayer;
        final Long hubSession;
        final UUID terraPlayer;
        final Long terraSession;
        try {
            data = JsonParser.parseString(json).getAsJsonObject();
            hubPlayer =
                    extension.equals("playerhub")
                                    && Set.of(
                                                    "playerHub",
                                                    "rankings",
                                                    "community",
                                                    "settlement",
                                                    "duo",
                                                    "newyear",
                                                    "landmarks",
                                                    "rankingsPlus",
                                                    "chronicle")
                                            .contains(method)
                            ? UUID.fromString(data.getAsJsonArray("args").get(0).getAsString())
                            : null;
            hubSession = hubPlayer == null ? null : playerHubSession(hubPlayer);
            terraPlayer =
                    extension.equals("wenzhouai")
                                    && method.equals("platform")
                                    && data.has("op")
                                    && Set.of("terra.view", "terra.start", "terra.poll")
                                            .contains(data.get("op").getAsString())
                            ? UUID.fromString(data.get("player").getAsString())
                            : null;
            terraSession = terraPlayer == null ? null : sessions.get(terraPlayer);
        } catch (RuntimeException invalid) {
            return CompletableFuture.failedFuture(
                    new IllegalArgumentException("Invalid extension request"));
        }
        if (extension.equals("playerhub") && method.equals("rankings"))
            return queueRanking(new RankingRead(hubPlayer, hubSession, generation, data, future));
        try {
            rpc.execute(
                    () -> {
                        try {
                            if (!runtimeCurrent(generation) || bridge == null || !bridge.enabled)
                                throw new IllegalStateException("Manager bridge is not connected");
                            if (ManagerBridgeApi.requiresPlatform(extension)
                                    && platformStorage != 1)
                                throw new IllegalStateException(
                                        "Manager unified storage unavailable");
                            if (hubPlayer != null
                                    && (hubSession == null
                                            || !hubSession.equals(playerHubSession(hubPlayer))
                                            || !admitted(hubPlayer)))
                                throw new SecurityException("Player session expired");
                            JsonObject body = new JsonObject();
                            body.addProperty("extension", extension);
                            body.addProperty("op", method);
                            body.add("data", data);
                            if (terraPlayer != null) {
                                requireTerraSession(terraPlayer, terraSession, generation);
                                body.addProperty("playerProof", terraPlayer.toString());
                            }
                            if (method.equals("platform")
                                    && data.has("player")
                                    && data.has("op")
                                    && data.get("op").getAsString().equals("avatars.upload")) {
                                UUID id = UUID.fromString(data.get("player").getAsString());
                                if (!admitted(id))
                                    throw new SecurityException("Player admission not confirmed");
                                body.addProperty("playerProof", id.toString());
                            }
                            if (extension.equals("dailyfortunes")
                                    || method.equals("login")
                                    || method.equals("setUnequippedReminder")
                                    || ((extension.equals("memorialtitles")
                                                    || extension.equals("playerhub"))
                                            && method.equals("playerHub"))
                                    || (extension.equals("playerhub")
                                            && Set.of(
                                                            "rankings",
                                                            "community",
                                                            "settlement",
                                                            "duo",
                                                            "newyear",
                                                            "landmarks",
                                                            "rankingsPlus",
                                                            "chronicle")
                                                    .contains(method))) {
                                UUID id =
                                        UUID.fromString(
                                                data.getAsJsonArray("args").get(0).getAsString());
                                if (!admitted(id))
                                    throw new SecurityException("Player admission not confirmed");
                                body.addProperty("playerProof", id.toString());
                            }
                            JsonObject response = request("rpc", body);
                            if (terraPlayer != null)
                                requireTerraSession(terraPlayer, terraSession, generation);
                            if (hubPlayer != null
                                    && (!runtimeCurrent(generation)
                                            || !hubSession.equals(playerHubSession(hubPlayer))
                                            || !admitted(hubPlayer)))
                                throw new SecurityException("Player session expired");
                            if (extension.equals("playerhub") && method.equals("duo"))
                                duoRevision(response);
                            if (extension.equals("playerhub") && method.equals("newyear"))
                                newyearRevision(response);
                            if (extension.equals("playerhub")
                                    && (method.equals("landmarks")
                                            || method.equals("landmarksServer")))
                                landmarksRevision(response);
                            if (extension.equals("playerhub")
                                    && (method.equals("rankingsPlus")
                                            || method.equals("rankingsPlusServer")))
                                rankingsPlusRevision(response);
                            if (extension.equals("playerhub")
                                    && (method.equals("chronicle")
                                            || method.equals("chronicleServer")))
                                chronicleRevision(response);
                            future.complete(
                                    Set.of(
                                                            "playerHub",
                                                            "rankings",
                                                            "community",
                                                            "settlement",
                                                            "duo",
                                                            "newyear",
                                                            "landmarks",
                                                            "landmarksServer",
                                                            "rankingsPlus",
                                                            "rankingsPlusServer",
                                                            "chronicle",
                                                            "chronicleServer")
                                                    .contains(method)
                                            ? response.toString()
                                            : JSON.toJson(response));
                        } catch (Exception e) {
                            future.completeExceptionally(e);
                        }
                    });
        } catch (RejectedExecutionException e) {
            future.completeExceptionally(new IllegalStateException("Extension queue is full"));
        }
        return future;
    }

    private void requireTerraSession(UUID player, Long session, long generation) {
        if (!runtimeCurrent(generation)
                || stopping
                || !admitted(player)
                || session == null
                || !session.equals(sessions.get(player)))
            throw new SecurityException("该玩家的 Terra 会话已失效，请重新连接");
    }

    private void dispatch(JsonObject command) {
        String id = command.get("id").getAsString();
        JsonObject done = completed.get(id);
        if (done != null) {
            ackQueue.add(done);
            return;
        }
        if (!executing.add(id)) return;
        MinecraftServer target = server;
        long generation = runtimeGeneration;
        if (target == null) return;
        target.execute(
                () -> {
                    if (!runtimeCurrent(generation) || server != target) return;
                    JsonObject ack = new JsonObject();
                    ack.addProperty("id", id);
                    try {
                        if (command.get("expiresAt").getAsLong() < System.currentTimeMillis())
                            throw new IllegalStateException("操作已过期");
                        String op = command.get("op").getAsString();
                        JsonObject payload =
                                JsonParser.parseString(command.get("payload").getAsString())
                                        .getAsJsonObject();
                        String message = execute(op, payload);
                        ack.addProperty("ok", true);
                        ack.addProperty("result", message);
                        if (Set.of("welcome", "announcements", "autoRestart").contains(op)) {
                            String serialized = config.snapshotJson();
                            io.execute(
                                    () -> {
                                        try {
                                            config.saveSnapshot(serialized);
                                        } catch (Exception failure) {
                                            ack.addProperty("ok", false);
                                            ack.addProperty("result", "配置已在内存应用，但写盘失败，请检查权限并保存配置");
                                        }
                                        finish(id, ack);
                                    });
                            return;
                        }
                    } catch (Exception e) {
                        ack.addProperty("ok", false);
                        ack.addProperty("result", Objects.toString(e.getMessage(), "操作未完成"));
                    }
                    finish(id, ack);
                });
    }

    private void finish(String id, JsonObject ack) {
        if (completed.size() > 512) completed.clear();
        completed.put(id, ack);
        executing.remove(id);
        ackQueue.add(ack);
    }

    private String execute(String op, JsonObject p) throws Exception {
        return switch (op) {
            case "console" -> mobileConsole.execute(server, p.get("command").getAsString());
            case "save" -> mobileConsole.execute(server, "pixelmcmanager save");
            case "announce" -> {
                String message = p.get("message").getAsString().strip();
                if (message.isEmpty()
                        || message.length() > 200
                        || message.contains("\n")
                        || message.contains("\r"))
                    throw new IllegalArgumentException("公告须为1至200字的单行文本");
                server.getPlayerList()
                        .broadcastSystemMessage(
                                net.minecraft.network.chat.Component.literal("[公告] " + message),
                                false);
                mobileConsole.add("command", "发送公告：" + message);
                mobileConsole.add("result", "公告已发送");
                yield "公告已发送";
            }
            case "kick" -> {
                UUID id = UUID.fromString(p.get("player").getAsString());
                ServerPlayer player = server.getPlayerList().getPlayer(id);
                if (player == null) throw new IllegalStateException("玩家已离线");
                String reason =
                        p.has("reason")
                                        && p.get("reason").isJsonPrimitive()
                                        && !p.get("reason").getAsString().isBlank()
                                ? p.get("reason").getAsString().strip()
                                : "管理员已将你移出服务器。";
                player.connection.disconnect(net.minecraft.network.chat.Component.literal(reason));
                yield "已移出玩家";
            }
            case "process.prepare" -> {
                String lease = UUID.fromString(p.get("lease").getAsString()).toString();
                if (p.get("onlyIfEmpty").getAsBoolean() && server.getPlayerCount() != 0)
                    throw new IllegalStateException("服务器已有玩家，未执行启停");
                restart.cancel();
                stop.cancel();
                mobileLease = lease;
                mobileHoldUntil = System.currentTimeMillis() + 60000;
                for (ServerPlayer player : List.copyOf(server.getPlayerList().getPlayers()))
                    player.connection.disconnect(
                            net.minecraft.network.chat.Component.literal("服务器正在执行启停操作，请稍后重连。"));
                yield "启停保护已生效，等待MCSM执行";
            }
            case "process.release" -> {
                if (p.get("lease").getAsString().equals(mobileLease)) {
                    mobileHoldUntil = 0;
                    mobileLease = "";
                }
                yield "启停保护已解除";
            }

            case "extension.callback" -> {
                ManagerBridgeApi.callback(
                        p.get("extension").getAsString(),
                        p.get("op").getAsString(),
                        JSON.toJson(p.get("data")));
                yield "已通知扩展";
            }
            case "restart.schedule" -> restart.schedule();
            case "restart.cancel" -> restart.cancel();
            case "stop.schedule" -> {
                int seconds = p.get("seconds").getAsInt();
                if (seconds < 10 || seconds > 604800)
                    throw new IllegalArgumentException("倒计时范围10秒至7天");
                yield stop.schedule(server, Duration.ofSeconds(seconds)).message();
            }
            case "stop.cancel" -> stop.cancel().message();
            case "maintenance" -> {
                String action = p.get("action").getAsString();
                yield switch (action) {
                    case "on" -> maintenance.startNow(server).message();
                    case "off" -> maintenance.turnOff().message();
                    case "schedule" ->
                            maintenance
                                    .schedule(
                                            server,
                                            Duration.ofSeconds(
                                                    Math.max(
                                                            10,
                                                            Math.min(
                                                                    604800,
                                                                    p.get("seconds").getAsInt()))))
                                    .message();
                    default -> throw new IllegalArgumentException("维护操作无效");
                };
            }
            case "autoRestart" -> {
                config.getConfig().restart.restartOnModChange = p.get("enabled").getAsBoolean();
                restart.optionChanged();
                yield "模组变更自动重启已更新";
            }
            case "welcome" -> {
                WelcomeConfig next = JSON.fromJson(p, WelcomeConfig.class);
                next.normalize(PixelMCManager.LOGGER);
                WelcomeConfig live = config.getConfig();
                live.enabled = next.enabled;
                live.delayTicks = next.delayTicks;
                live.firstJoinMessages = next.firstJoinMessages;
                live.returningMessages = next.returningMessages;
                yield "问候语已保存";
            }
            case "announcements" -> {
                AnnouncementConfig next = JSON.fromJson(p, AnnouncementConfig.class);
                next.normalize(PixelMCManager.LOGGER);
                config.getConfig().announcements = next;
                yield "轮播公告已保存";
            }
            default -> throw new IllegalArgumentException("未注册的游戏操作");
        };
    }

    @SubscribeEvent
    public void stopping(ServerStoppingEvent event) {
        stopping = true;
        PlayerHubApi.attach(null, null, null);
        PlayerHubUpdatesApi.attach(null, null, null);
        com.pixelmc.pixelmcmanager.api.PlayerHubCommunityApi.attach(null, null, null);
        com.pixelmc.pixelmcmanager.api.PlayerHubSettlementApi.attach(null, null, null);
        com.pixelmc.pixelmcmanager.api.PlayerHubDuoApi.attach(null, null, null, null);
        com.pixelmc.pixelmcmanager.api.PlayerHubNewYearApi.attach(null, null, null, null);
        com.pixelmc.pixelmcmanager.api.PlayerHubLandmarkApi.attach(null, null, null);
        com.pixelmc.pixelmcmanager.api.PlayerHubRankingsApi.attach(null, null, null);
        com.pixelmc.pixelmcmanager.api.PlayerHubRankingsPlusApi.attach(null, null, null);
        com.pixelmc.pixelmcmanager.api.PlayerHubChronicleApi.attach(null, null, null);
    }

    @SubscribeEvent
    public void stopped(ServerStoppedEvent event) {
        if (bridge != null && bridge.enabled) {
            try {
                io.submit(
                                () -> {
                                    pump();
                                    captureFinal();
                                    pump();
                                })
                        .get(5, TimeUnit.SECONDS);
                if (!finalized)
                    PixelMCManager.LOGGER.warn(
                            "Manager final synchronization pending; archive remains locked");
            } catch (Exception e) {
                PixelMCManager.LOGGER.warn(
                        "Manager final synchronization was not acknowledged; archive remains"
                                + " locked");
            }
        }
        chronicleCompat.clear();
        stopWorkers();
        admitted.clear();
        ManagerBridgeApi.attach(null);
        PlayerHubApi.attach(null, null, null);
        PlayerHubUpdatesApi.attach(null, null, null);
        com.pixelmc.pixelmcmanager.api.PlayerHubCommunityApi.attach(null, null, null);
        com.pixelmc.pixelmcmanager.api.PlayerHubSettlementApi.attach(null, null, null);
        com.pixelmc.pixelmcmanager.api.PlayerHubDuoApi.attach(null, null, null, null);
        com.pixelmc.pixelmcmanager.api.PlayerHubNewYearApi.attach(null, null, null, null);
        com.pixelmc.pixelmcmanager.api.PlayerHubLandmarkApi.attach(null, null, null);
        com.pixelmc.pixelmcmanager.api.PlayerHubRankingsApi.attach(null, null, null);
        com.pixelmc.pixelmcmanager.api.PlayerHubRankingsPlusApi.attach(null, null, null);
        com.pixelmc.pixelmcmanager.api.PlayerHubChronicleApi.attach(null, null, null);
        try {
            if (com.pixelmc.pixelmcmanager.compat.BackgroundExecutorShutdown.closeMca(
                    getClass().getClassLoader()))
                PixelMCManager.LOGGER.info(
                        "MCA background executor shutdown requested after server stopped; queued"
                                + " tasks may finish normally");
        } catch (ReflectiveOperationException | RuntimeException failure) {
            PixelMCManager.LOGGER.warn(
                    "Optional MCA shutdown integration unavailable: {}",
                    failure.getClass().getSimpleName());
        }
    }

    private void captureFinal() {
        if (current != null) {
            latest.set(current.stopped(stats.listAll(), System.currentTimeMillis()));
        }
    }
}
