package com.pixelmc.pixelmcmanager.api;

import com.google.gson.*;
import com.pixelmc.pixelmcmanager.stats.PlayerStatsStore;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.*;

/**
 * Independent optional 2027 New Year event capability ({@code event.newyear2027.v1}).
 *
 * <p>{@link #available()} reads a fast volatile cache updated by {@code BridgeAgent} and never
 * performs blocking IO on the server thread. Read and write rate limits are tracked independently,
 * and rejected bursts never refresh the stored timestamp.
 */
public final class PlayerHubNewYearApi {
    public static final String CAPABILITY = "event.newyear2027.v1";
    private static final String HUB_NETWORK_CLASS = "com.pixelmc.hub.network.HubNetwork";
    private static final Set<String> ACTIONS =
            Set.of("snapshot", "wall", "claim", "saveWish", "setReaction");
    private static final Set<String> WRITE_ACTIONS = Set.of("claim", "saveWish", "setReaction");
    private static final Set<String> PAPERS = Set.of("snow", "frost", "pine", "plum");
    private static final Set<String> REACTIONS = Set.of("snow", "lantern", "bowl", "star");
    private static final int MAX_WISH_CODE_POINTS = 60;
    private static final long READ_MIN_INTERVAL_NS = 100_000_000L;
    private static final long WRITE_MIN_INTERVAL_NS = 150_000_000L;

    private record Context(
            PlayerStatsStore stats,
            Predicate<UUID> admitted,
            BooleanSupplier backendReady,
            BooleanSupplier eventAvailable,
            Predicate<UUID> hubCapable,
            Map<UUID, Long> lastReadNs,
            Map<UUID, Long> lastWriteNs,
            LongSupplier clockNs) {}

    private static volatile Context runtime;

    private PlayerHubNewYearApi() {}

    public static int protocolVersion() {
        return 1;
    }

    /** Fast non-blocking availability check backed by BridgeAgent cached telemetry. */
    public static boolean available() {
        Context context = runtime;
        return context != null
                && context.backendReady.getAsBoolean()
                && context.eventAvailable.getAsBoolean();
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
        actions.add("wall");
        actions.add("claim");
        actions.add("saveWish");
        actions.add("setReaction");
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
            BooleanSupplier backendReady,
            BooleanSupplier eventAvailable) {
        attach(
                stats,
                admitted,
                backendReady,
                eventAvailable,
                PlayerHubNewYearApi::defaultHubSupports,
                System::nanoTime);
    }

    static void attach(
            PlayerStatsStore stats,
            Predicate<UUID> admitted,
            BooleanSupplier backendReady,
            BooleanSupplier eventAvailable,
            Predicate<UUID> hubCapable,
            LongSupplier clockNs) {
        runtime =
                stats == null
                        ? null
                        : new Context(
                                stats,
                                admitted != null ? admitted : id -> false,
                                backendReady != null ? backendReady : () -> false,
                                eventAvailable != null ? eventAvailable : () -> false,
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
        synchronized (context.lastWriteNs) {
            context.lastWriteNs.remove(player);
        }
    }

    static boolean defaultHubSupports(UUID playerId) {
        return PlayerHubDuoApi.invokeHubSupports(HUB_NETWORK_CLASS, playerId, CAPABILITY);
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
            case "snapshot" -> validatePaging(p, true);
            case "wall" -> validatePaging(p, false);
            case "claim" -> requireSingleUuid(p, "operationId");
            case "saveWish" -> validateWish(p);
            case "setReaction" -> validateReaction(p);
            default -> throw new IllegalArgumentException();
        };
    }

    private static JsonObject validatePaging(JsonObject p, boolean pageOptional) {
        for (String key : p.keySet()) {
            if (!key.equals("page") && !key.equals("pageSize"))
                throw new IllegalArgumentException();
        }
        JsonObject out = new JsonObject();
        if (p.has("page")) {
            int page = requireInt(p, "page", 0, 10000);
            out.addProperty("page", page);
        } else if (!pageOptional) {
            throw new IllegalArgumentException();
        }
        if (p.has("pageSize")) {
            int size = requireInt(p, "pageSize", 1, 50);
            out.addProperty("pageSize", size);
        }
        return out;
    }

    private static JsonObject requireSingleUuid(JsonObject obj, String key) {
        if (!obj.keySet().equals(Set.of(key))) throw new IllegalArgumentException();
        String canonical = requireUuidString(obj, key);
        JsonObject out = new JsonObject();
        out.addProperty(key, canonical);
        return out;
    }

    private static String requireUuidString(JsonObject obj, String key) {
        JsonElement value = obj.get(key);
        if (value == null
                || !value.isJsonPrimitive()
                || !value.getAsJsonPrimitive().isString()) throw new IllegalArgumentException();
        String raw = value.getAsString();
        if (raw.length() != 36 || !UUID.fromString(raw).toString().equalsIgnoreCase(raw))
            throw new IllegalArgumentException();
        return UUID.fromString(raw).toString();
    }

    private static int requireInt(JsonObject obj, String key, int min, int max) {
        JsonElement el = obj.get(key);
        if (el == null || !el.isJsonPrimitive() || !el.getAsJsonPrimitive().isNumber())
            throw new IllegalArgumentException();
        int val = el.getAsBigDecimal().intValueExact();
        if (val < min || val > max) throw new IllegalArgumentException();
        return val;
    }

    private static JsonObject validateWish(JsonObject p) {
        if (!p.keySet().equals(Set.of("paper", "content"))) throw new IllegalArgumentException();
        JsonElement paperEl = p.get("paper");
        JsonElement contentEl = p.get("content");
        if (!paperEl.isJsonPrimitive()
                || !paperEl.getAsJsonPrimitive().isString()
                || !contentEl.isJsonPrimitive()
                || !contentEl.getAsJsonPrimitive().isString())
            throw new IllegalArgumentException();
        String paper = paperEl.getAsString();
        if (!PAPERS.contains(paper)) throw new IllegalArgumentException();
        String cleaned = contentEl.getAsString().replace("\r\n", "\n").replace('\r', '\n').trim();
        if (cleaned.isEmpty()) throw new IllegalArgumentException();
        for (int i = 0; i < cleaned.length(); ) {
            int cp = cleaned.codePointAt(i);
            if (cp != '\n'
                    && (Character.isISOControl(cp) || Character.getType(cp) == Character.FORMAT))
                throw new IllegalArgumentException();
            i += Character.charCount(cp);
        }
        if (cleaned.codePointCount(0, cleaned.length()) > MAX_WISH_CODE_POINTS)
            throw new IllegalArgumentException();
        JsonObject out = new JsonObject();
        out.addProperty("paper", paper);
        out.addProperty("content", cleaned);
        return out;
    }

    private static JsonObject validateReaction(JsonObject p) {
        if (!p.keySet().equals(Set.of("noteId", "reaction", "active")))
            throw new IllegalArgumentException();
        String noteId = requireUuidString(p, "noteId");
        JsonElement reactEl = p.get("reaction");
        JsonElement activeEl = p.get("active");
        if (!reactEl.isJsonPrimitive()
                || !reactEl.getAsJsonPrimitive().isString()
                || !activeEl.isJsonPrimitive()
                || !activeEl.getAsJsonPrimitive().isBoolean())
            throw new IllegalArgumentException();
        String reaction = reactEl.getAsString();
        if (!REACTIONS.contains(reaction)) throw new IllegalArgumentException();
        JsonObject out = new JsonObject();
        out.addProperty("noteId", noteId);
        out.addProperty("reaction", reaction);
        out.addProperty("active", activeEl.getAsBoolean());
        return out;
    }

    /** PlayerHub optional capability RPC entry point (enforces negotiated client capability). */
    public static CompletableFuture<String> request(UUID player, String action, String payload) {
        return dispatch(player, action, payload, true);
    }

    /**
     * Server-side command entry point (e.g. {@code /newyear status} / {@code /newyear claim})
     * sharing the exact same Manager backend &amp; atomic claim receipt so older official clients
     * can still inspect status and claim the limited title without bypassing window or ownership.
     */
    public static CompletableFuture<String> commandRequest(
            UUID player, String action, String payload) {
        if (!Set.of("snapshot", "claim").contains(action)) {
            return failure("不支持的活动命令操作");
        }
        return dispatch(player, action, payload, false);
    }

    private static CompletableFuture<String> dispatch(
            UUID player, String action, String payload, boolean requireHubCapability) {
        final JsonObject query;
        try {
            query = validate(action, payload);
        } catch (RuntimeException invalid) {
            return failure("元旦活动请求参数无效");
        }
        Context context = runtime;
        if (player == null || context == null || !context.admitted.test(player))
            return failure("玩家会话已失效，请重新连接");
        if (!context.backendReady.getAsBoolean())
            return failure("元旦活动服务暂不可用，请确认Manager已更新并连接");
        var snapshot = context.stats.hubSnapshot(player, System.currentTimeMillis());
        if (snapshot == null) return failure("玩家会话已失效，请重新连接");
        if (requireHubCapability && !context.hubCapable.test(player))
            return failure("当前客户端未启用 2027 元旦活动能力，请更新手册或使用 /newyear 命令");

        // Independent read / write rate limits; rejected bursts NEVER advance the last timestamp.
        boolean write = WRITE_ACTIONS.contains(action);
        Map<UUID, Long> bucket = write ? context.lastWriteNs : context.lastReadNs;
        long minGap = write ? WRITE_MIN_INTERVAL_NS : READ_MIN_INTERVAL_NS;
        synchronized (bucket) {
            long now = context.clockNs.getAsLong();
            Long last = bucket.get(player);
            if (last != null && now - last < minGap) {
                return failure("操作过于频繁，请稍后重试");
            }
            bucket.put(player, now);
        }

        JsonArray args = new JsonArray();
        args.add(player.toString());
        args.add(action);
        args.add(query);
        JsonObject data = new JsonObject();
        data.add("args", args);

        return ManagerBridgeApi.call("playerhub", "newyear", data.toString())
                .thenApply(
                        raw -> {
                            var current =
                                    context.stats.hubSnapshot(player, System.currentTimeMillis());
                            if (runtime != context
                                    || !context.admitted.test(player)
                                    || (requireHubCapability && !context.hubCapable.test(player))
                                    || current == null
                                    || current.session() != snapshot.session())
                                throw new IllegalStateException("玩家会话已失效，请重新连接");
                            JsonObject reply = JsonParser.parseString(raw).getAsJsonObject();
                            if (reply.has("error") && !reply.get("error").isJsonNull())
                                throw new IllegalStateException(reply.get("error").getAsString());
                            if (!reply.has("result") || !reply.get("result").isJsonObject())
                                throw new IllegalStateException("元旦活动服务暂不可用，请稍后重试");
                            String serialized = reply.getAsJsonObject("result").toString();
                            if (serialized.getBytes(StandardCharsets.UTF_8).length > 524288)
                                throw new IllegalStateException("元旦活动响应过大，请稍后重试");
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
                                            ? Objects.toString(cause.getMessage(), "元旦活动请求失败")
                                            : cause instanceof TimeoutException
                                                    ? "元旦活动请求超时，请稍后重试"
                                                    : "元旦活动服务暂不可用，请稍后重试";
                            throw new CompletionException(new IllegalStateException(message));
                        });
    }

    private static CompletableFuture<String> failure(String message) {
        return CompletableFuture.failedFuture(new IllegalStateException(message));
    }
}
