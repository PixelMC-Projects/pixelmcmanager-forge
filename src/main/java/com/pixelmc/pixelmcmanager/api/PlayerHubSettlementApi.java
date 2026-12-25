package com.pixelmc.pixelmcmanager.api;

import com.google.gson.*;
import com.pixelmc.pixelmcmanager.stats.PlayerStatsStore;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.*;

/**
 * Independent optional settlement capability for previous-season read-only snapshots and
 * server-authorized one-time reward claims. Never widens legacy v1 or community paths.
 */
public final class PlayerHubSettlementApi {
    private record Context(
            PlayerStatsStore stats,
            Predicate<UUID> admitted,
            BooleanSupplier supported,
            Map<UUID, Long> requests) {}

    private static final String CAMPAIGN_PATTERN = "^(settlement|event):[a-z0-9][a-z0-9._-]{0,47}$";
    private static volatile Context runtime;

    private PlayerHubSettlementApi() {}

    public static int protocolVersion() {
        return 1;
    }

    public static boolean available() {
        Context c = runtime;
        return c != null && c.supported.getAsBoolean();
    }

    public static String descriptor() {
        JsonObject descriptor = new JsonObject();
        descriptor.addProperty("providerId", "pixelmcmanager");
        descriptor.addProperty("modVersion", "0.9.0-dev");
        descriptor.addProperty("providerVersion", 1);
        descriptor.addProperty("available", available());
        JsonObject capability = new JsonObject();
        capability.addProperty("id", "settlement.self");
        capability.addProperty("version", 1);
        capability.addProperty("available", descriptor.get("available").getAsBoolean());
        capability.addProperty("audience", "self");
        JsonArray actions = new JsonArray();
        actions.add("snapshot");
        actions.add("claim");
        capability.add("actions", actions);
        JsonArray capabilities = new JsonArray();
        capabilities.add(capability);
        descriptor.add("capabilities", capabilities);
        return descriptor.toString();
    }

    public static void attach(
            PlayerStatsStore stats, Predicate<UUID> admitted, BooleanSupplier supported) {
        runtime = stats == null ? null : new Context(stats, admitted, supported, new HashMap<>());
    }

    public static void logout(UUID player) {
        Context context = runtime;
        if (context != null)
            synchronized (context.requests) {
                context.requests.remove(player);
            }
    }

    static JsonObject validate(String action, String json) {
        if (action == null || !Set.of("snapshot", "claim").contains(action))
            throw new IllegalArgumentException();
        if (json == null || json.getBytes(StandardCharsets.UTF_8).length > 4096)
            throw new IllegalArgumentException();
        int depth = 0;
        boolean quoted = false, escaped = false;
        for (char ch : json.toCharArray()) {
            if (quoted) {
                if (escaped) escaped = false;
                else if (ch == '\\') escaped = true;
                else if (ch == '"') quoted = false;
            } else if (ch == '"') quoted = true;
            else if (ch == '{' || ch == '[') {
                if (++depth > 8) throw new IllegalArgumentException();
            } else if (ch == '}' || ch == ']') depth--;
        }
        JsonElement parsed = JsonParser.parseString(json);
        if (!parsed.isJsonObject()) throw new IllegalArgumentException();
        JsonObject p = parsed.getAsJsonObject();
        if (action.equals("snapshot")) {
            if (p.size() != 0) throw new IllegalArgumentException();
            return p;
        }
        if (!p.keySet().equals(Set.of("archiveId", "campaignKey", "operationId")))
            throw new IllegalArgumentException();
        for (var entry : p.entrySet())
            if (!entry.getValue().isJsonPrimitive() || !entry.getValue().getAsJsonPrimitive().isString())
                throw new IllegalArgumentException();
        validateUuid(p, "archiveId");
        validateUuid(p, "operationId");
        String campaign = p.get("campaignKey").getAsString();
        if (!campaign.matches(CAMPAIGN_PATTERN)) throw new IllegalArgumentException();
        return p;
    }

    private static void validateUuid(JsonObject obj, String key) {
        String raw = obj.get(key).getAsString();
        if (raw.length() != 36 || !UUID.fromString(raw).toString().equalsIgnoreCase(raw))
            throw new IllegalArgumentException();
    }

    public static CompletableFuture<String> request(UUID player, String action, String payload) {
        final JsonObject query;
        try {
            query = validate(action, payload);
        } catch (RuntimeException invalid) {
            return failure("结章结算请求参数无效");
        }
        Context context = runtime;
        if (player == null || context == null || !context.admitted.test(player))
            return failure("玩家会话已失效，请重新连接");
        if (!context.supported.getAsBoolean())
            return failure("结章结算服务暂不可用，请确认Manager已更新并连接");
        var snapshot = context.stats.hubSnapshot(player, System.currentTimeMillis());
        if (snapshot == null) return failure("玩家会话已失效，请重新连接");
        synchronized (context.requests) {
            long now = System.nanoTime();
            Long last = context.requests.put(player, now);
            if (last != null && now - last < 100_000_000L) return failure("操作过于频繁，请稍后重试");
        }
        JsonArray args = new JsonArray();
        args.add(player.toString());
        args.add(action);
        args.add(query);
        JsonObject data = new JsonObject();
        data.add("args", args);
        return ManagerBridgeApi.call("playerhub", "settlement", data.toString())
                .thenApply(
                        raw -> {
                            var current =
                                    context.stats.hubSnapshot(player, System.currentTimeMillis());
                            if (runtime != context
                                    || !context.admitted.test(player)
                                    || current == null
                                    || current.session() != snapshot.session())
                                throw new IllegalStateException("玩家会话已失效，请重新连接");
                            JsonObject reply = JsonParser.parseString(raw).getAsJsonObject();
                            if (reply.has("error") && !reply.get("error").isJsonNull())
                                throw new IllegalStateException(reply.get("error").getAsString());
                            if (!reply.has("result") || !reply.get("result").isJsonObject())
                                throw new IllegalStateException("结章结算服务暂不可用，请稍后重试");
                            String serialized = reply.getAsJsonObject("result").toString();
                            if (serialized.getBytes(StandardCharsets.UTF_8).length > 524288)
                                throw new IllegalStateException("结章结算响应过大，请稍后重试");
                            return serialized;
                        })
                .orTimeout(7, TimeUnit.SECONDS)
                .handle(
                        (value, error) -> {
                            if (error == null) return value;
                            Throwable cause = error;
                            while ((cause instanceof CompletionException
                                            || cause instanceof ExecutionException)
                                    && cause.getCause() != null) cause = cause.getCause();
                            String message =
                                    cause instanceof IllegalArgumentException
                                                    || cause instanceof IllegalStateException
                                                    || cause instanceof SecurityException
                                            ? Objects.toString(cause.getMessage(), "结章结算请求失败")
                                            : cause instanceof TimeoutException
                                                    ? "结章结算请求超时，请稍后重试"
                                                    : "结章结算服务暂不可用，请稍后重试";
                            throw new CompletionException(new IllegalStateException(message));
                        });
    }

    private static CompletableFuture<String> failure(String message) {
        return CompletableFuture.failedFuture(new IllegalStateException(message));
    }
}
