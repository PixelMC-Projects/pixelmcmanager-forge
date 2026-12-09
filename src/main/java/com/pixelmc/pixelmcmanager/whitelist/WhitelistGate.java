package com.pixelmc.pixelmcmanager.whitelist;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.authlib.GameProfile;
import com.pixelmc.pixelmcmanager.config.WelcomeConfig;
import com.pixelmc.pixelmcmanager.config.WelcomeConfigManager;
import com.pixelmc.pixelmcmanager.text.TextTemplateParser;

import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.fml.loading.FMLPaths;

import org.slf4j.Logger;

import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.function.Consumer;

/**
 * Local-first server-side whitelist gate. Login checks read only an immutable in-memory snapshot so
 * player joins never block on HTTP or disk I/O.
 */
public final class WhitelistGate {
    public static final String DEFAULT_DISCONNECT_MESSAGE =
            "&6&lPixelMC 白名单\n"
                    + "&7你好，&b{player}&7，你尚未加入服务器白名单\n"
                    + "&f为了快速且安全地核验身份，请将核验码交给服主\n"
                    + "&8[&e&l{code}&8]\n"
                    + "&c如果你并不在QQ群 &f[&b{group}&f] &c内，你的白名单将不予加入";

    private static final char[] CODE_ALPHABET = "ABCDEFGHJKMNPQRSTUVWXYZ23456789".toCharArray();
    private static final long CODE_RETAIN_MS = 24L * 60 * 60 * 1000;
    private static final int MAX_ACTIVE_CODES = 512;
    private static final Gson PRETTY_GSON =
            new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    private final WelcomeConfigManager configManager;
    private final TextTemplateParser textParser;
    private final Logger logger;
    private final Path cachePathOverride;
    private final SecureRandom random = new SecureRandom();
    private final Map<UUID, IssuedCode> activeCodes = new ConcurrentHashMap<>();
    private volatile Snapshot snapshot = Snapshot.empty();
    private volatile Consumer<JsonObject> blockedReporter = entry -> {};

    public record Snapshot(
            String revision,
            boolean enabled,
            boolean codeEnabled,
            String qqGroup,
            int codeTtlMinutes,
            String disconnectMessage,
            Set<UUID> members,
            Map<UUID, String> memberNames) {
        public static Snapshot empty() {
            return new Snapshot(
                    "", false, true, "", 15, DEFAULT_DISCONNECT_MESSAGE, Set.of(), Map.of());
        }
    }

    public record IssuedCode(String code, long issuedAt, long expiresAt) {}

    public WhitelistGate(
            WelcomeConfigManager configManager, TextTemplateParser textParser, Logger logger) {
        this(configManager, textParser, logger, null);
    }

    public WhitelistGate(
            WelcomeConfigManager configManager,
            TextTemplateParser textParser,
            Logger logger,
            Path cachePathOverride) {
        this.configManager = configManager;
        this.textParser = textParser;
        this.logger = logger;
        this.cachePathOverride = cachePathOverride;
    }

    public void setBlockedReporter(Consumer<JsonObject> reporter) {
        this.blockedReporter = reporter != null ? reporter : entry -> {};
    }

    public Snapshot snapshot() {
        return snapshot;
    }

    public String revision() {
        return snapshot.revision();
    }

    public int activeCodeCount() {
        return activeCodes.size();
    }

    public void load(MinecraftServer server) {
        Path path = resolveCachePath();
        if (path == null || !Files.isRegularFile(path)) {
            return;
        }
        try {
            String raw = Files.readString(path, StandardCharsets.UTF_8);
            JsonElement parsed = JsonParser.parseString(raw);
            if (!parsed.isJsonObject()) {
                return;
            }
            Snapshot loaded = parseSnapshot(parsed.getAsJsonObject());
            this.snapshot = loaded;
            logger.info(
                    "Loaded local whitelist cache: enabled={}, members={}",
                    loaded.enabled(),
                    loaded.members().size());
        } catch (Exception e) {
            logger.warn("Failed to load local whitelist cache: {}", e.getMessage());
        }
    }

    public void applySync(JsonObject sync, Path serverDir, Executor diskExecutor) {
        if (sync == null || sync.size() == 0) {
            return;
        }
        Snapshot next = parseSnapshot(sync);
        this.snapshot = next;
        for (UUID member : next.members()) {
            activeCodes.remove(member);
        }

        String cacheJson = serializeSnapshot(next);
        String vanillaJson = serializeVanillaWhitelist(next);
        Path cachePath = resolveCachePath();
        Path vanillaPath = serverDir != null ? serverDir.resolve("whitelist.json") : null;
        Runnable persist =
                () -> {
                    if (cachePath != null) {
                        writeAtomic(cachePath, cacheJson, "whitelist cache");
                    }
                    if (vanillaPath != null) {
                        writeAtomic(vanillaPath, vanillaJson, "vanilla whitelist backup");
                    }
                };
        if (diskExecutor != null) {
            try {
                diskExecutor.execute(persist);
            } catch (Exception e) {
                logger.warn("Deferred whitelist cache write failed: {}", e.getMessage());
            }
        } else {
            persist.run();
        }
    }

    public boolean isAllowed(UUID playerId) {
        Snapshot current = this.snapshot;
        if (!current.enabled()) {
            return true;
        }
        return playerId != null && current.members().contains(playerId);
    }

    public Component checkJoinRejection(GameProfile profile) {
        if (profile == null) {
            return null;
        }
        Snapshot current = this.snapshot;
        if (!current.enabled()) {
            return null;
        }
        UUID playerId = profile.getId();
        if (playerId == null || current.members().contains(playerId)) {
            return null;
        }

        long now = System.currentTimeMillis();
        String playerName = profile.getName();
        String safeName = playerName == null || playerName.isBlank() ? "Player" : playerName;
        IssuedCode issued = issueOrReuseCode(playerId, current, now);
        Component disconnectComponent =
                renderDisconnectMessage(current, safeName, playerId, issued.code());

        JsonObject blocked = new JsonObject();
        blocked.addProperty("id", playerId.toString().toLowerCase(Locale.ROOT));
        blocked.addProperty("name", safeName);
        blocked.addProperty("code", issued.code());
        blocked.addProperty("blockedAt", now);
        blocked.addProperty("expiresAt", issued.expiresAt());
        try {
            blockedReporter.accept(blocked);
        } catch (Exception e) {
            logger.debug("Whitelist blocked reporter error: {}", e.getMessage());
        }

        logger.info(
                "PixelMC whitelist blocked player {} ({}) code={}",
                safeName,
                playerId,
                issued.code());
        return disconnectComponent;
    }

    public boolean rejectJoinIfNeeded(ServerPlayer player) {
        if (player == null) {
            return false;
        }
        Component rejection = checkJoinRejection(player.getGameProfile());
        if (rejection == null) {
            return false;
        }
        player.connection.disconnect(rejection);
        return true;
    }

    public IssuedCode issueOrReuseCode(UUID playerId, Snapshot current, long now) {
        long ttlMs = Math.max(1, Math.min(120, current.codeTtlMinutes())) * 60_000L;
        if (!current.codeEnabled()) {
            return new IssuedCode("", now, now + ttlMs);
        }
        IssuedCode existing = activeCodes.get(playerId);
        if (existing != null && !existing.code().isEmpty() && existing.expiresAt() > now) {
            return existing;
        }
        String code = generateCode();
        IssuedCode created = new IssuedCode(code, now, now + ttlMs);
        activeCodes.put(playerId, created);
        pruneCodes(now);
        return created;
    }

    public Component renderDisconnectMessage(
            Snapshot current, String playerName, UUID playerId, String code) {
        String template =
                current.disconnectMessage() == null || current.disconnectMessage().isBlank()
                        ? DEFAULT_DISCONNECT_MESSAGE
                        : current.disconnectMessage();
        String safeName = playerName == null || playerName.isBlank() ? "Player" : playerName;
        String safeCode = code == null || code.isBlank() ? "未启用" : code;
        String safeGroup =
                current.qqGroup() == null || current.qqGroup().isBlank()
                        ? "未配置"
                        : current.qqGroup().trim();
        String safeUuid = playerId == null ? "" : playerId.toString();

        String replaced =
                template.replace("\r\n", "\n")
                        .replace('\r', '\n')
                        .replace('§', '&')
                        .replace("{player}", safeName)
                        .replace("{code}", safeCode)
                        .replace("{group}", safeGroup)
                        .replace("{ttl}", Integer.toString(current.codeTtlMinutes()))
                        .replace("{uuid}", safeUuid);

        WelcomeConfig cfg =
                configManager != null && configManager.getConfig() != null
                        ? configManager.getConfig()
                        : new WelcomeConfig();
        String[] lines = replaced.split("\n", -1);
        MutableComponent root = Component.empty();
        for (int i = 0; i < lines.length; i++) {
            if (i > 0) {
                root.append(Component.literal("\n"));
            }
            root.append(textParser.parse(lines[i], cfg));
        }
        return root;
    }

    public String statusSummary() {
        Snapshot current = this.snapshot;
        return String.format(
                Locale.ROOT,
                "白名单拦截：%s | 成员数：%d | 核验码：%s（%d 分钟）| QQ群：%s | 近期拦截码缓存：%d | 同步版本：%s",
                current.enabled() ? "已开启" : "已关闭",
                current.members().size(),
                current.codeEnabled() ? "已启用" : "已关闭",
                current.codeTtlMinutes(),
                current.qqGroup().isBlank() ? "未填写" : current.qqGroup(),
                activeCodes.size(),
                current.revision().isBlank() ? "仅本地/未同步" : current.revision());
    }

    private String generateCode() {
        StringBuilder sb = new StringBuilder(7);
        for (int i = 0; i < 6; i++) {
            if (i == 3) {
                sb.append('-');
            }
            sb.append(CODE_ALPHABET[random.nextInt(CODE_ALPHABET.length)]);
        }
        return sb.toString();
    }

    private void pruneCodes(long now) {
        activeCodes.entrySet().removeIf(e -> now - e.getValue().issuedAt() > CODE_RETAIN_MS);
        if (activeCodes.size() > MAX_ACTIVE_CODES) {
            List<Map.Entry<UUID, IssuedCode>> entries = new ArrayList<>(activeCodes.entrySet());
            entries.sort(Comparator.comparingLong(e -> e.getValue().issuedAt()));
            int toRemove = activeCodes.size() - MAX_ACTIVE_CODES;
            for (int i = 0; i < toRemove; i++) {
                activeCodes.remove(entries.get(i).getKey());
            }
        }
    }

    private Path resolveCachePath() {
        if (cachePathOverride != null) {
            return cachePathOverride;
        }
        try {
            return FMLPaths.CONFIGDIR.get().resolve("pixelmcmanager-whitelist-cache.json");
        } catch (Throwable ignored) {
            return Path.of("config", "pixelmcmanager-whitelist-cache.json");
        }
    }

    private void writeAtomic(Path path, String content, String label) {
        try {
            Path parent = path.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Path tmp = path.resolveSibling(path.getFileName() + ".tmp");
            Files.writeString(tmp, content, StandardCharsets.UTF_8);
            try {
                Files.move(
                        tmp,
                        path,
                        StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (Exception e) {
            logger.warn("Failed to write {}: {}", label, e.getMessage());
        }
    }

    public static Snapshot parseSnapshot(JsonObject obj) {
        String revision = getString(obj, "revision", "");
        boolean enabled = getBoolean(obj, "enabled", false);
        boolean codeEnabled = getBoolean(obj, "codeEnabled", true);
        String qqGroup = getString(obj, "qqGroup", "");
        int ttl = Math.max(1, Math.min(120, getInt(obj, "codeTtlMinutes", 15)));
        String msg = getString(obj, "disconnectMessage", "");
        if (msg.isBlank()) {
            msg = DEFAULT_DISCONNECT_MESSAGE;
        }
        Set<UUID> ids = new HashSet<>();
        Map<UUID, String> names = new HashMap<>();
        if (obj.has("members") && obj.get("members").isJsonArray()) {
            for (JsonElement el : obj.getAsJsonArray("members")) {
                if (!el.isJsonObject()) continue;
                JsonObject m = el.getAsJsonObject();
                String rawId = getString(m, "id", "");
                if (rawId.isBlank()) {
                    rawId = getString(m, "uuid", "");
                }
                if (rawId.isBlank()) continue;
                try {
                    UUID uuid = UUID.fromString(rawId.trim());
                    ids.add(uuid);
                    String name = getString(m, "name", "");
                    if (!name.isBlank()) {
                        names.put(uuid, name.trim());
                    }
                } catch (Exception ignored) {
                    // Skip malformed member id.
                }
            }
        }
        return new Snapshot(
                revision,
                enabled,
                codeEnabled,
                qqGroup,
                ttl,
                msg,
                Set.copyOf(ids),
                Map.copyOf(names));
    }

    private static String serializeSnapshot(Snapshot snap) {
        JsonObject obj = new JsonObject();
        obj.addProperty("revision", snap.revision());
        obj.addProperty("enabled", snap.enabled());
        obj.addProperty("codeEnabled", snap.codeEnabled());
        obj.addProperty("qqGroup", snap.qqGroup());
        obj.addProperty("codeTtlMinutes", snap.codeTtlMinutes());
        obj.addProperty("disconnectMessage", snap.disconnectMessage());
        JsonArray members = new JsonArray();
        List<UUID> sorted = new ArrayList<>(snap.members());
        sorted.sort(Comparator.comparing(UUID::toString));
        for (UUID id : sorted) {
            JsonObject m = new JsonObject();
            m.addProperty("id", id.toString().toLowerCase(Locale.ROOT));
            m.addProperty("name", snap.memberNames().getOrDefault(id, id.toString()));
            members.add(m);
        }
        obj.add("members", members);
        return PRETTY_GSON.toJson(obj);
    }

    private static String serializeVanillaWhitelist(Snapshot snap) {
        JsonArray arr = new JsonArray();
        List<UUID> sorted = new ArrayList<>(snap.members());
        sorted.sort(Comparator.comparing(UUID::toString));
        for (UUID id : sorted) {
            JsonObject m = new JsonObject();
            m.addProperty("uuid", id.toString().toLowerCase(Locale.ROOT));
            m.addProperty("name", snap.memberNames().getOrDefault(id, id.toString()));
            arr.add(m);
        }
        return PRETTY_GSON.toJson(arr);
    }

    private static String getString(JsonObject obj, String key, String fallback) {
        if (obj == null || !obj.has(key) || !obj.get(key).isJsonPrimitive()) return fallback;
        String value = obj.get(key).getAsString();
        return value != null ? value : fallback;
    }

    private static boolean getBoolean(JsonObject obj, String key, boolean fallback) {
        if (obj == null || !obj.has(key) || !obj.get(key).isJsonPrimitive()) return fallback;
        try {
            return obj.get(key).getAsBoolean();
        } catch (Exception ignored) {
            return fallback;
        }
    }

    private static int getInt(JsonObject obj, String key, int fallback) {
        if (obj == null || !obj.has(key) || !obj.get(key).isJsonPrimitive()) return fallback;
        try {
            return obj.get(key).getAsInt();
        } catch (Exception ignored) {
            return fallback;
        }
    }
}
