package com.pixelmc.manager.service;

import static com.pixelmc.manager.service.ManagerStore.rows;
import static com.pixelmc.manager.service.ManagerStore.update;
import static com.pixelmc.manager.service.Wire.*;

import com.google.gson.*;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

/**
 * Platform-wide whitelist members + per-instance switch/message settings + short-lived in-memory
 * join-block verification codes + audit log.
 */
public final class WhitelistStore {
    public static final String DEFAULT_DISCONNECT_MESSAGE =
            "&6&lPixelMC 白名单\n"
                    + "&7你好，&b{player}&7，你尚未加入服务器白名单\n"
                    + "&f为了快速且安全地核验身份，请将核验码交给服主\n"
                    + "&8[&e&l{code}&8]\n"
                    + "&c如果你并不在QQ群 &f[&b{group}&f] &c内，你的白名单将不予加入";

    private static final Pattern USERNAME_RE = Pattern.compile("^[A-Za-z0-9_]{3,16}$");
    private static final long BLOCK_RETAIN_MS = 24L * 60 * 60 * 1000;
    private static final int MAX_BLOCKED_PER_INSTANCE = 200;

    private final ManagerStore store;
    private final String boot = UUID.randomUUID().toString();
    private final AtomicLong revision = new AtomicLong(1);
    private final Map<String, Map<String, BlockedEntry>> blockedByInstance =
            new ConcurrentHashMap<>();
    private final HttpClient mojangHttp =
            HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(3))
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .build();

    private static final class BlockedEntry {
        final String id;
        volatile String name;
        volatile String code;
        volatile long blockedAt;
        volatile long expiresAt;
        volatile boolean dismissed;

        BlockedEntry(String id, String name, String code, long blockedAt, long expiresAt) {
            this.id = id;
            this.name = name;
            this.code = code;
            this.blockedAt = blockedAt;
            this.expiresAt = expiresAt;
        }

        JsonObject toJson() {
            JsonObject o = new JsonObject();
            o.addProperty("id", id);
            o.addProperty("name", name);
            o.addProperty("code", code);
            o.addProperty("blockedAt", blockedAt);
            o.addProperty("expiresAt", expiresAt);
            o.addProperty("dismissed", dismissed);
            return o;
        }
    }

    public WhitelistStore(ManagerStore store) {
        this.store = store;
    }

    public String revision() {
        return boot + ":" + revision.get();
    }

    public boolean isKnown(String instance, UUID id) {
        if (id == null) return false;
        String key = id.toString().toLowerCase(Locale.ROOT);
        Map<String, BlockedEntry> map = blockedByInstance.get(instance);
        if (map != null && map.containsKey(key)) return true;
        try (Connection c = store.open()) {
            return !rows(c, "SELECT uuid FROM pm_whitelist_members WHERE uuid=? LIMIT 1", key)
                    .isEmpty();
        } catch (Exception ignored) {
            return false;
        }
    }

    private void bump() {
        revision.incrementAndGet();
    }

    public void recordBlocked(String instance, JsonArray items) {
        if (instance == null || instance.isBlank() || items == null || items.size() == 0) return;
        Map<String, BlockedEntry> map =
                blockedByInstance.computeIfAbsent(instance, k -> new ConcurrentHashMap<>());
        long now = System.currentTimeMillis();
        boolean changed = false;
        for (JsonElement raw : items) {
            if (!raw.isJsonObject()) continue;
            JsonObject o = raw.getAsJsonObject();
            String rawId =
                    o.has("id") && o.get("id").isJsonPrimitive() ? o.get("id").getAsString() : "";
            String id;
            try {
                id = UUID.fromString(rawId.trim()).toString().toLowerCase(Locale.ROOT);
            } catch (Exception ignored) {
                continue;
            }
            String name =
                    o.has("name") && o.get("name").isJsonPrimitive()
                            ? o.get("name").getAsString().trim()
                            : "";
            if (name.isEmpty() || name.length() > 64) name = id.substring(0, 8);
            String code =
                    o.has("code") && o.get("code").isJsonPrimitive()
                            ? o.get("code").getAsString().trim().toUpperCase(Locale.ROOT)
                            : "";
            if (code.length() > 16) code = code.substring(0, 16);
            long blockedAt =
                    o.has("blockedAt") && o.get("blockedAt").isJsonPrimitive()
                            ? o.get("blockedAt").getAsLong()
                            : now;
            long expiresAt =
                    o.has("expiresAt") && o.get("expiresAt").isJsonPrimitive()
                            ? o.get("expiresAt").getAsLong()
                            : blockedAt + 15L * 60 * 1000;
            BlockedEntry existing = map.get(id);
            if (existing == null) {
                map.put(id, new BlockedEntry(id, name, code, blockedAt, expiresAt));
                changed = true;
            } else {
                existing.name = name;
                existing.code = code;
                existing.blockedAt = Math.max(existing.blockedAt, blockedAt);
                existing.expiresAt = Math.max(existing.expiresAt, expiresAt);
                existing.dismissed = false;
                changed = true;
            }
        }
        pruneBlocked(map, now);
        if (changed) bump();
    }

    private void pruneBlocked(Map<String, BlockedEntry> map, long now) {
        map.entrySet().removeIf(e -> now - e.getValue().blockedAt > BLOCK_RETAIN_MS);
        if (map.size() > MAX_BLOCKED_PER_INSTANCE) {
            List<BlockedEntry> all = new ArrayList<>(map.values());
            all.sort(Comparator.comparingLong(a -> a.blockedAt));
            int toDrop = map.size() - MAX_BLOCKED_PER_INSTANCE;
            for (int i = 0; i < toDrop; i++) map.remove(all.get(i).id);
        }
    }

    private JsonObject loadSettings(Connection c, String instance) throws Exception {
        var list =
                rows(
                        c,
                        "SELECT enabled, code_enabled codeEnabled, qq_group qqGroup,"
                            + " code_ttl_minutes codeTtlMinutes, disconnect_message"
                            + " disconnectMessage FROM pm_whitelist_settings WHERE instance_id=?",
                        instance);
        if (!list.isEmpty()) {
            JsonObject row = list.get(0);
            JsonObject out = new JsonObject();
            out.addProperty("enabled", boolVal(row, "enabled", false));
            out.addProperty("codeEnabled", boolVal(row, "codeEnabled", true));
            out.addProperty("qqGroup", strVal(row, "qqGroup", ""));
            int ttl = intVal(row, "codeTtlMinutes", 15);
            out.addProperty("codeTtlMinutes", Math.max(1, Math.min(120, ttl)));
            String msg = strVal(row, "disconnectMessage", "");
            out.addProperty("disconnectMessage", msg.isBlank() ? DEFAULT_DISCONNECT_MESSAGE : msg);
            return out;
        }
        JsonObject def = new JsonObject();
        def.addProperty("enabled", false);
        def.addProperty("codeEnabled", true);
        def.addProperty("qqGroup", "");
        def.addProperty("codeTtlMinutes", 15);
        def.addProperty("disconnectMessage", DEFAULT_DISCONNECT_MESSAGE);
        return def;
    }

    public JsonObject syncPayload(String instance) throws Exception {
        if (instance == null || instance.isBlank()) return new JsonObject();
        try (Connection c = store.open()) {
            JsonObject settings = loadSettings(c, instance);
            var memberRows =
                    rows(
                            c,
                            "SELECT uuid id, name FROM pm_whitelist_members ORDER BY added_at"
                                    + " DESC");
            JsonArray members = new JsonArray();
            for (JsonObject r : memberRows) {
                JsonObject m = new JsonObject();
                m.addProperty("id", strVal(r, "id", ""));
                m.addProperty("name", strVal(r, "name", ""));
                members.add(m);
            }
            JsonObject out = new JsonObject();
            out.addProperty("revision", revision());
            out.addProperty("enabled", settings.get("enabled").getAsBoolean());
            out.addProperty("codeEnabled", settings.get("codeEnabled").getAsBoolean());
            out.addProperty("qqGroup", settings.get("qqGroup").getAsString());
            out.addProperty("codeTtlMinutes", settings.get("codeTtlMinutes").getAsInt());
            out.addProperty("disconnectMessage", settings.get("disconnectMessage").getAsString());
            out.add("members", members);
            return out;
        }
    }

    public JsonObject state(
            String instance, Set<UUID> onlinePlayers, String archiveId, boolean gameConnected)
            throws Exception {
        try (Connection c = store.open()) {
            JsonObject settings = loadSettings(c, instance);
            var memberRows =
                    rows(
                            c,
                            "SELECT uuid id, name, note, source, source_detail sourceDetail, "
                                    + "added_by addedBy, added_at addedAt, updated_at updatedAt "
                                    + "FROM pm_whitelist_members ORDER BY added_at DESC");
            Set<String> memberIds = new HashSet<>();
            JsonArray members = new JsonArray();
            for (JsonObject r : memberRows) {
                String id = strVal(r, "id", "").toLowerCase(Locale.ROOT);
                memberIds.add(id);
                UUID uid = null;
                try {
                    uid = UUID.fromString(id);
                } catch (Exception ignored) {
                }
                JsonObject m = new JsonObject();
                m.addProperty("id", id);
                m.addProperty("name", strVal(r, "name", id));
                m.addProperty("online", uid != null && onlinePlayers.contains(uid));
                m.addProperty("note", strVal(r, "note", ""));
                m.addProperty("source", strVal(r, "source", "manual"));
                m.addProperty("sourceDetail", strVal(r, "sourceDetail", ""));
                m.addProperty("addedBy", strVal(r, "addedBy", ""));
                m.addProperty("addedAt", longVal(r, "addedAt", 0L));
                members.add(m);
            }

            // Recent blocked entries (exclude anyone already in whitelist)
            Map<String, BlockedEntry> map = blockedByInstance.getOrDefault(instance, Map.of());
            long now = System.currentTimeMillis();
            if (!map.isEmpty()) pruneBlocked(map, now);
            List<BlockedEntry> blockedList = new ArrayList<>();
            for (BlockedEntry entry : map.values()) {
                if (!entry.dismissed && !memberIds.contains(entry.id)) blockedList.add(entry);
            }
            blockedList.sort(Comparator.comparingLong((BlockedEntry b) -> b.blockedAt).reversed());
            JsonArray recentBlocked = new JsonArray();
            for (BlockedEntry b : blockedList) recentBlocked.add(b.toJson());

            // Historical players not yet in whitelist (from active archive pm_players, fallback all
            // archives)
            JsonArray historyCandidates = new JsonArray();
            List<JsonObject> playerRows;
            if (archiveId != null && !archiveId.isBlank()) {
                playerRows =
                        rows(
                                c,
                                "SELECT uuid id, name, total_ms totalMs, last_join lastSeen FROM"
                                    + " pm_players WHERE archive_id=? ORDER BY last_join DESC LIMIT"
                                    + " 500",
                                archiveId);
            } else {
                playerRows =
                        rows(
                                c,
                                "SELECT uuid id, MAX(name) name, SUM(total_ms) totalMs,"
                                    + " MAX(last_join) lastSeen FROM pm_players GROUP BY uuid ORDER"
                                    + " BY lastSeen DESC LIMIT 500");
            }
            for (JsonObject r : playerRows) {
                String id = strVal(r, "id", "").toLowerCase(Locale.ROOT);
                if (id.isEmpty() || memberIds.contains(id)) continue;
                UUID uid = null;
                try {
                    uid = UUID.fromString(id);
                } catch (Exception ignored) {
                }
                long totalMs = longVal(r, "totalMs", 0L);
                JsonObject cand = new JsonObject();
                cand.addProperty("id", id);
                cand.addProperty("name", strVal(r, "name", id));
                cand.addProperty("online", uid != null && onlinePlayers.contains(uid));
                cand.addProperty("playtimeLabel", formatPlaytime(totalMs));
                cand.addProperty("lastSeen", longVal(r, "lastSeen", 0L));
                historyCandidates.add(cand);
            }

            // Recent audit records (newest first, fixed order per UI spec)
            var auditRows =
                    rows(
                            c,
                            "SELECT id, at_ms at, actor, action, target_id targetId, target_name"
                                    + " targetName, detail FROM pm_whitelist_audit ORDER BY id DESC"
                                    + " LIMIT 200");
            JsonArray history = new JsonArray();
            for (JsonObject r : auditRows) history.add(r);

            JsonObject out = new JsonObject();
            out.addProperty("revision", revision());
            out.addProperty("gameConnected", gameConnected);
            out.add("settings", settings);
            out.add("members", members);
            out.add("recentBlocked", recentBlocked);
            out.add("historyCandidates", historyCandidates);
            out.add("history", history);
            return out;
        }
    }

    public void approveBlocked(
            String instance, String playerId, String code, String note, String actor)
            throws Exception {
        String id = uuid(playerId).toLowerCase(Locale.ROOT);
        String cleanNote = cleanNote(note);
        Map<String, BlockedEntry> map = blockedByInstance.get(instance);
        BlockedEntry entry = map == null ? null : map.get(id);
        String name = entry != null ? entry.name : lookupKnownName(id);
        if (name.isBlank()) name = id.substring(0, 8);
        String usedCode =
                (code != null && !code.isBlank())
                        ? code.trim().toUpperCase(Locale.ROOT)
                        : (entry != null ? entry.code : "");
        if (usedCode.length() > 32) usedCode = usedCode.substring(0, 32);

        String finalName = name;
        String finalCode = usedCode;
        long now = System.currentTimeMillis();
        store.transaction(
                c -> {
                    upsertMember(c, id, finalName, cleanNote, "code", finalCode, actor, now);
                    String detail =
                            "通过核验码 "
                                    + (finalCode.isEmpty() ? "—" : finalCode)
                                    + (cleanNote.isEmpty() ? "" : " · 备注：" + cleanNote);
                    writeAudit(c, instance, actor, "APPROVE_CODE", id, finalName, detail, now);
                    return null;
                });
        if (map != null) map.remove(id);
        bump();
    }

    public void dismissBlocked(String instance, String playerId, String actor) throws Exception {
        String id = uuid(playerId).toLowerCase(Locale.ROOT);
        Map<String, BlockedEntry> map = blockedByInstance.get(instance);
        BlockedEntry entry = map == null ? null : map.get(id);
        if (entry != null) {
            entry.dismissed = true;
            long now = System.currentTimeMillis();
            store.transaction(
                    c -> {
                        writeAudit(
                                c,
                                instance,
                                actor,
                                "DISMISS_BLOCK",
                                id,
                                entry.name,
                                "忽略核验码 " + entry.code + " 的拦截记录",
                                now);
                        return null;
                    });
            bump();
        }
    }

    public void addManual(String instance, String identifier, String note, String actor)
            throws Exception {
        String raw = identifier == null ? "" : identifier.trim();
        if (raw.isEmpty() || raw.length() > 64)
            throw new IllegalArgumentException("请输入有效的正版游戏名或 UUID");
        String cleanNote = cleanNote(note);

        String resolvedUuid;
        String resolvedName;
        UUID parsedUuid = tryParseUuid(raw);
        if (parsedUuid != null) {
            resolvedUuid = parsedUuid.toString().toLowerCase(Locale.ROOT);
            resolvedName = lookupKnownName(resolvedUuid);
            if (resolvedName.isBlank()) {
                resolvedName = resolveMojangNameByUuid(resolvedUuid);
            }
            if (resolvedName.isBlank()) resolvedName = "Player_" + resolvedUuid.substring(0, 6);
        } else {
            if (!USERNAME_RE.matcher(raw).matches())
                throw new IllegalArgumentException("游戏名格式无效（须为 3–16 位字母、数字或下划线）");
            String[] local = lookupLocalByName(raw);
            if (local != null) {
                resolvedUuid = local[0];
                resolvedName = local[1];
            } else {
                String[] mojang = resolveMojangByName(raw);
                if (mojang == null)
                    throw new IllegalArgumentException("未找到该正版账号（请核对拼写，或直接让玩家进服获取 6 位核验码）");
                resolvedUuid = mojang[0];
                resolvedName = mojang[1];
            }
        }

        String finalId = resolvedUuid;
        String finalName = resolvedName;
        long now = System.currentTimeMillis();
        store.transaction(
                c -> {
                    var exists =
                            rows(c, "SELECT uuid FROM pm_whitelist_members WHERE uuid=?", finalId);
                    if (!exists.isEmpty())
                        throw new IllegalStateException("玩家 " + finalName + " 已在白名单中");
                    upsertMember(c, finalId, finalName, cleanNote, "manual", "", actor, now);
                    String detail =
                            "手动添加至全平台白名单" + (cleanNote.isEmpty() ? "" : " · 备注：" + cleanNote);
                    writeAudit(c, instance, actor, "ADD_MANUAL", finalId, finalName, detail, now);
                    return null;
                });
        Map<String, BlockedEntry> map = blockedByInstance.get(instance);
        if (map != null) map.remove(finalId);
        bump();
    }

    public int importHistory(
            String instance, String archiveId, List<String> playerIds, String note, String actor)
            throws Exception {
        if (playerIds == null || playerIds.isEmpty())
            throw new IllegalArgumentException("请至少勾选一名历史玩家");
        if (playerIds.size() > 500) throw new IllegalArgumentException("单次最多导入 500 名玩家");
        String cleanNote = cleanNote(note);
        List<String> validIds = new ArrayList<>();
        for (String raw : playerIds) validIds.add(uuid(raw).toLowerCase(Locale.ROOT));

        long now = System.currentTimeMillis();
        int added =
                store.transaction(
                        c -> {
                            List<String> names = new ArrayList<>();
                            for (String id : validIds) {
                                var existing =
                                        rows(
                                                c,
                                                "SELECT uuid FROM pm_whitelist_members WHERE"
                                                        + " uuid=?",
                                                id);
                                if (!existing.isEmpty()) continue;
                                String name = findNameInTx(c, archiveId, id);
                                upsertMember(c, id, name, cleanNote, "history", "", actor, now);
                                names.add(name);
                            }
                            if (!names.isEmpty()) {
                                String preview =
                                        names.size() <= 8
                                                ? String.join("、", names)
                                                : String.join("、", names.subList(0, 8))
                                                        + " 等 "
                                                        + names.size()
                                                        + " 人";
                                String detail =
                                        preview + (cleanNote.isEmpty() ? "" : " · 备注：" + cleanNote);
                                writeAudit(
                                        c,
                                        instance,
                                        actor,
                                        "IMPORT_HISTORY",
                                        "",
                                        "批量导入 " + names.size() + " 名历史玩家",
                                        detail,
                                        now);
                            }
                            return names.size();
                        });
        Map<String, BlockedEntry> map = blockedByInstance.get(instance);
        if (map != null) validIds.forEach(map::remove);
        if (added > 0) bump();
        return added;
    }

    public void updateNote(String instance, String playerId, String note, String actor)
            throws Exception {
        String id = uuid(playerId).toLowerCase(Locale.ROOT);
        String cleanNote = cleanNote(note);
        long now = System.currentTimeMillis();
        store.transaction(
                c -> {
                    var list =
                            rows(c, "SELECT name, note FROM pm_whitelist_members WHERE uuid=?", id);
                    if (list.isEmpty()) throw new IllegalStateException("白名单成员不存在");
                    String name = strVal(list.get(0), "name", id);
                    String oldNote = strVal(list.get(0), "note", "");
                    update(
                            c,
                            "UPDATE pm_whitelist_members SET note=?, updated_at=? WHERE uuid=?",
                            cleanNote,
                            now,
                            id);
                    writeAudit(
                            c,
                            instance,
                            actor,
                            "UPDATE_NOTE",
                            id,
                            name,
                            "备注从「"
                                    + (oldNote.isEmpty() ? "空" : oldNote)
                                    + "」改为「"
                                    + (cleanNote.isEmpty() ? "空" : cleanNote)
                                    + "」",
                            now);
                    return null;
                });
        bump();
    }

    public String removeMember(String instance, String playerId, boolean kickIfOnline, String actor)
            throws Exception {
        String id = uuid(playerId).toLowerCase(Locale.ROOT);
        long now = System.currentTimeMillis();
        String removedName =
                store.transaction(
                        c -> {
                            var list =
                                    rows(
                                            c,
                                            "SELECT name FROM pm_whitelist_members WHERE uuid=?",
                                            id);
                            if (list.isEmpty()) throw new IllegalStateException("白名单成员不存在");
                            String name = strVal(list.get(0), "name", id);
                            update(c, "DELETE FROM pm_whitelist_members WHERE uuid=?", id);
                            writeAudit(
                                    c,
                                    instance,
                                    actor,
                                    kickIfOnline ? "REMOVE_KICK" : "REMOVE",
                                    id,
                                    name,
                                    kickIfOnline ? "移出白名单并请求踢出在线连接" : "移出全平台白名单（仅禁止下次登录）",
                                    now);
                            return name;
                        });
        bump();
        return removedName;
    }

    public void toggleEnabled(String instance, boolean enabled, String actor) throws Exception {
        long now = System.currentTimeMillis();
        store.transaction(
                c -> {
                    JsonObject current = loadSettings(c, instance);
                    update(
                            c,
                            "INSERT INTO"
                                + " pm_whitelist_settings(instance_id,enabled,code_enabled,qq_group,code_ttl_minutes,disconnect_message,updated_at)"
                                + " VALUES(?,?,?,?,?,?,?) ON DUPLICATE KEY UPDATE"
                                + " enabled=VALUES(enabled), updated_at=VALUES(updated_at)",
                            instance,
                            enabled,
                            current.get("codeEnabled").getAsBoolean(),
                            current.get("qqGroup").getAsString(),
                            current.get("codeTtlMinutes").getAsInt(),
                            current.get("disconnectMessage").getAsString(),
                            now);
                    writeAudit(
                            c,
                            instance,
                            actor,
                            "TOGGLE_ENABLED",
                            "",
                            "白名单开关",
                            enabled ? "已开启当前实例白名单保护" : "已关闭当前实例白名单保护",
                            now);
                    return null;
                });
        bump();
    }

    public void saveSettings(String instance, JsonObject payload, String actor) throws Exception {
        boolean enabled = bool(payload, "enabled", false);
        boolean codeEnabled = bool(payload, "codeEnabled", true);
        String qqGroup = text(payload, "qqGroup", 64).trim();
        int ttl = (int) number(payload, "codeTtlMinutes", 15, 1, 120);
        String msg = text(payload, "disconnectMessage", 4000);
        if (msg.isBlank()) msg = DEFAULT_DISCONNECT_MESSAGE;

        String finalMsg = msg;
        long now = System.currentTimeMillis();
        store.transaction(
                c -> {
                    update(
                            c,
                            "INSERT INTO"
                                + " pm_whitelist_settings(instance_id,enabled,code_enabled,qq_group,code_ttl_minutes,disconnect_message,updated_at)"
                                + " VALUES(?,?,?,?,?,?,?) ON DUPLICATE KEY UPDATE"
                                + " enabled=VALUES(enabled), code_enabled=VALUES(code_enabled),"
                                + " qq_group=VALUES(qq_group),"
                                + " code_ttl_minutes=VALUES(code_ttl_minutes),"
                                + " disconnect_message=VALUES(disconnect_message),"
                                + " updated_at=VALUES(updated_at)",
                            instance,
                            enabled,
                            codeEnabled,
                            qqGroup,
                            ttl,
                            finalMsg,
                            now);
                    String detail =
                            "开关="
                                    + (enabled ? "开启" : "关闭")
                                    + " · 核验码="
                                    + (codeEnabled ? ttl + "分钟" : "关闭")
                                    + " · 群号="
                                    + (qqGroup.isEmpty() ? "未填" : qqGroup);
                    writeAudit(c, instance, actor, "UPDATE_SETTINGS", "", "拒登文案与设置", detail, now);
                    return null;
                });
        bump();
    }

    private static void upsertMember(
            Connection c,
            String id,
            String name,
            String note,
            String source,
            String sourceDetail,
            String actor,
            long now)
            throws Exception {
        update(
                c,
                "INSERT INTO"
                    + " pm_whitelist_members(uuid,name,note,source,source_detail,added_by,added_at,updated_at)"
                    + " VALUES(?,?,?,?,?,?,?,?) ON DUPLICATE KEY UPDATE name=VALUES(name),"
                    + " note=VALUES(note), updated_at=VALUES(updated_at)",
                id,
                name,
                note,
                source,
                sourceDetail,
                actor,
                now,
                now);
    }

    private static void writeAudit(
            Connection c,
            String instance,
            String actor,
            String action,
            String targetId,
            String targetName,
            String detail,
            long now)
            throws Exception {
        update(
                c,
                "INSERT INTO"
                    + " pm_whitelist_audit(at_ms,instance_id,actor,action,target_id,target_name,detail)"
                    + " VALUES(?,?,?,?,?,?,?)",
                now,
                instance,
                actor,
                action,
                targetId,
                targetName,
                detail);
    }

    private String lookupKnownName(String uuidStr) {
        try (Connection c = store.open()) {
            return findNameInTx(c, "", uuidStr);
        } catch (Exception ignored) {
            return "";
        }
    }

    private static String findNameInTx(Connection c, String archiveId, String uuidStr)
            throws Exception {
        if (archiveId != null && !archiveId.isBlank()) {
            var r =
                    rows(
                            c,
                            "SELECT name FROM pm_players WHERE archive_id=? AND uuid=? LIMIT 1",
                            archiveId,
                            uuidStr);
            if (!r.isEmpty()) return strVal(r.get(0), "name", uuidStr);
        }
        var r =
                rows(
                        c,
                        "SELECT name FROM pm_players WHERE uuid=? ORDER BY last_join DESC LIMIT 1",
                        uuidStr);
        if (!r.isEmpty()) return strVal(r.get(0), "name", uuidStr);
        return "";
    }

    private String[] lookupLocalByName(String name) {
        try (Connection c = store.open()) {
            var r =
                    rows(
                            c,
                            "SELECT uuid, name FROM pm_players WHERE LOWER(name)=LOWER(?) ORDER BY"
                                    + " last_join DESC LIMIT 1",
                            name);
            if (!r.isEmpty()) {
                return new String[] {
                    strVal(r.get(0), "uuid", "").toLowerCase(Locale.ROOT),
                    strVal(r.get(0), "name", name)
                };
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private String[] resolveMojangByName(String name) {
        try {
            HttpRequest req =
                    HttpRequest.newBuilder(
                                    URI.create(
                                            "https://api.mojang.com/users/profiles/minecraft/"
                                                    + name))
                            .timeout(Duration.ofSeconds(3))
                            .GET()
                            .build();
            HttpResponse<String> resp = mojangHttp.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200) return null;
            JsonObject o = JsonParser.parseString(resp.body()).getAsJsonObject();
            String rawId = strVal(o, "id", "");
            String realName = strVal(o, "name", name);
            if (rawId.length() != 32) return null;
            String dashed =
                    rawId.substring(0, 8)
                            + "-"
                            + rawId.substring(8, 12)
                            + "-"
                            + rawId.substring(12, 16)
                            + "-"
                            + rawId.substring(16, 20)
                            + "-"
                            + rawId.substring(20);
            return new String[] {
                UUID.fromString(dashed).toString().toLowerCase(Locale.ROOT), realName
            };
        } catch (Exception ignored) {
            return null;
        }
    }

    private String resolveMojangNameByUuid(String dashedUuid) {
        try {
            String compact = dashedUuid.replace("-", "");
            HttpRequest req =
                    HttpRequest.newBuilder(
                                    URI.create(
                                            "https://sessionserver.mojang.com/session/minecraft/profile/"
                                                    + compact))
                            .timeout(Duration.ofSeconds(3))
                            .GET()
                            .build();
            HttpResponse<String> resp = mojangHttp.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200) return "";
            JsonObject o = JsonParser.parseString(resp.body()).getAsJsonObject();
            return strVal(o, "name", "");
        } catch (Exception ignored) {
            return "";
        }
    }

    private static UUID tryParseUuid(String raw) {
        try {
            return UUID.fromString(raw);
        } catch (Exception ignored) {
            return null;
        }
    }

    private static String cleanNote(String note) {
        String s = note == null ? "" : note.trim();
        if (s.length() > 240) s = s.substring(0, 240);
        return s;
    }

    private static String formatPlaytime(long ms) {
        if (ms <= 0) return "0 分钟";
        long mins = ms / 60_000L;
        if (mins < 60) return mins + " 分钟";
        return String.format(Locale.ROOT, "%.1f 小时", ms / 3_600_000.0);
    }

    private static String strVal(JsonObject o, String key, String def) {
        JsonElement el = o.get(key);
        return el == null || el.isJsonNull() ? def : el.getAsString();
    }

    private static boolean boolVal(JsonObject o, String key, boolean def) {
        JsonElement el = o.get(key);
        if (el == null || el.isJsonNull()) return def;
        return el.getAsJsonPrimitive().isBoolean() ? el.getAsBoolean() : el.getAsInt() != 0;
    }

    private static int intVal(JsonObject o, String key, int def) {
        JsonElement el = o.get(key);
        return el == null || el.isJsonNull() ? def : el.getAsInt();
    }

    private static long longVal(JsonObject o, String key, long def) {
        JsonElement el = o.get(key);
        return el == null || el.isJsonNull() ? def : el.getAsLong();
    }
}
