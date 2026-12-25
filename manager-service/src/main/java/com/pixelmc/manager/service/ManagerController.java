package com.pixelmc.manager.service;

import static com.pixelmc.manager.service.Wire.*;

import cn.pixelmc.dailyfortunes.service.FortuneBackend;
import cn.pixelmc.dailyfortunes.service.FortuneRpcResponse;
import cn.pixelmc.memorialtitles.domain.Model.*;
import cn.pixelmc.memorialtitles.service.*;
import cn.pixelmc.memorialtitles.web.*;

import com.google.gson.*;
import com.sun.net.httpserver.HttpExchange;

import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.BooleanSupplier;

public final class ManagerController implements PlatformWebServer.Host, AutoCloseable {
    public final ManagerStore store;
    public final TitleService titles;
    public final FortuneBackend fortunes;
    public final ServiceConfig config;
    public final Path data;
    public PlatformWebServer web;
    public final PlatformStore platform;
    public final PlayerHubUpdatesStore updates;
    public final PlayerHubRankingsStore rankings;
    public final PlayerHubRankingsPlusStore rankingsPlus;
    public final PlayerHubCommunityStore community;
    public final PlayerHubSettlementStore settlement;
    public final PlayerHubDuoStore duo;
    public final PlayerHubNewYearStore newyear;
    public final PlayerHubLandmarkStore landmarks;
    public final PlayerHubChronicleStore chronicle;
    public final WhitelistStore whitelist;
    private TitlesPlatformAdapter titlesAdapter;
    private final WenzhouAdmin wenzhou;
    private final Map<String, JsonObject> gameModules = new ConcurrentHashMap<>();
    private final Map<String, Set<String>> gameNamespaces = new ConcurrentHashMap<>();
    private final java.util.concurrent.locks.ReentrantReadWriteLock moduleGate =
            new java.util.concurrent.locks.ReentrantReadWriteLock(true);

    private record Presence(Set<UUID> players, long until) {}

    private final Map<String, Presence> presence = new ConcurrentHashMap<>();
    private final ScheduledExecutorService tasks =
            Executors.newScheduledThreadPool(
                    2,
                    r -> {
                        Thread t = new Thread(r, "PixelMCManager-ServiceMaintenance");
                        t.setDaemon(true);
                        return t;
                    });
    private final AtomicInteger streams = new AtomicInteger();
    private final String boot = UUID.randomUUID().toString();
    private final AtomicLong titleRevision = new AtomicLong();
    private final AtomicInteger observedTitleRetention = new AtomicInteger(-1);
    private volatile long nextBackup, lastBackup;
    private volatile String maintenanceError = "";
    private volatile boolean platformReady;
    private volatile long offsiteStatusCheckedAt;
    private volatile JsonObject cachedOffsiteStatus;
    private final Map<String, long[]> limits = new HashMap<>();
    private final ModpackPrelaunchGateway modpackGateway;

    public ManagerController(ServiceConfig config, Path data) throws Exception {
        this.config = config;
        this.data = data;
        Files.createDirectories(data);
        this.modpackGateway = ModpackPrelaunchGateway.startFromEnvironment();
        store = new ManagerStore(config.database());
        platform = new PlatformStore(store);
        wenzhou =
                config.unified()
                        ? WenzhouAdmin.open(
                                data,
                                store,
                                this::wenzhouPlatformRequest,
                                this::wenzhouAccessChanged,
                                this::wenzhouQuotaChanged,
                                this::wenzhouTerraGrantChanged,
                                this::wenzhouTerraConfigChanged,
                                this::wenzhouTerraPlayerQuotaChanged)
                        : null;
        updates = new PlayerHubUpdatesStore(store);
        rankings = new PlayerHubRankingsStore(store);
        rankingsPlus = new PlayerHubRankingsPlusStore(store, rankings);
        community = new PlayerHubCommunityStore(store);
        settlement = new PlayerHubSettlementStore(store);
        duo = new PlayerHubDuoStore(store);
        newyear = new PlayerHubNewYearStore(store);
        landmarks = new PlayerHubLandmarkStore(store);
        chronicle = new PlayerHubChronicleStore(store);
        whitelist = new WhitelistStore(store);
        if (config.unified()) {
            store.rankings(rankings);
            store.rankingsPlus(rankingsPlus);
        }
        try {
            store.migrate();
            platform.migrate();
            if (config.unified()) {
                updates.migrate();
            }
        } catch (Exception unavailable) {
            maintenanceError = "Manager数据库暂不可用，自动重连中";
        }
        titles =
                config.titlesEnabled()
                        ? new TitleService(
                                new cn.pixelmc.memorialtitles.persistence.Database(
                                        config.titlesDatabase()))
                        : null;
        fortunes =
                config.fortunesEnabled()
                        ? new FortuneBackend(
                                config.fortunesDatabase().url(),
                                config.fortunesDatabase().user(),
                                config.fortunesDatabase().password(),
                                data.resolve("dailyfortunes"))
                        : null;
        if (titles != null) {
            titles.attachHubAdmission(id -> online().contains(id));
            if (config.unified()) titles.attachPlatform(platformHook("memorialtitles"));
            titlesAdapter = new TitlesPlatformAdapter(titles, platformHook("memorialtitles"));
            if (!config.unified()) titles.attachPlatform(null);
            titles.listen(
                    s -> {
                        titleRevision.incrementAndGet();
                        community.changed();
                        int prior = observedTitleRetention.getAndSet(s.settings().retentionDays());
                        if (prior >= 0 && prior != s.settings().retentionDays())
                            try {
                                platform.retention(
                                        s.settings().retentionDays(),
                                        "titles-settings-compatibility");
                            } catch (Exception e) {
                                maintenanceError = "平台备份保留策略保存失败";
                            }
                        mirror();
                    });
        }
        if (config.unified() && fortunes != null)
            fortunes.attachPlatform(platformHook("dailyfortunes"));
        try {
            if (config.unified()) initializePlatform();
            else {
                if (titles != null)
                    platform.register(
                            "memorialtitles",
                            moduleManifest(
                                    "memorialtitles", TitlesPlatformAdapter.storageManifest()));
                if (fortunes != null)
                    platform.register(
                            "dailyfortunes",
                            moduleManifest("dailyfortunes", FortuneBackend.storageManifest()));
                platform.backfill();
            }
        } catch (Exception unavailable) {
            maintenanceError = "平台数据库暂不可用，等待自动重连";
        }
        if (config.titlesEnabled())
            try {
                titles.reconnect().get(15, TimeUnit.SECONDS);
            } catch (Exception unavailable) {
                maintenanceError = "称号数据库暂不可用，其他功能继续运行";
            }
        try {
            JsonObject state =
                    JsonParser.parseString(Files.readString(data.resolve("maintenance.json")))
                            .getAsJsonObject();
            lastBackup = state.get("lastBackup").getAsLong();
        } catch (Exception ignored) {
        }
        nextBackup =
                lastBackup > 0
                        ? Math.max(System.currentTimeMillis(), lastBackup + 12 * ManagerStore.HOUR)
                        : System.currentTimeMillis() + 12 * ManagerStore.HOUR;
    }

    public void startMaintenance() {
        tasks.scheduleWithFixedDelay(
                () -> {
                    try {
                        store.migrate();
                        platform.migrate();
                        if (config.unified()) {
                            updates.migrate();
                        }
                        if (config.unified() && !platformReady) initializePlatform();
                        store.cleanup(System.currentTimeMillis());
                        maintenanceError = "";
                    } catch (Exception e) {
                        maintenanceError = "性能清理暂未完成";
                    }
                },
                1,
                300,
                TimeUnit.SECONDS);
        tasks.scheduleWithFixedDelay(
                () -> {
                    try {
                        if (config.titlesEnabled())
                            try {
                                titles.reconnect().get(15, TimeUnit.SECONDS);
                            } catch (Exception unavailable) {
                                maintenanceError = "称号数据库暂不可用，其他功能继续运行";
                            }
                        syncPack();
                        if (System.currentTimeMillis() >= nextBackup) {
                            backupAll();
                            nextBackup = System.currentTimeMillis() + 12 * ManagerStore.HOUR;
                        }
                    } catch (Exception e) {
                        maintenanceError = "数据维护或备份失败，请检查服务日志";
                        nextBackup = Math.max(nextBackup, System.currentTimeMillis() + 60000);
                    }
                },
                15,
                30,
                TimeUnit.SECONDS);
    }

    private void syncPack() throws Exception {
        if (!config.titlesEnabled() || !titles.healthy()) return;
        var instances =
                store.instances().stream().filter(i -> !i.get("archiveId").isJsonNull()).toList();
        if (instances.size() != 1) return;
        var archive = store.archiveInfo(instances.get(0).get("archiveId").getAsString());
        var old = titles.snapshot().settings();
        String name =
                archive.get("name").getAsString()
                        + (archive.get("version").getAsString().isBlank()
                                ? ""
                                : " " + archive.get("version").getAsString());
        String date = archive.get("startedOn").getAsString();
        if (!old.packName().equals(name) || !old.packStartedOn().equals(date))
            titles.settings(
                            TitleService.Actor.consoleActor(),
                            new Settings(
                                    old.reward(),
                                    old.head(),
                                    old.chat(),
                                    old.tab(),
                                    old.headScale(),
                                    old.headOffset(),
                                    old.chatPrefix(),
                                    old.retentionDays(),
                                    name,
                                    date))
                    .get(5, TimeUnit.SECONDS);
    }

    @Override
    public boolean bridgeAuthority(HttpExchange e, String path) {
        if (!path.startsWith("/bridge/")
                || !e.getRequestMethod().equals("POST")
                || e.getRequestHeaders().getFirst("Origin") != null) return false;
        try {
            var uri = java.net.URI.create("http://" + e.getRequestHeaders().getFirst("Host"));
            return uri.getHost() != null
                    && uri.getUserInfo() == null
                    && uri.getPort() == config.port()
                    && uri.getRawPath().isEmpty()
                    && uri.getRawQuery() == null;
        } catch (Exception invalid) {
            return false;
        }
    }

    @Override
    public int httpThreads() {
        return 8;
    }

    @Override
    public boolean platformAdmin(UUID id) {
        return config.owners().contains(id);
    }

    @Override
    public String profileName(UUID id) {
        try {
            JsonObject value = platform.profile(id.toString());
            return value.get("profile").isJsonNull()
                    ? id.toString()
                    : value.getAsJsonObject("profile").get("name").getAsString();
        } catch (Exception e) {
            return id.toString();
        }
    }

    @Override
    public Set<UUID> online() {
        long now = System.currentTimeMillis();
        Set<UUID> out = new HashSet<>();
        presence.values().stream()
                .filter(p -> p.until() > now)
                .forEach(p -> out.addAll(p.players()));
        return Set.copyOf(out);
    }

    public void mirror() {
        if (!config.titlesEnabled()) return;
        try {
            ServiceConfig.atomic(
                    data.resolve("titles/definitions.json"),
                    cn.pixelmc.memorialtitles.domain.Model.JSON.toJson(
                            AdminWebServer.definitions(titles.snapshot())));
        } catch (Exception e) {
            maintenanceError = "称号已提交，配置镜像待写入";
        }
    }

    public CompletableFuture<Path> backup(TitleService.Actor actor) {
        TitleService.requireAdmin(titles.snapshot(), actor);
        return titles.background(this::backupAll);
    }

    public CompletableFuture<Void> reload(TitleService.Actor actor) {
        return titles.background(
                        () ->
                                cn.pixelmc.memorialtitles.domain.Model.JSON.fromJson(
                                        Files.readString(data.resolve("titles/definitions.json")),
                                        AdminWebServer.Definitions.class))
                .thenCompose(d -> titles.reload(actor, d.titles(), d.settings()));
    }

    @Override
    public void requestAvatar(UUID id, String nonce) {
        for (var entry : presence.entrySet())
            if (entry.getValue().until() > System.currentTimeMillis()
                    && entry.getValue().players().contains(id)) {
                for (var module : gameModules.entrySet()) {
                    if (!gameNamespaces
                            .getOrDefault(entry.getKey(), Set.of())
                            .contains(module.getKey())) continue;
                    JsonObject metadata = module.getValue();
                    JsonObject manifest =
                            metadata.has("storage")
                                    ? metadata.getAsJsonObject("storage")
                                    : metadata;
                    JsonArray caps =
                            manifest.has("capabilities")
                                    ? manifest.getAsJsonArray("capabilities")
                                    : new JsonArray();
                    if (!caps.contains(new JsonPrimitive("client-avatar"))) continue;
                    try {
                        store.callback(
                                entry.getKey(),
                                module.getKey(),
                                "avatarRequest",
                                Map.of("player", id.toString(), "nonce", nonce));
                    } catch (Exception ignored) {
                    }
                    return;
                }
                return;
            }
    }

    private synchronized boolean rate(String key, int max) {
        long now = System.currentTimeMillis();
        if (limits.size() > 4096) limits.entrySet().removeIf(e -> now - e.getValue()[0] > 60000);
        if (limits.size() > 8192) return false;
        long[] counter = limits.computeIfAbsent(key, k -> new long[] {now, 0});
        if (now - counter[0] > 60000) {
            counter[0] = now;
            counter[1] = 0;
        }
        return ++counter[1] <= max;
    }

    @Override
    public boolean publicRoute(HttpExchange e, String path) throws Exception {
        if ("/api/modpack/prelaunch".equals(path)) {
            if (modpackGateway == null) {
                json(e, 404, Map.of("error", "未启用整合包预启动同步网关"));
                return true;
            }
            modpackGateway.handle(e);
            return true;
        }
        if (!path.startsWith("/bridge/")) return false;
        if (!e.getRequestMethod().equals("POST")
                || e.getRequestHeaders().getFirst("Origin") != null) {
            json(e, 403, Map.of("error", "仅游戏桥接可用"));
            return true;
        }
        if (!Optional.ofNullable(e.getRequestHeaders().getFirst("Content-Type"))
                .orElse("")
                .startsWith("application/json")) {
            json(e, 415, Map.of("error", "需要JSON"));
            return true;
        }
        String ip = e.getRemoteAddress().getAddress().getHostAddress();
        if (!rate("bridge:" + ip, 600)) {
            json(e, 429, Map.of("error", "桥接请求过多"));
            return true;
        }
        String instance =
                Objects.toString(e.getRequestHeaders().getFirst("X-PixelMC-Instance"), "");
        String auth = Objects.toString(e.getRequestHeaders().getFirst("Authorization"), "");
        if (!auth.startsWith("Bearer ") || !store.authenticate(instance, auth.substring(7))) {
            json(e, 403, Map.of("error", "桥接认证失败"));
            return true;
        }
        JsonObject b = body(e);
        moduleGate.readLock().lock();
        try {
            switch (path) {
                case "/bridge/capabilities" -> json(e, 200, bridgeCapabilities());
                case "/bridge/hello" -> {
                    JsonObject response = store.hello(instance, b);
                    registerGameModules(instance, object(b, "info"));
                    if (config.unified()) {
                        updates.syncPacks();
                        community.changed();
                    }
                    response.addProperty("playerHubApi", config.unified() ? 1 : 0);
                    response.addProperty("communityApi", config.unified() ? 1 : 0);
                    response.addProperty("settlementApi", config.unified() ? 1 : 0);
                    response.addProperty("duoApi", config.unified() ? 1 : 0);
                    response.addProperty("newyearApi", config.unified() ? 1 : 0);
                    response.addProperty(
                            "newyearAvailable",
                            config.unified() && newyear.availableForInstance(instance));
                    response.addProperty("newyearRevision", newyear.revision());
                    response.addProperty("landmarksApi", config.unified() ? 1 : 0);
                    response.addProperty("landmarksRevision", landmarks.revision());
                    response.addProperty("rankingsPlusApi", config.unified() ? 1 : 0);
                    response.addProperty("rankingsPlusRevision", rankingsPlus.revision());
                    response.addProperty("chronicleApi", config.unified() ? 1 : 0);
                    response.addProperty("chronicleRevision", chronicle.revision());
                    response.addProperty("leaderboardsApi", config.unified() ? 1 : 0);
                    response.addProperty("communityRevision", community.revision());
                    response.addProperty("duoRevision", duo.revision());
                    response.addProperty("playerHubRevision", updates.revision());
                    response.addProperty("leaderboardsRevision", rankings.revision());
                    response.add("leaderboardsRevisions", rankings.revisions());
                    response.addProperty("publicUrl", config.publicUrl());
                    response.addProperty("protocol", 1);
                    response.addProperty("platformStorage", config.unified() ? 1 : 0);
                    response.addProperty("whitelistRevision", whitelist.revision());
                    response.add("whitelistSync", whitelist.syncPayload(instance));
                    json(e, 200, response);
                }
                case "/bridge/snapshot" -> {
                    if (b.has("whitelistBlocked") && b.get("whitelistBlocked").isJsonArray()) {
                        whitelist.recordBlocked(instance, b.getAsJsonArray("whitelistBlocked"));
                    }
                    JsonObject response = store.ingest(instance, b);
                    if (response.has("accepted") && response.get("accepted").getAsBoolean()) {
                        int rankingMask = (int) number(response, "rankingsMask", 0, 0, 7);
                        if (rankingMask != 0) rankings.changed(rankingMask);
                        if (bool(response, "rankingsPlusChanged", false)) rankingsPlus.changed();
                        if (b.has("logins") && !b.getAsJsonArray("logins").isEmpty())
                            community.changed();
                        registerGameModules(instance, object(b, "snapshot"));
                        Set<UUID> players = new HashSet<>();
                        for (JsonElement raw : array(b, "players", 2000)) {
                            JsonObject p = raw.getAsJsonObject();
                            if (!bool(p, "fake", false))
                                players.add(UUID.fromString(text(p, "id", 36)));
                        }
                        Presence before =
                                presence.put(
                                        instance,
                                        new Presence(
                                                Set.copyOf(players),
                                                bool(b, "stopped", false)
                                                        ? 0
                                                        : System.currentTimeMillis() + 10000));
                        if (web != null) {
                            if (before != null)
                                for (UUID id : before.players())
                                    if (!players.contains(id)) web.avatars.logout(id);
                            for (JsonElement raw : array(b, "logins", 512)) {
                                UUID id = UUID.fromString(text(raw.getAsJsonObject(), "uuid", 36));
                                if (players.contains(id)) web.avatars.login(id);
                            }
                        }
                    }
                    response.addProperty("communityRevision", community.revision());
                    response.addProperty("duoApi", config.unified() ? 1 : 0);
                    response.addProperty("duoRevision", duo.revision());
                    response.addProperty("newyearApi", config.unified() ? 1 : 0);
                    response.addProperty(
                            "newyearAvailable",
                            config.unified() && newyear.availableForInstance(instance));
                    response.addProperty("newyearRevision", newyear.revision());
                    response.addProperty("landmarksApi", config.unified() ? 1 : 0);
                    response.addProperty("landmarksRevision", landmarks.revision());
                    response.addProperty("rankingsPlusApi", config.unified() ? 1 : 0);
                    response.addProperty("rankingsPlusRevision", rankingsPlus.revision());
                    response.addProperty("chronicleApi", config.unified() ? 1 : 0);
                    response.addProperty("chronicleRevision", chronicle.revision());
                    response.addProperty("playerHubRevision", updates.revision());
                    response.addProperty("leaderboardsRevision", rankings.revision());
                    response.add("leaderboardsRevisions", rankings.revisions());
                    String wlRev = whitelist.revision();
                    response.addProperty("whitelistRevision", wlRev);
                    String clientWlRev =
                            b.has("whitelistRevision")
                                            && b.get("whitelistRevision").isJsonPrimitive()
                                    ? b.get("whitelistRevision").getAsString()
                                    : "";
                    if (!wlRev.equals(clientWlRev)) {
                        response.add("whitelistSync", whitelist.syncPayload(instance));
                    }
                    json(e, 200, response);
                }
                case "/bridge/rpc" -> {
                    String module = text(b, "extension", 64);
                    if (text(b, "op", 64).equals("platform")) {
                        JsonObject payload = object(b, "data");
                        String operation = text(payload, "op", 64);
                        JsonObject result = new JsonObject();
                        if (operation.startsWith("terra.")) {
                            result.add(
                                    "result",
                                    wenzhouTerraRpc(instance, module, b, payload, operation));
                            playerJson(e, 200, result);
                            break;
                        }
                        if (!gameNamespaces.getOrDefault(instance, Set.of()).contains(module))
                            throw new SecurityException(
                                    "Extension not registered for this instance");
                        if (operation.equals("avatars.upload")) {
                            UUID player = UUID.fromString(text(payload, "player", 36));
                            if (!admitted(instance).contains(player)
                                    || !player.toString().equals(text(b, "playerProof", 36)))
                                throw new SecurityException(
                                        "Client avatar requires current admission proof");
                        }
                        result.add("result", platformHook(module).apply(payload));
                        json(e, 200, result);
                    } else if (module.equals("playerhub")) {
                        String playerHubOp = text(b, "op", 64);
                        playerJson(
                                e,
                                200,
                                playerHubOp.equals("duo")
                                        ? duoRpc(instance, b)
                                        : playerHubOp.equals("newyear")
                                                ? newyearRpc(instance, b)
                                                : playerHubOp.equals("landmarks")
                                                        ? landmarksRpc(instance, b)
                                                        : playerHubOp.equals("landmarksServer")
                                                                ? landmarksServerRpc(instance, b)
                                                                : playerHubOp.equals("rankingsPlus")
                                                                        ? rankingsPlusRpc(instance, b)
                                                                        : playerHubOp.equals("rankingsPlusServer")
                                                                                ? rankingsPlusServerRpc(instance, b)
                                                                                : playerHubOp.equals("chronicle")
                                                                                        ? chronicleRpc(instance, b)
                                                                                        : playerHubOp.equals("chronicleServer")
                                                                                                ? chronicleServerRpc(instance, b)
                                                                                                : playerHubOp.equals("settlement")
                                                ? settlementRpc(instance, b)
                                                : playerHubOp.equals("community")
                                                        ? communityRpc(instance, b)
                                                        : playerHubOp.equals("rankingsBatch")
                                                                ? rankingsBatchRpc(instance, b)
                                                                : playerHubOp.equals("rankings")
                                                                        ? rankingsRpc(instance, b)
                                                                        : updatesRpc(instance, b));
                    } else if (module.equals("dailyfortunes") || module.equals("memorialtitles")) {
                        JsonObject response =
                                module.equals("dailyfortunes")
                                        ? fortuneRpc(instance, b)
                                        : titleRpc(instance, b);
                        if (text(b, "op", 64).equals("playerHub")) playerJson(e, 200, response);
                        else json(e, 200, response);
                    } else throw new IllegalArgumentException("Extension RPC not registered");
                }
                default -> json(e, 404, Map.of("error", "桥接路由不存在"));
            }
        } finally {
            moduleGate.readLock().unlock();
        }
        return true;
    }

    private JsonObject bridgeCapabilities() {
        JsonObject out = new JsonObject();
        out.addProperty("version", "0.9.0-dev");
        out.addProperty("protocol", 1);
        out.addProperty("titlesApi", 3);
        out.addProperty("platformStorage", config.unified() ? 1 : 0);
        out.addProperty("titlesHealthy", titles != null && titles.healthy());
        out.addProperty("fortunesEnabled", fortunes != null);
        out.addProperty("playerHubApi", config.unified() ? 1 : 0);
        out.addProperty("leaderboardsApi", config.unified() ? 1 : 0);
        out.addProperty("communityApi", config.unified() ? 1 : 0);
        out.addProperty("settlementApi", config.unified() ? 1 : 0);
        out.addProperty("duoApi", config.unified() ? 1 : 0);
        out.addProperty("newyearApi", config.unified() ? 1 : 0);
        out.addProperty("landmarksApi", config.unified() ? 1 : 0);
        out.addProperty("rankingsPlusApi", config.unified() ? 1 : 0);
        out.addProperty("chronicleApi", config.unified() ? 1 : 0);
        return out;
    }

    private JsonObject chronicleRpc(String instance, JsonObject request) {
        JsonObject response = new JsonObject();
        try {
            if (!config.unified()) throw new IllegalStateException("方寸史诗需要统一平台存储");
            JsonArray args = array(object(request, "data"), "args", 3);
            if (args.size() != 3 || !args.get(2).isJsonObject())
                throw new IllegalArgumentException("方寸史诗请求格式无效");
            UUID player = UUID.fromString(args.get(0).getAsString());
            Set<UUID> admittedAtRequest = admitted(instance);
            if (!player.toString().equals(text(request, "playerProof", 36))
                    || !admittedAtRequest.contains(player)) throw new SecurityException("玩家会话已失效");
            JsonObject result =
                    chronicle.player(
                            instance,
                            player,
                            args.get(1).getAsString(),
                            args.get(2).getAsJsonObject());
            if (!admitted(instance).contains(player)) throw new SecurityException("玩家会话已失效");
            response.add("result", result);
            response.addProperty("chronicleApi", 1);
            response.addProperty("chronicleRevision", chronicle.revision());
        } catch (SecurityException | IllegalArgumentException | IllegalStateException error) {
            response = new JsonObject();
            response.addProperty("error", Objects.toString(error.getMessage(), "方寸史诗查询未完成"));
        } catch (Exception unavailable) {
            Throwable cause = unavailable;
            while ((cause instanceof ExecutionException || cause instanceof CompletionException)
                    && cause.getCause() != null) cause = cause.getCause();
            response = new JsonObject();
            response.addProperty(
                    "error",
                    cause instanceof SecurityException
                                    || cause instanceof IllegalArgumentException
                                    || cause instanceof IllegalStateException
                            ? Objects.toString(cause.getMessage(), "方寸史诗查询未完成")
                            : "方寸史诗暂不可用，请稍后重试");
        }
        return response;
    }

    private JsonObject chronicleServerRpc(String instance, JsonObject request) {
        JsonObject response = new JsonObject();
        try {
            if (!config.unified()) throw new IllegalStateException("方寸史诗需要统一平台存储");
            JsonArray args = array(object(request, "data"), "args", 2);
            if (args.size() != 2 || !args.get(1).isJsonObject())
                throw new IllegalArgumentException("服务端方寸史诗请求格式无效");
            JsonObject result =
                    chronicle.server(
                            instance, args.get(0).getAsString(), args.get(1).getAsJsonObject());
            response.add("result", result);
            response.addProperty("chronicleApi", 1);
            response.addProperty("chronicleRevision", chronicle.revision());
        } catch (SecurityException | IllegalArgumentException | IllegalStateException error) {
            response = new JsonObject();
            response.addProperty("error", Objects.toString(error.getMessage(), "方寸史诗操作未完成"));
        } catch (Exception unavailable) {
            Throwable cause = unavailable;
            while ((cause instanceof ExecutionException || cause instanceof CompletionException)
                    && cause.getCause() != null) cause = cause.getCause();
            response = new JsonObject();
            response.addProperty(
                    "error",
                    cause instanceof SecurityException
                                    || cause instanceof IllegalArgumentException
                                    || cause instanceof IllegalStateException
                            ? Objects.toString(cause.getMessage(), "方寸史诗操作未完成")
                            : "方寸史诗服务暂不可用，请稍后重试");
        }
        return response;
    }

    private JsonObject rankingsPlusRpc(String instance, JsonObject request) {
        JsonObject response = new JsonObject();
        try {
            if (!config.unified()) throw new IllegalStateException("六榜排行需要统一平台存储");
            JsonArray args = array(object(request, "data"), "args", 3);
            if (args.size() != 3 || !args.get(2).isJsonObject())
                throw new IllegalArgumentException("六榜请求格式无效");
            UUID player = UUID.fromString(args.get(0).getAsString());
            Set<UUID> admittedAtRequest = admitted(instance);
            if (!player.toString().equals(text(request, "playerProof", 36))
                    || !admittedAtRequest.contains(player)) throw new SecurityException("玩家会话已失效");
            JsonObject result =
                    rankingsPlus.player(
                            instance,
                            player,
                            args.get(1).getAsString(),
                            args.get(2).getAsJsonObject(),
                            fortunes);
            if (!admitted(instance).contains(player)) throw new SecurityException("玩家会话已失效");
            response.add("result", result);
            response.addProperty("rankingsPlusApi", 1);
            response.addProperty("rankingsPlusRevision", rankingsPlus.revision());
        } catch (SecurityException | IllegalArgumentException | IllegalStateException error) {
            response = new JsonObject();
            response.addProperty("error", Objects.toString(error.getMessage(), "六榜查询未完成"));
        } catch (Exception unavailable) {
            Throwable cause = unavailable;
            while ((cause instanceof ExecutionException || cause instanceof CompletionException)
                    && cause.getCause() != null) cause = cause.getCause();
            response = new JsonObject();
            response.addProperty(
                    "error",
                    cause instanceof SecurityException
                                    || cause instanceof IllegalArgumentException
                                    || cause instanceof IllegalStateException
                            ? Objects.toString(cause.getMessage(), "六榜查询未完成")
                            : "六榜排行暂不可用，请稍后重试");
        }
        return response;
    }

    private JsonObject rankingsPlusServerRpc(String instance, JsonObject request) {
        JsonObject response = new JsonObject();
        try {
            if (!config.unified()) throw new IllegalStateException("六榜排行需要统一平台存储");
            JsonArray args = array(object(request, "data"), "args", 2);
            if (args.size() != 2 || !args.get(1).isJsonObject())
                throw new IllegalArgumentException("服务端排行上报格式无效");
            JsonObject result =
                    rankingsPlus.server(
                            instance, args.get(0).getAsString(), args.get(1).getAsJsonObject());
            response.add("result", result);
            response.addProperty("rankingsPlusApi", 1);
            response.addProperty("rankingsPlusRevision", rankingsPlus.revision());
        } catch (SecurityException | IllegalArgumentException | IllegalStateException error) {
            response = new JsonObject();
            response.addProperty("error", Objects.toString(error.getMessage(), "排行上报未完成"));
        } catch (Exception unavailable) {
            Throwable cause = unavailable;
            while ((cause instanceof ExecutionException || cause instanceof CompletionException)
                    && cause.getCause() != null) cause = cause.getCause();
            response = new JsonObject();
            response.addProperty(
                    "error",
                    cause instanceof SecurityException
                                    || cause instanceof IllegalArgumentException
                                    || cause instanceof IllegalStateException
                            ? Objects.toString(cause.getMessage(), "排行上报未完成")
                            : "排行上报暂不可用，请稍后重试");
        }
        return response;
    }

    private JsonObject landmarksRpc(String instance, JsonObject request) {
        JsonObject response = new JsonObject();
        try {
            if (!config.unified()) throw new IllegalStateException("旅人地标需要统一平台存储");
            JsonArray args = array(object(request, "data"), "args", 3);
            if (args.size() != 3 || !args.get(2).isJsonObject())
                throw new IllegalArgumentException("地标请求格式无效");
            UUID player = UUID.fromString(args.get(0).getAsString());
            Set<UUID> admittedAtRequest = admitted(instance);
            if (!player.toString().equals(text(request, "playerProof", 36))
                    || !admittedAtRequest.contains(player)) throw new SecurityException("玩家会话已失效");
            JsonObject result =
                    landmarks.player(
                            instance,
                            player,
                            args.get(1).getAsString(),
                            args.get(2).getAsJsonObject());
            if (!admitted(instance).contains(player)) throw new SecurityException("玩家会话已失效");
            response.add("result", result);
            response.addProperty("landmarksApi", 1);
            response.addProperty("landmarksRevision", landmarks.revision());
        } catch (SecurityException | IllegalArgumentException | IllegalStateException error) {
            response = new JsonObject();
            response.addProperty("error", Objects.toString(error.getMessage(), "地标查询未完成"));
        } catch (Exception unavailable) {
            Throwable cause = unavailable;
            while ((cause instanceof ExecutionException || cause instanceof CompletionException)
                    && cause.getCause() != null) cause = cause.getCause();
            response = new JsonObject();
            response.addProperty(
                    "error",
                    cause instanceof SecurityException
                                    || cause instanceof IllegalArgumentException
                                    || cause instanceof IllegalStateException
                            ? Objects.toString(cause.getMessage(), "地标查询未完成")
                            : "地标数据暂不可用，请稍后重试");
        }
        return response;
    }

    private JsonObject landmarksServerRpc(String instance, JsonObject request) {
        JsonObject response = new JsonObject();
        try {
            if (!config.unified()) throw new IllegalStateException("旅人地标需要统一平台存储");
            JsonArray args = array(object(request, "data"), "args", 2);
            if (args.size() != 2 || !args.get(1).isJsonObject())
                throw new IllegalArgumentException("服务端地标请求格式无效");
            JsonObject result =
                    landmarks.server(
                            instance, args.get(0).getAsString(), args.get(1).getAsJsonObject());
            response.add("result", result);
            response.addProperty("landmarksApi", 1);
            response.addProperty("landmarksRevision", landmarks.revision());
        } catch (SecurityException | IllegalArgumentException | IllegalStateException error) {
            response = new JsonObject();
            response.addProperty("error", Objects.toString(error.getMessage(), "地标操作未完成"));
        } catch (Exception unavailable) {
            Throwable cause = unavailable;
            while ((cause instanceof ExecutionException || cause instanceof CompletionException)
                    && cause.getCause() != null) cause = cause.getCause();
            response = new JsonObject();
            response.addProperty(
                    "error",
                    cause instanceof SecurityException
                                    || cause instanceof IllegalArgumentException
                                    || cause instanceof IllegalStateException
                            ? Objects.toString(cause.getMessage(), "地标操作未完成")
                            : "地标服务暂不可用，请稍后重试");
        }
        return response;
    }

    private JsonObject newyearRpc(String instance, JsonObject request) {
        JsonObject response = new JsonObject();
        try {
            if (!config.unified()) throw new IllegalStateException("元旦活动需要统一平台存储");
            JsonArray args = array(object(request, "data"), "args", 3);
            if (args.size() != 3 || !args.get(2).isJsonObject())
                throw new IllegalArgumentException("元旦活动请求格式无效");
            UUID player = UUID.fromString(args.get(0).getAsString());
            Set<UUID> admittedAtRequest = admitted(instance);
            if (!player.toString().equals(text(request, "playerProof", 36))
                    || !admittedAtRequest.contains(player)) throw new SecurityException("玩家会话已失效");
            JsonObject result =
                    newyear.player(
                            instance,
                            player,
                            args.get(1).getAsString(),
                            args.get(2).getAsJsonObject(),
                            titles,
                            fortunes,
                            community);
            if (!admitted(instance).contains(player)) throw new SecurityException("玩家会话已失效");
            response.add("result", result);
            response.addProperty("newyearApi", 1);
            response.addProperty("newyearAvailable", newyear.availableForInstance(instance));
            response.addProperty("newyearRevision", newyear.revision());
        } catch (SecurityException | IllegalArgumentException | IllegalStateException error) {
            response = new JsonObject();
            response.addProperty("error", Objects.toString(error.getMessage(), "元旦活动操作未完成"));
        } catch (Exception unavailable) {
            Throwable cause = unavailable;
            while ((cause instanceof ExecutionException || cause instanceof CompletionException)
                    && cause.getCause() != null) cause = cause.getCause();
            response = new JsonObject();
            response.addProperty(
                    "error",
                    cause instanceof SecurityException
                                    || cause instanceof IllegalArgumentException
                                    || cause instanceof IllegalStateException
                            ? Objects.toString(cause.getMessage(), "元旦活动操作未完成")
                            : "元旦活动数据暂不可用，请稍后重试");
        }
        return response;
    }

    private JsonObject duoRpc(String instance, JsonObject request) {
        JsonObject response = new JsonObject();
        try {
            if (!config.unified()) throw new IllegalStateException("同行关系需要统一平台存储");
            JsonObject data = object(request, "data");
            JsonArray args = array(data, "args", 3);
            if (args.size() != 3 || !args.get(2).isJsonObject())
                throw new IllegalArgumentException("同行关系请求格式无效");
            UUID player = UUID.fromString(args.get(0).getAsString());
            Set<UUID> admittedAtRequest = admitted(instance);
            if (!player.toString().equals(text(request, "playerProof", 36))
                    || !admittedAtRequest.contains(player)) throw new SecurityException("玩家会话已失效");
            if (!data.has("actorCapable")
                    || !data.get("actorCapable").isJsonPrimitive()
                    || !data.getAsJsonPrimitive("actorCapable").isBoolean()
                    || !data.get("actorCapable").getAsBoolean())
                throw new SecurityException("当前客户端未启用同行关系能力，请更新手册后重试");
            Set<UUID> verifiedPeers = new LinkedHashSet<>();
            if (data.has("capablePeers")) {
                for (JsonElement raw : array(data, "capablePeers", 2000)) {
                    if (!raw.isJsonPrimitive() || !raw.getAsJsonPrimitive().isString())
                        throw new IllegalArgumentException("同行关系候选列表格式无效");
                    UUID peer = UUID.fromString(raw.getAsString());
                    if (admittedAtRequest.contains(peer)) verifiedPeers.add(peer);
                }
            }
            JsonObject result =
                    duo.player(
                            instance,
                            player,
                            args.get(1).getAsString(),
                            args.get(2).getAsJsonObject(),
                            true,
                            admittedAtRequest,
                            verifiedPeers);
            if (!admitted(instance).contains(player)) throw new SecurityException("玩家会话已失效");
            response.add("result", result);
            response.addProperty("duoRevision", duo.revision());
        } catch (SecurityException | IllegalArgumentException | IllegalStateException error) {
            response = new JsonObject();
            response.addProperty("error", Objects.toString(error.getMessage(), "同行关系操作未完成"));
        } catch (Exception unavailable) {
            Throwable cause = unavailable;
            while ((cause instanceof ExecutionException || cause instanceof CompletionException)
                    && cause.getCause() != null) cause = cause.getCause();
            response = new JsonObject();
            response.addProperty(
                    "error",
                    cause instanceof SecurityException
                                    || cause instanceof IllegalArgumentException
                                    || cause instanceof IllegalStateException
                            ? Objects.toString(cause.getMessage(), "同行关系操作未完成")
                            : "同行关系数据暂不可用，请稍后重试");
        }
        return response;
    }

    private JsonObject settlementRpc(String instance, JsonObject request) {
        JsonObject response = new JsonObject();
        try {
            if (!config.unified()) throw new IllegalStateException("结章结算需要统一平台存储");
            JsonArray args = array(object(request, "data"), "args", 3);
            if (args.size() != 3 || !args.get(2).isJsonObject())
                throw new IllegalArgumentException("结章结算请求格式无效");
            UUID player = UUID.fromString(args.get(0).getAsString());
            Set<UUID> admittedAtRequest = admitted(instance);
            if (!player.toString().equals(text(request, "playerProof", 36))
                    || !admittedAtRequest.contains(player)) throw new SecurityException("玩家会话已失效");
            JsonObject result =
                    settlement.player(
                            instance,
                            player,
                            args.get(1).getAsString(),
                            args.get(2).getAsJsonObject(),
                            titles,
                            fortunes,
                            community);
            if (!admitted(instance).contains(player)) throw new SecurityException("玩家会话已失效");
            response.add("result", result);
        } catch (SecurityException | IllegalArgumentException | IllegalStateException error) {
            response = new JsonObject();
            response.addProperty("error", Objects.toString(error.getMessage(), "结章结算操作未完成"));
        } catch (Exception unavailable) {
            Throwable cause = unavailable;
            while ((cause instanceof ExecutionException || cause instanceof CompletionException)
                    && cause.getCause() != null) cause = cause.getCause();
            response = new JsonObject();
            response.addProperty(
                    "error",
                    cause instanceof SecurityException
                                    || cause instanceof IllegalArgumentException
                                    || cause instanceof IllegalStateException
                            ? Objects.toString(cause.getMessage(), "结章结算操作未完成")
                            : "结章结算数据暂不可用，请稍后重试");
        }
        return response;
    }

    private static boolean communityFeatureWrite(JsonObject request) {
        JsonArray args = object(request, "data").getAsJsonArray("args");
        return args != null
                && args.size() > 1
                && args.get(1).isJsonPrimitive()
                && args.get(1).getAsString().equals("feature");
    }

    private JsonObject communityRpc(String instance, JsonObject request) {
        JsonObject response = new JsonObject();
        try {
            if (!config.unified()) throw new IllegalStateException("社区功能需要统一平台存储");
            JsonArray args = array(object(request, "data"), "args", 3);
            if (args.size() != 3 || !args.get(2).isJsonObject())
                throw new IllegalArgumentException("社区请求格式无效");
            UUID player = UUID.fromString(args.get(0).getAsString());
            Set<UUID> admittedAtRequest = admitted(instance);
            if (!player.toString().equals(text(request, "playerProof", 36))
                    || !admittedAtRequest.contains(player)) throw new SecurityException("玩家会话已失效");
            JsonObject result =
                    community.player(
                            instance,
                            player,
                            args.get(1).getAsString(),
                            args.get(2).getAsJsonObject(),
                            titles,
                            fortunes,
                            admittedAtRequest);
            Set<UUID> admittedAtReply = admitted(instance);
            if (!admittedAtReply.contains(player)) throw new SecurityException("玩家会话已失效");
            if (result.has("sharedArchiveCounts")) {
                result.getAsJsonObject("sharedArchiveCounts")
                        .entrySet()
                        .removeIf(
                                peer -> !admittedAtReply.contains(UUID.fromString(peer.getKey())));
            }
            response.add("result", result);
        } catch (SecurityException | IllegalArgumentException | IllegalStateException error) {
            response = new JsonObject();
            response.addProperty("error", Objects.toString(error.getMessage(), "社区操作未完成"));
        } catch (Exception unavailable) {
            response = new JsonObject();
            response.addProperty("error", "社区数据暂不可用，请稍后重试");
        }
        return response;
    }

    private JsonObject rankingsBatchRpc(String instance, JsonObject request) {
        JsonArray batch = array(object(request, "data"), "requests", 32);
        if (batch.isEmpty()) throw new IllegalArgumentException("排行批量请求不能为空");
        JsonArray results = new JsonArray();
        for (JsonElement item : batch) {
            if (!item.isJsonObject()) throw new IllegalArgumentException("排行批量请求无效");
            results.add(rankingsRpc(instance, item.getAsJsonObject()));
        }
        JsonObject response = new JsonObject();
        response.add("results", results);
        return response;
    }

    private JsonObject rankingsRpc(String instance, JsonObject request) {
        JsonObject response = new JsonObject();
        try {
            if (!config.unified()) throw new IllegalStateException("玩家排行需要统一平台存储");
            JsonArray args = array(object(request, "data"), "args", 3);
            if (args.size() != 3 || !args.get(2).isJsonObject())
                throw new IllegalArgumentException("排行请求参数无效");
            UUID player = UUID.fromString(uuid(args.get(0).getAsString()));
            if (!player.toString().equals(text(request, "playerProof", 36))
                    || !admitted(instance).contains(player))
                throw new SecurityException("只接受当前已入服玩家的排行请求");
            response.add(
                    "result",
                    rankings.player(
                            instance,
                            player,
                            args.get(1).getAsString(),
                            args.get(2).getAsJsonObject(),
                            fortunes));
        } catch (Exception error) {
            response.addProperty(
                    "error",
                    error instanceof IllegalArgumentException
                                    || error instanceof IllegalStateException
                                    || error instanceof SecurityException
                            ? Objects.toString(error.getMessage(), "排行请求未完成")
                            : "排行数据暂不可用，请稍后重试");
        }
        return response;
    }

    private JsonObject updatesRpc(String instance, JsonObject b) {
        JsonObject response = new JsonObject();
        try {
            if (!config.unified()) throw new IllegalStateException("PlayerHub 更新日志需要统一平台存储");
            if (config.unified() && !text(b, "op", 64).equals("playerHub"))
                throw new SecurityException("玩家更新日志操作未注册");
            JsonArray args = array(object(b, "data"), "args", 3);
            if (args.size() != 3
                    || !args.get(0).isJsonPrimitive()
                    || !args.get(0).getAsJsonPrimitive().isString()
                    || !args.get(1).isJsonPrimitive()
                    || !args.get(1).getAsJsonPrimitive().isString()
                    || !args.get(2).isJsonObject())
                throw new IllegalArgumentException("玩家更新日志请求参数无效");
            String player = uuid(args.get(0).getAsString());
            if (!player.equals(text(b, "playerProof", 36))
                    || !admitted(instance).contains(UUID.fromString(player)))
                throw new SecurityException("只接受已入服玩家本人的更新日志请求");
            response.add(
                    "result",
                    updates.player(
                            instance,
                            player,
                            args.get(1).getAsString(),
                            args.get(2).getAsJsonObject()));
        } catch (Exception error) {
            response.addProperty(
                    "error",
                    error instanceof IllegalArgumentException
                                    || error instanceof IllegalStateException
                                    || error instanceof SecurityException
                            ? Objects.toString(error.getMessage(), "更新日志操作未完成")
                            : "更新日志数据暂不可用，请稍后重试");
        }
        response.addProperty("healthy", store.healthy());
        response.addProperty("revision", updates.revision());
        return response;
    }

    private JsonObject fortuneRpc(String instance, JsonObject b) throws Exception {
        if (fortunes == null) throw new IllegalArgumentException("DailyFortunes 扩展未启用");
        Presence report = presence.get(instance);
        Set<UUID> admitted =
                report != null && report.until() > System.currentTimeMillis()
                        ? report.players()
                        : Set.of();
        JsonObject response = new JsonObject();
        try {
            response =
                    FortuneRpcResponse.success(
                            fortunes.rpc(
                                    text(b, "op", 64),
                                    object(b, "data"),
                                    text(b, "playerProof", 36),
                                    admitted));
            if (Set.of("archive", "recover").contains(text(b, "op", 64))
                    || text(b, "op", 64).equals("playerHub") && communityFeatureWrite(b))
                community.changed();
            if (!text(b, "op", 64).equals("playerHub"))
                rankings.fortuneChanged(UUID.fromString(text(b, "playerProof", 36)));
        } catch (Exception error) {
            response.addProperty("error", fortuneError(error));
        }
        response.addProperty("healthy", bool(fortunes.status(), "database", false));
        return response;
    }

    private static String fortuneError(Exception error) {
        return error instanceof IllegalArgumentException
                        || error instanceof IllegalStateException
                        || error instanceof SecurityException
                ? Objects.toString(error.getMessage(), "抽签操作未完成")
                : "抽签数据暂不可用，请稍后重试";
    }

    private JsonObject titleRpc(String instance, JsonObject b) throws Exception {
        if (!config.titlesEnabled() || !text(b, "extension", 64).equals("memorialtitles"))
            throw new IllegalArgumentException("扩展未启用");
        String op = text(b, "op", 64);
        JsonObject request = object(b, "data");
        JsonArray args = array(request, "args", 16);
        JsonObject response = new JsonObject();
        try {
            Object result;
            if (op.equals("backendBackup")) {
                result =
                        backup(
                                        cn.pixelmc.memorialtitles.domain.Model.JSON.fromJson(
                                                args.get(0), TitleService.Actor.class))
                                .get(30, TimeUnit.SECONDS)
                                .toString();
            } else if (op.equals("backendReload")) {
                reload(
                                cn.pixelmc.memorialtitles.domain.Model.JSON.fromJson(
                                        args.get(0), TitleService.Actor.class))
                        .get(30, TimeUnit.SECONDS);
                result = null;
            } else if (op.equals("playerHub")) {
                if (args.size() != 3
                        || !args.get(0).isJsonPrimitive()
                        || !args.get(0).getAsJsonPrimitive().isString()
                        || !args.get(1).isJsonPrimitive()
                        || !args.get(1).getAsJsonPrimitive().isString()
                        || !args.get(2).isJsonObject())
                    throw new IllegalArgumentException("玩家称号请求参数无效");
                UUID player = UUID.fromString(args.get(0).getAsString());
                String action = args.get(1).getAsString();
                if (!player.toString().equals(text(b, "playerProof", 36))
                        || !admitted(instance).contains(player))
                    throw new SecurityException("只接受已入服玩家本人的称号请求");
                if (!PlayerHubView.ACTIONS.contains(action))
                    throw new IllegalArgumentException("玩家称号操作未注册");
                result =
                        titles.playerHub(player, action, args.get(2).getAsJsonObject())
                                .get(30, TimeUnit.SECONDS);
            } else if (op.equals("saveTitle")) {
                // Determine field presence before turning old wire JSON into a Title. Only the
                // trusted bridge reaches this route. The service still checks admin and revision.
                if (args.size() != 3) throw new IllegalArgumentException("扩展参数不匹配");
                var gson = cn.pixelmc.memorialtitles.domain.Model.JSON;
                var value = args.get(1).getAsJsonObject();
                result =
                        titles.saveTitle(
                                        gson.fromJson(args.get(0), TitleService.Actor.class),
                                        gson.fromJson(value, Title.class),
                                        args.get(2).getAsLong(),
                                        !AdminWebServer.hasSourceLabelField(value))
                                .get(30, TimeUnit.SECONDS);
            } else if (op.equals("avatarUpload")) {
                UUID player = UUID.fromString(args.get(0).getAsString());
                if (!online().contains(player)) throw new SecurityException("玩家不在线");
                web.avatars.uploadFallback(
                        player, args.get(1).getAsString(), args.get(2).getAsString());
                result = null;
            } else {
                Set<String> allowed =
                        Set.of(
                                "reconnect",
                                "login",
                                "notifications",
                                "acknowledgeNotifications",
                                "authorize",
                                "grant",
                                "titleDeletePreview",
                                "deleteTitle",
                                "revoke",
                                "equip",
                                "privacy",
                                "toggleDisplayPosition",
                                "setUnequippedReminder",
                                "settings",
                                "reload",
                                "history",
                                "searchHistory",
                                "migrateIdentity",
                                "changes",
                                "undo",
                                "deletePreview",
                                "deletePlayer",
                                "export",
                                "importPreview",
                                "restoreEmpty");
                if (!allowed.contains(op)) throw new SecurityException("扩展操作未注册");
                if (op.equals("login") && !store.bound(instance))
                    throw new IllegalStateException("当前存档尚未绑定整合包，首登处理等待管理员完成设置");
                if (op.equals("login")
                        && (!args.get(0).getAsString().equals(text(b, "playerProof", 36))
                                || !admitted(instance)
                                        .contains(UUID.fromString(args.get(0).getAsString()))))
                    throw new SecurityException("只接受成功入服玩家的身份报告");
                if (op.equals("setUnequippedReminder")
                        && (args.size() != 2
                                || !args.get(0).getAsString().equals(text(b, "playerProof", 36))
                                || !args.get(1).isJsonPrimitive()
                                || !args.get(1).getAsJsonPrimitive().isBoolean()))
                    throw new SecurityException("只接受已入服玩家本人的提醒开关与布尔参数");
                var method =
                        Arrays.stream(TitleService.class.getMethods())
                                .filter(
                                        m ->
                                                m.getName().equals(op)
                                                        && m.getParameterCount() == args.size()
                                                        && m.getReturnType()
                                                                == CompletableFuture.class)
                                .findFirst()
                                .orElseThrow(() -> new IllegalArgumentException("扩展参数不匹配"));
                if (op.equals("reconnect")) {
                    result = null;
                } else {
                    Object[] values = new Object[args.size()];
                    for (int j = 0; j < values.length; j++)
                        values[j] =
                                cn.pixelmc.memorialtitles.domain.Model.JSON.fromJson(
                                        args.get(j), method.getGenericParameterTypes()[j]);
                    result =
                            ((CompletableFuture<?>) method.invoke(titles, values))
                                    .get(30, TimeUnit.SECONDS);
                    if (op.equals("login") && web != null)
                        web.avatars.login(UUID.fromString(args.get(0).getAsString()));
                }
            }
            response.add("result", cn.pixelmc.memorialtitles.domain.Model.JSON.toJsonTree(result));
        } catch (Exception error) {
            Throwable cause = error;
            while (cause.getCause() != null
                    && (cause instanceof ExecutionException
                            || cause instanceof java.lang.reflect.InvocationTargetException))
                cause = cause.getCause();
            response.addProperty(
                    "error",
                    cause instanceof java.sql.SQLException
                            ? "称号数据库暂不可用"
                            : Objects.toString(cause.getMessage(), "扩展操作失败"));
        }
        response.addProperty("healthy", titles.healthy());
        String revision = boot + ":" + titleRevision.get();
        response.addProperty("revision", revision);
        if (!op.equals("playerHub") && !revision.equals(text(request, "revision", 128)))
            response.add(
                    "snapshot",
                    cn.pixelmc.memorialtitles.domain.Model.JSON.toJsonTree(
                            SnapshotTransfer.of(titles.snapshot())));
        return response;
    }

    private String instance(Map<String, String> q) throws Exception {
        String id = q.getOrDefault("instance", "");
        if (!id.isBlank()) return Wire.id(id);
        var all = store.instances();
        return all.isEmpty() ? "" : all.get(0).get("id").getAsString();
    }

    private JsonObject bootstrap(String instance, String archive, UUID viewer) throws Exception {
        JsonObject out = new JsonObject();
        out.addProperty("version", "0.9.0-dev");
        out.add("instances", JSON.toJsonTree(store.instances()));
        out.add(
                "archives",
                JSON.toJsonTree(instance.isBlank() ? List.of() : store.archives(instance)));
        JsonObject state = instance.isBlank() ? new JsonObject() : store.state(instance, archive);
        avatars(state);
        out.add("state", state);
        out.addProperty("databaseHealthy", true);
        out.add("extensions", extensions());
        if (wenzhou != null)
            wenzhou.addRevisions(
                    out, viewer, boot, wenzhouPlayersRevision.get(), wenzhouConfigRevision.get());
        out.addProperty("communityRevision", community.revision());
        out.addProperty("communityApi", config.unified() ? 1 : 0);
        out.addProperty("settlementApi", config.unified() ? 1 : 0);
        out.addProperty("duoApi", config.unified() ? 1 : 0);
        out.addProperty("duoRevision", duo.revision());
        out.addProperty("newyearApi", config.unified() ? 1 : 0);
        out.addProperty(
                "newyearAvailable",
                config.unified() && !instance.isBlank() && newyear.availableForInstance(instance));
        out.addProperty("newyearRevision", newyear.revision());
        out.addProperty("landmarksApi", config.unified() ? 1 : 0);
        out.addProperty("landmarksRevision", landmarks.revision());
        out.addProperty("rankingsPlusApi", config.unified() ? 1 : 0);
        out.addProperty("rankingsPlusRevision", rankingsPlus.revision());
        out.addProperty("chronicleApi", config.unified() ? 1 : 0);
        out.addProperty("chronicleRevision", chronicle.revision());
        out.addProperty("playerHubRevision", updates.revision());
        out.addProperty("leaderboardsRevision", rankings.revision());
        out.add("leaderboardsRevisions", rankings.revisions());
        out.addProperty("titleRevision", boot + ":" + titleRevision.get());
        out.addProperty("whitelistRevision", whitelist.revision());
        out.addProperty("maintenanceError", maintenanceError);
        out.addProperty("lastBackup", lastBackup);
        out.add("offsiteBackup", offsiteBackupStatus());
        return out;
    }

    JsonObject offsiteBackupStatus() {
        long now = System.currentTimeMillis();
        JsonObject cached = cachedOffsiteStatus;
        if (cached != null && now - offsiteStatusCheckedAt < 15_000L) {
            return cached.deepCopy();
        }
        JsonObject fresh = readOffsiteBackupStatus(resolveOffsiteStatusPath(), now);
        cachedOffsiteStatus = fresh;
        offsiteStatusCheckedAt = now;
        return fresh.deepCopy();
    }

    private Path resolveOffsiteStatusPath() {
        String env = System.getenv("PIXELMC_OFFSITE_BACKUP_STATUS_FILE");
        if (env != null && !env.isBlank()) {
            return Path.of(env.trim());
        }
        Path normalized = data.toAbsolutePath().normalize();
        Path parent = normalized.getParent();
        if (parent != null) {
            Path besideConfig = parent.resolve("offsite-status/status.json");
            if (Files.isRegularFile(besideConfig)) return besideConfig;
        }
        return normalized.resolve("offsite-status/status.json");
    }

    static JsonObject readOffsiteBackupStatus(Path statusFile, long nowMs) {
        JsonObject out = new JsonObject();
        if (statusFile == null
                || Files.isSymbolicLink(statusFile)
                || !Files.isRegularFile(statusFile)) {
            out.addProperty("configured", false);
            out.addProperty("healthy", true);
            return out;
        }
        out.addProperty("configured", true);
        try {
            if (Files.size(statusFile) > 16_384L) {
                throw new IllegalStateException("状态文件体积异常");
            }
            JsonElement parsed =
                    JsonParser.parseString(Files.readString(statusFile, StandardCharsets.UTF_8));
            if (!parsed.isJsonObject()) throw new IllegalStateException("状态文件格式无效");
            JsonObject raw = parsed.getAsJsonObject();
            String state = jsonStr(raw, "state");
            String lastSuccess = jsonStr(raw, "last_success");
            String lastAttempt = jsonStr(raw, "last_attempt");
            String error = jsonStr(raw, "error");
            long staleHours = -1L;
            boolean stale = true;
            if (!lastSuccess.isBlank()) {
                try {
                    long successMs = java.time.Instant.parse(lastSuccess).toEpochMilli();
                    long ageMs = Math.max(0L, nowMs - successMs);
                    staleHours = ageMs / 3_600_000L;
                    stale = ageMs > 24L * 3_600_000L;
                } catch (Exception ignored) {
                    stale = true;
                }
            }
            boolean okState = "ok".equalsIgnoreCase(state);
            boolean healthy = okState && !stale;
            out.addProperty("healthy", healthy);
            out.addProperty("state", state.isBlank() ? "unknown" : state);
            out.addProperty("stale", stale);
            out.addProperty("staleHours", staleHours);
            out.addProperty("lastSuccess", lastSuccess);
            out.addProperty("lastAttempt", lastAttempt);
            if (raw.has("captured_files") && raw.get("captured_files").isJsonPrimitive()) {
                out.addProperty("capturedFiles", raw.get("captured_files").getAsInt());
            }
            if (raw.has("bytes_processed") && raw.get("bytes_processed").isJsonPrimitive()) {
                out.addProperty("bytesProcessed", raw.get("bytes_processed").getAsLong());
            }
            if (!error.isBlank()) {
                out.addProperty("error", error.length() > 240 ? error.substring(0, 240) : error);
            }
            if (!healthy) {
                StringBuilder warning = new StringBuilder();
                if (!okState) {
                    warning.append("数据库异地备份失败");
                    if (staleHours >= 0) {
                        warning.append("（距上次成功已约 ").append(staleHours).append(" 小时）");
                    }
                    if (!error.isBlank()) {
                        String brief = error.length() > 140 ? error.substring(0, 140) + "…" : error;
                        warning.append("：").append(brief);
                    } else {
                        warning.append("，请检查服务器备份服务日志。");
                    }
                } else {
                    warning.append("数据库异地备份已超过 ")
                            .append(Math.max(24L, staleHours))
                            .append(" 小时未成功，请检查服务器定时备份任务。");
                }
                out.addProperty("warning", warning.toString());
            }
            return out;
        } catch (Exception e) {
            out.addProperty("healthy", false);
            out.addProperty("state", "error");
            out.addProperty("stale", true);
            out.addProperty("warning", "数据库异地备份状态文件读取失败，请检查服务器备份服务。");
            return out;
        }
    }

    private static String jsonStr(JsonObject obj, String key) {
        if (!obj.has(key) || obj.get(key).isJsonNull() || !obj.get(key).isJsonPrimitive()) {
            return "";
        }
        return obj.get(key).getAsString().trim();
    }

    private void avatars(JsonObject state) {
        if (web == null) return;
        if (state.has("players"))
            for (JsonElement raw : state.getAsJsonArray("players")) {
                JsonObject p = raw.getAsJsonObject();
                if (!bool(p, "fake", false)) {
                    UUID id = UUID.fromString(text(p, "id", 36));
                    long version = web.avatars.version(id);
                    p.addProperty("avatarVersion", version);
                    p.addProperty("avatarUrl", "/api/manager/avatars/" + id + ".png?v=" + version);
                }
            }
    }

    private JsonArray extensions() throws Exception {
        JsonArray values = new JsonArray();
        for (JsonObject manifest : platform.modules()) {
            JsonObject value = manifest.deepCopy();
            String ns = text(value, "id", 64);
            value.addProperty("registered", true);
            value.addProperty(
                    "enabled",
                    ns.equals("memorialtitles")
                            ? titles != null
                            : ns.equals("dailyfortunes")
                                    ? fortunes != null
                                    : ns.equals("playerhub")
                                            ? config.unified()
                                            : ns.equals(WenzhouAdmin.ID)
                                                    ? wenzhou != null || gameModules.containsKey(ns)
                                                    : gameModules.containsKey(ns));
            value.addProperty(
                    "gameConnected",
                    gameNamespaces.entrySet().stream()
                            .anyMatch(
                                    entry ->
                                            entry.getValue().contains(ns)
                                                    && onlineInstances().contains(entry.getKey())));
            if (ns.equals(WenzhouAdmin.ID)) {
                value.addProperty("savedDataReady", wenzhou != null && wenzhou.ready());
            }
            value.addProperty("storageReady", store.healthy());
            value.addProperty("storageMode", config.storageMode());
            value.addProperty(
                    "scope", value.has("scope") ? value.get("scope").getAsString() : "global");
            value.addProperty(
                    "healthy",
                    store.healthy()
                            && (ns.equals("memorialtitles")
                                    ? titles != null && titles.healthy()
                                    : ns.equals("dailyfortunes")
                                            ? fortunes != null
                                                    && bool(fortunes.status(), "database", false)
                                            : true));
            if (ns.equals("memorialtitles"))
                value.add("capabilities", JSON.toJsonTree(List.of("称号档案", "玩家收藏", "首登奖励", "操作记录")));
            else if (ns.equals("dailyfortunes"))
                value.add("capabilities", JSON.toJsonTree(List.of("签文档案", "玩家签历", "操作记录", "抽签设置")));
            else if (value.has("uiCapabilities"))
                value.add("capabilities", value.get("uiCapabilities"));
            if (ns.equals("memorialtitles") && titles != null) {
                value.addProperty("titles", titles.snapshot().titles().size());
                value.addProperty("players", platform.profiles().getAsJsonArray("players").size());
            }
            values.add(value);
        }
        return values;
    }

    private final AtomicLong wenzhouPlayersRevision = new AtomicLong();
    private final AtomicLong wenzhouConfigRevision = new AtomicLong();

    private JsonObject wenzhouPlatformRequest(JsonObject request) throws Exception {
        JsonObject result = platform.request(WenzhouAdmin.ID, request, online());
        String operation = text(request, "op", 64);
        switch (operation) {
            case "quota.configure", "quota.resetall" -> {
                wenzhouConfigRevision.incrementAndGet();
                wenzhouPlayersRevision.incrementAndGet();
            }
            case "storage.set" -> {
                if (Set.of("access", "agreement").contains(text(request, "field", 32)))
                    wenzhouPlayersRevision.incrementAndGet();
            }
            case "quota.edit",
                            "quota.reset",
                            "quota.open",
                            "quota.charge",
                            "quota.legacy",
                            "quota.sweep" ->
                    wenzhouPlayersRevision.incrementAndGet();
        }
        return result;
    }

    private JsonObject wenzhouTerraRpc(
            String instance, String module, JsonObject request, JsonObject payload, String op) {
        JsonObject result = new JsonObject();
        try {
            if (!WenzhouAdmin.ID.equals(module)
                    || !gameNamespaces.getOrDefault(instance, Set.of()).contains(module))
                throw new SecurityException("该实例未注册问舟扩展");
            if (!Set.of("terra.view", "terra.start", "terra.poll").contains(op))
                throw new IllegalArgumentException("Terra 游戏接口无效");
            String id = text(payload, "player", 36);
            UUID player = UUID.fromString(id);
            if (!player.toString().equals(id)
                    || !id.equals(text(request, "playerProof", 36))
                    || !admitted(instance).contains(player))
                throw new SecurityException("该玩家当前未通过准入");
            if (wenzhou == null) throw new IllegalStateException("Terra 服务尚未接入 Manager");
            return wenzhou.terraBridge(instance, player, op, payload);
        } catch (IllegalArgumentException | IllegalStateException | SecurityException failure) {
            result.addProperty("error", Objects.toString(failure.getMessage(), "Terra 请求无效"));
        } catch (Exception unavailable) {
            result.addProperty("error", "Terra 服务暂不可用，请稍后重试");
        }
        return result;
    }

    private void wenzhouTerraGrantChanged(UUID player) {
        wenzhouPlayersRevision.incrementAndGet();
        wenzhouAccessChanged(player);
    }

    private void wenzhouTerraPlayerQuotaChanged(UUID player) {
        wenzhouPlayersRevision.incrementAndGet();
        wenzhouQuotaChanged(player);
    }

    private void wenzhouTerraConfigChanged() {
        wenzhouConfigRevision.incrementAndGet();
        wenzhouPlayersRevision.incrementAndGet();
        wenzhouQuotaChanged(null);
    }

    private void wenzhouAccessChanged(UUID player) {
        notifyWenzhou("accessChanged", player);
    }

    private void wenzhouQuotaChanged(UUID player) {
        notifyWenzhou("quotaChanged", player);
    }

    private void notifyWenzhou(String operation, UUID player) {
        for (String instance : onlineInstances()) {
            if (!gameNamespaces.getOrDefault(instance, Set.of()).contains(WenzhouAdmin.ID))
                continue;
            if (player != null && !admitted(instance).contains(player)) continue;
            try {
                store.callback(
                        instance,
                        WenzhouAdmin.ID,
                        operation,
                        player == null ? Map.of() : Map.of("player", player.toString()));
            } catch (Exception unavailable) {
                // The grant is already committed. The game checks it on each request.
                System.err.println("WenZhou access updated; game change notification unavailable.");
            }
        }
    }

    private Set<String> onlineInstances() {
        long now = System.currentTimeMillis();
        Set<String> result = new HashSet<>();
        presence.forEach(
                (key, value) -> {
                    if (value.until() > now) result.add(key);
                });
        return result;
    }

    private Set<UUID> admitted(String instance) {
        Presence p = presence.get(instance);
        return p != null && p.until() > System.currentTimeMillis() ? p.players() : Set.of();
    }

    public void initializePlatform() throws Exception {
        updates.migrate();
        platform.register("playerhub", PlayerHubUpdatesStore.manifest());
        if (wenzhou != null) platform.register(WenzhouAdmin.ID, WenzhouAdmin.storageManifest());
        updates.syncPacks();
        if (titles != null)
            platform.register(
                    "memorialtitles",
                    moduleManifest("memorialtitles", TitlesPlatformAdapter.storageManifest()));
        if (fortunes != null)
            platform.register(
                    "dailyfortunes",
                    moduleManifest("dailyfortunes", FortuneBackend.storageManifest()));
        if (fortunes != null)
            fortunes.request(
                    "GET", "/state", new JsonObject(), Map.of(), "platform-init", Set.of());
        platform.backfill();
        platformReady = true;
    }

    private static JsonObject moduleManifest(String namespace, JsonObject manifest) {
        JsonArray rules = new JsonArray();
        if (namespace.equals("memorialtitles")) {
            for (String table :
                    List.of(
                            "mt_players",
                            "mt_owned",
                            "mt_equipped",
                            "mt_receipts",
                            "mt_admins",
                            "mt_notifications",
                            "mt_display_preferences"))
                rules.add(
                        cleanupRule(table, table.equals("mt_players") ? "uuid" : "player", false));
            for (String column : List.of("actor", "target"))
                rules.add(cleanupRule("mt_audit", column, false));
            rules.add(cleanupRule("mt_cell_versions", "cell_key", true));
            rules.add(cleanupRule("mt_changes", "payload", true));
        } else if (namespace.equals("dailyfortunes")) {
            rules.add(cleanupRule("df_players", "uuid", false));
            rules.add(cleanupRule("df_records", "player", false));
            rules.add(cleanupRule("df_requests", "player", false));
            rules.add(cleanupRule("df_hub_preferences", "player", false));
            rules.add(cleanupRule("df_audit", "payload", true));
        }
        manifest.add("playerTables", rules);
        return manifest;
    }

    private static JsonObject cleanupRule(String table, String column, boolean contains) {
        JsonObject rule = new JsonObject();
        rule.addProperty("table", table);
        rule.addProperty("column", column);
        rule.addProperty("contains", contains);
        return rule;
    }

    private void registerGameModules(String instance, JsonObject info) throws Exception {
        if (!info.has("extensions")) return;
        Set<String> present = new HashSet<>();
        for (JsonElement element : array(info, "extensions", 64)) {
            JsonObject module = element.getAsJsonObject();
            String ns = text(module, "id", 64);
            if (!module.has("storage")) continue;
            present.add(ns);
            if (module.equals(gameModules.get(ns))) continue;
            JsonObject manifest = object(module, "storage");
            if (ns.equals(WenzhouAdmin.ID)) {
                JsonObject canonical = WenzhouAdmin.storageManifest();
                long version =
                        number(manifest, "version", 1, 1, canonical.get("version").getAsInt());
                if (version >= 2 && !WenzhouAdmin.matchesStorageManifest(manifest, (int) version))
                    throw new IllegalArgumentException("问舟存储清单不匹配");
                // v1 clients still use the same access/agreement fields. Table ownership is
                // service-defined.
                platform.register(ns, canonical);
            } else if (!ns.equals("memorialtitles")
                    && !ns.equals("dailyfortunes")
                    && !ns.equals("playerhub")) {
                if (manifest.has("tables") && !manifest.getAsJsonArray("tables").isEmpty())
                    throw new SecurityException("Only native service adapters own SQL tables");
                platform.register(ns, manifest);
            }
            gameModules.put(ns, module.deepCopy());
        }
        gameNamespaces.put(instance, Set.copyOf(present));
        gameModules
                .keySet()
                .removeIf(
                        ns -> gameNamespaces.values().stream().noneMatch(set -> set.contains(ns)));
    }

    private java.util.function.Function<JsonObject, JsonObject> platformHook(String namespace) {
        return request -> {
            try {
                String op = text(request, "op", 64);
                if (op.startsWith("storage.") && !config.unified())
                    throw new IllegalStateException("命名空间存储需要先迁移到统一平台");
                if (op.equals("avatars.version")) {
                    JsonObject value = new JsonObject();
                    value.addProperty(
                            "version",
                            web == null
                                    ? 0
                                    : web.avatars.version(
                                            UUID.fromString(text(request, "player", 36))));
                    return value;
                }
                if (op.equals("avatars.head")) {
                    JsonObject value = new JsonObject();
                    value.addProperty(
                            "png",
                            Base64.getEncoder()
                                    .encodeToString(
                                            web.avatars.head(
                                                    UUID.fromString(text(request, "player", 36)))));
                    return value;
                }
                if (op.equals("avatars.upload")) {
                    UUID id = UUID.fromString(text(request, "player", 36));
                    if (!online().contains(id)) throw new SecurityException("Player not admitted");
                    web.avatars.uploadFallback(
                            id, text(request, "nonce", 128), text(request, "png", 1048576));
                    JsonObject out = new JsonObject();
                    out.addProperty("ok", true);
                    return out;
                }
                if (op.equals("titles.mirror")) {
                    mirror();
                    JsonObject value = new JsonObject();
                    value.addProperty("ok", true);
                    return value;
                }
                if (op.equals("titles.definitions"))
                    return JSON.toJsonTree(AdminWebServer.definitions(titles.snapshot()))
                            .getAsJsonObject();
                if (WenzhouAdmin.ID.equals(namespace)) return wenzhouPlatformRequest(request);
                return platform.request(namespace, request, online());
            } catch (RuntimeException e) {
                throw e;
            } catch (Exception e) {
                throw new IllegalStateException("平台服务暂不可用", e);
            }
        };
    }

    private boolean platformRoute(HttpExchange e, String path, UUID actor) throws Exception {
        boolean post = e.getRequestMethod().equals("POST");
        if (path.startsWith("/api/manager/player-delete/")
                || path.equals("/api/manager/player-recoveries")
                || path.equals("/api/manager/player-restore")) {
            if (!config.unified()) throw new IllegalStateException("全局资料操作需要先迁移到统一平台存储");
            PlatformDeletion deletion = new PlatformDeletion(store, platform, web.avatars);
            if (path.equals("/api/manager/player-recoveries") && !post) {
                json(e, 200, deletion.recoveries());
                return true;
            }
            if (!post) throw new IllegalArgumentException("需要POST");
            for (JsonObject instance : store.instances())
                if (!instance.get("stopped").getAsBoolean()
                        && System.currentTimeMillis() - instance.get("lastSeen").getAsLong()
                                > 10000)
                    throw new IllegalStateException("游戏连接中断，无法确认玩家已离线，请恢复连接后再操作");
            JsonObject b = body(e);
            if (path.equals("/api/manager/player-restore")) {
                deletion.restore(actor, text(b, "recovery", 36), online());
                updates.changed();
                community.changed();
                duo.changed();
                newyear.changed();
                landmarks.changed();
                chronicle.changed();
                rankings.invalidateAll();
                rankingsPlus.rebuildStarlampValues();
                if (titles != null) titles.reconnect().get(15, TimeUnit.SECONDS);
                json(e, 200, Map.of("ok", true));
                return true;
            }
            UUID player = UUID.fromString(text(b, "player", 36));
            if (config.owners().contains(player)
                    || web.accounts.list().stream().anyMatch(a -> a.endsWith(" → " + player)))
                throw new IllegalStateException("此玩家关联平台管理员或网页账号，请先单独处理账号；本入口不删除管理身份");
            if (path.endsWith("/preview")) {
                json(e, 200, deletion.preview(player, online()));
                return true;
            }
            if (!path.endsWith("/confirm") || !bool(b, "confirm", false))
                throw new IllegalArgumentException("需要明确二次确认");
            String recovery =
                    deletion.delete(
                            actor,
                            player,
                            text(b, "stamp", 64),
                            text(b, "confirmName", 64),
                            online());
            updates.changed();
            community.changed();
            duo.changed();
            newyear.changed();
            landmarks.changed();
            chronicle.changed();
            rankings.invalidateAll();
            rankingsPlus.rebuildStarlampValues();
            if (titles != null) titles.reconnect().get(15, TimeUnit.SECONDS);
            json(e, 200, Map.of("ok", true, "recovery", recovery));
            return true;
        }
        if (path.equals("/api/manager/backup-policy")) {
            if (post) {
                JsonObject b = body(e);
                platform.retention((int) number(b, "retentionDays", -1, 1, 3650), actor.toString());
            }
            json(
                    e,
                    200,
                    Map.of(
                            "retentionDays",
                            platform.retention(config.backupRetentionDays()),
                            "intervalHours",
                            12));
            return true;
        }
        if (path.equals("/api/manager/profiles") && !post) {
            json(e, 200, platform.profiles());
            return true;
        }
        if (path.startsWith("/api/avatars/") && !post) {
            String tail = path.substring("/api/avatars/".length());
            if (!tail.endsWith(".png")) throw new IllegalArgumentException("头像路径无效");
            UUID id = UUID.fromString(tail.substring(0, tail.length() - 4));
            if (platform.profile(id.toString()).get("profile").isJsonNull())
                throw new IllegalArgumentException("玩家未登记");
            byte[] bytes = web.avatars.head(id);
            e.getResponseHeaders().set("Content-Type", "image/png");
            e.sendResponseHeaders(200, bytes.length);
            e.getResponseBody().write(bytes);
            return true;
        }
        if (path.startsWith("/api/extensions/")) {
            if (!config.unified()) throw new IllegalStateException("命名空间存储需要先迁移到统一平台");
            String[] parts = path.substring("/api/extensions/".length()).split("/");
            if (parts.length != 3
                    || !parts[1].equals("storage")
                    || !Set.of("get", "set").contains(parts[2])
                    || !post) throw new IllegalArgumentException("扩展存储路由无效");
            if (parts[0].equals(WenzhouAdmin.ID)) throw new SecurityException("问舟玩家权限和回执由问舟接口管理");
            JsonObject request = body(e);
            request.addProperty("op", "storage." + parts[2]);
            json(e, 200, platform.request(parts[0], request, online()));
            return true;
        }
        boolean daily = path.startsWith("/api/dailyfortunes/");
        if (daily && !config.unified()) return false;
        String local =
                daily
                        ? path.substring("/api/dailyfortunes".length())
                        : path.substring(Math.min(4, path.length()));
        if (!Set.of(
                                "/backup",
                                "/backups",
                                "/backup/download",
                                "/backup/checksum",
                                "/backup/verify",
                                "/backup-preview")
                        .contains(local)
                && !local.startsWith("/backups/")) return false;
        Path folder = data.resolve("backups/manager").toAbsolutePath().normalize();
        if (local.equals("/backup") && post) {
            json(e, 200, Map.of("file", backupAll().getFileName().toString(), "scope", "platform"));
            return true;
        }
        if (local.equals("/backups") && !post) {
            List<Map<String, Object>> result = new ArrayList<>();
            if (Files.isDirectory(folder))
                try (var files = Files.list(folder)) {
                    for (Path file :
                            files.filter(
                                            p ->
                                                    p.getFileName()
                                                            .toString()
                                                            .matches(
                                                                    "manager-[0-9]+-[0-9a-f]{8}\\.zip"))
                                    .sorted(Comparator.reverseOrder())
                                    .limit(2000)
                                    .toList())
                        result.add(
                                Map.of(
                                        "file",
                                        file.getFileName().toString(),
                                        "bytes",
                                        Files.size(file),
                                        "modified",
                                        Files.getLastModifiedTime(file).toMillis(),
                                        "checksum",
                                        Files.isRegularFile(
                                                file.resolveSibling(
                                                        file.getFileName() + ".sha256")),
                                        "scope",
                                        "platform"));
                }
            json(e, 200, daily ? Map.of("rows", result) : result);
            return true;
        }
        if (local.equals("/backup-preview") && post) {
            JsonObject b = body(e);
            String name = text(b, "file", 160);
            json(e, 200, backupPreview(folder, name));
            return true;
        }
        if (local.equals("/backup/verify") && !post) {
            json(e, 200, backupPreview(folder, query(e).getOrDefault("file", "")));
            return true;
        }
        if (!post) {
            String name =
                    Set.of("/backup/download", "/backup/checksum", "/backup/verify").contains(local)
                            ? query(e).getOrDefault("file", "")
                            : local.substring("/backups/".length())
                                    .replaceFirst("/(download|checksum)$", "");
            if (!name.matches("manager-[0-9]+-[0-9a-f]{8}\\.zip"))
                throw new IllegalArgumentException("备份文件名无效");
            Path file =
                    folder.resolve(
                            name
                                    + ((local.endsWith("/checksum")
                                                    || local.equals("/backup/checksum"))
                                            ? ".sha256"
                                            : ""));
            if (Files.isSymbolicLink(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS))
                throw new IllegalArgumentException("备份不存在");
            e.getResponseHeaders()
                    .set(
                            "Content-Type",
                            (local.endsWith("/checksum") || local.equals("/backup/checksum"))
                                    ? "text/plain; charset=utf-8"
                                    : "application/zip");
            e.getResponseHeaders()
                    .set(
                            "Content-Disposition",
                            "attachment; filename=\"" + file.getFileName() + "\"");
            e.sendResponseHeaders(200, Files.size(file));
            Files.copy(file, e.getResponseBody());
            return true;
        }
        throw new IllegalArgumentException("平台备份恢复仅支持停服后空库恢复");
    }

    private Map<String, Object> backupPreview(Path folder, String name) throws Exception {
        if (!name.matches("manager-[0-9]+-[0-9a-f]{8}\\.zip"))
            throw new IllegalArgumentException("备份文件名无效");
        Path file = folder.resolve(name), sha = folder.resolve(name + ".sha256");
        if (Files.isSymbolicLink(file) || !Files.isRegularFile(file) || !Files.isRegularFile(sha))
            throw new IllegalArgumentException("备份或校验文件不存在");
        String actual = ManagerBackup.checksum(file);
        if (!Files.readString(sha).strip().split("\\s+")[0].equals(actual))
            throw new IllegalStateException("备份校验失败");
        try (var zip = new java.util.zip.ZipFile(file.toFile())) {
            JsonObject manifest;
            try (var in = zip.getInputStream(zip.getEntry("manifest.json"))) {
                manifest =
                        JsonParser.parseString(
                                        new String(in.readAllBytes(), StandardCharsets.UTF_8))
                                .getAsJsonObject();
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("file", name);
            out.put("valid", true);
            out.put("verified", true);
            out.put("checksum", actual);
            out.put("scope", "platform");
            out.put("createdAt", manifest.get("createdAt").getAsLong());
            out.put("tables", manifest.getAsJsonArray("tables").size());
            out.put("message", "完整平台备份校验通过；恢复需停止游戏和网页，在空库执行 restore。");
            return out;
        }
    }

    @Override
    public boolean adminRoute(HttpExchange e, String path, UUID actorId, BooleanSupplier authorized)
            throws Exception {
        // The owner-only model call does not access the module store. Keep upstream latency
        // outside the lock used for player deletion and restore.
        if (path.equals(WenzhouAdmin.PREFIX + "openai.respond")) {
            return adminRouteLocked(e, path, actorId, authorized);
        }
        boolean destructive =
                path.startsWith("/api/manager/player-delete/")
                        || path.equals("/api/manager/player-restore");
        java.util.concurrent.locks.Lock gate =
                destructive
                        ? moduleGate.writeLock()
                        : path.startsWith("/api/manager/") ? null : moduleGate.readLock();
        if (gate != null) gate.lock();
        try {
            return adminRouteLocked(e, path, actorId, authorized);
        } finally {
            if (gate != null) gate.unlock();
        }
    }

    private static final Set<String> TOKEN_UPDATES_PATHS =
            Set.of(
                    "/api/playerhub/state",
                    "/api/playerhub/packs",
                    "/api/playerhub/entries",
                    "/api/playerhub/entry",
                    "/api/playerhub/entry/save",
                    "/api/playerhub/entry/status",
                    "/api/playerhub/entry/pin");

    @Override
    public boolean tokenRoute(
            HttpExchange e,
            String path,
            PlatformApiTokens.TokenRecord token,
            BooleanSupplier authorized)
            throws Exception {
        if (!TOKEN_UPDATES_PATHS.contains(path) || !token.canDraftUpdates()) {
            return false;
        }
        java.util.concurrent.locks.Lock gate = moduleGate.readLock();
        gate.lock();
        try {
            if (!authorized.getAsBoolean()) {
                json(e, 403, Map.of("error", "API令牌或管理授权已失效"));
                return true;
            }
            if (!config.unified()) {
                throw new IllegalStateException("PlayerHub 更新日志需要统一平台存储");
            }
            String actor = "token:" + token.id() + ":" + token.player();
            playerJson(
                    e,
                    200,
                    updates.tokenAdmin(
                            e.getRequestMethod(),
                            path.substring("/api/playerhub".length()),
                            e.getRequestMethod().equals("POST") ? body(e) : new JsonObject(),
                            query(e),
                            actor,
                            token.canPublishUpdates()));
        } catch (SecurityException denied) {
            json(e, 403, Map.of("error", Objects.toString(denied.getMessage(), "操作未获授权")));
        } catch (IllegalArgumentException invalid) {
            json(e, 400, Map.of("error", Objects.toString(invalid.getMessage(), "请求参数无效")));
        } catch (IllegalStateException conflict) {
            json(e, 409, Map.of("error", Objects.toString(conflict.getMessage(), "内容已改变，请刷新")));
        } catch (Exception unavailable) {
            json(e, 503, Map.of("error", "更新日志数据暂不可用，请稍后重试"));
        } finally {
            gate.unlock();
        }
        return true;
    }

    private boolean adminRouteLocked(
            HttpExchange e, String path, UUID actorId, BooleanSupplier authorized)
            throws Exception {
        TitleService.Actor actor = new TitleService.Actor(actorId, actorId.toString(), false, true);
        if (path.startsWith(WenzhouAdmin.PREFIX)) {
            if (wenzhou == null) {
                json(e, 503, Map.of("error", "问舟已保存的数据尚未接入 Manager"));
            } else {
                wenzhou.handle(e, path.substring(WenzhouAdmin.PREFIX.length()), actorId);
            }
            return true;
        }
        if (path.startsWith("/api/playerhub/newyear/")) {
            try {
                if (!config.unified()) throw new IllegalStateException("元旦活动需要统一平台存储");
                Map<String, String> q = query(e);
                JsonObject payload;
                if (e.getRequestMethod().equals("POST") || e.getRequestMethod().equals("PUT")) {
                    payload = body(e);
                } else {
                    payload = new JsonObject();
                    if (q.containsKey("page")) payload.addProperty("page", Integer.parseInt(q.get("page")));
                    if (q.containsKey("pageSize"))
                        payload.addProperty("pageSize", Integer.parseInt(q.get("pageSize")));
                    if (q.containsKey("archiveId")) payload.addProperty("archiveId", q.get("archiveId"));
                    if (q.containsKey("q")) payload.addProperty("q", q.get("q"));
                    if (q.containsKey("hidden")) payload.addProperty("hidden", q.get("hidden"));
                }
                if (payload.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8).length
                        > 8192) throw new IllegalArgumentException("元旦活动请求过大");
                playerJson(
                        e,
                        200,
                        newyear.admin(
                                instance(q),
                                e.getRequestMethod(),
                                path.substring("/api/playerhub/newyear".length()),
                                payload,
                                actorId.toString(),
                                titles));
            } catch (SecurityException denied) {
                json(e, 403, Map.of("error", Objects.toString(denied.getMessage(), "操作未获授权")));
            } catch (IllegalArgumentException invalid) {
                json(e, 400, Map.of("error", Objects.toString(invalid.getMessage(), "参数无效")));
            } catch (IllegalStateException conflict) {
                json(e, 409, Map.of("error", Objects.toString(conflict.getMessage(), "内容已更新")));
            } catch (Exception unavailable) {
                json(e, 503, Map.of("error", "元旦活动数据暂不可用，请稍后重试"));
            }
            return true;
        }
        if (path.startsWith("/api/playerhub/landmarks/")) {
            try {
                if (!config.unified()) throw new IllegalStateException("旅人地标需要统一平台存储");
                Map<String, String> q = query(e);
                JsonObject payload;
                if (e.getRequestMethod().equals("POST") || e.getRequestMethod().equals("PUT")) {
                    payload = body(e);
                } else {
                    payload = new JsonObject();
                    if (q.containsKey("page")) payload.addProperty("page", Integer.parseInt(q.get("page")));
                    if (q.containsKey("pageSize"))
                        payload.addProperty("pageSize", Integer.parseInt(q.get("pageSize")));
                    if (q.containsKey("archiveId")) payload.addProperty("archiveId", q.get("archiveId"));
                }
                if (payload.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8).length
                        > 8192) throw new IllegalArgumentException("地标管理请求过大");
                playerJson(
                        e,
                        200,
                        landmarks.admin(
                                instance(q),
                                e.getRequestMethod(),
                                path.substring("/api/playerhub/landmarks".length()),
                                payload,
                                actorId.toString()));
            } catch (SecurityException denied) {
                json(e, 403, Map.of("error", Objects.toString(denied.getMessage(), "操作未获授权")));
            } catch (IllegalArgumentException invalid) {
                json(e, 400, Map.of("error", Objects.toString(invalid.getMessage(), "参数无效")));
            } catch (IllegalStateException conflict) {
                json(e, 409, Map.of("error", Objects.toString(conflict.getMessage(), "内容已更新")));
            } catch (Exception unavailable) {
                json(e, 503, Map.of("error", "地标数据暂不可用，请稍后重试"));
            }
            return true;
        }
        if (path.startsWith("/api/playerhub/chronicle/")) {
            try {
                if (!config.unified()) throw new IllegalStateException("方寸史诗需要统一平台存储");
                Map<String, String> q = query(e);
                JsonObject payload;
                if (e.getRequestMethod().equals("POST") || e.getRequestMethod().equals("PUT")) {
                    payload = body(e);
                } else {
                    payload = new JsonObject();
                    if (q.containsKey("archiveId")) payload.addProperty("archiveId", q.get("archiveId"));
                }
                if (payload.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8).length
                        > 131_072) throw new IllegalArgumentException("方寸史诗管理请求过大");
                playerJson(
                        e,
                        200,
                        chronicle.admin(
                                instance(q),
                                e.getRequestMethod(),
                                path.substring("/api/playerhub/chronicle".length()),
                                payload,
                                actorId.toString()));
            } catch (SecurityException denied) {
                json(e, 403, Map.of("error", Objects.toString(denied.getMessage(), "操作未获授权")));
            } catch (IllegalArgumentException invalid) {
                json(e, 400, Map.of("error", Objects.toString(invalid.getMessage(), "参数无效")));
            } catch (IllegalStateException conflict) {
                json(e, 409, Map.of("error", Objects.toString(conflict.getMessage(), "内容已更新")));
            } catch (Exception unavailable) {
                json(e, 503, Map.of("error", "方寸史诗数据暂不可用，请稍后重试"));
            }
            return true;
        }
        if (path.startsWith("/api/playerhub/settlement/")) {
            try {
                if (!config.unified()) throw new IllegalStateException("结章结算需要统一平台存储");
                Map<String, String> q = query(e);
                JsonObject payload =
                        e.getRequestMethod().equals("POST") ? body(e) : new JsonObject();
                if (payload.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8).length
                        > 8192) throw new IllegalArgumentException("结章结算请求过大");
                playerJson(
                        e,
                        200,
                        settlement.admin(
                                instance(q),
                                e.getRequestMethod(),
                                path.substring("/api/playerhub/settlement".length()),
                                payload,
                                actorId.toString(),
                                titles));
            } catch (SecurityException denied) {
                json(e, 403, Map.of("error", Objects.toString(denied.getMessage(), "操作未获授权")));
            } catch (IllegalArgumentException invalid) {
                json(e, 400, Map.of("error", Objects.toString(invalid.getMessage(), "参数无效")));
            } catch (IllegalStateException conflict) {
                json(e, 409, Map.of("error", Objects.toString(conflict.getMessage(), "内容已更新")));
            } catch (Exception unavailable) {
                json(e, 503, Map.of("error", "结章结算数据暂不可用，请稍后重试"));
            }
            return true;
        }
        if (path.startsWith("/api/playerhub/community/")) {
            try {
                if (!config.unified()) throw new IllegalStateException("社区功能需要统一平台存储");
                Map<String, String> q = query(e);
                JsonObject payload =
                        e.getRequestMethod().equals("POST") ? body(e) : new JsonObject();
                if (payload.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8).length
                        > 8192) throw new IllegalArgumentException("社区请求过大");
                playerJson(
                        e,
                        200,
                        community.admin(
                                instance(q),
                                e.getRequestMethod(),
                                path.substring("/api/playerhub/community".length()),
                                payload,
                                q,
                                actorId.toString(),
                                titles,
                                fortunes,
                                online()));
            } catch (SecurityException denied) {
                json(e, 403, Map.of("error", Objects.toString(denied.getMessage(), "操作未获授权")));
            } catch (IllegalArgumentException invalid) {
                json(e, 400, Map.of("error", Objects.toString(invalid.getMessage(), "参数无效")));
            } catch (IllegalStateException conflict) {
                json(e, 409, Map.of("error", Objects.toString(conflict.getMessage(), "内容已更新")));
            } catch (Exception unavailable) {
                json(e, 503, Map.of("error", "社区数据暂不可用，请稍后重试"));
            }
            return true;
        }
        if (path.equals("/api/playerhub/leaderboards")) {
            if (!e.getRequestMethod().equals("GET")) throw new IllegalArgumentException("排行为只读接口");
            if (!config.unified()) throw new IllegalStateException("玩家排行需要统一平台存储");
            Map<String, String> query = query(e);
            playerJson(e, 200, rankings.admin(instance(query), actorId, query, fortunes));
            return true;
        }
        if (path.startsWith("/api/playerhub/")) {
            try {
                if (!config.unified()) throw new IllegalStateException("PlayerHub 更新日志需要统一平台存储");
                playerJson(
                        e,
                        200,
                        updates.admin(
                                e.getRequestMethod(),
                                path.substring("/api/playerhub".length()),
                                e.getRequestMethod().equals("POST") ? body(e) : new JsonObject(),
                                query(e),
                                actorId.toString(),
                                profileName(actorId)));
            } catch (SecurityException denied) {
                json(e, 403, Map.of("error", Objects.toString(denied.getMessage(), "操作未获授权")));
            } catch (IllegalArgumentException invalid) {
                json(e, 400, Map.of("error", Objects.toString(invalid.getMessage(), "请求参数无效")));
            } catch (IllegalStateException conflict) {
                json(e, 409, Map.of("error", Objects.toString(conflict.getMessage(), "内容已改变，请刷新")));
            } catch (Exception unavailable) {
                json(e, 503, Map.of("error", "更新日志数据暂不可用，请稍后重试"));
            }
            return true;
        }
        if (platformRoute(e, path, actorId)) return true;
        if (titlesAdapter != null && titlesAdapter.handle(e, path, actorId, online())) return true;
        if (path.startsWith("/api/dailyfortunes/")) {
            if (fortunes == null) {
                json(e, 404, Map.of("error", "DailyFortunes 扩展未启用"));
                return true;
            }
            String method = e.getRequestMethod();
            if (!method.equals("GET") && !method.equals("POST")) {
                json(e, 405, Map.of("error", "仅支持 GET / POST"));
                return true;
            }
            try {
                JsonObject fortuneResult =
                        fortunes.request(
                                method,
                                path.substring("/api/dailyfortunes".length()),
                                method.equals("POST") ? body(e) : new JsonObject(),
                                query(e),
                                actor.player().toString(),
                                online());
                if (config.unified() && method.equals("POST")) {
                    rankings.invalidateAll();
                    community.changed();
                }
                json(e, 200, fortuneResult);
            } catch (SecurityException denied) {
                json(e, 403, Map.of("error", fortuneError(denied)));
            } catch (IllegalArgumentException invalid) {
                json(e, 400, Map.of("error", fortuneError(invalid)));
            } catch (IllegalStateException conflict) {
                json(e, 409, Map.of("error", fortuneError(conflict)));
            } catch (Exception unavailable) {
                json(e, 503, Map.of("error", "抽签数据暂不可用，请稍后重试"));
            }
            return true;
        }
        if (!path.startsWith("/api/manager/")) return false;
        var q = query(e);
        String instance = instance(q), archive = q.getOrDefault("archive", "");
        boolean post = e.getRequestMethod().equals("POST");
        if (path.startsWith("/api/manager/avatars/") && !post) {
            String tail = path.substring("/api/manager/avatars/".length());
            if (!tail.endsWith(".png")) throw new IllegalArgumentException("头像路径无效");
            UUID id = UUID.fromString(tail.substring(0, tail.length() - 4));
            boolean known = !platform.profile(id.toString()).get("profile").isJsonNull();
            if (!known && !config.owners().contains(id) && !whitelist.isKnown(instance, id))
                throw new IllegalArgumentException("玩家未登记");
            byte[] bytes;
            if (known) bytes = web.avatars.head(id);
            else
                try (var in =
                        getClass()
                                .getResourceAsStream(
                                        "/web/default-heads/"
                                                + Math.floorMod(id.hashCode(), 18)
                                                + ".png")) {
                    bytes = Objects.requireNonNull(in).readAllBytes();
                }
            e.getResponseHeaders().set("Content-Type", "image/png");
            e.sendResponseHeaders(200, bytes.length);
            e.getResponseBody().write(bytes);
            return true;
        }
        switch (path) {
            case "/api/manager/bootstrap", "/api/manager/state" -> {
                if (post) throw new IllegalArgumentException("只读接口");
                json(e, 200, bootstrap(instance, archive, actor.player()));
            }
            case "/api/manager/events" -> {
                if (post) throw new IllegalArgumentException("只读接口");
                stream(e, instance, archive, actor.player(), authorized);
            }
            case "/api/manager/archives" -> {
                if (!post) {
                    json(e, 200, store.archives(instance));
                    break;
                }
                JsonObject created = store.createArchive(body(e), actor.player().toString());
                syncPack();
                if (config.unified()) {
                    updates.syncPacks();
                    community.changed();
                    chronicle.changed();
                }
                json(e, 200, created);
            }
            case "/api/manager/archive" -> {
                if (!post) throw new IllegalArgumentException("需要POST");
                JsonObject b = body(e);
                store.archive(text(b, "id", 36), actor.player().toString());
                if (config.unified()) {
                    updates.syncPacks();
                    community.changed();
                    chronicle.changed();
                }
                json(e, 200, Map.of("ok", true));
            }
            case "/api/manager/import/preview", "/api/manager/import/confirm" -> {
                if (!post) throw new IllegalArgumentException("需要POST");
                JsonObject b = body(e);
                if (path.endsWith("confirm")
                        && !text(b, "checksum", 64).equals(digest(JSON.toJson(object(b, "file")))))
                    throw new IllegalArgumentException("导入文件已改变");
                json(
                        e,
                        200,
                        store.importLegacy(
                                text(b, "archiveId", 36),
                                object(b, "file"),
                                actor.player().toString(),
                                path.endsWith("confirm")));
            }
            case "/api/manager/players" -> {
                if (post) throw new IllegalArgumentException("只读接口");
                JsonObject state = store.state(instance, archive);
                String target = state.get("archiveId").getAsString();
                if (state.get("historical").getAsBoolean()) q.put("historical", "true");
                JsonObject result =
                        target.isEmpty()
                                ? new JsonObject()
                                : store.players(
                                        target,
                                        q,
                                        state.get("connected").getAsBoolean()
                                                && !state.get("historical").getAsBoolean());
                if (!result.has("rows")) {
                    result.add("rows", new JsonArray());
                    result.addProperty("total", 0);
                }
                for (JsonElement raw : result.getAsJsonArray("rows")) {
                    JsonObject p = raw.getAsJsonObject();
                    UUID id = UUID.fromString(text(p, "id", 36));
                    long version = web.avatars.version(id);
                    p.addProperty("avatarVersion", version);
                    p.addProperty("avatarUrl", "/api/manager/avatars/" + id + ".png?v=" + version);
                }
                json(e, 200, result);
            }
            case "/api/manager/lifetime" -> {
                if (post) throw new IllegalArgumentException("只读接口");
                json(e, 200, store.lifetime(q.getOrDefault("player", "")));
            }
            case "/api/manager/logins" -> {
                if (post) throw new IllegalArgumentException("只读接口");
                String target = store.state(instance, archive).get("archiveId").getAsString();
                json(
                        e,
                        200,
                        target.isEmpty()
                                ? Map.of("rows", List.of(), "total", 0, "page", 0, "size", 8)
                                : store.logins(
                                        target,
                                        q.getOrDefault("player", ""),
                                        integer(q, "page", 0, 0, 1000000),
                                        integer(q, "size", 8, 1, 100)));
            }
            case "/api/manager/performance" -> {
                if (post) throw new IllegalArgumentException("只读接口");
                JsonObject state = store.state(instance, archive);
                long window = Long.parseLong(q.getOrDefault("window", "300000"));
                json(
                        e,
                        200,
                        state.get("historical").getAsBoolean()
                                        || !state.has("runId")
                                        || state.get("runId").isJsonNull()
                                ? List.of()
                                : store.metrics(
                                        instance,
                                        state.get("runId").getAsString(),
                                        window,
                                        System.currentTimeMillis()));
            }
            case "/api/manager/long-ticks" -> {
                if (post) throw new IllegalArgumentException("只读接口");
                JsonObject state = store.state(instance, archive);
                json(
                        e,
                        200,
                        state.get("historical").getAsBoolean()
                                        || !state.has("runId")
                                        || state.get("runId").isJsonNull()
                                ? Map.of("rows", List.of(), "total", 0, "events", 0)
                                : store.longTickPage(
                                        instance,
                                        state.get("runId").getAsString(),
                                        integer(q, "threshold", 50, 50, 200),
                                        integer(q, "page", 0, 0, 1000000),
                                        System.currentTimeMillis()));
            }
            case "/api/manager/command" -> {
                if (post) {
                    JsonObject b = body(e);
                    String selected = text(b, "archiveId", 36);
                    JsonObject state = store.state(instance, selected);
                    if (state.get("historical").getAsBoolean())
                        throw new IllegalStateException("历史档案只读");
                    json(e, 200, store.command(instance, b, actor.player().toString()));
                } else json(e, 200, store.commandResult(instance, q.getOrDefault("id", "")));
            }
            case "/api/manager/backup" -> {
                if (!post) throw new IllegalArgumentException("需要POST");
                json(e, 200, Map.of("file", backupAll().getFileName().toString()));
            }
            case "/api/manager/whitelist/state" -> {
                if (post) throw new IllegalArgumentException("只读接口");
                json(e, 200, whitelistState(instance, archive));
            }
            case "/api/manager/whitelist/approve" -> {
                if (!post) throw new IllegalArgumentException("需要POST");
                JsonObject b = body(e);
                whitelist.approveBlocked(
                        instance,
                        text(b, "playerId", 36),
                        text(b, "code", 32),
                        text(b, "note", 240),
                        actorLabel(actor));
                json(e, 200, whitelistState(instance, archive));
            }
            case "/api/manager/whitelist/dismiss" -> {
                if (!post) throw new IllegalArgumentException("需要POST");
                JsonObject b = body(e);
                whitelist.dismissBlocked(instance, text(b, "playerId", 36), actorLabel(actor));
                json(e, 200, whitelistState(instance, archive));
            }
            case "/api/manager/whitelist/add" -> {
                if (!post) throw new IllegalArgumentException("需要POST");
                JsonObject b = body(e);
                whitelist.addManual(
                        instance,
                        text(b, "identifier", 64),
                        text(b, "note", 240),
                        actorLabel(actor));
                json(e, 200, whitelistState(instance, archive));
            }
            case "/api/manager/whitelist/import" -> {
                if (!post) throw new IllegalArgumentException("需要POST");
                JsonObject b = body(e);
                JsonArray ids = array(b, "playerIds", 500);
                List<String> list = new ArrayList<>(ids.size());
                for (JsonElement el : ids) {
                    if (!el.isJsonPrimitive()) throw new IllegalArgumentException("玩家列表格式无效");
                    list.add(el.getAsString());
                }
                JsonObject st =
                        instance.isBlank() ? new JsonObject() : store.state(instance, archive);
                String activeArchive = st.has("archiveId") ? st.get("archiveId").getAsString() : "";
                whitelist.importHistory(
                        instance, activeArchive, list, text(b, "note", 240), actorLabel(actor));
                json(e, 200, whitelistState(instance, archive));
            }
            case "/api/manager/whitelist/note" -> {
                if (!post) throw new IllegalArgumentException("需要POST");
                JsonObject b = body(e);
                whitelist.updateNote(
                        instance, text(b, "playerId", 36), text(b, "note", 240), actorLabel(actor));
                json(e, 200, whitelistState(instance, archive));
            }
            case "/api/manager/whitelist/remove" -> {
                if (!post) throw new IllegalArgumentException("需要POST");
                JsonObject b = body(e);
                String playerId = text(b, "playerId", 36);
                boolean kickIfOnline = bool(b, "kickIfOnline", false);
                whitelist.removeMember(instance, playerId, kickIfOnline, actorLabel(actor));
                if (kickIfOnline) {
                    store.enqueueKickIfConnected(instance, playerId, actorLabel(actor));
                }
                json(e, 200, whitelistState(instance, archive));
            }
            case "/api/manager/whitelist/toggle" -> {
                if (!post) throw new IllegalArgumentException("需要POST");
                JsonObject b = body(e);
                whitelist.toggleEnabled(instance, bool(b, "enabled", false), actorLabel(actor));
                json(e, 200, whitelistState(instance, archive));
            }
            case "/api/manager/whitelist/settings" -> {
                if (!post) throw new IllegalArgumentException("需要POST");
                JsonObject b = body(e);
                whitelist.saveSettings(instance, b, actorLabel(actor));
                json(e, 200, whitelistState(instance, archive));
            }
            default -> json(e, 404, Map.of("error", "Manager接口不存在"));
        }
        return true;
    }

    private String actorLabel(TitleService.Actor actor) {
        if (actor == null) return "管理员";
        if (actor.player() != null) {
            try {
                JsonObject prof = platform.profile(actor.player().toString());
                if (prof.has("profile") && prof.get("profile").isJsonObject()) {
                    JsonObject po = prof.getAsJsonObject("profile");
                    if (po.has("name") && !po.get("name").isJsonNull()) {
                        String n = po.get("name").getAsString();
                        if (!n.isBlank()) return n;
                    }
                }
            } catch (Exception ignored) {
            }
            return actor.player().toString();
        }
        return actor.name() != null && !actor.name().isBlank() ? actor.name() : "管理员";
    }

    private JsonObject whitelistState(String instance, String archive) throws Exception {
        JsonObject st = instance.isBlank() ? new JsonObject() : store.state(instance, archive);
        String activeArchive = st.has("archiveId") ? st.get("archiveId").getAsString() : "";
        boolean connected =
                st.has("connected")
                        && st.get("connected").getAsBoolean()
                        && (!st.has("historical") || !st.get("historical").getAsBoolean());
        Presence p = presence.get(instance);
        Set<UUID> onlinePlayers =
                p != null && p.until() > System.currentTimeMillis() ? p.players() : Set.of();
        return whitelist.state(instance, onlinePlayers, activeArchive, connected);
    }

    private void stream(
            HttpExchange e,
            String instance,
            String archive,
            UUID viewer,
            BooleanSupplier authorized)
            throws Exception {
        if (streams.incrementAndGet() > 2) {
            streams.decrementAndGet();
            json(e, 429, Map.of("error", "实时连接数量已满"));
            return;
        }
        try {
            e.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
            e.getResponseHeaders().set("Cache-Control", "no-store");
            e.getResponseHeaders().set("X-Accel-Buffering", "no");
            e.sendResponseHeaders(200, 0);
            long until = System.nanoTime() + 60_000_000_000L;
            while (System.nanoTime() < until && authorized.getAsBoolean()) {
                String event =
                        "event: snapshot\ndata: "
                                + JSON.toJson(bootstrap(instance, archive, viewer))
                                + "\n\n";
                e.getResponseBody().write(event.getBytes(StandardCharsets.UTF_8));
                e.getResponseBody().flush();
                Thread.sleep(1000);
            }
        } finally {
            streams.decrementAndGet();
        }
    }

    public synchronized Path backupAll() throws Exception {
        Path file = ManagerBackup.write(store, data, titles, config);
        lastBackup = System.currentTimeMillis();
        ServiceConfig.atomic(
                data.resolve("maintenance.json"), JSON.toJson(Map.of("lastBackup", lastBackup)));
        ManagerBackup.retain(data, platform.retention(config.backupRetentionDays()));
        return file;
    }

    private final AtomicBoolean closing = new AtomicBoolean();
    private final CountDownLatch closed = new CountDownLatch(1);

    @Override
    public void close() {
        if (!closing.compareAndSet(false, true)) {
            try {
                closed.await(12, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return;
        }
        try {
            tasks.shutdownNow();
            if (modpackGateway != null) modpackGateway.close();
            if (web != null) web.close();
            if (wenzhou != null) wenzhou.close();
            if (fortunes != null) fortunes.close();
            if (titles != null) titles.close();
        } finally {
            closed.countDown();
        }
    }
}
