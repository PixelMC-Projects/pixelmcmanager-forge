package com.pixelmc.pixelmcmanager.api;

import com.google.gson.*;
import com.pixelmc.pixelmcmanager.stats.PlayerStatsStore;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.*;

/**
 * Independent optional companion-relationship capability ({@code home.duo.v1}).
 *
 * <p>Enforces two-sided server-verified client capability negotiation via optional reflection on
 * {@code HubNetwork.supportsPlayer(UUID, String)}. Personal display poses remain client-local and
 * are never accepted or persisted by the server.
 */
public final class PlayerHubDuoApi {
    public static final String CAPABILITY = "home.duo.v1";
    private static final String HUB_NETWORK_CLASS = "com.pixelmc.hub.network.HubNetwork";
    private static final Set<String> ACTIONS =
            Set.of("snapshot", "invite", "withdraw", "accept", "decline", "unbind");
    private static final Set<String> WRITE_ACTIONS =
            Set.of("invite", "withdraw", "accept", "decline", "unbind");

    private record Context(
            PlayerStatsStore stats,
            Predicate<UUID> admitted,
            BooleanSupplier supported,
            Supplier<Set<UUID>> onlineAdmitted,
            Predicate<UUID> hubCapable,
            Map<UUID, Long> readRequests,
            Map<UUID, Long> writeRequests) {}

    private static volatile Context runtime;

    private PlayerHubDuoApi() {}

    public static int protocolVersion() {
        return 1;
    }

    /** Dynamically reports whether the unified Manager duo backend is currently available. */
    public static boolean available() {
        Context context = runtime;
        return context != null && context.supported.getAsBoolean();
    }

    public static String descriptor() {
        boolean ready = available();
        JsonObject capability = new JsonObject();
        capability.addProperty("id", CAPABILITY);
        capability.addProperty("version", 1);
        capability.addProperty("audience", "self");
        capability.addProperty("available", ready);
        JsonArray actions = new JsonArray();
        actions.add("snapshot");
        actions.add("invite");
        actions.add("withdraw");
        actions.add("accept");
        actions.add("decline");
        actions.add("unbind");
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
            PlayerStatsStore stats,
            Predicate<UUID> admitted,
            BooleanSupplier supported,
            Supplier<Set<UUID>> onlineAdmitted) {
        attach(stats, admitted, supported, onlineAdmitted, PlayerHubDuoApi::defaultHubSupports);
    }

    static void attach(
            PlayerStatsStore stats,
            Predicate<UUID> admitted,
            BooleanSupplier supported,
            Supplier<Set<UUID>> onlineAdmitted,
            Predicate<UUID> hubCapable) {
        runtime =
                stats == null
                        ? null
                        : new Context(
                                stats,
                                admitted != null ? admitted : id -> false,
                                supported != null ? supported : () -> false,
                                onlineAdmitted != null ? onlineAdmitted : Set::of,
                                hubCapable != null ? hubCapable : id -> false,
                                new HashMap<>(),
                                new HashMap<>());
    }

    public static void logout(UUID player) {
        Context context = runtime;
        if (context != null) {
            synchronized (context.readRequests) {
                context.readRequests.remove(player);
            }
            synchronized (context.writeRequests) {
                context.writeRequests.remove(player);
            }
        }
    }

    static boolean defaultHubSupports(UUID playerId) {
        return invokeHubSupports(HUB_NETWORK_CLASS, playerId, CAPABILITY);
    }

    static boolean invokeHubSupports(String className, UUID playerId, String capability) {
        if (className == null || playerId == null || capability == null) return false;
        try {
            Object value =
                    Class.forName(className)
                            .getMethod("supportsPlayer", UUID.class, String.class)
                            .invoke(null, playerId, capability);
            return Boolean.TRUE.equals(value);
        } catch (ReflectiveOperationException | LinkageError | RuntimeException unavailable) {
            return false;
        }
    }

    static JsonObject validate(String action, String json) {
        if (action == null || !ACTIONS.contains(action)) throw new IllegalArgumentException();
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
        return switch (action) {
            case "snapshot" -> {
                if (p.size() != 0) throw new IllegalArgumentException();
                yield p;
            }
            case "invite" -> requireSingleUuid(p, "targetId");
            case "withdraw", "accept", "decline" -> requireSingleUuid(p, "inviteId");
            case "unbind" -> requireSingleUuid(p, "pairId");
            default -> throw new IllegalArgumentException();
        };
    }

    private static JsonObject requireSingleUuid(JsonObject obj, String key) {
        if (!obj.keySet().equals(Set.of(key))) throw new IllegalArgumentException();
        JsonElement value = obj.get(key);
        if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString())
            throw new IllegalArgumentException();
        String raw = value.getAsString();
        if (raw.length() != 36 || !UUID.fromString(raw).toString().equalsIgnoreCase(raw))
            throw new IllegalArgumentException();
        JsonObject canonical = new JsonObject();
        canonical.addProperty(key, UUID.fromString(raw).toString());
        return canonical;
    }

    public static CompletableFuture<String> request(UUID player, String action, String payload) {
        final JsonObject query;
        try {
            query = validate(action, payload);
        } catch (RuntimeException invalid) {
            return failure("同行关系请求参数无效");
        }
        Context context = runtime;
        if (player == null || context == null || !context.admitted.test(player))
            return failure("玩家会话已失效，请重新连接");
        if (!context.supported.getAsBoolean())
            return failure("同行关系服务暂不可用，请确认Manager已更新并连接");
        var snapshot = context.stats.hubSnapshot(player, System.currentTimeMillis());
        if (snapshot == null) return failure("玩家会话已失效，请重新连接");
        if (!context.hubCapable.test(player))
            return failure("当前客户端未启用同行关系能力，请更新手册后重试");

        Set<UUID> capablePeers = new LinkedHashSet<>();
        Set<UUID> online = context.onlineAdmitted.get();
        if (online != null) {
            for (UUID peer : online) {
                if (peer != null && context.admitted.test(peer) && context.hubCapable.test(peer))
                    capablePeers.add(peer);
            }
        }
        if (action.equals("invite")) {
            UUID target = UUID.fromString(query.get("targetId").getAsString());
            if (target.equals(player)) return failure("不能向自己发起同行邀请");
            if (!capablePeers.contains(target)) return failure("对方当前不在线或客户端不支持同行关系");
        }

        Map<UUID, Long> bucket =
                WRITE_ACTIONS.contains(action) ? context.writeRequests : context.readRequests;
        synchronized (bucket) {
            long now = System.nanoTime();
            Long last = bucket.get(player);
            if (last != null && now - last < 100_000_000L) return failure("操作过于频繁，请稍后重试");
            bucket.put(player, now);
        }

        JsonArray args = new JsonArray();
        args.add(player.toString());
        args.add(action);
        args.add(query);

        JsonArray peersJson = new JsonArray();
        for (UUID peer : capablePeers) peersJson.add(peer.toString());

        JsonObject data = new JsonObject();
        data.add("args", args);
        data.addProperty("actorCapable", true);
        data.add("capablePeers", peersJson);

        return ManagerBridgeApi.call("playerhub", "duo", data.toString())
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
                            JsonObject reply = JsonParser.parseString(raw).getAsJsonObject();
                            if (reply.has("error") && !reply.get("error").isJsonNull())
                                throw new IllegalStateException(reply.get("error").getAsString());
                            if (!reply.has("result") || !reply.get("result").isJsonObject())
                                throw new IllegalStateException("同行关系服务暂不可用，请稍后重试");
                            String serialized = reply.getAsJsonObject("result").toString();
                            if (serialized.getBytes(StandardCharsets.UTF_8).length > 524288)
                                throw new IllegalStateException("同行关系响应过大，请稍后重试");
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
                                            ? Objects.toString(cause.getMessage(), "同行关系请求失败")
                                            : cause instanceof TimeoutException
                                                    ? "同行关系请求超时，请稍后重试"
                                                    : "同行关系服务暂不可用，请稍后重试";
                            throw new CompletionException(new IllegalStateException(message));
                        });
    }

    private static CompletableFuture<String> failure(String message) {
        return CompletableFuture.failedFuture(new IllegalStateException(message));
    }
}
