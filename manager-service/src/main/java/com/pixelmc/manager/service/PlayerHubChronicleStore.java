package com.pixelmc.manager.service;

import static com.pixelmc.manager.service.ManagerStore.*;
import static com.pixelmc.manager.service.Wire.*;

import com.google.gson.*;

import java.sql.*;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Server-authoritative backend for PlayerHub Chronicle ("方寸史诗", capability {@code chronicle.v1},
 * module {@code chronicle}).
 *
 * <p>Design invariants:
 * <ul>
 *   <li>Zero hardcoded Web preview sample data: node definitions are configuration-driven per
 *       {@code (instance_id, archive_id)} and freeze automatically when an archive is closed.
 *   <li>Atomic unique first-clear ingestion via {@code INSERT IGNORE} on primary key
 *       {@code (archive_id, milestone_id)}: concurrent completions never overwrite an earlier
 *       first clear.
 *   <li>Conservative attribution: only verified actual completers are stored as {@code role =
 *       'achiever'}; party snapshots are frozen at completion time in
 *       {@code ph_chronicle_first_clear_members} and are never backfilled from current teams;
 *       shared-progress completions without a verifiable individual record {@code team_only} or
 *       {@code source_only} with {@code achiever = null}.
 *   <li>Profile exclusion &amp; platform deletion safety: excluded profiles are filtered out of
 *       {@code achiever}, {@code teamMembers}, and {@code count} at read time; player UUIDs live
 *       only in {@code ph_chronicle_first_clear_members} and {@code ph_chronicle_completions} so
 *       {@link PlatformDeletion} deletes and restores zero-orphan player rows without erasing
 *       archive-wide milestone history.
 *   <li>Zero duplicate pushes: {@link #changed()} is incremented only when actual stored state
 *       changes.
 * </ul>
 */
public final class PlayerHubChronicleStore {
    public static final List<String> TABLES =
            List.of(
                    "ph_chronicle_nodes",
                    "ph_chronicle_first_clears",
                    "ph_chronicle_first_clear_members",
                    "ph_chronicle_completions");
    public static final Set<String> MATCH_TYPES =
            Set.of("quest", "chapter", "quest_all", "quest_any", "advancement_all", "order_count");
    public static final Set<String> ATTRIBUTIONS =
            Set.of("player", "player_and_team", "team_only", "source_only");
    public static final int MAX_NODES = 64;
    public static final int MAX_TARGETS_PER_NODE = 80;
    public static final int MAX_TEAM_SNAPSHOT_MEMBERS = 32;
    public static final int MAX_COMPLETED_PLAYERS_BATCH = 64;
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter WHEN_FORMAT =
            DateTimeFormatter.ofPattern("yyyy.MM.dd  HH:mm");

    private final ManagerStore store;
    private final String epoch = UUID.randomUUID().toString();
    private final AtomicLong changes = new AtomicLong();
    private volatile Clock clock = Clock.system(ZONE);

    public PlayerHubChronicleStore(ManagerStore store) {
        this.store = store;
    }

    public String revision() {
        return epoch + ":" + changes.get();
    }

    public void changed() {
        changes.incrementAndGet();
    }

    public void migrate() throws Exception {
        try (Connection c = store.open()) {
            String[] ddl = {
                "CREATE TABLE IF NOT EXISTS ph_chronicle_nodes("
                        + "instance_id VARCHAR(64) CHARACTER SET ascii NOT NULL,"
                        + "archive_id CHAR(36) CHARACTER SET ascii NOT NULL,"
                        + "milestone_id VARCHAR(48) CHARACTER SET ascii NOT NULL,"
                        + "title VARCHAR(64) NOT NULL,"
                        + "story VARCHAR(240) NOT NULL,"
                        + "relic VARCHAR(32) CHARACTER SET ascii NOT NULL DEFAULT 'inn',"
                        + "major BOOLEAN NOT NULL DEFAULT FALSE,"
                        + "sort_order INT NOT NULL DEFAULT 0,"
                        + "match_type VARCHAR(24) CHARACTER SET ascii NOT NULL DEFAULT 'quest',"
                        + "match_targets_json TEXT NOT NULL,"
                        + "elapsed_from VARCHAR(48) CHARACTER SET ascii NULL,"
                        + "config_source VARCHAR(16) CHARACTER SET ascii NOT NULL DEFAULT 'server',"
                        + "enabled BOOLEAN NOT NULL DEFAULT TRUE,"
                        + "updated_at BIGINT NOT NULL,"
                        + "PRIMARY KEY(instance_id,archive_id,milestone_id),"
                        + "KEY archive_order(instance_id,archive_id,sort_order,milestone_id)"
                        + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4",
                "CREATE TABLE IF NOT EXISTS ph_chronicle_first_clears("
                        + "archive_id CHAR(36) CHARACTER SET ascii NOT NULL,"
                        + "milestone_id VARCHAR(48) CHARACTER SET ascii NOT NULL,"
                        + "instance_id VARCHAR(64) CHARACTER SET ascii NOT NULL,"
                        + "completed_at BIGINT NOT NULL,"
                        + "archive_day INT NOT NULL,"
                        + "source_kind VARCHAR(32) CHARACTER SET ascii NOT NULL,"
                        + "source_ref VARCHAR(256) CHARACTER SET ascii NOT NULL DEFAULT '',"
                        + "attribution_kind VARCHAR(24) CHARACTER SET ascii NOT NULL,"
                        + "team_id CHAR(36) CHARACTER SET ascii NULL,"
                        + "team_name VARCHAR(64) NULL,"
                        + "created_at BIGINT NOT NULL,"
                        + "PRIMARY KEY(archive_id,milestone_id),"
                        + "KEY instance_archive_time(instance_id,archive_id,completed_at,milestone_id)"
                        + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4",
                "CREATE TABLE IF NOT EXISTS ph_chronicle_first_clear_members("
                        + "archive_id CHAR(36) CHARACTER SET ascii NOT NULL,"
                        + "milestone_id VARCHAR(48) CHARACTER SET ascii NOT NULL,"
                        + "player_uuid CHAR(36) CHARACTER SET ascii NOT NULL,"
                        + "instance_id VARCHAR(64) CHARACTER SET ascii NOT NULL,"
                        + "player_name VARCHAR(64) NOT NULL,"
                        + "role VARCHAR(16) CHARACTER SET ascii NOT NULL,"
                        + "sort_order INT NOT NULL DEFAULT 0,"
                        + "PRIMARY KEY(archive_id,milestone_id,player_uuid),"
                        + "KEY player_idx(player_uuid),"
                        + "KEY archive_milestone_order(archive_id,milestone_id,sort_order,player_uuid)"
                        + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4",
                "CREATE TABLE IF NOT EXISTS ph_chronicle_completions("
                        + "archive_id CHAR(36) CHARACTER SET ascii NOT NULL,"
                        + "milestone_id VARCHAR(48) CHARACTER SET ascii NOT NULL,"
                        + "player_uuid CHAR(36) CHARACTER SET ascii NOT NULL,"
                        + "instance_id VARCHAR(64) CHARACTER SET ascii NOT NULL,"
                        + "completed_at BIGINT NOT NULL,"
                        + "via_team_share BOOLEAN NOT NULL DEFAULT FALSE,"
                        + "source_ref VARCHAR(256) CHARACTER SET ascii NOT NULL DEFAULT '',"
                        + "updated_at BIGINT NOT NULL,"
                        + "PRIMARY KEY(archive_id,milestone_id,player_uuid),"
                        + "KEY player_idx(player_uuid),"
                        + "KEY archive_milestone(archive_id,milestone_id)"
                        + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4"
            };
            for (String sql : ddl) {
                try (Statement s = c.createStatement()) {
                    s.execute(sql);
                }
            }
        }
    }

    /** Clean up all chronicle rows belonging to a purged archive inside an outer transaction. */
    public static void purgeArchive(Connection c, String archiveId) throws Exception {
        String id = uuid(archiveId);
        update(c, "DELETE FROM ph_chronicle_completions WHERE archive_id=?", id);
        update(c, "DELETE FROM ph_chronicle_first_clear_members WHERE archive_id=?", id);
        update(c, "DELETE FROM ph_chronicle_first_clears WHERE archive_id=?", id);
        update(c, "DELETE FROM ph_chronicle_nodes WHERE archive_id=?", id);
    }

    private <T> T transaction(ManagerStore.Work<T> action) throws Exception {
        try (Connection c = store.open()) {
            c.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
            c.setAutoCommit(false);
            try {
                T result = action.run(c);
                c.commit();
                return result;
            } catch (Exception e) {
                c.rollback();
                throw e;
            }
        }
    }

    private static JsonObject obj(Object... pairs) {
        JsonObject out = new JsonObject();
        for (int i = 0; i < pairs.length; i += 2) {
            Object val = pairs[i + 1];
            out.add(
                    pairs[i].toString(),
                    val == null
                            ? JsonNull.INSTANCE
                            : val instanceof JsonElement el ? el.deepCopy() : JSON.toJsonTree(val));
        }
        return out;
    }

    private static boolean truth(JsonObject row, String key) {
        if (row == null || !row.has(key) || row.get(key).isJsonNull()) return false;
        JsonElement el = row.get(key);
        if (!el.isJsonPrimitive()) return false;
        return el.getAsJsonPrimitive().isBoolean() ? el.getAsBoolean() : el.getAsLong() != 0L;
    }

    private static String optStr(JsonObject row, String key) {
        if (row == null || !row.has(key) || row.get(key).isJsonNull()) return "";
        return row.get(key).getAsString();
    }

    private static long optLong(JsonObject row, String key) {
        if (row == null || !row.has(key) || row.get(key).isJsonNull()) return 0L;
        return row.get(key).getAsLong();
    }

    private static int optInt(JsonObject row, String key) {
        if (row == null || !row.has(key) || row.get(key).isJsonNull()) return 0;
        return row.get(key).getAsInt();
    }

    private JsonObject stamp(JsonObject out) {
        out.addProperty("revision", revision());
        out.addProperty("serverTime", clock.millis());
        return out;
    }

    private static String cleanKey(String raw, int maxLen, String label) {
        if (raw == null) throw new IllegalArgumentException(label + "必填");
        String s = raw.trim().toLowerCase(Locale.ROOT);
        if (s.isEmpty() || s.length() > maxLen || !s.matches("[a-z0-9][a-z0-9_-]*")) {
            throw new IllegalArgumentException(label + "格式无效");
        }
        return s;
    }

    private static String cleanText(String raw, int minCp, int maxCp, String label) {
        if (raw == null) {
            if (minCp > 0) throw new IllegalArgumentException(label + "不能为空");
            return "";
        }
        String normalized = raw.replace("\r\n", " ").replace('\r', ' ').replace('\n', ' ').trim();
        int cp = normalized.codePointCount(0, normalized.length());
        if (cp < minCp) throw new IllegalArgumentException(label + "不能为空");
        if (cp > maxCp) throw new IllegalArgumentException(label + "不能超过 " + maxCp + " 字");
        for (int i = 0; i < normalized.length(); ) {
            int code = normalized.codePointAt(i);
            if (Character.isISOControl(code) || Character.getType(code) == Character.FORMAT) {
                throw new IllegalArgumentException(label + "包含非法控制字符");
            }
            i += Character.charCount(code);
        }
        return normalized;
    }

    private static String parseTarget(String type, String raw) {
        String value = raw.trim();
        if ("advancement_all".equals(type)) {
            if (!Set.of(
                            "starcatcher:catch_every_biome",
                            "starcatcher:catch_legendary_fish",
                            "kaleidoscope_doll:doll/full_collection",
                            "tarotcards:deck_collector")
                    .contains(value))
                throw new IllegalArgumentException("Unsupported chronicle advancement");
            return value;
        }
        if ("order_count".equals(type)) {
            if (!"100".equals(value)) throw new IllegalArgumentException("Invalid order threshold");
            return value;
        }
        return cleanFtbHexId(value);
    }

    private static String cleanFtbHexId(String raw) {
        if (raw == null) throw new IllegalArgumentException("FTB 任务 ID 必填");
        String hex = raw.trim().toUpperCase(Locale.ROOT);
        if (!hex.matches("[0-9A-F]{16}")) {
            throw new IllegalArgumentException("FTB 任务 ID 须为 16 位十六进制字符串");
        }
        return hex;
    }

    private static String cleanSourceKind(String raw) {
        if (raw == null || raw.isBlank()) return "ftb_quest";
        String s = raw.trim().toLowerCase(Locale.ROOT);
        if (s.length() > 32 || !s.matches("[a-z0-9_.-]+")) {
            throw new IllegalArgumentException("来源标识无效");
        }
        return s;
    }

    private static String cleanSourceRef(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        if (s.length() > 256) s = s.substring(0, 256);
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch < 0x20 || ch > 0x7E) throw new IllegalArgumentException("来源引用须为 ASCII");
        }
        return s;
    }

    private record NodeSpec(
            String id,
            String title,
            String story,
            String relic,
            boolean major,
            int sortOrder,
            String matchType,
            List<String> matchTargets,
            String elapsedFrom,
            boolean enabled) {
        String matchTargetsJson() {
            return JSON.toJson(matchTargets);
        }
    }

    private static List<NodeSpec> parseNodes(JsonObject payload) {
        JsonArray rawList = array(payload, "milestones", MAX_NODES);
        List<NodeSpec> out = new ArrayList<>();
        Set<String> seenIds = new HashSet<>();
        int index = 0;
        for (JsonElement el : rawList) {
            if (!el.isJsonObject()) throw new IllegalArgumentException("里程碑节点须为对象");
            JsonObject m = el.getAsJsonObject();
            String id = cleanKey(m.has("id") ? m.get("id").getAsString() : null, 48, "里程碑 ID");
            if (!seenIds.add(id)) throw new IllegalArgumentException("存在重复的里程碑 ID：" + id);
            String title =
                    cleanText(m.has("title") ? m.get("title").getAsString() : null, 1, 32, "里程碑标题");
            String story =
                    cleanText(
                            m.has("story") ? m.get("story").getAsString() : null,
                            1,
                            160,
                            "里程碑风味描述");
            String relic =
                    cleanKey(m.has("relic") ? m.get("relic").getAsString() : "inn", 32, "微缩主题");
            boolean major = bool(m, "major", false);
            int order = (int) number(m, "order", index + 1, 0, 10000);
            String matchType =
                    m.has("matchType") && !m.get("matchType").isJsonNull()
                            ? m.get("matchType").getAsString().trim().toLowerCase(Locale.ROOT)
                            : "quest";
            if (!MATCH_TYPES.contains(matchType)) {
                throw new IllegalArgumentException("不支持的匹配类型：" + matchType);
            }
            List<String> targets = new ArrayList<>();
            if (m.has("matchTargets") && m.get("matchTargets").isJsonArray()) {
                JsonArray arr = m.getAsJsonArray("matchTargets");
                if (arr.size() > MAX_TARGETS_PER_NODE) {
                    throw new IllegalArgumentException("单节点匹配目标过多");
                }
                for (JsonElement t : arr) {
                    if (!t.isJsonPrimitive() || !t.getAsJsonPrimitive().isString()) {
                        throw new IllegalArgumentException("匹配目标须为字符串");
                    }
                    String hex = parseTarget(matchType, t.getAsString());
                    if (!targets.contains(hex)) targets.add(hex);
                }
            } else if (matchType.equals("quest")
                    && m.has("questId")
                    && !m.get("questId").isJsonNull()) {
                targets.add(cleanFtbHexId(m.get("questId").getAsString()));
            }
            if (targets.size() > 80)
                throw new IllegalArgumentException("Too many chronicle targets");
            if (targets.isEmpty()) {
                throw new IllegalArgumentException("节点 " + id + " 缺少真实 FTB 目标 ID");
            }
            if ((matchType.equals("quest") || matchType.equals("chapter")) && targets.size() != 1) {
                throw new IllegalArgumentException(
                        "节点 " + id + " 的 " + matchType + " 类型仅允许 1 个目标 ID");
            }
            String elapsedFrom = null;
            if (m.has("elapsedFrom") && !m.get("elapsedFrom").isJsonNull()) {
                String ref = m.get("elapsedFrom").getAsString().trim();
                if (!ref.isEmpty()) {
                    elapsedFrom = cleanKey(ref, 48, "前置对照节点");
                    if (elapsedFrom.equals(id)) {
                        throw new IllegalArgumentException("前置对照节点不能指向自身");
                    }
                }
            }
            boolean enabled = bool(m, "enabled", true);
            out.add(
                    new NodeSpec(
                            id,
                            title,
                            story,
                            relic,
                            major,
                            order,
                            matchType,
                            targets,
                            elapsedFrom,
                            enabled));
            index++;
        }
        return out;
    }

    private static JsonObject resolveActiveArchiveForWrite(
            Connection c, String instanceId, String requestedArchiveId) throws Exception {
        List<JsonObject> inst =
                rows(
                        c,
                        "SELECT id,active_archive FROM pm_instances WHERE id=? FOR UPDATE",
                        instanceId);
        if (inst.isEmpty()) throw new IllegalArgumentException("实例不存在");
        JsonElement activeEl = inst.get(0).get("active_archive");
        if (activeEl == null || activeEl.isJsonNull()) {
            throw new IllegalStateException("当前实例没有活动周目，历史周目已封存为只读");
        }
        String activeId = activeEl.getAsString();
        if (requestedArchiveId != null && !requestedArchiveId.isBlank()) {
            String req = uuid(requestedArchiveId);
            if (!req.equals(activeId)) {
                throw new IllegalStateException("跨周目写入已拒绝：历史周目仅支持只读浏览");
            }
        }
        List<JsonObject> arch =
                rows(
                        c,
                        "SELECT id,name,version,CAST(start_date AS CHAR) startedOn,end_at endedAt,status"
                                + " FROM pm_archives WHERE id=? AND instance_id=? FOR UPDATE",
                        activeId,
                        instanceId);
        if (arch.isEmpty() || !"active".equals(optStr(arch.get(0), "status"))) {
            throw new IllegalStateException("当前周目已封存为只读，无法再写入方寸史诗");
        }
        return arch.get(0);
    }

    private static JsonObject resolveArchiveForRead(
            Connection c, String instanceId, String requestedArchiveId) throws Exception {
        if (requestedArchiveId != null && !requestedArchiveId.isBlank()) {
            String req = uuid(requestedArchiveId);
            List<JsonObject> found =
                    rows(
                            c,
                            "SELECT id,name,version,CAST(start_date AS CHAR) startedOn,end_at endedAt,status"
                                    + " FROM pm_archives WHERE id=? AND instance_id=?",
                            req,
                            instanceId);
            if (found.isEmpty()) throw new IllegalArgumentException("目标周目不存在");
            return found.get(0);
        }
        List<JsonObject> active =
                rows(
                        c,
                        "SELECT a.id,a.name,a.version,CAST(a.start_date AS CHAR) startedOn,a.end_at endedAt,a.status"
                                + " FROM pm_instances i JOIN pm_archives a ON a.id=i.active_archive"
                                + " AND a.instance_id=i.id WHERE i.id=?",
                        instanceId);
        if (!active.isEmpty()) return active.get(0);
        List<JsonObject> latest =
                rows(
                        c,
                        "SELECT id,name,version,CAST(start_date AS CHAR) startedOn,end_at endedAt,status"
                                + " FROM pm_archives WHERE instance_id=? ORDER BY created_at DESC,id LIMIT 1",
                        instanceId);
        return latest.isEmpty() ? null : latest.get(0);
    }

    private static int computeArchiveDay(String startedOn, long completedAt) {
        try {
            LocalDate start = LocalDate.parse(startedOn);
            LocalDate day = Instant.ofEpochMilli(completedAt).atZone(ZONE).toLocalDate();
            long diff = ChronoUnit.DAYS.between(start, day) + 1L;
            return (int) Math.max(1L, Math.min(99999L, diff));
        } catch (Exception ignored) {
            return 1;
        }
    }

    private static String formatWhen(long epochMs) {
        return Instant.ofEpochMilli(epochMs).atZone(ZONE).format(WHEN_FORMAT);
    }

    private static boolean isExcluded(Connection c, String playerUuid) throws Exception {
        return !rows(c, "SELECT 1 FROM pm_profile_exclusions WHERE uuid=? LIMIT 1", playerUuid)
                .isEmpty();
    }

    private static String resolvePlayerName(
            Connection c, String archiveId, String playerUuid, String fallbackName)
            throws Exception {
        // Keep a real name captured at the time of achievement even on a delayed receipt.
        String cleanFallback = fallbackName == null ? "" : fallbackName.trim();
        if (!cleanFallback.isEmpty()
                && !cleanFallback.equalsIgnoreCase(playerUuid.substring(0, 8))) {
            return cleanText(cleanFallback, 1, 32, "玩家名称");
        }
        List<JsonObject> p =
                rows(
                        c,
                        "SELECT name FROM pm_players WHERE archive_id=? AND uuid=? LIMIT 1",
                        archiveId,
                        playerUuid);
        if (!p.isEmpty()) {
            String found = optStr(p.get(0), "name").trim();
            if (!found.isEmpty()) return found;
        }
        return playerUuid.substring(0, 8);
    }

    // ---------- Read-only player entry point ----------

    public JsonObject player(String instanceId, UUID viewer, String action, JsonObject payload)
            throws Exception {
        String instance = id(instanceId);
        String viewerUuid = viewer.toString();
        return switch (action) {
            case "archives" -> transaction(c -> stamp(listArchives(c, instance)));
            case "volume" -> {
                String reqArchive =
                        payload.has("archiveId") && !payload.get("archiveId").isJsonNull()
                                ? payload.get("archiveId").getAsString()
                                : null;
                yield transaction(
                        c -> stamp(readVolume(c, instance, reqArchive, viewerUuid, false)));
            }
            default -> throw new IllegalArgumentException("不支持的方寸史诗只读操作");
        };
    }

    private JsonObject listArchives(Connection c, String instanceId) throws Exception {
        List<JsonObject> activeRow =
                rows(c, "SELECT active_archive FROM pm_instances WHERE id=?", instanceId);
        String activeArchiveId =
                activeRow.isEmpty() || activeRow.get(0).get("active_archive").isJsonNull()
                        ? null
                        : activeRow.get(0).get("active_archive").getAsString();
        List<JsonObject> archiveRows =
                rows(
                        c,
                        "SELECT a.id,a.name,a.version,CAST(a.start_date AS CHAR) startedOn,"
                                + "a.end_at endedAt,a.status,"
                                + "(SELECT COUNT(*) FROM ph_chronicle_nodes n"
                                + " WHERE n.instance_id=a.instance_id AND n.archive_id=a.id AND n.enabled=TRUE) totalCount,"
                                + "(SELECT COUNT(*) FROM ph_chronicle_first_clears f"
                                + " JOIN ph_chronicle_nodes n ON n.instance_id=f.instance_id"
                                + " AND n.archive_id=f.archive_id AND n.milestone_id=f.milestone_id AND n.enabled=TRUE"
                                + " WHERE f.instance_id=a.instance_id AND f.archive_id=a.id) writtenCount"
                                + " FROM pm_archives a WHERE a.instance_id=?"
                                + " ORDER BY (a.status='active') DESC,a.created_at DESC,a.id",
                        instanceId);
        JsonArray archives = new JsonArray();
        for (JsonObject r : archiveRows) {
            String status = optStr(r, "status");
            boolean archived = !"active".equals(status);
            archives.add(
                    obj(
                            "id", optStr(r, "id"),
                            "name", optStr(r, "name"),
                            "version", optStr(r, "version"),
                            "startedOn", optStr(r, "startedOn"),
                            "endedAt",
                                    r.has("endedAt") && !r.get("endedAt").isJsonNull()
                                            ? optLong(r, "endedAt")
                                            : null,
                            "status", status,
                            "archived", archived,
                            "readOnly", archived,
                            "writtenCount", optInt(r, "writtenCount"),
                            "totalCount", optInt(r, "totalCount")));
        }
        return obj(
                "serverId", instanceId,
                "activeArchiveId", activeArchiveId,
                "archives", archives);
    }

    private JsonObject readVolume(
            Connection c,
            String instanceId,
            String requestedArchiveId,
            String viewerUuid,
            boolean includeMatchConfig)
            throws Exception {
        JsonObject arch = resolveArchiveForRead(c, instanceId, requestedArchiveId);
        if (arch == null) {
            return obj(
                    "serverId",
                    instanceId,
                    "archiveId",
                    null,
                    "archiveName",
                    "",
                    "archiveVersion",
                    "",
                    "startedOn",
                    "",
                    "endedAt",
                    null,
                    "archived",
                    true,
                    "readOnly",
                    true,
                    "written",
                    0,
                    "total",
                    0,
                    "entries",
                    new JsonArray());
        }
        String archiveId = optStr(arch, "id");
        String status = optStr(arch, "status");
        boolean archived = !"active".equals(status);
        String startedOn = optStr(arch, "startedOn");

        List<JsonObject> nodes =
                rows(
                        c,
                        "SELECT milestone_id,title,story,relic,major,sort_order,match_type,"
                                + "match_targets_json,elapsed_from,config_source,enabled,updated_at"
                                + " FROM ph_chronicle_nodes"
                                + " WHERE instance_id=? AND archive_id=?"
                                + (includeMatchConfig ? "" : " AND enabled=TRUE")
                                + " ORDER BY sort_order ASC,milestone_id ASC",
                        instanceId,
                        archiveId);

        Map<String, JsonObject> firstClears = new HashMap<>();
        for (JsonObject fc :
                rows(
                        c,
                        "SELECT milestone_id,completed_at,archive_day,source_kind,source_ref,"
                                + "attribution_kind,team_id,team_name"
                                + " FROM ph_chronicle_first_clears"
                                + " WHERE instance_id=? AND archive_id=?",
                        instanceId,
                        archiveId)) {
            firstClears.put(optStr(fc, "milestone_id"), fc);
        }

        // Load frozen first-clear member snapshots filtered against pm_profile_exclusions
        Map<String, List<JsonObject>> membersByMilestone = new HashMap<>();
        for (JsonObject m :
                rows(
                        c,
                        "SELECT m.milestone_id,m.player_uuid,m.player_name,m.role,m.sort_order"
                                + " FROM ph_chronicle_first_clear_members m"
                                + " WHERE m.instance_id=? AND m.archive_id=?"
                                + " AND NOT EXISTS(SELECT 1 FROM pm_profile_exclusions e WHERE e.uuid=m.player_uuid)"
                                + " ORDER BY m.milestone_id ASC,m.sort_order ASC,m.player_uuid ASC",
                        instanceId,
                        archiveId)) {
            membersByMilestone
                    .computeIfAbsent(optStr(m, "milestone_id"), k -> new ArrayList<>())
                    .add(m);
        }

        // Load per-milestone non-excluded completion counts
        Map<String, Integer> counts = new HashMap<>();
        Map<String, Integer> shared = new HashMap<>();
        for (JsonObject cnt :
                rows(
                        c,
                        "SELECT p.milestone_id,COUNT(*) n, SUM(CASE WHEN p.via_team_share THEN 1 ELSE 0 END) shared_n"
                                + " FROM ph_chronicle_completions p"
                                + " WHERE p.instance_id=? AND p.archive_id=?"
                                + " AND NOT EXISTS(SELECT 1 FROM pm_profile_exclusions e WHERE e.uuid=p.player_uuid)"
                                + " GROUP BY p.milestone_id",
                        instanceId,
                        archiveId)) {
            counts.put(optStr(cnt, "milestone_id"), optInt(cnt, "n"));
            shared.put(optStr(cnt, "milestone_id"), optInt(cnt, "shared_n"));
        }

        // Load viewer's personal completion rows (only if viewer is provided & not excluded)
        Map<String, JsonObject> viewerCompletions = new HashMap<>();
        if (viewerUuid != null && !isExcluded(c, viewerUuid)) {
            for (JsonObject vc :
                    rows(
                            c,
                            "SELECT milestone_id,completed_at,via_team_share"
                                    + " FROM ph_chronicle_completions"
                                    + " WHERE instance_id=? AND archive_id=? AND player_uuid=?",
                            instanceId,
                            archiveId,
                            viewerUuid)) {
                viewerCompletions.put(optStr(vc, "milestone_id"), vc);
            }
        }

        List<JsonObject> achievedList = new ArrayList<>();
        List<JsonObject> pendingList = new ArrayList<>();

        for (JsonObject n : nodes) {
            String mid = optStr(n, "milestone_id");
            JsonObject fc = firstClears.get(mid);
            boolean enabled = truth(n, "enabled");
            JsonObject entry =
                    obj(
                            "id", mid,
                            "title", optStr(n, "title"),
                            "relic", optStr(n, "relic"),
                            "story", optStr(n, "story"),
                            "major", truth(n, "major"),
                            "order", optInt(n, "sort_order"),
                            "achieved", fc != null);
            if (includeMatchConfig) {
                entry.addProperty("enabled", enabled);
                entry.addProperty("matchType", optStr(n, "match_type"));
                entry.add("matchTargets", JsonParser.parseString(optStr(n, "match_targets_json")));
                entry.addProperty("configSource", optStr(n, "config_source"));
            }
            String elapsedFrom = optStr(n, "elapsed_from");
            if (!elapsedFrom.isEmpty()) {
                entry.addProperty("elapsedFrom", elapsedFrom);
            }

            if (fc != null) {
                long completedAt = optLong(fc, "completed_at");
                int day = Math.max(1, optInt(fc, "archive_day"));
                String storedAttr = optStr(fc, "attribution_kind");
                String teamName = optStr(fc, "team_name");
                String teamId = optStr(fc, "team_id");
                List<JsonObject> snapMembers = membersByMilestone.getOrDefault(mid, List.of());

                JsonObject achieverObj = null;
                JsonArray teamMembersArr = new JsonArray();
                for (JsonObject sm : snapMembers) {
                    boolean isAchiever = "achiever".equals(optStr(sm, "role"));
                    if (isAchiever && achieverObj == null) {
                        achieverObj =
                                obj(
                                        "uuid", optStr(sm, "player_uuid"),
                                        "name", optStr(sm, "player_name"));
                    }
                    if (!teamName.isEmpty()) {
                        teamMembersArr.add(
                                obj(
                                        "uuid", optStr(sm, "player_uuid"),
                                        "name", optStr(sm, "player_name"),
                                        "achiever", isAchiever));
                    }
                }

                // Recompute effective attribution after profile exclusion / deletion filtering
                String effectiveAttribution;
                if (achieverObj != null && !teamName.isEmpty()) {
                    effectiveAttribution = "player_and_team";
                } else if (achieverObj != null) {
                    effectiveAttribution = "player";
                } else if (!teamName.isEmpty()) {
                    effectiveAttribution = "team_only";
                } else {
                    effectiveAttribution = "source_only";
                }
                if ("team_only".equals(storedAttr) || "source_only".equals(storedAttr)) {
                    // Never escalate a conservatively recorded event into a personal achiever.
                    achieverObj = null;
                    effectiveAttribution = !teamName.isEmpty() ? "team_only" : "source_only";
                }

                entry.addProperty("day", day);
                entry.addProperty("when", formatWhen(completedAt));
                entry.addProperty("completedAt", completedAt);
                entry.addProperty("attribution", effectiveAttribution);
                entry.addProperty("source", optStr(fc, "source_kind"));
                entry.addProperty("sourceRef", optStr(fc, "source_ref"));
                entry.add("achiever", achieverObj == null ? JsonNull.INSTANCE : achieverObj);
                entry.add(
                        "team",
                        teamName.isEmpty() ? JsonNull.INSTANCE : new JsonPrimitive(teamName));
                if (!teamId.isEmpty()) {
                    entry.addProperty("teamId", teamId);
                }
                if (!teamName.isEmpty()) {
                    entry.add("teamMembers", teamMembersArr);
                }
                entry.addProperty("count", counts.getOrDefault(mid, 0));
                entry.addProperty("sharedCount", shared.getOrDefault(mid, 0));
                if (viewerUuid != null) {
                    JsonObject vc = viewerCompletions.get(mid);
                    entry.addProperty("mine", vc != null);
                    entry.addProperty("mineShared", vc != null && truth(vc, "via_team_share"));
                }
                Long elapsedMinutes = null;
                if (!elapsedFrom.isEmpty()) {
                    JsonObject refFc = firstClears.get(elapsedFrom);
                    if (refFc != null) {
                        long diffMs = completedAt - optLong(refFc, "completed_at");
                        if (diffMs > 0L) {
                            elapsedMinutes = diffMs / 60_000L;
                        }
                    }
                }
                entry.add(
                        "elapsedMinutes",
                        elapsedMinutes == null
                                ? JsonNull.INSTANCE
                                : new JsonPrimitive(elapsedMinutes));
                achievedList.add(entry);
            } else {
                pendingList.add(entry);
            }
        }

        achievedList.sort(
                Comparator.comparingLong((JsonObject o) -> optLong(o, "completedAt"))
                        .thenComparingInt(o -> optInt(o, "order"))
                        .thenComparing(o -> optStr(o, "id")));
        pendingList.sort(
                Comparator.comparingInt((JsonObject o) -> optInt(o, "order"))
                        .thenComparing(o -> optStr(o, "id")));

        JsonArray entries = new JsonArray();
        achievedList.forEach(entries::add);
        pendingList.forEach(entries::add);

        return obj(
                "serverId", instanceId,
                "archiveId", archiveId,
                "archiveName", optStr(arch, "name"),
                "archiveVersion", optStr(arch, "version"),
                "startedOn", startedOn,
                "endedAt",
                        arch.has("endedAt") && !arch.get("endedAt").isJsonNull()
                                ? optLong(arch, "endedAt")
                                : null,
                "archived", archived,
                "readOnly", archived,
                "written", achievedList.size(),
                "total", entries.size(),
                "entries", entries);
    }

    // ---------- Trusted server-only entry point ----------

    public JsonObject server(String instanceId, String action, JsonObject payload)
            throws Exception {
        String instance = id(instanceId);
        return switch (action) {
            case "syncConfig" -> syncConfig(instance, payload, "server");
            case "recordEvent" -> recordEvent(instance, payload);
            case "reconcilePlayer" -> reconcilePlayer(instance, payload);
            default -> throw new IllegalArgumentException("不支持的服务端方寸史诗操作");
        };
    }

    private JsonObject syncConfig(String instanceId, JsonObject payload, String source)
            throws Exception {
        String reqArchive =
                payload.has("archiveId") && !payload.get("archiveId").isJsonNull()
                        ? payload.get("archiveId").getAsString()
                        : null;
        boolean force = bool(payload, "force", false);
        List<NodeSpec> incoming = parseNodes(payload);
        long now = clock.millis();

        JsonObject result =
                transaction(
                        c -> {
                            JsonObject arch =
                                    resolveActiveArchiveForWrite(c, instanceId, reqArchive);
                            String archiveId = optStr(arch, "id");

                            List<JsonObject> existingRows =
                                    rows(
                                            c,
                                            "SELECT milestone_id,title,story,relic,major,sort_order,"
                                                    + "match_type,match_targets_json,elapsed_from,"
                                                    + "config_source,enabled"
                                                    + " FROM ph_chronicle_nodes"
                                                    + " WHERE instance_id=? AND archive_id=? FOR UPDATE",
                                            instanceId,
                                            archiveId);

                            // If admin has explicitly customized config and this is an automatic
                            // server startup sync without force, keep admin config intact.
                            boolean hasAdminOverride =
                                    existingRows.stream()
                                            .anyMatch(
                                                    r ->
                                                            "admin"
                                                                    .equals(
                                                                            optStr(
                                                                                    r,
                                                                                    "config_source")));
                            if ("server".equals(source) && hasAdminOverride && !force) {
                                JsonArray effective = new JsonArray();
                                for (JsonObject node : existingRows) {
                                    effective.add(
                                            obj(
                                                    "id",
                                                    optStr(node, "milestone_id"),
                                                    "title",
                                                    optStr(node, "title"),
                                                    "story",
                                                    optStr(node, "story"),
                                                    "relic",
                                                    optStr(node, "relic"),
                                                    "major",
                                                    truth(node, "major"),
                                                    "order",
                                                    optInt(node, "sort_order"),
                                                    "matchType",
                                                    optStr(node, "match_type"),
                                                    "matchTargets",
                                                    JsonParser.parseString(
                                                            optStr(node, "match_targets_json")),
                                                    "elapsedFrom",
                                                    optStr(node, "elapsed_from"),
                                                    "enabled",
                                                    truth(node, "enabled")));
                                }
                                return obj(
                                        "milestones",
                                        effective,
                                        "archiveId",
                                        archiveId,
                                        "nodeCount",
                                        existingRows.size(),
                                        "changed",
                                        false,
                                        "keptAdminConfig",
                                        true);
                            }

                            Map<String, JsonObject> existingById = new HashMap<>();
                            for (JsonObject r : existingRows) {
                                existingById.put(optStr(r, "milestone_id"), r);
                            }

                            boolean changed =
                                    existingById.size() != incoming.size()
                                            || ("admin".equals(source) && !hasAdminOverride);
                            if (!changed) {
                                for (NodeSpec n : incoming) {
                                    JsonObject old = existingById.get(n.id());
                                    if (old == null
                                            || !optStr(old, "title").equals(n.title())
                                            || !optStr(old, "story").equals(n.story())
                                            || !optStr(old, "relic").equals(n.relic())
                                            || truth(old, "major") != n.major()
                                            || optInt(old, "sort_order") != n.sortOrder()
                                            || !optStr(old, "match_type").equals(n.matchType())
                                            || !optStr(old, "match_targets_json")
                                                    .equals(n.matchTargetsJson())
                                            || !optStr(old, "elapsed_from")
                                                    .equals(Objects.toString(n.elapsedFrom(), ""))
                                            || truth(old, "enabled") != n.enabled()) {
                                        changed = true;
                                        break;
                                    }
                                }
                            }

                            if (changed) {
                                update(
                                        c,
                                        "DELETE FROM ph_chronicle_nodes WHERE instance_id=? AND archive_id=?",
                                        instanceId,
                                        archiveId);
                                for (NodeSpec n : incoming) {
                                    update(
                                            c,
                                            "INSERT INTO ph_chronicle_nodes("
                                                    + "instance_id,archive_id,milestone_id,title,story,relic,"
                                                    + "major,sort_order,match_type,match_targets_json,"
                                                    + "elapsed_from,config_source,enabled,updated_at)"
                                                    + " VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                                            instanceId,
                                            archiveId,
                                            n.id(),
                                            n.title(),
                                            n.story(),
                                            n.relic(),
                                            n.major(),
                                            n.sortOrder(),
                                            n.matchType(),
                                            n.matchTargetsJson(),
                                            n.elapsedFrom(),
                                            source,
                                            n.enabled(),
                                            now);
                                }
                            }

                            return obj(
                                    "archiveId",
                                    archiveId,
                                    "nodeCount",
                                    incoming.size(),
                                    "changed",
                                    changed,
                                    "keptAdminConfig",
                                    false);
                        });
        if (truth(result, "changed")) {
            changed();
        }
        return stamp(result);
    }

    private record MemberSnap(String uuid, String name, boolean achiever) {}

    private JsonObject recordEvent(String instanceId, JsonObject payload) throws Exception {
        String reqArchive =
                payload.has("archiveId") && !payload.get("archiveId").isJsonNull()
                        ? payload.get("archiveId").getAsString()
                        : null;
        String milestoneId =
                cleanKey(
                        payload.has("milestoneId")
                                ? payload.get("milestoneId").getAsString()
                                : null,
                        48,
                        "里程碑 ID");
        long now = clock.millis();
        long completedAt = number(payload, "completedAt", now, 1_000_000_000_000L, now + 60_000L);
        String sourceKind =
                cleanSourceKind(
                        payload.has("sourceKind") && !payload.get("sourceKind").isJsonNull()
                                ? payload.get("sourceKind").getAsString()
                                : "ftb_quest");
        String sourceRef =
                cleanSourceRef(
                        payload.has("sourceRef") && !payload.get("sourceRef").isJsonNull()
                                ? payload.get("sourceRef").getAsString()
                                : "");
        String rawAttribution =
                payload.has("attributionKind") && !payload.get("attributionKind").isJsonNull()
                        ? payload.get("attributionKind")
                                .getAsString()
                                .trim()
                                .toLowerCase(Locale.ROOT)
                        : "source_only";
        if (!ATTRIBUTIONS.contains(rawAttribution)) {
            throw new IllegalArgumentException("无效的首通署名类型：" + rawAttribution);
        }

        String achieverUuid =
                payload.has("achieverUuid")
                                && !payload.get("achieverUuid").isJsonNull()
                                && !payload.get("achieverUuid").getAsString().isBlank()
                        ? uuid(payload.get("achieverUuid").getAsString())
                        : null;
        String achieverNameRaw =
                payload.has("achieverName") && !payload.get("achieverName").isJsonNull()
                        ? payload.get("achieverName").getAsString()
                        : null;

        String teamId =
                payload.has("teamId")
                                && !payload.get("teamId").isJsonNull()
                                && !payload.get("teamId").getAsString().isBlank()
                        ? uuid(payload.get("teamId").getAsString())
                        : null;
        String teamNameRaw =
                payload.has("teamName") && !payload.get("teamName").isJsonNull()
                        ? payload.get("teamName").getAsString().trim()
                        : "";
        String teamName = teamNameRaw.isEmpty() ? null : cleanText(teamNameRaw, 1, 48, "小队名称");

        // Enforce conservative consistency: never accept achieverUuid on team_only / source_only
        if ("team_only".equals(rawAttribution) || "source_only".equals(rawAttribution)) {
            achieverUuid = null;
        }
        if (("player".equals(rawAttribution) || "player_and_team".equals(rawAttribution))
                && achieverUuid == null) {
            throw new IllegalArgumentException("个人首通署名缺少可确认的达成者 UUID");
        }
        if (("player_and_team".equals(rawAttribution) || "team_only".equals(rawAttribution))
                && teamName == null) {
            throw new IllegalArgumentException("小队首通署名缺少小队名称");
        }
        if ("player".equals(rawAttribution) || "source_only".equals(rawAttribution)) {
            teamId = null;
            teamName = null;
        }

        // Parse frozen team member snapshot (only for party attributions)
        List<MemberSnap> rawTeamMembers = new ArrayList<>();
        if (teamName != null
                && payload.has("teamMembers")
                && payload.get("teamMembers").isJsonArray()) {
            JsonArray arr = array(payload, "teamMembers", MAX_TEAM_SNAPSHOT_MEMBERS);
            Set<String> seen = new HashSet<>();
            for (JsonElement el : arr) {
                if (!el.isJsonObject()) throw new IllegalArgumentException("小队成员快照项须为对象");
                JsonObject mo = el.getAsJsonObject();
                String mu = uuid(text(mo, "uuid", 36));
                if (!seen.add(mu)) continue;
                String mn =
                        mo.has("name") && !mo.get("name").isJsonNull()
                                ? mo.get("name").getAsString()
                                : "";
                rawTeamMembers.add(new MemberSnap(mu, mn, mu.equals(achieverUuid)));
            }
        }

        // Parse completed players list (for ph_chronicle_completions)
        Map<String, Boolean> completedViaShare = new LinkedHashMap<>();
        if (achieverUuid != null) {
            completedViaShare.put(achieverUuid, false);
        }
        if (payload.has("completedPlayers") && payload.get("completedPlayers").isJsonArray()) {
            JsonArray arr = array(payload, "completedPlayers", MAX_COMPLETED_PLAYERS_BATCH);
            for (JsonElement el : arr) {
                if (el.isJsonPrimitive() && el.getAsJsonPrimitive().isString()) {
                    String pu = uuid(el.getAsString());
                    boolean shared = !pu.equals(achieverUuid);
                    completedViaShare.merge(pu, shared, (a, b) -> a && b);
                } else if (el.isJsonObject()) {
                    JsonObject po = el.getAsJsonObject();
                    String pu = uuid(text(po, "uuid", 36));
                    boolean shared = bool(po, "viaTeamShare", !pu.equals(achieverUuid));
                    completedViaShare.merge(pu, shared, (a, b) -> a && b);
                } else {
                    throw new IllegalArgumentException("completedPlayers 格式无效");
                }
            }
        }

        final String finalAchieverUuid = achieverUuid;
        final String finalTeamId = teamId;
        final String finalTeamName = teamName;

        JsonObject result =
                transaction(
                        c -> {
                            JsonObject arch =
                                    resolveActiveArchiveForWrite(c, instanceId, reqArchive);
                            String archiveId = optStr(arch, "id");
                            String startedOn = optStr(arch, "startedOn");

                            // Node must exist and be enabled in active archive config
                            List<JsonObject> nodeRows =
                                    rows(
                                            c,
                                            "SELECT milestone_id,match_type,match_targets_json FROM ph_chronicle_nodes"
                                                    + " WHERE instance_id=? AND archive_id=? AND milestone_id=? AND enabled=TRUE",
                                            instanceId,
                                            archiveId,
                                            milestoneId);
                            if (nodeRows.isEmpty()) {
                                throw new IllegalArgumentException("当前周目未配置该方寸史诗节点：" + milestoneId);
                            }

                            JsonObject node = nodeRows.get(0);
                            String prefix = optStr(node, "match_type") + ":";
                            JsonArray allowedTargets =
                                    JsonParser.parseString(optStr(node, "match_targets_json"))
                                            .getAsJsonArray();
                            if ((prefix.equals("order_count:") && !"ordertocook".equals(sourceKind))
                                    || (prefix.equals("advancement_all:")
                                            && !"advancement".equals(sourceKind)))
                                throw new IllegalArgumentException("事件类型与目标不符");
                            if (!sourceRef.startsWith(prefix)
                                    || !allowedTargets.contains(
                                            new JsonPrimitive(
                                                    sourceRef.substring(prefix.length())))) {
                                throw new IllegalArgumentException("事件来源与当前节点配置不符");
                            }

                            // Exclude profiles marked in pm_profile_exclusions from first-clear
                            // attribution
                            String effectiveAchiever =
                                    finalAchieverUuid != null && !isExcluded(c, finalAchieverUuid)
                                            ? finalAchieverUuid
                                            : null;
                            String effectiveAttr = rawAttribution;
                            if (effectiveAchiever == null) {
                                effectiveAttr = finalTeamName != null ? "team_only" : "source_only";
                            }
                            int archiveDay = computeArchiveDay(startedOn, completedAt);

                            // Atomic unique concurrent first-clear insert!
                            int insertedFirst =
                                    update(
                                            c,
                                            "INSERT IGNORE INTO ph_chronicle_first_clears("
                                                    + "archive_id,milestone_id,instance_id,completed_at,"
                                                    + "archive_day,source_kind,source_ref,attribution_kind,"
                                                    + "team_id,team_name,created_at)"
                                                    + " VALUES(?,?,?,?,?,?,?,?,?,?,?)",
                                            archiveId,
                                            milestoneId,
                                            instanceId,
                                            completedAt,
                                            archiveDay,
                                            sourceKind,
                                            sourceRef,
                                            effectiveAttr,
                                            finalTeamId,
                                            finalTeamName,
                                            now);

                            boolean recordedFirstClear = insertedFirst > 0;
                            if (recordedFirstClear) {
                                int sort = 0;
                                Set<String> writtenMembers = new HashSet<>();
                                if (effectiveAchiever != null) {
                                    String name =
                                            resolvePlayerName(
                                                    c,
                                                    archiveId,
                                                    effectiveAchiever,
                                                    achieverNameRaw);
                                    update(
                                            c,
                                            "INSERT IGNORE INTO ph_chronicle_first_clear_members("
                                                    + "archive_id,milestone_id,player_uuid,instance_id,"
                                                    + "player_name,role,sort_order)"
                                                    + " VALUES(?,?,?,?,?,?,?)",
                                            archiveId,
                                            milestoneId,
                                            effectiveAchiever,
                                            instanceId,
                                            name,
                                            "achiever",
                                            sort++);
                                    writtenMembers.add(effectiveAchiever);
                                }
                                if (finalTeamName != null) {
                                    for (MemberSnap ms : rawTeamMembers) {
                                        if (writtenMembers.contains(ms.uuid())
                                                || isExcluded(c, ms.uuid())) continue;
                                        String name =
                                                resolvePlayerName(
                                                        c, archiveId, ms.uuid(), ms.name());
                                        update(
                                                c,
                                                "INSERT IGNORE INTO ph_chronicle_first_clear_members("
                                                        + "archive_id,milestone_id,player_uuid,instance_id,"
                                                        + "player_name,role,sort_order)"
                                                        + " VALUES(?,?,?,?,?,?,?)",
                                                archiveId,
                                                milestoneId,
                                                ms.uuid(),
                                                instanceId,
                                                name,
                                                "teammate",
                                                sort++);
                                        writtenMembers.add(ms.uuid());
                                    }
                                }
                            }

                            // Upsert per-player completion records (skipping excluded players)
                            int addedCompletions = 0;
                            boolean upgradedPersonal = false;
                            for (var entry : completedViaShare.entrySet()) {
                                String pu = entry.getKey();
                                boolean viaShare = entry.getValue();
                                if (isExcluded(c, pu)) continue;
                                List<JsonObject> prev =
                                        rows(
                                                c,
                                                "SELECT via_team_share FROM ph_chronicle_completions"
                                                        + " WHERE archive_id=? AND milestone_id=? AND player_uuid=? FOR UPDATE",
                                                archiveId,
                                                milestoneId,
                                                pu);
                                if (prev.isEmpty()) {
                                    update(
                                            c,
                                            "INSERT INTO ph_chronicle_completions("
                                                    + "archive_id,milestone_id,player_uuid,instance_id,"
                                                    + "completed_at,via_team_share,source_ref,updated_at)"
                                                    + " VALUES(?,?,?,?,?,?,?,?)",
                                            archiveId,
                                            milestoneId,
                                            pu,
                                            instanceId,
                                            completedAt,
                                            viaShare,
                                            sourceRef,
                                            now);
                                    addedCompletions++;
                                } else if (!viaShare && truth(prev.get(0), "via_team_share")) {
                                    update(
                                            c,
                                            "UPDATE ph_chronicle_completions SET via_team_share=FALSE,updated_at=?"
                                                    + " WHERE archive_id=? AND milestone_id=? AND player_uuid=?",
                                            now,
                                            archiveId,
                                            milestoneId,
                                            pu);
                                    upgradedPersonal = true;
                                }
                            }

                            boolean mutated =
                                    recordedFirstClear || addedCompletions > 0 || upgradedPersonal;
                            return obj(
                                    "archiveId", archiveId,
                                    "milestoneId", milestoneId,
                                    "recordedFirstClear", recordedFirstClear,
                                    "addedCompletions", addedCompletions,
                                    "changed", mutated);
                        });
        if (truth(result, "changed")) {
            changed();
        }
        return stamp(result);
    }

    /**
     * Login reconciliation: inserts missing {@code ph_chronicle_completions} rows for milestones
     * already marked completed in FTB TeamData. Never overwrites existing first clears and never
     * guesses an individual first-clear achiever from login reconciliation.
     */
    private JsonObject reconcilePlayer(String instanceId, JsonObject payload) throws Exception {
        String reqArchive =
                payload.has("archiveId") && !payload.get("archiveId").isJsonNull()
                        ? payload.get("archiveId").getAsString()
                        : null;
        String playerUuid = uuid(text(payload, "playerUuid", 36));
        boolean viaTeamShare = bool(payload, "viaTeamShare", true);
        JsonArray milestoneIdsRaw = array(payload, "milestoneIds", MAX_NODES);
        List<String> milestoneIds = new ArrayList<>();
        for (JsonElement el : milestoneIdsRaw) {
            if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isString()) {
                throw new IllegalArgumentException("milestoneIds 须为字符串数组");
            }
            String mid = cleanKey(el.getAsString(), 48, "里程碑 ID");
            if (!milestoneIds.contains(mid)) milestoneIds.add(mid);
        }
        long now = clock.millis();

        JsonObject result =
                transaction(
                        c -> {
                            JsonObject arch =
                                    resolveActiveArchiveForWrite(c, instanceId, reqArchive);
                            String archiveId = optStr(arch, "id");
                            if (milestoneIds.isEmpty() || isExcluded(c, playerUuid)) {
                                return obj(
                                        "archiveId",
                                        archiveId,
                                        "addedCompletions",
                                        0,
                                        "changed",
                                        false);
                            }
                            Set<String> validNodes = new HashSet<>();
                            for (JsonObject nr :
                                    rows(
                                            c,
                                            "SELECT milestone_id FROM ph_chronicle_nodes"
                                                    + " WHERE instance_id=? AND archive_id=? AND enabled=TRUE",
                                            instanceId,
                                            archiveId)) {
                                validNodes.add(optStr(nr, "milestone_id"));
                            }
                            int added = 0;
                            for (String mid : milestoneIds) {
                                if (!validNodes.contains(mid)) continue;
                                int ins =
                                        update(
                                                c,
                                                "INSERT IGNORE INTO ph_chronicle_completions("
                                                        + "archive_id,milestone_id,player_uuid,instance_id,"
                                                        + "completed_at,via_team_share,source_ref,updated_at)"
                                                        + " VALUES(?,?,?,?,?,?,?,?)",
                                                archiveId,
                                                mid,
                                                playerUuid,
                                                instanceId,
                                                now,
                                                viaTeamShare,
                                                "ftb_login_reconcile",
                                                now);
                                if (ins > 0) added++;
                            }
                            return obj(
                                    "archiveId", archiveId,
                                    "addedCompletions", added,
                                    "changed", added > 0);
                        });
        if (truth(result, "changed")) {
            changed();
        }
        return stamp(result);
    }

    // ---------- Admin HTTP endpoints ----------

    public JsonObject admin(
            String instanceId, String method, String subPath, JsonObject payload, String actor)
            throws Exception {
        String instance = id(instanceId);
        if ("GET".equals(method) && "/archives".equals(subPath)) {
            return transaction(c -> stamp(listArchives(c, instance)));
        }
        if ("GET".equals(method) && "/volume".equals(subPath)) {
            String reqArchive =
                    payload.has("archiveId") && !payload.get("archiveId").isJsonNull()
                            ? payload.get("archiveId").getAsString()
                            : null;
            return transaction(c -> stamp(readVolume(c, instance, reqArchive, null, true)));
        }
        if (("PUT".equals(method) || "POST".equals(method)) && "/config".equals(subPath)) {
            JsonObject out = syncConfig(instance, payload, "admin");
            try (Connection c = store.open()) {
                audit(
                        c,
                        actor,
                        "CHRONICLE_CONFIG_SAVE",
                        Map.of(
                                "instanceId", instance,
                                "archiveId", optStr(out, "archiveId"),
                                "nodeCount", optInt(out, "nodeCount")));
            }
            return out;
        }
        if ("POST".equals(method) && "/clear".equals(subPath)) {
            if (!bool(payload, "confirm", false)) {
                throw new IllegalArgumentException("清空方寸史诗数据需要明确 confirm=true");
            }
            String reqArchive =
                    payload.has("archiveId") && !payload.get("archiveId").isJsonNull()
                            ? payload.get("archiveId").getAsString()
                            : null;
            boolean includeConfig = bool(payload, "includeConfig", false);
            JsonObject out =
                    transaction(
                            c -> {
                                JsonObject arch =
                                        resolveActiveArchiveForWrite(c, instance, reqArchive);
                                String archiveId = optStr(arch, "id");
                                int delComp =
                                        update(
                                                c,
                                                "DELETE FROM ph_chronicle_completions WHERE instance_id=? AND archive_id=?",
                                                instance,
                                                archiveId);
                                int delMembers =
                                        update(
                                                c,
                                                "DELETE FROM ph_chronicle_first_clear_members WHERE instance_id=? AND archive_id=?",
                                                instance,
                                                archiveId);
                                int delClears =
                                        update(
                                                c,
                                                "DELETE FROM ph_chronicle_first_clears WHERE instance_id=? AND archive_id=?",
                                                instance,
                                                archiveId);
                                int delNodes = 0;
                                if (includeConfig) {
                                    delNodes =
                                            update(
                                                    c,
                                                    "DELETE FROM ph_chronicle_nodes WHERE instance_id=? AND archive_id=?",
                                                    instance,
                                                    archiveId);
                                }
                                boolean mutated = (delComp + delMembers + delClears + delNodes) > 0;
                                audit(
                                        c,
                                        actor,
                                        "CHRONICLE_CLEAR",
                                        Map.of(
                                                "instanceId", instance,
                                                "archiveId", archiveId,
                                                "includeConfig", includeConfig,
                                                "deletedClears", delClears,
                                                "deletedCompletions", delComp));
                                return obj(
                                        "archiveId", archiveId,
                                        "deletedFirstClears", delClears,
                                        "deletedMembers", delMembers,
                                        "deletedCompletions", delComp,
                                        "deletedNodes", delNodes,
                                        "changed", mutated);
                            });
            if (truth(out, "changed")) {
                changed();
            }
            return stamp(out);
        }
        throw new IllegalArgumentException("方寸史诗管理路由不存在：" + subPath);
    }
}
