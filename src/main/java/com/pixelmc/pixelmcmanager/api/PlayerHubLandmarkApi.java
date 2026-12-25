package com.pixelmc.pixelmcmanager.api;

import com.google.gson.*;
import com.pixelmc.pixelmcmanager.stats.PlayerStatsStore;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.*;

/**
 * Independent optional Landmarks capability ({@code landmark.v1}, module {@code landmarks}).
 *
 * <p>{@link #available()} reads a fast volatile cache updated by {@code BridgeAgent} and never
 * performs blocking IO on the server thread.
 *
 * <p>Player-facing calls ({@link #request(UUID, String, String)}) are strictly read-only (archives,
 * list, featured, detail, comments) and never allow mutation or teleportation. Trusted-server write
 * and sync operations from {@code Doorstep-Guestbook} must go through {@link #serverRequest(String,
 * String)} which routes to the separate bridge-authenticated {@code landmarksServer} operation.
 */
public final class PlayerHubLandmarkApi {
    public static final String CAPABILITY = "landmark.v1";
    public static final String MODULE = "landmarks";
    private static final String HUB_NETWORK_CLASS = "com.pixelmc.hub.network.HubNetwork";
    private static final Set<String> PLAYER_ACTIONS =
            Set.of("archives", "list", "featured", "detail", "comments");
    private static final Set<String> SERVER_ACTIONS =
            Set.of(
                    "ownerDesks",
                    "register",
                    "withdraw",
                    "deskRemoved",
                    "syncComments",
                    "updatePhoto",
                    "authorizePhoto");
    private static final Set<String> SORTS = Set.of("updated", "notes", "created");
    private static final Set<String> STAMPS =
            Set.of("snow", "cherry", "coast", "wheat", "moss", "star");
    private static final int MAX_SEARCH_CP = 48;
    private static final int MAX_TITLE_CP = 24;
    private static final int MAX_MESSAGE_CP = 60;
    private static final int MAX_SIGN_CP = 24;
    private static final long READ_MIN_INTERVAL_NS = 80_000_000L;

    private record Context(
            PlayerStatsStore stats,
            Predicate<UUID> admitted,
            BooleanSupplier backendReady,
            Predicate<UUID> hubCapable,
            Map<UUID, Long> lastReadNs,
            LongSupplier clockNs) {}

    private static volatile Context runtime;

    private PlayerHubLandmarkApi() {}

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
        actions.add("list");
        actions.add("featured");
        actions.add("detail");
        actions.add("comments");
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
                PlayerHubLandmarkApi::defaultHubSupports,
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
            throw new IllegalArgumentException("Unsupported player landmark action");
        }
        JsonObject p = parseObject(json, 4096, 6);
        return switch (action) {
            case "archives", "featured" -> {
                if (!p.keySet().isEmpty()) throw new IllegalArgumentException();
                yield new JsonObject();
            }
            case "list" -> validateList(p);
            case "detail" -> validateDetail(p);
            case "comments" -> validateComments(p);
            default -> throw new IllegalArgumentException();
        };
    }

    static JsonObject validateServer(String action, String json) {
        if (action == null || !SERVER_ACTIONS.contains(action)) {
            throw new IllegalArgumentException("Unsupported server landmark action");
        }
        JsonObject p = parseObject(json, 131_072, 10);
        if (p.has("photoBytes") || p.has("photoData") || p.has("imageBase64") || p.has("bytes")) {
            throw new IllegalArgumentException("Raw photo bytes forbidden in landmark metadata");
        }
        return switch (action) {
            case "ownerDesks" -> {
                if (!p.keySet().equals(Set.of("ownerUuid"))) throw new IllegalArgumentException();
                JsonObject out = new JsonObject();
                out.addProperty("ownerUuid", requireUuid(p, "ownerUuid"));
                yield out;
            }
            case "register" -> validateServerRegister(p);
            case "withdraw" -> {
                requireAllowedKeys(p, Set.of("deskId", "ownerUuid", "archiveId"));
                JsonObject out = new JsonObject();
                out.addProperty("deskId", requireDeskId(p, "deskId"));
                out.addProperty("ownerUuid", requireUuid(p, "ownerUuid"));
                copyOptionalUuid(p, out, "archiveId");
                yield out;
            }
            case "deskRemoved" -> {
                requireAllowedKeys(p, Set.of("deskId", "archiveId", "reason"));
                JsonObject out = new JsonObject();
                out.addProperty("deskId", requireDeskId(p, "deskId"));
                copyOptionalUuid(p, out, "archiveId");
                if (p.has("reason") && !p.get("reason").isJsonNull()) {
                    out.addProperty("reason", cleanText(requireString(p, "reason"), 0, 32, false));
                }
                yield out;
            }
            case "syncComments" -> {
                requireAllowedKeys(p, Set.of("deskId", "archiveId", "notesCount", "comments"));
                JsonObject out = new JsonObject();
                out.addProperty("deskId", requireDeskId(p, "deskId"));
                copyOptionalUuid(p, out, "archiveId");
                out.addProperty("notesCount", requireInt(p, "notesCount", 0, 1_000_000));
                if (p.has("comments")) {
                    if (!p.get("comments").isJsonArray()) throw new IllegalArgumentException();
                    out.add("comments", p.getAsJsonArray("comments").deepCopy());
                }
                yield out;
            }
            case "updatePhoto" -> {
                requireAllowedKeys(
                        p,
                        Set.of(
                                "deskId",
                                "ownerUuid",
                                "archiveId",
                                "photoSha256",
                                "photoMime",
                                "photoUpdatedAt"));
                JsonObject out = new JsonObject();
                out.addProperty("deskId", requireDeskId(p, "deskId"));
                out.addProperty("ownerUuid", requireUuid(p, "ownerUuid"));
                copyOptionalUuid(p, out, "archiveId");
                copyOptionalPhotoMeta(p, out);
                yield out;
            }
            case "authorizePhoto" -> {
                requireAllowedKeys(p, Set.of("archiveId", "landmarkId", "expectedSha256"));
                JsonObject out = new JsonObject();
                out.addProperty("archiveId", requireUuid(p, "archiveId"));
                out.addProperty("landmarkId", requireUuid(p, "landmarkId"));
                String sha = requireString(p, "expectedSha256").trim().toLowerCase(Locale.ROOT);
                if (!sha.matches("[0-9a-f]{64}")) throw new IllegalArgumentException();
                out.addProperty("expectedSha256", sha);
                yield out;
            }
            default -> throw new IllegalArgumentException();
        };
    }

    private static JsonObject validateList(JsonObject p) {
        requireAllowedKeys(p, Set.of("archiveId", "q", "dimension", "sort", "page", "pageSize"));
        JsonObject out = new JsonObject();
        copyOptionalUuid(p, out, "archiveId");
        if (p.has("q") && !p.get("q").isJsonNull()) {
            out.addProperty("q", cleanText(requireString(p, "q"), 0, MAX_SEARCH_CP, false));
        }
        if (p.has("dimension") && !p.get("dimension").isJsonNull()) {
            String dim = requireString(p, "dimension").trim().toLowerCase(Locale.ROOT);
            if (!dim.isEmpty()) {
                if (dim.length() > 128 || !dim.matches("[a-z0-9_.-]+:[a-z0-9_./-]+"))
                    throw new IllegalArgumentException();
                out.addProperty("dimension", dim);
            }
        }
        if (p.has("sort") && !p.get("sort").isJsonNull()) {
            String sort = requireString(p, "sort");
            if (!SORTS.contains(sort)) throw new IllegalArgumentException();
            out.addProperty("sort", sort);
        }
        if (p.has("page")) out.addProperty("page", requireInt(p, "page", 0, 10000));
        if (p.has("pageSize")) out.addProperty("pageSize", requireInt(p, "pageSize", 1, 50));
        return out;
    }

    private static JsonObject validateDetail(JsonObject p) {
        requireAllowedKeys(p, Set.of("landmarkId", "commentPageSize"));
        JsonObject out = new JsonObject();
        out.addProperty("landmarkId", requireUuid(p, "landmarkId"));
        if (p.has("commentPageSize")) {
            out.addProperty("commentPageSize", requireInt(p, "commentPageSize", 1, 50));
        }
        return out;
    }

    private static JsonObject validateComments(JsonObject p) {
        requireAllowedKeys(p, Set.of("landmarkId", "page", "pageSize"));
        JsonObject out = new JsonObject();
        out.addProperty("landmarkId", requireUuid(p, "landmarkId"));
        if (p.has("page")) out.addProperty("page", requireInt(p, "page", 0, 10000));
        if (p.has("pageSize")) out.addProperty("pageSize", requireInt(p, "pageSize", 1, 50));
        return out;
    }

    private static JsonObject validateServerRegister(JsonObject p) {
        requireAllowedKeys(
                p,
                Set.of(
                        "deskId",
                        "ownerUuid",
                        "ownerName",
                        "archiveId",
                        "title",
                        "message",
                        "sign",
                        "stamp",
                        "dimension",
                        "x",
                        "y",
                        "z",
                        "photoSha256",
                        "photoMime",
                        "photoUpdatedAt",
                        "notesCount",
                        "comments"));
        JsonObject out = new JsonObject();
        out.addProperty("deskId", requireDeskId(p, "deskId"));
        out.addProperty("ownerUuid", requireUuid(p, "ownerUuid"));
        if (p.has("ownerName") && !p.get("ownerName").isJsonNull()) {
            out.addProperty("ownerName", cleanText(requireString(p, "ownerName"), 0, 32, false));
        }
        copyOptionalUuid(p, out, "archiveId");
        out.addProperty("title", cleanText(requireString(p, "title"), 1, MAX_TITLE_CP, false));
        out.addProperty("message", cleanText(requireString(p, "message"), 1, MAX_MESSAGE_CP, true));
        if (p.has("sign") && !p.get("sign").isJsonNull()) {
            out.addProperty("sign", cleanText(requireString(p, "sign"), 0, MAX_SIGN_CP, false));
        }
        String stamp = p.has("stamp") && !p.get("stamp").isJsonNull() ? requireString(p, "stamp") : "snow";
        if (!STAMPS.contains(stamp)) throw new IllegalArgumentException();
        out.addProperty("stamp", stamp);
        String dim = requireString(p, "dimension").trim().toLowerCase(Locale.ROOT);
        if (dim.length() > 128 || !dim.matches("[a-z0-9_.-]+:[a-z0-9_./-]+"))
            throw new IllegalArgumentException();
        out.addProperty("dimension", dim);
        out.addProperty("x", requireInt(p, "x", -30_000_000, 30_000_000));
        out.addProperty("y", requireInt(p, "y", -2048, 4096));
        out.addProperty("z", requireInt(p, "z", -30_000_000, 30_000_000));
        copyOptionalPhotoMeta(p, out);
        if (p.has("notesCount") && !p.get("notesCount").isJsonNull()) {
            out.addProperty("notesCount", requireInt(p, "notesCount", 0, 1_000_000));
        }
        if (p.has("comments") && !p.get("comments").isJsonNull()) {
            if (!p.get("comments").isJsonArray()) throw new IllegalArgumentException();
            out.add("comments", p.getAsJsonArray("comments").deepCopy());
        }
        return out;
    }

    private static void copyOptionalPhotoMeta(JsonObject p, JsonObject out) {
        if (p.has("photoSha256") && !p.get("photoSha256").isJsonNull()) {
            String sha = requireString(p, "photoSha256").trim().toLowerCase(Locale.ROOT);
            if (!sha.isEmpty()) {
                if (!sha.matches("[0-9a-f]{64}")) throw new IllegalArgumentException();
                out.addProperty("photoSha256", sha);
                String mime = "image/jpeg";
                if (p.has("photoMime") && !p.get("photoMime").isJsonNull()) {
                    String raw = requireString(p, "photoMime").trim().toLowerCase(Locale.ROOT);
                    if (!raw.isEmpty() && !raw.equals("image/jpeg"))
                        throw new IllegalArgumentException();
                }
                out.addProperty("photoMime", mime);
                if (p.has("photoUpdatedAt") && !p.get("photoUpdatedAt").isJsonNull()) {
                    JsonElement el = p.get("photoUpdatedAt");
                    if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isNumber())
                        throw new IllegalArgumentException();
                    long ts = el.getAsBigDecimal().longValueExact();
                    if (ts < 0L) throw new IllegalArgumentException();
                    out.addProperty("photoUpdatedAt", ts);
                }
            }
        }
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

    private static void requireAllowedKeys(JsonObject obj, Set<String> allowed) {
        for (String key : obj.keySet()) {
            if (!allowed.contains(key)) throw new IllegalArgumentException();
        }
    }

    private static String requireString(JsonObject obj, String key) {
        JsonElement el = obj.get(key);
        if (el == null || !el.isJsonPrimitive() || !el.getAsJsonPrimitive().isString())
            throw new IllegalArgumentException();
        return el.getAsString();
    }

    private static String requireDeskId(JsonObject obj, String key) {
        String s = requireString(obj, key).trim();
        if (s.isEmpty() || s.length() > 64 || !s.matches("[A-Za-z0-9_.:-]+"))
            throw new IllegalArgumentException();
        return s;
    }

    private static String requireUuid(JsonObject obj, String key) {
        String raw = requireString(obj, key);
        if (raw.length() != 36 || !UUID.fromString(raw).toString().equalsIgnoreCase(raw))
            throw new IllegalArgumentException();
        return UUID.fromString(raw).toString();
    }

    private static void copyOptionalUuid(JsonObject src, JsonObject dst, String key) {
        if (src.has(key) && !src.get(key).isJsonNull()) {
            String raw = requireString(src, key).trim();
            if (!raw.isEmpty()) {
                if (raw.length() != 36 || !UUID.fromString(raw).toString().equalsIgnoreCase(raw))
                    throw new IllegalArgumentException();
                dst.addProperty(key, UUID.fromString(raw).toString());
            }
        }
    }

    private static int requireInt(JsonObject obj, String key, int min, int max) {
        JsonElement el = obj.get(key);
        if (el == null || !el.isJsonPrimitive() || !el.getAsJsonPrimitive().isNumber())
            throw new IllegalArgumentException();
        int val = el.getAsBigDecimal().intValueExact();
        if (val < min || val > max) throw new IllegalArgumentException();
        return val;
    }

    private static String cleanText(String raw, int minCp, int maxCp, boolean allowNewlines) {
        String cleaned = raw.replace("\r\n", "\n").replace('\r', '\n');
        if (!allowNewlines) cleaned = cleaned.replace('\n', ' ');
        cleaned = cleaned.trim();
        int cpCount = cleaned.codePointCount(0, cleaned.length());
        if (cpCount < minCp || cpCount > maxCp) throw new IllegalArgumentException();
        for (int i = 0; i < cleaned.length(); ) {
            int cp = cleaned.codePointAt(i);
            if (cp != '\n'
                    && (Character.isISOControl(cp) || Character.getType(cp) == Character.FORMAT))
                throw new IllegalArgumentException();
            i += Character.charCount(cp);
        }
        return cleaned;
    }

    /** PlayerHub optional capability read-only RPC entry point. */
    public static CompletableFuture<String> request(UUID player, String action, String payload) {
        final JsonObject query;
        try {
            query = validatePlayer(action, payload);
        } catch (RuntimeException invalid) {
            return failure("地标查询参数无效");
        }
        Context context = runtime;
        if (player == null || context == null || !context.admitted.test(player))
            return failure("玩家会话已失效，请重新连接");
        if (!context.backendReady.getAsBoolean())
            return failure("地标服务暂不可用，请确认Manager已更新并连接");
        var snapshot = context.stats.hubSnapshot(player, System.currentTimeMillis());
        if (snapshot == null) return failure("玩家会话已失效，请重新连接");
        if (!context.hubCapable.test(player))
            return failure("当前客户端未启用旅人地标能力，请更新手册");

        synchronized (context.lastReadNs) {
            long now = context.clockNs.getAsLong();
            Long last = context.lastReadNs.get(player);
            if (last != null && now - last < READ_MIN_INTERVAL_NS) {
                return failure("操作过于频繁，请稍后重试");
            }
            context.lastReadNs.put(player, now);
        }

        JsonArray args = new JsonArray();
        args.add(player.toString());
        args.add(action);
        args.add(query);
        JsonObject data = new JsonObject();
        data.add("args", args);

        return ManagerBridgeApi.call("playerhub", "landmarks", data.toString())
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
                            return unwrapReply(raw, "地标服务暂不可用，请稍后重试");
                        })
                .orTimeout(7, TimeUnit.SECONDS)
                .handle(PlayerHubLandmarkApi::mapFailure);
    }

    /**
     * Trusted server-only write/sync entry point for {@code Doorstep-Guestbook}.
     *
     * <p>Never call this method directly with unverified client payloads; the server mod must
     * verify desk ownership, coordinates, dimension, and photo digest before invoking.
     */
    public static CompletableFuture<String> serverRequest(String action, String payload) {
        final JsonObject validated;
        try {
            validated = validateServer(action, payload);
        } catch (RuntimeException invalid) {
            return failure("服务端地标请求参数无效");
        }
        Context context = runtime;
        if (context == null || !context.backendReady.getAsBoolean()) {
            return failure("地标服务暂不可用，请确认Manager已更新并连接");
        }
        JsonArray args = new JsonArray();
        args.add(action);
        args.add(validated);
        JsonObject data = new JsonObject();
        data.add("args", args);

        return ManagerBridgeApi.call("playerhub", "landmarksServer", data.toString())
                .thenApply(raw -> unwrapReply(raw, "地标服务暂不可用，请稍后重试"))
                .orTimeout(8, TimeUnit.SECONDS)
                .handle(PlayerHubLandmarkApi::mapFailure);
    }

    private static String unwrapReply(String raw, String fallbackMsg) {
        JsonObject reply = JsonParser.parseString(raw).getAsJsonObject();
        if (reply.has("error") && !reply.get("error").isJsonNull())
            throw new IllegalStateException(reply.get("error").getAsString());
        if (!reply.has("result") || !reply.get("result").isJsonObject())
            throw new IllegalStateException(fallbackMsg);
        String serialized = reply.getAsJsonObject("result").toString();
        if (serialized.getBytes(StandardCharsets.UTF_8).length > 524288)
            throw new IllegalStateException("地标响应过大，请稍后重试");
        return serialized;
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
                        ? Objects.toString(cause.getMessage(), "地标请求失败")
                        : cause instanceof TimeoutException
                                ? "地标请求超时，请稍后重试"
                                : "地标服务暂不可用，请稍后重试";
        throw new CompletionException(new IllegalStateException(message));
    }

    private static CompletableFuture<String> failure(String message) {
        return CompletableFuture.failedFuture(new IllegalStateException(message));
    }
}
