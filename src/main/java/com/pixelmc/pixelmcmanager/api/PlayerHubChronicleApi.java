package com.pixelmc.pixelmcmanager.api;

import com.google.gson.*;
import com.pixelmc.pixelmcmanager.stats.PlayerStatsStore;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.*;

/**
 * Independent optional Chronicle ("方寸史诗") capability ({@code chronicle.v1}, module {@code
 * chronicle}).
 *
 * <p>{@link #available()} reads a fast volatile cache updated by {@code BridgeAgent} and never
 * performs blocking IO on the server thread.
 *
 * <p>Player-facing calls ({@link #request(UUID, String, String)}) are strictly read-only ({@code
 * archives}, {@code volume}, {@code progress}). Trusted-server ingestion and configuration sync go
 * through {@link #serverRequest(String, String)} over the separate bridge-authenticated {@code
 * chronicleServer} operation.
 */
public final class PlayerHubChronicleApi {
    public static final String CAPABILITY = "chronicle.v1";
    public static final String MODULE = "chronicle";
    private static final String HUB_NETWORK_CLASS = "com.pixelmc.hub.network.HubNetwork";
    private static final Set<String> PLAYER_ACTIONS = Set.of("archives", "volume", "progress");
    private static final Set<String> SERVER_ACTIONS =
            Set.of("syncConfig", "recordEvent", "reconcilePlayer");
    private static final Set<String> ATTRIBUTIONS =
            Set.of("player", "player_and_team", "team_only", "source_only");
    private static final long READ_MIN_INTERVAL_NS = 80_000_000L;

    private record Context(
            PlayerStatsStore stats,
            Predicate<UUID> admitted,
            BooleanSupplier backendReady,
            Predicate<UUID> hubCapable,
            Map<UUID, Long> lastReadNs,
            Map<UUID, Long> progressReads,
            LongSupplier clockNs) {}

    private static volatile Context runtime;

    private PlayerHubChronicleApi() {}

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
        capability.addProperty("audience", "all");
        capability.addProperty("available", ready);
        JsonArray actions = new JsonArray();
        actions.add("archives");
        actions.add("volume");
        actions.add("progress");
        capability.add("actions", actions);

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
                PlayerHubChronicleApi::defaultHubSupports,
                System::nanoTime);
    }

    static void attach(
            PlayerStatsStore stats,
            Predicate<UUID> admitted,
            BooleanSupplier backendReady,
            Predicate<UUID> hubCapable,
            LongSupplier clockNs) {
        runtime =
                stats == null
                        ? null
                        : new Context(
                                stats,
                                admitted != null ? admitted : id -> false,
                                backendReady != null ? backendReady : () -> false,
                                hubCapable != null ? hubCapable : id -> false,
                                new HashMap<>(),
                                new HashMap<>(),
                                clockNs != null ? clockNs : System::nanoTime);
    }

    public static void logout(UUID player) {
        Context context = runtime;
        if (context == null || player == null) return;
        synchronized (context.lastReadNs) {
            context.lastReadNs.remove(player);
        }
        synchronized (context.progressReads) {
            context.progressReads.remove(player);
        }
    }

    static boolean defaultHubSupports(UUID playerId) {
        return PlayerHubDuoApi.invokeHubSupports(HUB_NETWORK_CLASS, playerId, CAPABILITY);
    }

    static JsonObject validatePlayer(String action, String json) {
        if (action == null || !PLAYER_ACTIONS.contains(action)) {
            throw new IllegalArgumentException("Unsupported player chronicle action");
        }
        JsonObject p = parseObject(json, 4096, 4);
        if ("archives".equals(action)) {
            if (!p.keySet().isEmpty()) throw new IllegalArgumentException();
            return new JsonObject();
        }
        if ("progress".equals(action)) {
            if (!p.keySet().equals(Set.of("archiveId", "id", "seen"))
                    || !requireString(p, "id").matches("a[0-9]{2}")
                    || !requireString(p, "seen").matches("-|[a-f0-9]{64}"))
                throw new IllegalArgumentException();
            requireUuidValue(requireString(p, "archiveId"));
            return p;
        }
        // volume: {} or {"archiveId": "<uuid>"}
        for (String k : p.keySet()) {
            if (!k.equals("archiveId")) throw new IllegalArgumentException();
        }
        JsonObject out = new JsonObject();
        if (p.has("archiveId") && !p.get("archiveId").isJsonNull()) {
            String raw = requireString(p, "archiveId").trim();
            if (!raw.isEmpty()) {
                out.addProperty("archiveId", requireUuidValue(raw));
            }
        }
        return out;
    }

    static JsonObject validateServer(String action, String json) {
        if (action == null || !SERVER_ACTIONS.contains(action)) {
            throw new IllegalArgumentException("Unsupported server chronicle action");
        }
        JsonObject p = parseObject(json, 131_072, 8);
        return switch (action) {
            case "syncConfig" -> {
                if (!p.has("milestones") || !p.get("milestones").isJsonArray()) {
                    throw new IllegalArgumentException("Missing milestones array");
                }
                yield p.deepCopy();
            }
            case "recordEvent" -> {
                String mid = requireString(p, "milestoneId").trim().toLowerCase(Locale.ROOT);
                if (mid.isEmpty() || mid.length() > 48 || !mid.matches("[a-z0-9][a-z0-9_-]*")) {
                    throw new IllegalArgumentException("Invalid milestoneId");
                }
                String attr =
                        p.has("attributionKind") && !p.get("attributionKind").isJsonNull()
                                ? requireString(p, "attributionKind")
                                        .trim()
                                        .toLowerCase(Locale.ROOT)
                                : "source_only";
                if (!ATTRIBUTIONS.contains(attr)) {
                    throw new IllegalArgumentException("Invalid attributionKind");
                }
                if (("player".equals(attr) || "player_and_team".equals(attr))
                        && (!p.has("achieverUuid") || p.get("achieverUuid").isJsonNull())) {
                    throw new IllegalArgumentException("Missing achieverUuid");
                }
                if ("team_only".equals(attr) || "source_only".equals(attr)) {
                    if (p.has("achieverUuid")
                            && !p.get("achieverUuid").isJsonNull()
                            && !p.get("achieverUuid").getAsString().isBlank()) {
                        throw new IllegalArgumentException(
                                "Conservative attribution must not include achieverUuid");
                    }
                }
                yield p.deepCopy();
            }
            case "reconcilePlayer" -> {
                requireUuidValue(requireString(p, "playerUuid"));
                if (!p.has("milestoneIds") || !p.get("milestoneIds").isJsonArray()) {
                    throw new IllegalArgumentException("Missing milestoneIds");
                }
                yield p.deepCopy();
            }
            default -> throw new IllegalArgumentException();
        };
    }

    private static JsonObject parseObject(String json, int maxBytes, int maxDepth) {
        if (json == null || json.getBytes(StandardCharsets.UTF_8).length > maxBytes) {
            throw new IllegalArgumentException();
        }
        int depth = 0;
        boolean quoted = false, escaped = false;
        for (char ch : json.toCharArray()) {
            if (quoted) {
                if (escaped) escaped = false;
                else if (ch == '\\') escaped = true;
                else if (ch == '"') quoted = false;
            } else if (ch == '"') quoted = true;
            else if (ch == '{' || ch == '[') {
                if (++depth > maxDepth) throw new IllegalArgumentException();
            } else if (ch == '}' || ch == ']') depth--;
        }
        JsonElement parsed = JsonParser.parseString(json);
        if (!parsed.isJsonObject()) throw new IllegalArgumentException();
        return parsed.getAsJsonObject();
    }

    private static String requireString(JsonObject obj, String key) {
        JsonElement el = obj.get(key);
        if (el == null || !el.isJsonPrimitive() || !el.getAsJsonPrimitive().isString()) {
            throw new IllegalArgumentException();
        }
        return el.getAsString();
    }

    private static String requireUuidValue(String raw) {
        if (raw == null
                || raw.length() != 36
                || !UUID.fromString(raw).toString().equalsIgnoreCase(raw)) {
            throw new IllegalArgumentException();
        }
        return UUID.fromString(raw).toString();
    }

    /** PlayerHub optional capability read-only RPC entry point ({@code chronicle.v1}). */
    public static CompletableFuture<String> request(UUID player, String action, String payload) {
        final JsonObject query;
        try {
            query = validatePlayer(action, payload);
        } catch (RuntimeException invalid) {
            return failure("方寸史诗查询参数无效");
        }
        Context context = runtime;
        if (player == null || context == null || !context.admitted.test(player))
            return failure("玩家会话已失效，请重新连接");
        if (!context.backendReady.getAsBoolean()) return failure("方寸史诗服务暂不可用，请确认Manager已更新并连接");
        var snapshot = context.stats.hubSnapshot(player, System.currentTimeMillis());
        if (snapshot == null) return failure("玩家会话已失效，请重新连接");
        if (!context.hubCapable.test(player)) return failure("当前客户端未启用方寸史诗能力，请更新手册");

        var limits = "progress".equals(action) ? context.progressReads : context.lastReadNs;
        synchronized (limits) {
            long now = context.clockNs.getAsLong();
            Long last = limits.get(player);
            if (last != null && now - last < READ_MIN_INTERVAL_NS) {
                return failure("方寸史诗请求过于频繁，请稍后重试");
            }
            limits.put(player, now);
        }

        if ("progress".equals(action)) {
            BooleanSupplier valid =
                    () -> {
                        var now = context.stats.hubSnapshot(player, System.currentTimeMillis());
                        return runtime == context
                                && context.admitted.test(player)
                                && context.hubCapable.test(player)
                                && context.backendReady.getAsBoolean()
                                && now != null
                                && now.session() == snapshot.session();
                    };
            return com.pixelmc.pixelmcmanager.compat.FtbQuestsChronicleCompat.progress(
                            player,
                            requireString(query, "archiveId"),
                            requireString(query, "id"),
                            valid)
                    .thenApplyAsync(
                            value -> {
                                if (!valid.getAsBoolean())
                                    throw new IllegalStateException("玩家会话已失效");
                                String digest;
                                try {
                                    digest =
                                            HexFormat.of()
                                                    .formatHex(
                                                            java.security.MessageDigest.getInstance(
                                                                            "SHA-256")
                                                                    .digest(
                                                                            value.toString()
                                                                                    .getBytes(
                                                                                            StandardCharsets
                                                                                                    .UTF_8)));
                                } catch (java.security.NoSuchAlgorithmException impossible) {
                                    throw new IllegalStateException(impossible);
                                }
                                if (digest.equals(requireString(query, "seen"))) {
                                    value = new JsonObject();
                                    value.add("archiveId", query.get("archiveId"));
                                    value.add("id", query.get("id"));
                                }
                                value.addProperty("stamp", digest);
                                return value.toString();
                            })
                    .handle(PlayerHubChronicleApi::mapFailure);
        }
        JsonArray args = new JsonArray();
        args.add(player.toString());
        args.add(action);
        args.add(query);
        JsonObject data = new JsonObject();
        data.add("args", args);

        return ManagerBridgeApi.call("playerhub", "chronicle", data.toString())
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
                            String reply = unwrapReply(raw, "方寸史诗暂不可用，请稍后重试");
                            if (!action.equals("volume")) return reply;
                            JsonObject volume = JsonParser.parseString(reply).getAsJsonObject();
                            volume.addProperty("progressVersion", 1);
                            return volume.toString();
                        })
                .orTimeout(7, TimeUnit.SECONDS)
                .handle(PlayerHubChronicleApi::mapFailure);
    }

    /**
     * Trusted server-only write/sync entry point for FTB Quests chronicle ingestion and config
     * sync.
     */
    public static CompletableFuture<String> serverRequest(String action, String payload) {
        final JsonObject validated;
        try {
            validated = validateServer(action, payload);
        } catch (RuntimeException invalid) {
            return failure("服务端方寸史诗参数无效");
        }
        Context context = runtime;
        if (context == null || !context.backendReady.getAsBoolean()) {
            return failure("方寸史诗服务暂不可用");
        }
        JsonArray args = new JsonArray();
        args.add(action);
        args.add(validated);
        JsonObject data = new JsonObject();
        data.add("args", args);

        return ManagerBridgeApi.call("playerhub", "chronicleServer", data.toString())
                .thenApply(raw -> unwrapReply(raw, "方寸史诗写入未完成"))
                .orTimeout(8, TimeUnit.SECONDS)
                .handle(PlayerHubChronicleApi::mapFailure);
    }

    private static String unwrapReply(String raw, String fallbackMsg) {
        if (raw == null || raw.getBytes(StandardCharsets.UTF_8).length > 524288) {
            throw new IllegalStateException("方寸史诗响应过大");
        }
        JsonObject reply = JsonParser.parseString(raw).getAsJsonObject();
        if (reply.has("error") && !reply.get("error").isJsonNull()) {
            throw new IllegalStateException(reply.get("error").getAsString());
        }
        if (!reply.has("result") || !reply.get("result").isJsonObject()) {
            throw new IllegalStateException(fallbackMsg);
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
                        ? Objects.toString(cause.getMessage(), "方寸史诗请求失败")
                        : cause instanceof TimeoutException ? "方寸史诗请求超时，请稍后重试" : "方寸史诗暂不可用，请稍后重试";
        throw new CompletionException(new IllegalStateException(message));
    }

    private static CompletableFuture<String> failure(String message) {
        return CompletableFuture.failedFuture(new IllegalStateException(message));
    }
}
