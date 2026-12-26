package com.pixelmc.pixelmcmanager.compat;

import com.google.gson.*;
import com.pixelmc.pixelmcmanager.PixelMCManager;
import com.pixelmc.pixelmcmanager.api.PlayerHubChronicleApi;
import com.pixelmc.pixelmcmanager.bridge.BridgeAgent;
import com.pixelmc.pixelmcmanager.config.ChronicleConfigManager;
import com.pixelmc.pixelmcmanager.config.ChronicleConfigManager.MilestoneRule;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

import java.lang.reflect.*;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.*;

/**
 * Zero-hard-dependency reflection adapter for FTB Quests ({@code 2001.4.22}) and FTB Teams ({@code
 * 2001.3.2}).
 *
 * <p>Conservative first-clear attribution verified against FTB Quests 2001.4.22 bytecode:
 *
 * <ul>
 *   <li>{@code FTBQuestsInventoryListener}, {@code SubmitTaskMessage}, {@code playerTick}, {@code
 *       changedDimension}, and {@code StageTask} set {@code ServerQuestFile.currentPlayer} via
 *       {@code withPlayerContext}.
 *   <li>{@code FTBQuestsEventHandler.playerKill} ({@code KillTask}) does NOT set {@code
 *       currentPlayer}.
 *   <li>{@code ServerQuestFile.playerChangedTeam} and {@code playerLoggedIn} DO set {@code
 *       currentPlayer}, so call-stack inspection via {@link StackWalker} explicitly detects
 *       team-merge, login-sync, and {@code ProgressChange} admin force paths so shared/merged
 *       progress is never misattributed to a joining or logging-in player.
 *   <li>Multiplayer {@code PartyTeam} (&gt; 1 member) records frozen team snapshot at completion
 *       moment; when the individual actor cannot be confirmed, records {@code team_only} with
 *       {@code achiever = null}. Never guesses an individual or backfills current teammates.
 * </ul>
 */
public final class FtbQuestsChronicleCompat {
    public enum CallContext {
        NORMAL,
        PLAYER_KILL,
        TEAM_MERGE,
        LOGIN_SYNC,
        ADMIN_FORCE
    }

    public record MemberRef(UUID uuid, String name) {}

    public record TeamSnapshot(
            UUID teamId, boolean partyTeam, String teamName, List<MemberRef> members) {}

    public record AttributionDecision(
            boolean accepted,
            String attributionKind,
            String sourceKind,
            MemberRef achiever,
            TeamSnapshot team,
            List<CompletedMember> completedPlayers) {}

    public record CompletedMember(UUID uuid, boolean viaTeamShare) {}

    private static final AtomicBoolean HOOKS_REGISTERED = new AtomicBoolean(false);
    private static volatile FtbQuestsChronicleCompat activeInstance;

    private final Predicate<UUID> admitted;
    private final ChronicleConfigManager configManager;
    private volatile MinecraftServer server;
    private volatile boolean ftbPresent;
    private volatile String confirmedArchiveId = "";
    private String activeArchiveId = "";
    private List<MilestoneRule> activeRules = List.of();
    private String syncedRevision = "";
    private long nextSync;
    private int reconcileCursor;
    private CompletableFuture<String> syncResponse;
    private ChronicleDelivery delivery;
    private boolean synced;
    private final ArrayDeque<JsonObject> beforeHello = new ArrayDeque<>();
    private final Set<String> reconciledThisRun = ConcurrentHashMap.newKeySet();

    public FtbQuestsChronicleCompat(
            Predicate<UUID> admitted, ChronicleConfigManager configManager) {
        this.admitted = admitted != null ? admitted : id -> false;
        this.configManager = configManager;
    }

    public boolean ftbPresent() {
        return ftbPresent;
    }

    public void start(MinecraftServer server) {
        this.server = server;
        resetState();
        activeInstance = this;
        this.ftbPresent = ensureHooksRegistered();
        ChronicleSources.start();
        ChronicleProgress.warm();
    }

    public void clear() {
        this.server = null;
        resetState();
        if (activeInstance == this) {
            activeInstance = null;
        }
    }

    private void resetState() {
        confirmedArchiveId = "";
        activeArchiveId = "";
        activeRules = List.of();
        syncedRevision = "";
        synced = false;
        nextSync = 0;
        reconcileCursor = 0;
        syncResponse = null;
        delivery = null;
        beforeHello.clear();
        earlyOrders.clear();
        reconciledThisRun.clear();
    }

    /** Publish just the binding. Never access FTB or SavedData on the HTTP worker. */
    public void onBridgeReady(String archiveId) {
        if (server == null || archiveId == null || archiveId.isBlank()) return;
        try {
            confirmedArchiveId = UUID.fromString(archiveId).toString();
        } catch (IllegalArgumentException ignored) {
            /* no speculative archive */
        }
    }

    public void logout(UUID id) {
        if (id != null) reconciledThisRun.remove(activeArchiveId + ":" + id);
    }

    private void bind(MinecraftServer srv, String archive) {
        if (archive.isEmpty() || archive.equals(activeArchiveId)) return;
        ChronicleDelivery out = ChronicleDelivery.get(srv);
        out.select(archive);
        delivery = out;
        activeArchiveId = archive;
        syncResponse = null;
        synced = false;
        syncedRevision = "";
        nextSync = 0;
        activeRules = configManager.rules();
        reconciledThisRun.clear();
        while (!beforeHello.isEmpty()) enqueue(beforeHello.removeFirst());
        while (!earlyOrders.isEmpty()) countOrder(earlyOrders.removeFirst());
    }

    static FtbQuestsChronicleCompat active() {
        return activeInstance;
    }

    public static CompletableFuture<JsonObject> progress(
            UUID id, String archive, String milestone, java.util.function.BooleanSupplier valid) {
        var a = activeInstance;
        var srv = a == null ? null : a.server;
        var result = new CompletableFuture<JsonObject>();
        if (srv == null)
            return CompletableFuture.failedFuture(new IllegalStateException("当前周目不可用"));
        srv.execute(
                () -> {
                    try {
                        if (result.isDone()) return;
                        var sp = srv.getPlayerList().getPlayer(id);
                        if (a != activeInstance
                                || !a.synced
                                || !archive.equals(a.activeArchiveId)
                                || !archive.equals(a.confirmedArchiveId)
                                || !valid.getAsBoolean()
                                || !a.admitted.test(id)
                                || sp == null
                                || BridgeAgent.fake(sp)) {
                            throw new IllegalStateException("当前周目正在同步");
                        }
                        var rule =
                                a.activeRules.stream()
                                        .filter(r -> r.enabled() && milestone.equals(r.id()))
                                        .findFirst()
                                        .orElseThrow();
                        JsonObject value =
                                ChronicleProgress.snapshot(
                                        sp, rule, a.delivery, getServerQuestFile());
                        value.addProperty("archiveId", archive);
                        value.addProperty("id", milestone);
                        result.complete(value);
                    } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                        PixelMCManager.LOGGER.debug("Cannot project chronicle {}", milestone, e);
                        result.completeExceptionally(new IllegalStateException("暂时无法核对这篇的完成条件"));
                    }
                });
        return result.orTimeout(4, java.util.concurrent.TimeUnit.SECONDS);
    }

    private record Order(UUID owner, String id, JsonObject event) {}

    private final ArrayDeque<Order> earlyOrders = new ArrayDeque<>();

    private void countOrder(Order order) {
        if (delivery == null) {
            if (earlyOrders.size() < 8192) earlyOrders.addLast(order);
            return;
        }
        if (delivery.completeOrder(activeArchiveId, order.owner(), order.id()))
            enqueue(order.event());
    }

    void personal(ServerPlayer sp, String advancement, String orderId) {
        var srv = server;
        if (srv == null
                || !srv.isSameThread()
                || srv != sp.getServer()
                || BridgeAgent.fake(sp)
                || !admitted.test(sp.getUUID())
                || srv.getPlayerList().getPlayer(sp.getUUID()) != sp) return;
        var rules = activeArchiveId.isEmpty() ? configManager.rules() : activeRules;
        for (var rule : rules) {
            if (!rule.enabled()) continue;
            if (orderId != null) {
                if (!"order_count".equals(rule.matchType())) continue;
                if (delivery != null && delivery.hundred(sp.getUUID())) return;
            } else {
                if (!ChronicleSources.match(rule, advancement, id -> ChronicleSources.done(sp, id)))
                    continue;
                if (StackWalker.getInstance()
                        .walk(
                                s ->
                                        s.anyMatch(
                                                f ->
                                                        f.getClassName()
                                                                .startsWith(
                                                                        "net.minecraft.server.commands.AdvancementCommands"))))
                    return;
            }
            TeamSnapshot team = null;
            try {
                var file = getServerQuestFile();
                if (file != null) {
                    Object td =
                            invoke(
                                    file,
                                    "getOrCreateTeamData",
                                    new Class<?>[] {net.minecraft.world.entity.Entity.class},
                                    sp);
                    team = resolveTeamSnapshot((UUID) invoke(td, "getTeamId"), srv);
                }
            } catch (Exception | LinkageError absent) {
                /* Optional team attribution. */
            }
            var actor = new MemberRef(sp.getUUID(), sp.getGameProfile().getName());
            var credit =
                    evaluateAttribution(
                            CallContext.NORMAL, false, actor, false, true, team, List.of(actor));
            // A personal advancement/order does not complete it for the rest of the party.
            var personal =
                    new AttributionDecision(
                            true,
                            credit.team() == null ? "player" : "player_and_team",
                            orderId == null ? "advancement" : "ordertocook",
                            actor,
                            credit.team(),
                            List.of(new CompletedMember(actor.uuid(), false)));
            var event =
                    buildRecordEventPayload(
                            rule,
                            orderId == null ? advancement : "100",
                            System.currentTimeMillis(),
                            personal);
            if (orderId == null) enqueue(event);
            else countOrder(new Order(actor.uuid(), orderId, event));
        }
    }

    private void enqueue(JsonObject event) {
        if (delivery == null) {
            // This run only. Never persist events under an unconfirmed world binding.
            if (beforeHello.size() < 8192) {
                beforeHello.addLast(event.deepCopy());
                return;
            }
        } else if (delivery.offer(activeArchiveId, event)) return;
        PixelMCManager.LOGGER.warn(
                "Chronicle queue full or invalid entry for milestone {}", event.get("milestoneId"));
    }

    static List<MilestoneRule> effectiveRules(
            String archive, List<MilestoneRule> local, JsonObject reply) {
        if (!archive.equals(reply.get("archiveId").getAsString()))
            throw new IllegalStateException("Wrong archive");
        List<MilestoneRule> applied =
                reply.get("keptAdminConfig").getAsBoolean()
                        ? ChronicleConfigManager.parse(reply.toString())
                        : local;
        if (applied.size() != reply.get("nodeCount").getAsInt())
            throw new IllegalStateException("Incomplete configuration");
        return applied;
    }

    /** Run on END. No HTTP waits or changes to world data from completion callbacks. */
    public void tick(long tick, String revision) {
        MinecraftServer srv = server;
        if (srv == null || !srv.isSameThread()) return;
        try {
            bind(srv, confirmedArchiveId);
            if (delivery == null || configManager.rules().isEmpty()) return;
            if (!PlayerHubChronicleApi.available()) {
                synced = false;
                syncResponse = null;
                nextSync = 0;
                return;
            }
            if (syncResponse != null && syncResponse.isDone()) {
                var receipt = syncResponse;
                syncResponse = null;
                try {
                    JsonObject result =
                            JsonParser.parseString(receipt.getNow(null)).getAsJsonObject();
                    var effective = effectiveRules(activeArchiveId, configManager.rules(), result);
                    if (!effective.equals(activeRules)) reconciledThisRun.clear();
                    activeRules = effective;
                    syncedRevision = result.get("revision").getAsString();
                    synced = true;
                    nextSync = tick + 200;
                } catch (RuntimeException unavailable) {
                    synced = false;
                    nextSync = tick + 200;
                    PixelMCManager.LOGGER.debug("Chronicle config acknowledgement deferred");
                }
            }
            if (syncResponse == null
                    && tick >= nextSync
                    && (!synced || !syncedRevision.equals(revision))) {
                nextSync = tick + 200;
                syncResponse =
                        PlayerHubChronicleApi.serverRequest(
                                "syncConfig",
                                configManager.buildSyncPayload(activeArchiveId).toString());
            }
            if (!synced) return;
            delivery.pump(
                    tick,
                    payload -> PlayerHubChronicleApi.serverRequest("recordEvent", payload),
                    activeRules);
            if (!ftbPresent || tick % 20 != 0 || activeRules.isEmpty()) return;
            int remaining = 3;
            var players = srv.getPlayerList().getPlayers();
            for (int i = 0; i < players.size(); i++) {
                ServerPlayer player = players.get(Math.floorMod(reconcileCursor++, players.size()));
                if (!admitted.test(player.getUUID())
                        || reconciledThisRun.contains(activeArchiveId + ":" + player.getUUID())
                        || BridgeAgent.fake(player)) continue;
                reconcilePlayerOnServerThread(player, activeArchiveId);
                if (--remaining == 0) break;
            }
        } catch (RuntimeException | LinkageError transientFailure) {
            PixelMCManager.LOGGER.debug(
                    "Chronicle tick deferred: {}", transientFailure.getClass().getSimpleName());
        }
    }

    /**
     * One-shot login reconciliation on game thread: syncs already-completed configured milestones
     * from FTB TeamData into {@code ph_chronicle_completions} only (never fabricates first clears).
     */
    private void reconcilePlayerOnServerThread(ServerPlayer player, String archiveId) {
        if (player == null || BridgeAgent.fake(player)) return;
        if (!ftbPresent || !PlayerHubChronicleApi.available()) return;
        if (archiveId == null || archiveId.isBlank()) return;
        UUID playerId = player.getUUID();
        if (!admitted.test(playerId)) return;
        String dedupKey = archiveId + ":" + playerId;
        if (!reconciledThisRun.add(dedupKey)) return;

        List<MilestoneRule> rules = activeRules;
        if (rules.isEmpty()) {
            reconciledThisRun.remove(dedupKey);
            return;
        }
        try {
            Object questFile = getServerQuestFile();
            if (questFile == null) {
                reconciledThisRun.remove(dedupKey);
                return;
            }
            Object teamData =
                    invoke(
                            questFile,
                            "getOrCreateTeamData",
                            new Class<?>[] {net.minecraft.world.entity.Entity.class},
                            player);
            if (teamData == null) {
                reconciledThisRun.remove(dedupKey);
                return;
            }
            UUID teamId = (UUID) invoke(teamData, "getTeamId");
            TeamSnapshot snap = resolveTeamSnapshot(teamId, player.getServer());
            boolean viaTeamShare =
                    snap == null
                            || snap.members().size() != 1
                            || !playerId.equals(snap.members().get(0).uuid());

            JsonArray completedIds = new JsonArray();
            for (MilestoneRule rule : rules) {
                if (!rule.enabled()) continue;
                if (rule.matchType().equals("advancement_all")
                        || rule.matchType().equals("order_count")) {
                    // These only belong to the individual. Never mark them as FTB-shared on login.
                    continue;
                }
                if (isRuleCompletedInTeamData(rule, teamData)) {
                    completedIds.add(rule.id());
                }
            }
            if (completedIds.isEmpty()) return;

            JsonObject payload = new JsonObject();
            payload.addProperty("archiveId", archiveId);
            payload.addProperty("playerUuid", playerId.toString());
            payload.addProperty("viaTeamShare", viaTeamShare);
            payload.add("milestoneIds", completedIds);
            PlayerHubChronicleApi.serverRequest("reconcilePlayer", payload.toString())
                    .whenComplete(
                            (ok, err) -> {
                                try {
                                    if (err != null
                                            || !archiveId.equals(
                                                    JsonParser.parseString(ok)
                                                            .getAsJsonObject()
                                                            .get("archiveId")
                                                            .getAsString()))
                                        reconciledThisRun.remove(dedupKey);
                                } catch (RuntimeException invalid) {
                                    reconciledThisRun.remove(dedupKey);
                                }
                            });
        } catch (Throwable ignored) {
            reconciledThisRun.remove(dedupKey);
        }
    }

    // ---------- Pure-JVM testable decision & matching helpers ----------

    /** Evaluates whether a configured milestone rule is matched by an incoming completion event. */
    public static boolean matchesRule(
            MilestoneRule rule,
            boolean isChapterEvent,
            long completedObjectId,
            LongPredicate isCompletedInTeam) {
        if (rule == null || !rule.enabled()) return false;
        return switch (rule.matchType()) {
            case "quest" -> !isChapterEvent && rule.targetLongIds().contains(completedObjectId);
            case "chapter" -> isChapterEvent && rule.targetLongIds().contains(completedObjectId);
            case "quest_any" -> !isChapterEvent && rule.targetLongIds().contains(completedObjectId);
            case "quest_all" -> {
                if (isChapterEvent || !rule.targetLongIds().contains(completedObjectId)) {
                    yield false;
                }
                for (long target : rule.targetLongIds()) {
                    if (target != completedObjectId && !isCompletedInTeam.test(target)) {
                        yield false;
                    }
                }
                yield true;
            }
            default -> false;
        };
    }

    /** Inspects stack frames to identify FTB team-merge, login-sync, or admin-force contexts. */
    public static CallContext detectCallContext(List<String> stackFrames) {
        if (stackFrames == null) return CallContext.NORMAL;
        CallContext detected = CallContext.NORMAL;
        for (String frame : stackFrames) {
            if (frame.contains("ProgressChange") || frame.contains("FTBQuestsCommands")) {
                return CallContext.ADMIN_FORCE;
            }
            if (frame.contains("playerChangedTeam") || frame.contains("mergeData")) {
                detected = CallContext.TEAM_MERGE;
            } else if (frame.contains("playerLoggedIn") && detected != CallContext.TEAM_MERGE) {
                detected = CallContext.LOGIN_SYNC;
            } else if (frame.endsWith("FTBQuestsEventHandler.playerKill")
                    && detected == CallContext.NORMAL) {
                detected = CallContext.PLAYER_KILL;
            }
        }
        return detected;
    }

    /**
     * Conservative first-clear attribution rule engine.
     *
     * <p>Guarantees:
     *
     * <ul>
     *   <li>Admin-forced completions ({@link CallContext#ADMIN_FORCE}) are rejected.
     *   <li>Fake or unadmitted actors are never credited.
     *   <li>Team-merge ({@link CallContext#TEAM_MERGE}) never credits an individual achiever.
     *   <li>Login-sync ({@link CallContext#LOGIN_SYNC}) never credits an individual achiever.
     *   <li>Multiplayer party with unknown actor ({@code currentPlayer == null}, e.g. {@code
     *       KillTask}) records {@code team_only} with {@code achiever == null} and the frozen party
     *       snapshot — never picks a random or first teammate.
     * </ul>
     */
    public static AttributionDecision evaluateAttribution(
            CallContext context,
            boolean isChapterEvent,
            MemberRef currentPlayer,
            boolean currentPlayerFake,
            boolean currentPlayerAdmitted,
            TeamSnapshot team,
            List<MemberRef> onlineRealAdmittedMembers) {
        if (context == CallContext.ADMIN_FORCE) {
            return new AttributionDecision(
                    false, "source_only", "ftb_admin_force", null, null, List.of());
        }

        boolean isMultiParty =
                team != null
                        && team.partyTeam()
                        && team.teamName() != null
                        && !team.teamName().isBlank()
                        && team.members() != null
                        && team.members().size() > 1;

        String baseSource =
                switch (context) {
                    case TEAM_MERGE -> "ftb_team_merge";
                    case LOGIN_SYNC -> "ftb_login_sync";
                    default -> isChapterEvent ? "ftb_chapter" : "ftb_quest";
                };

        if (currentPlayerFake
                || (currentPlayer != null
                        && (!currentPlayerAdmitted || currentPlayer.uuid() == null))) {
            return new AttributionDecision(false, "source_only", baseSource, null, null, List.of());
        }
        boolean live = context == CallContext.NORMAL || context == CallContext.PLAYER_KILL;
        boolean confirmedMember =
                currentPlayer != null
                        && (team == null
                                || team.members() == null
                                || team.members().isEmpty()
                                || team.members().stream()
                                        .anyMatch(m -> currentPlayer.uuid().equals(m.uuid())));
        MemberRef verifiedAchiever = live && confirmedMember ? currentPlayer : null;
        // Only a true solo KillTask owner can be inferred. One online player is not proof
        // of a one-person team. Other tasks can finish during sync with no actor at all.
        if (context == CallContext.PLAYER_KILL
                && currentPlayer == null
                && team != null
                && team.members() != null
                && team.members().size() == 1
                && onlineRealAdmittedMembers != null
                && onlineRealAdmittedMembers.size() == 1
                && onlineRealAdmittedMembers.get(0).uuid() != null
                && onlineRealAdmittedMembers.get(0).uuid().equals(team.members().get(0).uuid())) {
            verifiedAchiever = onlineRealAdmittedMembers.get(0);
        }

        String attributionKind;
        String sourceKind = baseSource;
        TeamSnapshot effectiveTeam = isMultiParty ? team : null;
        if (verifiedAchiever != null && isMultiParty) {
            attributionKind = "player_and_team";
        } else if (verifiedAchiever != null) {
            attributionKind = "player";
        } else if (isMultiParty) {
            attributionKind = "team_only";
            if (live) sourceKind = "ftb_quest_shared";
        } else {
            attributionKind = "source_only";
        }

        // Build per-player completion rows: verified achiever has viaTeamShare=false,
        // other team members have viaTeamShare=true (never promoted to personal first-clear!).
        Map<UUID, Boolean> completions = new LinkedHashMap<>();
        if (verifiedAchiever != null) {
            completions.put(verifiedAchiever.uuid(), false);
        }
        if (team != null && team.members() != null) {
            for (MemberRef m : team.members()) {
                if (m.uuid() != null && !completions.containsKey(m.uuid())) {
                    completions.put(m.uuid(), true);
                }
            }
        }
        List<CompletedMember> completedList =
                completions.entrySet().stream()
                        .map(e -> new CompletedMember(e.getKey(), e.getValue()))
                        .toList();

        return new AttributionDecision(
                true, attributionKind, sourceKind, verifiedAchiever, effectiveTeam, completedList);
    }

    // ---------- Reflection hooks into FTB Quests & FTB Teams ----------

    private static synchronized boolean ensureHooksRegistered() {
        if (HOOKS_REGISTERED.get()) return true;
        try {
            Class<?> eventClass =
                    Class.forName("dev.ftb.mods.ftbquests.events.ObjectCompletedEvent");
            Class<?> actorInterface = Class.forName("dev.architectury.event.EventActor");
            Class<?> eventResultClass = Class.forName("dev.architectury.event.EventResult");
            Object passResult = eventResultClass.getMethod("pass").invoke(null);

            Object questEvent = eventClass.getField("QUEST").get(null);
            Object chapterEvent = eventClass.getField("CHAPTER").get(null);

            Object questActor =
                    Proxy.newProxyInstance(
                            actorInterface.getClassLoader(),
                            new Class<?>[] {actorInterface},
                            (proxy, method, args) -> {
                                if ("act".equals(method.getName())
                                        && args != null
                                        && args.length == 1) {
                                    FtbQuestsChronicleCompat inst = activeInstance;
                                    if (inst != null) {
                                        inst.handleCompletedEvent(args[0], false);
                                    }
                                    return passResult;
                                }
                                return defaultProxyMethod(proxy, method, args);
                            });

            Object chapterActor =
                    Proxy.newProxyInstance(
                            actorInterface.getClassLoader(),
                            new Class<?>[] {actorInterface},
                            (proxy, method, args) -> {
                                if ("act".equals(method.getName())
                                        && args != null
                                        && args.length == 1) {
                                    FtbQuestsChronicleCompat inst = activeInstance;
                                    if (inst != null) {
                                        inst.handleCompletedEvent(args[0], true);
                                    }
                                    return passResult;
                                }
                                return defaultProxyMethod(proxy, method, args);
                            });

            // EventFactory.EventImpl is package-private in Architectury 9.2.14.
            Class<?> publicEvent = Class.forName("dev.architectury.event.Event");
            Method registerMethod = publicEvent.getMethod("register", Object.class);
            Method unregisterMethod = publicEvent.getMethod("unregister", Object.class);
            registerMethod.invoke(questEvent, questActor);
            try {
                registerMethod.invoke(chapterEvent, chapterActor);
            } catch (ReflectiveOperationException | RuntimeException failure) {
                unregisterMethod.invoke(questEvent, questActor);
                throw failure;
            }
            HOOKS_REGISTERED.set(true);
            PixelMCManager.LOGGER.info("Registered optional FTB Quests chronicle listeners.");
            return true;
        } catch (ClassNotFoundException absent) {
            PixelMCManager.LOGGER.debug("FTB Quests not installed; chronicle listener inactive.");
            return false;
        } catch (Throwable err) {
            PixelMCManager.LOGGER.warn(
                    "Optional FTB Quests chronicle listener unavailable: {}",
                    err.getClass().getSimpleName());
            return false;
        }
    }

    private void handleCompletedEvent(Object event, boolean isChapterEvent) {
        MinecraftServer srv = this.server;
        if (srv == null || !srv.isSameThread()) return;
        List<MilestoneRule> rules = activeArchiveId.isEmpty() ? configManager.rules() : activeRules;
        if (rules.isEmpty()) return;

        try {
            Object questObject = invoke(event, "getObject");
            Object teamData = invoke(event, "getData");
            Date time = (Date) invoke(event, "getTime");
            if (questObject == null || teamData == null) return;

            long objectId = questObject.getClass().getField("id").getLong(questObject);
            List<MilestoneRule> matched = new ArrayList<>();
            for (MilestoneRule rule : rules) {
                if (matchesRule(
                        rule,
                        isChapterEvent,
                        objectId,
                        targetId -> isObjectCompleted(teamData, targetId))) {
                    matched.add(rule);
                }
            }
            if (matched.isEmpty()) return;

            // Capture call context synchronously on game thread
            List<String> frames =
                    StackWalker.getInstance()
                            .walk(
                                    stream ->
                                            stream.limit(32)
                                                    .map(
                                                            f ->
                                                                    f.getClassName()
                                                                            + "."
                                                                            + f.getMethodName())
                                                    .toList());
            CallContext callCtx = detectCallContext(frames);
            if (callCtx == CallContext.TEAM_MERGE || callCtx == CallContext.LOGIN_SYNC) {
                // Joining a party or replaying old progress cannot reserve a first-clear slot.
                for (Object member : (Collection<?>) invoke(event, "getOnlineMembers")) {
                    if (member instanceof ServerPlayer online) logout(online.getUUID());
                }
                return;
            }

            Object questFile = getServerQuestFile();
            ServerPlayer currentSp =
                    questFile != null ? (ServerPlayer) invoke(questFile, "getCurrentPlayer") : null;
            boolean currentFake = currentSp != null && BridgeAgent.fake(currentSp);
            boolean currentAdmitted =
                    currentSp != null && !currentFake && admitted.test(currentSp.getUUID());
            MemberRef currentRef =
                    currentSp != null
                            ? new MemberRef(
                                    currentSp.getUUID(), currentSp.getGameProfile().getName())
                            : null;

            UUID teamId = (UUID) invoke(teamData, "getTeamId");
            TeamSnapshot teamSnap = resolveTeamSnapshot(teamId, srv);

            List<MemberRef> onlineRealAdmitted = new ArrayList<>();
            Object onlineRaw = invoke(event, "getOnlineMembers");
            if (onlineRaw instanceof Collection<?> col) {
                for (Object item : col) {
                    if (item instanceof ServerPlayer sp
                            && !BridgeAgent.fake(sp)
                            && admitted.test(sp.getUUID())) {
                        onlineRealAdmitted.add(
                                new MemberRef(sp.getUUID(), sp.getGameProfile().getName()));
                    }
                }
            }

            AttributionDecision decision =
                    evaluateAttribution(
                            callCtx,
                            isChapterEvent,
                            currentRef,
                            currentFake,
                            currentAdmitted,
                            teamSnap,
                            onlineRealAdmitted);
            if (!decision.accepted()) return;

            long completedAt = time != null ? time.getTime() : System.currentTimeMillis();
            String hexId = ChronicleConfigManager.formatHex(objectId);

            for (MilestoneRule rule : matched) {
                JsonObject payload = buildRecordEventPayload(rule, hexId, completedAt, decision);
                enqueue(payload);
            }
        } catch (Throwable err) {
            PixelMCManager.LOGGER.debug(
                    "Ignored chronicle event reflection error: {}", err.getMessage());
        }
    }

    public static JsonObject buildRecordEventPayload(
            MilestoneRule rule,
            String matchedHexId,
            long completedAt,
            AttributionDecision decision) {
        JsonObject p = new JsonObject();
        p.addProperty("milestoneId", rule.id());
        p.addProperty("completedAt", completedAt);
        p.addProperty("sourceKind", decision.sourceKind());
        p.addProperty("sourceRef", rule.matchType() + ":" + matchedHexId);
        p.addProperty("attributionKind", decision.attributionKind());
        if (decision.achiever() != null) {
            p.addProperty("achieverUuid", decision.achiever().uuid().toString());
            p.addProperty("achieverName", decision.achiever().name());
        }
        if (decision.team() != null) {
            if (decision.team().teamId() != null) {
                p.addProperty("teamId", decision.team().teamId().toString());
            }
            p.addProperty("teamName", decision.team().teamName());
            JsonArray members = new JsonArray();
            for (MemberRef m : decision.team().members()) {
                JsonObject mo = new JsonObject();
                mo.addProperty("uuid", m.uuid().toString());
                mo.addProperty("name", m.name());
                members.add(mo);
            }
            p.add("teamMembers", members);
        }
        JsonArray completed = new JsonArray();
        for (CompletedMember cm : decision.completedPlayers()) {
            JsonObject co = new JsonObject();
            co.addProperty("uuid", cm.uuid().toString());
            co.addProperty("viaTeamShare", cm.viaTeamShare());
            completed.add(co);
        }
        p.add("completedPlayers", completed);
        return p;
    }

    private boolean isRuleCompletedInTeamData(MilestoneRule rule, Object teamData) {
        return switch (rule.matchType()) {
            case "quest", "chapter", "quest_all" -> {
                for (long target : rule.targetLongIds()) {
                    if (!isObjectCompleted(teamData, target)) yield false;
                }
                yield true;
            }
            case "quest_any" -> {
                for (long target : rule.targetLongIds()) {
                    if (isObjectCompleted(teamData, target)) yield true;
                }
                yield false;
            }
            default -> false;
        };
    }

    private static boolean isObjectCompleted(Object teamData, long objectId) {
        try {
            Object questFile = getServerQuestFile();
            if (questFile == null) return false;
            Object questObj = invoke(questFile, "get", new Class<?>[] {long.class}, objectId);
            if (questObj == null) return false;
            Class<?> qoClass = Class.forName("dev.ftb.mods.ftbquests.quest.QuestObject");
            if (!qoClass.isInstance(questObj)) return false;
            Object res = invoke(teamData, "isCompleted", new Class<?>[] {qoClass}, questObj);
            return Boolean.TRUE.equals(res);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static Object getServerQuestFile() {
        try {
            Class<?> sqf = Class.forName("dev.ftb.mods.ftbquests.quest.ServerQuestFile");
            return sqf.getField("INSTANCE").get(null);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static TeamSnapshot resolveTeamSnapshot(UUID teamId, MinecraftServer srv) {
        if (teamId == null) return null;
        try {
            Class<?> apiClass = Class.forName("dev.ftb.mods.ftbteams.api.FTBTeamsAPI");
            Object api = apiClass.getMethod("api").invoke(null);
            String interfaces = "dev.ftb.mods.ftbteams.api.";
            Object mgr =
                    Class.forName(interfaces + "FTBTeamsAPI$API")
                            .getMethod("getManager")
                            .invoke(api);
            if (mgr == null) return null;
            Object optTeam =
                    Class.forName(interfaces + "TeamManager")
                            .getMethod("getTeamByID", UUID.class)
                            .invoke(mgr, teamId);
            if (!(optTeam instanceof Optional<?> opt) || opt.isEmpty()) return null;
            Object team = opt.get();
            Class<?> teamApi = Class.forName(interfaces + "Team");
            boolean isParty = Boolean.TRUE.equals(teamApi.getMethod("isPartyTeam").invoke(team));
            String teamName = "";
            Object comp = teamApi.getMethod("getName").invoke(team);
            if (comp instanceof net.minecraft.network.chat.Component c) {
                teamName = c.getString();
            } else {
                Object shortName = teamApi.getMethod("getShortName").invoke(team);
                if (shortName != null) teamName = shortName.toString();
            }
            List<MemberRef> members = new ArrayList<>();
            Object rawMembers = teamApi.getMethod("getMembers").invoke(team);
            if (rawMembers instanceof Collection<?> col) {
                for (Object item : col) {
                    if (item instanceof UUID uid) {
                        ServerPlayer online =
                                srv != null ? srv.getPlayerList().getPlayer(uid) : null;
                        if (online != null && BridgeAgent.fake(online)) continue;
                        String name = resolveName(srv, online, uid);
                        members.add(new MemberRef(uid, name));
                    }
                }
            }
            return new TeamSnapshot(teamId, isParty, teamName, List.copyOf(members));
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String resolveName(MinecraftServer srv, ServerPlayer online, UUID uid) {
        if (online != null) return online.getGameProfile().getName();
        if (srv != null && srv.getProfileCache() != null) {
            var cached = srv.getProfileCache().get(uid);
            if (cached.isPresent()
                    && cached.get().getName() != null
                    && !cached.get().getName().isBlank()) {
                return cached.get().getName();
            }
        }
        return uid.toString().substring(0, 8);
    }

    private static Object invoke(Object target, String name) throws Exception {
        return target.getClass().getMethod(name).invoke(target);
    }

    private static Object invoke(Object target, String name, Class<?>[] types, Object... args)
            throws Exception {
        return target.getClass().getMethod(name, types).invoke(target, args);
    }

    private static Object defaultProxyMethod(Object proxy, Method method, Object[] args) {
        return switch (method.getName()) {
            case "toString" -> "PixelMCChronicleEventActor";
            case "hashCode" -> System.identityHashCode(proxy);
            case "equals" -> args != null && args.length == 1 && proxy == args[0];
            default -> null;
        };
    }
}
