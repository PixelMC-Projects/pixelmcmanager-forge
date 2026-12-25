package com.pixelmc.pixelmcmanager.api;

import com.google.gson.*;
import com.pixelmc.pixelmcmanager.stats.PlayerStatsStore;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.*;

/**
 * Optional six-board leaderboards capability ({@code rankings.six.v1}, module {@code
 * rankingsPlus}).
 *
 * <p>Preserves {@link PlayerHubRankingsApi} (the legacy 3-board contract) completely untouched.
 * {@link #available()} reads a fast volatile cache updated by {@code BridgeAgent} and never blocks
 * the server thread.
 */
public final class PlayerHubRankingsPlusApi {
    public static final String CAPABILITY = "rankings.six.v1";
    public static final String MODULE = "rankingsPlus";
    private static final String HUB_NETWORK_CLASS = "com.pixelmc.hub.network.HubNetwork";
    private static final Set<String> BOARDS =
            Set.of("food", "fishing", "treats", "online", "fortunes", "starlamp");
    private static final Set<String> PLAYER_ACTIONS =
            Set.of("snapshot", "page", "aroundMe", "window", "fishRecord");
    private static final long READ_MIN_INTERVAL_NS = 80_000_000L;

    private record Context(
            PlayerStatsStore stats,
            Predicate<UUID> admitted,
            BooleanSupplier backendReady,
            Predicate<UUID> hubCapable,
            Map<UUID, Long> lastReadNs,
            LongSupplier clockNs) {}

    private static volatile Context runtime;
    private static volatile Supplier<String> winScope;

    /** Only the instance id is exposed. It remains stable if the HTTP bridge is reconnecting. */
    public static void winScope(Supplier<String> scope) {
        winScope = scope;
    }

    public static String starlampInstance() {
        var scope = winScope;
        if (runtime == null || scope == null) return "";
        String id = scope.get();
        return id == null || id.isBlank() || id.length() > 64 ? "" : id;
    }

    private PlayerHubRankingsPlusApi() {}

    public static int protocolVersion() {
        return 1;
    }

    /** Fast non-blocking availability check backed by BridgeAgent cached telemetry. */
    public static boolean available() {
        Context context = runtime;
        return context != null && context.backendReady.getAsBoolean();
    }

    public static String descriptor() {
        boolean ready = available();
        JsonObject capability = new JsonObject();
        capability.addProperty("id", CAPABILITY);
        capability.addProperty("module", MODULE);
        capability.addProperty("version", 1);
        capability.addProperty("audience", "public-summary");
        capability.addProperty("available", ready);
        JsonArray actions = new JsonArray();
        actions.add("snapshot");
        actions.add("page");
        actions.add("aroundMe");
        actions.add("window");
        actions.add("fishRecord");
        capability.add("actions", actions);
        JsonArray boards = new JsonArray();
        for (String b : List.of("food", "fishing", "treats", "online", "fortunes", "starlamp")) {
            boards.add(b);
        }
        capability.add("boards", boards);

        JsonArray capabilities = new JsonArray();
        capabilities.add(capability);

        JsonObject out = new JsonObject();
        out.addProperty("providerId", "pixelmcmanager");
        out.addProperty("modVersion", "0.9.0-dev");
        out.addProperty("providerVersion", 1);
        out.addProperty("available", ready);
        out.add("capabilities", capabilities);
        return out.toString();
    }

    public static void attach(
            PlayerStatsStore stats, Predicate<UUID> admitted, BooleanSupplier backendReady) {
        attach(
                stats,
                admitted,
                backendReady,
                PlayerHubRankingsPlusApi::defaultHubSupports,
                System::nanoTime);
    }

    static void attach(
            PlayerStatsStore stats,
            Predicate<UUID> admitted,
            BooleanSupplier backendReady,
            Predicate<UUID> hubCapable,
            LongSupplier clockNs) {
        winScope = null;
        runtime =
                stats == null
                        ? null
                        : new Context(
                                stats,
                                admitted != null ? admitted : id -> false,
                                backendReady != null ? backendReady : () -> false,
                                hubCapable != null ? hubCapable : id -> false,
                                new HashMap<>(),
                                clockNs != null ? clockNs : System::nanoTime);
    }

    public static void logout(UUID player) {
        Context context = runtime;
        if (context == null || player == null) return;
        synchronized (context.lastReadNs) {
            context.lastReadNs.remove(player);
        }
    }

    static boolean defaultHubSupports(UUID playerId) {
        return PlayerHubDuoApi.invokeHubSupports(HUB_NETWORK_CLASS, playerId, CAPABILITY);
    }

    static JsonObject validatePlayer(String action, String json) {
        if (action == null || !PLAYER_ACTIONS.contains(action)) {
            throw new IllegalArgumentException();
        }
        if (json == null || json.getBytes(StandardCharsets.UTF_8).length > 8192) {
            throw new IllegalArgumentException();
        }
        Set<String> allowed =
                switch (action) {
                    case "snapshot", "fishRecord" -> Set.of();
                    case "page" -> Set.of("board", "page", "revision");
                    case "window" -> Set.of("board", "page", "count");
                    default -> Set.of("board", "revision");
                };
        JsonElement parsed = JsonParser.parseString(json);
        if (!parsed.isJsonObject()) throw new IllegalArgumentException();
        JsonObject query = parsed.getAsJsonObject();
        if (!allowed.containsAll(query.keySet())
                || query.entrySet().stream().anyMatch(e -> !e.getValue().isJsonPrimitive())) {
            throw new IllegalArgumentException();
        }
        if (!action.equals("snapshot") && !action.equals("fishRecord")) {
            if (!query.has("board")
                    || !query.getAsJsonPrimitive("board").isString()
                    || !BOARDS.contains(query.get("board").getAsString())) {
                throw new IllegalArgumentException();
            }
            if (query.has("revision")
                    && (!query.getAsJsonPrimitive("revision").isString()
                            || query.get("revision").getAsString().length() > 160)) {
                throw new IllegalArgumentException();
            }
        }
        if (action.equals("page") || action.equals("window")) {
            if (!query.has("page") || !query.getAsJsonPrimitive("page").isNumber()) {
                throw new IllegalArgumentException();
            }
            int page = query.get("page").getAsBigDecimal().intValueExact();
            if (page < 0 || page > 100000) throw new IllegalArgumentException();
        }
        if (action.equals("window")) {
            if (!query.has("count") || !query.getAsJsonPrimitive("count").isNumber()) {
                throw new IllegalArgumentException();
            }
            int count = query.get("count").getAsBigDecimal().intValueExact();
            if (count < 1 || count > 5) throw new IllegalArgumentException();
        }
        return query;
    }

    static JsonObject validateStarlampWin(UUID matchId, UUID winnerUuid, int humanCount) {
        if (matchId == null || winnerUuid == null || humanCount < 2 || humanCount > 16) {
            throw new IllegalArgumentException("星灯牌局胜场参数无效（至少需 2 名真人玩家）");
        }
        JsonObject p = new JsonObject();
        p.addProperty("matchId", matchId.toString());
        p.addProperty("winnerUuid", winnerUuid.toString());
        p.addProperty("humanCount", humanCount);
        return p;
    }

    /** PlayerHub optional capability read-only RPC entry point ({@code rankings.six.v1}). */
    public static CompletableFuture<String> request(UUID player, String action, String payload) {
        final JsonObject query;
        try {
            query = validatePlayer(action, payload);
        } catch (RuntimeException invalid) {
            return failure("六榜排行参数无效");
        }
        Context context = runtime;
        if (player == null || context == null || !context.admitted.test(player))
            return failure("玩家会话已失效，请重新连接");
        if (!context.backendReady.getAsBoolean())
            return failure("六榜排行服务暂不可用，请确认Manager已更新并连接");
        var snapshot = context.stats.hubSnapshot(player, System.currentTimeMillis());
        if (snapshot == null) return failure("玩家会话已失效，请重新连接");
        if (!context.hubCapable.test(player))
            return failure("当前客户端未启用六榜排行能力，请更新手册");

        synchronized (context.lastReadNs) {
            long now = context.clockNs.getAsLong();
            Long last = context.lastReadNs.get(player);
            if (last != null && now - last < READ_MIN_INTERVAL_NS) {
                return failure("排行请求过于频繁，请稍后重试");
            }
            context.lastReadNs.put(player, now);
        }

        JsonArray args = new JsonArray();
        args.add(player.toString());
        args.add(action);
        args.add(query);
        JsonObject data = new JsonObject();
        data.add("args", args);

        return ManagerBridgeApi.call("playerhub", "rankingsPlus", data.toString())
                .thenApply(
                        raw -> {
                            var current =
                                    context.stats.hubSnapshot(player, System.currentTimeMillis());
                            if (runtime != context
                                    || !context.admitted.test(player)
                                    || !context.hubCapable.test(player)
                                    || current == null
                                    || current.session() != snapshot.session())
                                throw new IllegalStateException("玩家会话已失效，请重新连接");
                            return unwrapReply(raw);
                        })
                .orTimeout(7, TimeUnit.SECONDS)
                .handle(PlayerHubRankingsPlusApi::mapFailure);
    }

    /**
     * Trusted server-only idempotent StarlampCards real-human win reporter.
     *
     * <p>Called via optional reflection from {@code StarlampCards} only when a match finishes with
     * at least 2 distinct real human participants and a real human winner.
     */
    public static CompletableFuture<String> reportStarlampWin(
            UUID matchId, UUID winnerUuid, int humanCount) {
        final JsonObject payload;
        try {
            payload = validateStarlampWin(matchId, winnerUuid, humanCount);
        } catch (RuntimeException invalid) {
            return failure(invalid.getMessage());
        }
        Context context = runtime;
        if (context == null || !context.backendReady.getAsBoolean()) {
            return failure("六榜排行服务暂不可用");
        }
        JsonArray args = new JsonArray();
        args.add("recordStarlampWin");
        args.add(payload);
        JsonObject data = new JsonObject();
        data.add("args", args);

        return ManagerBridgeApi.call("playerhub", "rankingsPlusServer", data.toString())
                .thenApply(PlayerHubRankingsPlusApi::unwrapReply)
                .orTimeout(8, TimeUnit.SECONDS)
                .handle(PlayerHubRankingsPlusApi::mapFailure);
    }

    private static String unwrapReply(String raw) {
        if (raw == null || raw.getBytes(StandardCharsets.UTF_8).length > 524288) {
            throw new IllegalStateException("六榜响应过大");
        }
        JsonObject reply = JsonParser.parseString(raw).getAsJsonObject();
        if (reply.has("error") && !reply.get("error").isJsonNull()) {
            throw new IllegalStateException(reply.get("error").getAsString());
        }
        if (!reply.has("result") || !reply.get("result").isJsonObject()) {
            throw new IllegalStateException("六榜排行暂不可用，请稍后重试");
        }
        return reply.getAsJsonObject("result").toString();
    }

    private static String mapFailure(String value, Throwable error) {
        if (error == null) return value;
        Throwable cause = error;
        while ((cause instanceof CompletionException || cause instanceof ExecutionException)
                && cause.getCause() != null) cause = cause.getCause();
        String message =
                cause instanceof IllegalArgumentException
                                || cause instanceof IllegalStateException
                                || cause instanceof SecurityException
                        ? Objects.toString(cause.getMessage(), "六榜排行请求失败")
                        : cause instanceof TimeoutException
                                ? "六榜排行请求超时，请稍后重试"
                                : "六榜排行暂不可用，请稍后重试";
        throw new CompletionException(new IllegalStateException(message));
    }

    private static CompletableFuture<String> failure(String message) {
        return CompletableFuture.failedFuture(new IllegalStateException(message));
    }
}
