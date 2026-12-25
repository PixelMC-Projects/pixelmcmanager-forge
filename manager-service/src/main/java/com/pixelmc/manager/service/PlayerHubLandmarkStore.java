package com.pixelmc.manager.service;

import static com.pixelmc.manager.service.ManagerStore.*;
import static com.pixelmc.manager.service.Wire.*;

import com.google.gson.*;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Server-authoritative backend for PlayerHub Landmarks ({@code landmark.v1}, module {@code
 * landmarks}).
 *
 * <p>Only explicitly registered landmarks are exposed to players (strictly read-only, zero
 * teleport). Trusted-server writes from {@code Doorstep-Guestbook} are bound to the Manager's real
 * {@code instance_id} and currently active {@code archive_id}; archived volumes remain immutable
 * read-only records across server seasons. Photo bytes are never stored or broadcast here — only
 * content hashes and metadata are tracked, and withdrawn/removed/hidden/unregistered desks never
 * leak photo hashes.
 */
public final class PlayerHubLandmarkStore {
    public static final int DEFAULT_MAX_PER_PLAYER = 3;
    public static final int MIN_MAX_PER_PLAYER = 1;
    public static final int MAX_MAX_PER_PLAYER = 20;
    public static final int MAX_TITLE_CP = 24;
    public static final int MAX_MESSAGE_CP = 60;
    public static final int MAX_SIGN_CP = 24;
    public static final int MAX_SEARCH_CP = 48;
    public static final int MAX_COMMENT_BODY_CP = 240;
    public static final int MAX_SYNC_COMMENTS = 200;
    public static final Set<String> STAMPS =
            Set.of("snow", "cherry", "coast", "wheat", "moss", "star");
    public static final List<String> TABLES =
            List.of("ph_landmark_configs", "ph_landmarks", "ph_landmark_comments");

    // The same authoritative exclusion list is used by profile, ranking and wish projections.
    private static final String PUBLIC_OWNER =
            " AND NOT EXISTS(SELECT 1 FROM pm_profile_exclusions e WHERE e.uuid=l.owner_uuid)";
    private static final String PUBLIC_NOTE =
            " AND NOT EXISTS(SELECT 1 FROM pm_profile_exclusions e WHERE e.uuid=n.author_uuid)";
    private static final String PUBLIC_COUNT =
            ", GREATEST(0,CAST(l.notes_count AS SIGNED) - (SELECT COUNT(*) FROM ph_landmark_comments n"
                    + " JOIN pm_profile_exclusions e ON e.uuid=n.author_uuid WHERE n.landmark_id=l.id)) public_count";
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private final ManagerStore store;
    private final String epoch = UUID.randomUUID().toString();
    private final AtomicLong changes = new AtomicLong();
    private volatile Clock clock = Clock.system(ZONE);

    public PlayerHubLandmarkStore(ManagerStore store) {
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
                "CREATE TABLE IF NOT EXISTS ph_landmark_configs("
                        + "instance_id VARCHAR(64) CHARACTER SET ascii NOT NULL,"
                        + "archive_id CHAR(36) CHARACTER SET ascii NOT NULL,"
                        + "max_per_player INT NOT NULL DEFAULT 3,"
                        + "updated_by VARCHAR(64) CHARACTER SET ascii NULL,"
                        + "updated_at BIGINT NOT NULL DEFAULT 0,"
                        + "PRIMARY KEY(instance_id,archive_id)"
                        + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4",
                "CREATE TABLE IF NOT EXISTS ph_landmarks("
                        + "id CHAR(36) CHARACTER SET ascii PRIMARY KEY,"
                        + "instance_id VARCHAR(64) CHARACTER SET ascii NOT NULL,"
                        + "archive_id CHAR(36) CHARACTER SET ascii NOT NULL,"
                        + "desk_id VARCHAR(64) CHARACTER SET ascii NOT NULL,"
                        + "owner_uuid CHAR(36) CHARACTER SET ascii NOT NULL,"
                        + "owner_name VARCHAR(64) NOT NULL DEFAULT '',"
                        + "title VARCHAR(96) NOT NULL,"
                        + "message VARCHAR(260) NOT NULL,"
                        + "waystone_sign VARCHAR(96) NOT NULL DEFAULT '',"
                        + "stamp VARCHAR(16) CHARACTER SET ascii NOT NULL DEFAULT 'snow',"
                        + "dimension VARCHAR(128) CHARACTER SET ascii NOT NULL,"
                        + "pos_x INT NOT NULL,"
                        + "pos_y INT NOT NULL,"
                        + "pos_z INT NOT NULL,"
                        + "photo_sha256 CHAR(64) CHARACTER SET ascii NULL,"
                        + "photo_mime VARCHAR(32) CHARACTER SET ascii NULL,"
                        + "photo_updated_at BIGINT NOT NULL DEFAULT 0,"
                        + "status VARCHAR(16) CHARACTER SET ascii NOT NULL DEFAULT 'active',"
                        + "hidden BOOLEAN NOT NULL DEFAULT FALSE,"
                        + "hidden_by VARCHAR(64) CHARACTER SET ascii NULL,"
                        + "hidden_at BIGINT NULL,"
                        + "notes_count INT NOT NULL DEFAULT 0,"
                        + "created_at BIGINT NOT NULL,"
                        + "updated_at BIGINT NOT NULL,"
                        + "withdrawn_at BIGINT NULL,"
                        + "UNIQUE KEY desk_identity(instance_id,archive_id,desk_id),"
                        + "KEY archive_owner_status(instance_id,archive_id,owner_uuid,status),"
                        + "KEY archive_visible(instance_id,archive_id,status,hidden,updated_at),"
                        + "KEY owner_idx(owner_uuid)"
                        + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4",
                "CREATE TABLE IF NOT EXISTS ph_landmark_comments("
                        + "landmark_id CHAR(36) CHARACTER SET ascii NOT NULL,"
                        + "id VARCHAR(80) CHARACTER SET ascii NOT NULL,"
                        + "instance_id VARCHAR(64) CHARACTER SET ascii NOT NULL,"
                        + "archive_id CHAR(36) CHARACTER SET ascii NOT NULL,"
                        + "owner_uuid CHAR(36) CHARACTER SET ascii NOT NULL,"
                        + "author_uuid CHAR(36) CHARACTER SET ascii NULL,"
                        + "author_name VARCHAR(64) NOT NULL,"
                        + "body VARCHAR(600) NOT NULL,"
                        + "created_at BIGINT NOT NULL,"
                        + "sort_order INT NOT NULL DEFAULT 0,"
                        + "PRIMARY KEY(landmark_id,id),"
                        + "KEY landmark_order(landmark_id,created_at,sort_order,id),"
                        + "KEY archive_idx(instance_id,archive_id),"
                        + "KEY owner_idx(owner_uuid),"
                        + "KEY author_idx(author_uuid)"
                        + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4"
            };
            for (String sql : ddl) {
                try (Statement s = c.createStatement()) {
                    s.execute(sql);
                }
            }
        }
    }

    /** Clean up all landmark rows belonging to a deleted archive inside an outer transaction. */
    public static void purgeArchive(Connection c, String archiveId) throws Exception {
        String id = uuid(archiveId);
        update(c, "DELETE FROM ph_landmark_comments WHERE archive_id=?", id);
        update(c, "DELETE FROM ph_landmarks WHERE archive_id=?", id);
        update(c, "DELETE FROM ph_landmark_configs WHERE archive_id=?", id);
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
                            : val instanceof JsonElement el
                                    ? el.deepCopy()
                                    : JSON.toJsonTree(val));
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

    private static String cleanText(String raw, int minCp, int maxCp, boolean allowNewlines, String label) {
        if (raw == null) {
            if (minCp > 0) throw new IllegalArgumentException(label + "不能为空");
            return "";
        }
        String normalized = raw.replace("\r\n", "\n").replace('\r', '\n');
        if (!allowNewlines) normalized = normalized.replace('\n', ' ');
        normalized = normalized.trim();
        int cpCount = normalized.codePointCount(0, normalized.length());
        if (cpCount < minCp) throw new IllegalArgumentException(label + "不能为空");
        if (cpCount > maxCp) throw new IllegalArgumentException(label + "不能超过 " + maxCp + " 字");
        for (int i = 0; i < normalized.length(); ) {
            int cp = normalized.codePointAt(i);
            if (cp != '\n' && (Character.isISOControl(cp) || Character.getType(cp) == Character.FORMAT)) {
                throw new IllegalArgumentException(label + "包含不支持的控制字符");
            }
            i += Character.charCount(cp);
        }
        return normalized;
    }

    private static String cleanDeskId(String raw) {
        if (raw == null) throw new IllegalArgumentException("来客台标识必填");
        String trimmed = raw.trim();
        if (trimmed.isEmpty() || trimmed.length() > 64 || !trimmed.matches("[A-Za-z0-9_.:-]+")) {
            throw new IllegalArgumentException("来客台标识格式无效");
        }
        return trimmed;
    }

    private static String cleanDimension(String raw) {
        if (raw == null) throw new IllegalArgumentException("维度标识必填");
        String trimmed = raw.trim().toLowerCase(Locale.ROOT);
        if (trimmed.isEmpty()
                || trimmed.length() > 128
                || !trimmed.matches("[a-z0-9_.-]+:[a-z0-9_./-]+")) {
            throw new IllegalArgumentException("维度标识格式无效");
        }
        return trimmed;
    }

    private static String cleanStamp(String raw) {
        String s = raw == null ? "snow" : raw.trim().toLowerCase(Locale.ROOT);
        if (!STAMPS.contains(s)) throw new IllegalArgumentException("地标印章类型无效");
        return s;
    }

    private record PhotoMeta(String sha256, String mime, long updatedAt) {}

    private static PhotoMeta parsePhotoMeta(JsonObject p, long fallbackTime) {
        if (p.has("photoBytes") || p.has("photoData") || p.has("imageBase64") || p.has("bytes")) {
            throw new IllegalArgumentException("地标元数据禁止直接携带图片字节");
        }
        if (!p.has("photoSha256") || p.get("photoSha256").isJsonNull()) {
            return new PhotoMeta(null, null, 0L);
        }
        String sha = p.get("photoSha256").getAsString().trim().toLowerCase(Locale.ROOT);
        if (sha.isEmpty()) return new PhotoMeta(null, null, 0L);
        if (!sha.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("地标照片哈希格式无效");
        }
        String mime = "image/jpeg";
        if (p.has("photoMime") && !p.get("photoMime").isJsonNull()) {
            String rawMime = p.get("photoMime").getAsString().trim().toLowerCase(Locale.ROOT);
            if (!rawMime.isEmpty()) {
                if (!rawMime.equals("image/jpeg")) {
                    throw new IllegalArgumentException("仅支持 image/jpeg 照片元数据");
                }
                mime = rawMime;
            }
        }
        long updatedAt = number(p, "photoUpdatedAt", fallbackTime, 0L, Long.MAX_VALUE);
        return new PhotoMeta(sha, mime, updatedAt);
    }

    private static int maxPerPlayer(Connection c, String instanceId, String archiveId) throws Exception {
        List<JsonObject> cfg =
                rows(
                        c,
                        "SELECT max_per_player FROM ph_landmark_configs WHERE instance_id=? AND archive_id=?",
                        instanceId,
                        archiveId);
        if (cfg.isEmpty()) return DEFAULT_MAX_PER_PLAYER;
        int val = optInt(cfg.get(0), "max_per_player");
        return Math.max(MIN_MAX_PER_PLAYER, Math.min(MAX_MAX_PER_PLAYER, val));
    }

    private static String resolveActiveArchive(Connection c, String instanceId) throws Exception {
        List<JsonObject> list =
                rows(
                        c,
                        "SELECT i.active_archive archive_id FROM pm_instances i"
                                + " JOIN pm_archives a ON a.id=i.active_archive"
                                + " AND a.instance_id=i.id AND a.status='active'"
                                + " WHERE i.id=?",
                        instanceId);
        return list.isEmpty() || list.get(0).get("archive_id").isJsonNull()
                ? null
                : list.get(0).get("archive_id").getAsString();
    }

    private static String resolveActiveArchiveForWrite(
            Connection c, String instanceId, String requestedArchiveId) throws Exception {
        List<JsonObject> inst =
                rows(c, "SELECT id,active_archive FROM pm_instances WHERE id=? FOR UPDATE", instanceId);
        if (inst.isEmpty()) throw new IllegalArgumentException("实例不存在");
        JsonElement activeEl = inst.get(0).get("active_archive");
        if (activeEl == null || activeEl.isJsonNull()) {
            throw new IllegalStateException("当前实例没有活动周目，历史周目已封存只读");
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
                        "SELECT id,status FROM pm_archives WHERE id=? AND instance_id=? FOR UPDATE",
                        activeId,
                        instanceId);
        if (arch.isEmpty() || !"active".equals(optStr(arch.get(0), "status"))) {
            throw new IllegalStateException("当前周目已封存为只读，无法再修改地标");
        }
        return activeId;
    }

    private static String resolveOwnerName(
            Connection c, String archiveId, String ownerUuid, String fallbackName) throws Exception {
        List<JsonObject> p =
                rows(
                        c,
                        "SELECT name FROM pm_players WHERE archive_id=? AND uuid=? LIMIT 1",
                        archiveId,
                        ownerUuid);
        if (!p.isEmpty()) {
            String found = optStr(p.get(0), "name").trim();
            if (!found.isEmpty()) return found;
        }
        // A name observed on a different server or archived identity cannot identify this host.
        return cleanText(
                fallbackName == null || fallbackName.isBlank()
                        ? ownerUuid.substring(0, 8)
                        : fallbackName,
                1,
                32,
                false,
                "旅人名称");
    }

    private static JsonObject archiveJson(JsonObject row) {
        String status = optStr(row, "status");
        return obj(
                "id", optStr(row, "id"),
                "name", optStr(row, "name"),
                "version", optStr(row, "version"),
                "startedOn", optStr(row, "startedOn"),
                "endedAt", row.has("endedAt") && !row.get("endedAt").isJsonNull() ? optLong(row, "endedAt") : null,
                "status", status,
                "readOnly", !"active".equals(status),
                "landmarkCount", optInt(row, "landmarkCount"));
    }

    private static JsonObject landmarkCardJson(JsonObject row, boolean archivedReadOnly) {
        String sha = optStr(row, "photo_sha256");
        boolean hasPhoto = !sha.isEmpty();
        return obj(
                "id", optStr(row, "id"),
                "deskId", optStr(row, "desk_id"),
                "archiveId", optStr(row, "archive_id"),
                "archiveName", optStr(row, "archive_name"),
                "archiveVersion", optStr(row, "archive_version"),
                "ownerUuid", optStr(row, "owner_uuid"),
                "ownerName", optStr(row, "owner_name"),
                "title", optStr(row, "title"),
                "message", optStr(row, "message"),
                "sign", optStr(row, "waystone_sign"),
                "stamp", optStr(row, "stamp"),
                "dimension", optStr(row, "dimension"),
                "x", optInt(row, "pos_x"),
                "y", optInt(row, "pos_y"),
                "z", optInt(row, "pos_z"),
                "notesCount", optInt(row, row.has("public_count") ? "public_count" : "notes_count"),
                "photoSha256", hasPhoto ? sha : null,
                "photoMime", hasPhoto ? optStr(row, "photo_mime") : null,
                "photoUpdatedAt", hasPhoto ? optLong(row, "photo_updated_at") : 0L,
                "photoReachable",
                        hasPhoto ? (archivedReadOnly ? "archive_cached" : "live") : "none",
                "readOnly", archivedReadOnly,
                "createdAt", optLong(row, "created_at"),
                "updatedAt", optLong(row, "updated_at"));
    }

    private static JsonObject commentJson(JsonObject row) {
        String authorUuid = optStr(row, "author_uuid");
        return obj(
                "id", optStr(row, "id"),
                "authorUuid", authorUuid.isEmpty() ? null : authorUuid,
                "authorName", optStr(row, "author_name"),
                "body", optStr(row, "body"),
                "createdAt", optLong(row, "created_at"));
    }

    private static JsonObject quotaJson(Connection c, String instanceId, String archiveId, UUID player)
            throws Exception {
        if (archiveId == null || archiveId.isBlank()) {
            return obj("used", 0, "limit", DEFAULT_MAX_PER_PLAYER, "readOnly", true);
        }
        int limit = maxPerPlayer(c, instanceId, archiveId);
        List<JsonObject> cnt =
                rows(
                        c,
                        "SELECT COUNT(*) n FROM ph_landmarks"
                                + " WHERE instance_id=? AND archive_id=? AND owner_uuid=? AND status='active'",
                        instanceId,
                        archiveId,
                        player.toString());
        int used = cnt.isEmpty() ? 0 : optInt(cnt.get(0), "n");
        return obj("used", used, "limit", limit, "readOnly", false);
    }

    /**
     * Player-facing strictly read-only RPC under {@code playerhub.landmarks}.
     *
     * <p>Supported actions: {@code archives}, {@code list}, {@code featured}, {@code detail}, {@code
     * comments}. No mutation or teleport is ever permitted here.
     */
    public JsonObject player(String instanceId, UUID viewer, String action, JsonObject payload)
            throws Exception {
        String inst = id(instanceId);
        JsonObject p = payload == null ? new JsonObject() : payload;
        return switch (action) {
            case "archives" -> playerArchives(inst, viewer);
            case "list" -> playerList(inst, viewer, p);
            case "featured" -> playerFeatured(inst, viewer, p);
            case "detail" -> playerDetail(inst, p);
            case "comments" -> playerComments(inst, p);
            default -> throw new IllegalArgumentException("不支持的地标查询操作");
        };
    }

    private JsonObject playerArchives(String instanceId, UUID viewer) throws Exception {
        try (Connection c = store.open()) {
            String activeId = resolveActiveArchive(c, instanceId);
            List<JsonObject> archRows =
                    rows(
                            c,
                            "SELECT a.id,a.name,a.version,CAST(a.start_date AS CHAR) startedOn,"
                                    + "a.end_at endedAt,a.status,"
                                    + "(SELECT COUNT(*) FROM ph_landmarks l"
                                    + " WHERE l.instance_id=a.instance_id AND l.archive_id=a.id"
                                    + " AND l.status='active' AND l.hidden=FALSE"
                                    + PUBLIC_OWNER
                                    + ") landmarkCount"
                                    + " FROM pm_archives a"
                                    + " WHERE a.instance_id=? AND a.status IN ('active','archived')"
                                    + " ORDER BY (a.status='active') DESC,a.created_at DESC,a.id DESC"
                                    + " LIMIT 64",
                            instanceId);
            JsonArray archives = new JsonArray();
            for (JsonObject r : archRows) archives.add(archiveJson(r));
            return stamp(
                    obj(
                            "activeArchiveId", activeId,
                            "archives", archives,
                            "quota", quotaJson(c, instanceId, activeId, viewer)));
        }
    }

    private JsonObject playerList(String instanceId, UUID viewer, JsonObject p) throws Exception {
        int page = (int) number(p, "page", 0, 0, 10000);
        int pageSize = (int) number(p, "pageSize", 10, 1, 50);
        String sort = p.has("sort") && !p.get("sort").isJsonNull() ? p.get("sort").getAsString() : "updated";
        if (!Set.of("updated", "notes", "created").contains(sort)) {
            throw new IllegalArgumentException("排序方式无效");
        }
        String q =
                p.has("q") && !p.get("q").isJsonNull()
                        ? cleanText(p.get("q").getAsString(), 0, MAX_SEARCH_CP, false, "搜索词")
                        : "";
        String dimension =
                p.has("dimension") && !p.get("dimension").isJsonNull() && !p.get("dimension").getAsString().isBlank()
                        ? cleanDimension(p.get("dimension").getAsString())
                        : "";
        String reqArchive =
                p.has("archiveId") && !p.get("archiveId").isJsonNull() && !p.get("archiveId").getAsString().isBlank()
                        ? uuid(p.get("archiveId").getAsString())
                        : null;

        try (Connection c = store.open()) {
            String activeId = resolveActiveArchive(c, instanceId);
            JsonObject targetArchive = null;
            if (reqArchive != null) {
                List<JsonObject> found =
                        rows(
                                c,
                                "SELECT a.id,a.name,a.version,CAST(a.start_date AS CHAR) startedOn,"
                                        + "a.end_at endedAt,a.status,"
                                        + "(SELECT COUNT(*) FROM ph_landmarks l"
                                        + " WHERE l.instance_id=a.instance_id AND l.archive_id=a.id"
                                        + " AND l.status='active' AND l.hidden=FALSE"
                                        + PUBLIC_OWNER
                                        + ") landmarkCount"
                                        + " FROM pm_archives a"
                                        + " WHERE a.id=? AND a.instance_id=? AND a.status IN ('active','archived')",
                                reqArchive,
                                instanceId);
                if (found.isEmpty()) throw new IllegalArgumentException("周目档案不存在或不可见");
                targetArchive = found.get(0);
            } else if (activeId != null) {
                List<JsonObject> found =
                        rows(
                                c,
                                "SELECT a.id,a.name,a.version,CAST(a.start_date AS CHAR) startedOn,"
                                        + "a.end_at endedAt,a.status,"
                                        + "(SELECT COUNT(*) FROM ph_landmarks l"
                                        + " WHERE l.instance_id=a.instance_id AND l.archive_id=a.id"
                                        + " AND l.status='active' AND l.hidden=FALSE"
                                        + PUBLIC_OWNER
                                        + ") landmarkCount"
                                        + " FROM pm_archives a WHERE a.id=? AND a.instance_id=?",
                                activeId,
                                instanceId);
                if (!found.isEmpty()) targetArchive = found.get(0);
            } else {
                List<JsonObject> latest =
                        rows(
                                c,
                                "SELECT a.id,a.name,a.version,CAST(a.start_date AS CHAR) startedOn,"
                                        + "a.end_at endedAt,a.status,"
                                        + "(SELECT COUNT(*) FROM ph_landmarks l"
                                        + " WHERE l.instance_id=a.instance_id AND l.archive_id=a.id"
                                        + " AND l.status='active' AND l.hidden=FALSE"
                                        + PUBLIC_OWNER
                                        + ") landmarkCount"
                                        + " FROM pm_archives a"
                                        + " WHERE a.instance_id=? AND a.status='archived'"
                                        + " ORDER BY a.created_at DESC,a.id DESC LIMIT 1",
                                instanceId);
                if (!latest.isEmpty()) targetArchive = latest.get(0);
            }

            if (targetArchive == null) {
                return stamp(
                        obj(
                                "archive", null,
                                "readOnly", true,
                                "page", page,
                                "pageSize", pageSize,
                                "total", 0,
                                "hasMore", false,
                                "dimensions", new JsonArray(),
                                "items", new JsonArray(),
                                "quota", quotaJson(c, instanceId, activeId, viewer)));
            }

            String archiveId = optStr(targetArchive, "id");
            boolean readOnly = !"active".equals(optStr(targetArchive, "status"));

            // Distinct available dimensions in this archive for filter pills
            List<JsonObject> dimRows =
                    rows(
                            c,
                            "SELECT DISTINCT dimension FROM ph_landmarks l"
                                    + " WHERE instance_id=? AND archive_id=? AND status='active' AND hidden=FALSE"
                                    + PUBLIC_OWNER
                                    + " ORDER BY dimension ASC",
                            instanceId,
                            archiveId);
            JsonArray dimensions = new JsonArray();
            for (JsonObject d : dimRows) dimensions.add(optStr(d, "dimension"));

            StringBuilder where =
                    new StringBuilder(
                            " WHERE l.instance_id=? AND l.archive_id=? AND l.status='active' AND l.hidden=FALSE"
                                    + PUBLIC_OWNER);
            List<Object> params = new ArrayList<>();
            params.add(instanceId);
            params.add(archiveId);
            if (!dimension.isEmpty()) {
                where.append(" AND l.dimension=?");
                params.add(dimension);
            }
            if (!q.isEmpty()) {
                String like = "%" + escapeLike(q.toLowerCase(Locale.ROOT)) + "%";
                where.append(
                        " AND (LOWER(l.title) LIKE ? ESCAPE '\\\\'"
                                + " OR LOWER(l.owner_name) LIKE ? ESCAPE '\\\\'"
                                + " OR LOWER(l.waystone_sign) LIKE ? ESCAPE '\\\\'"
                                + " OR LOWER(l.message) LIKE ? ESCAPE '\\\\')");
                params.add(like);
                params.add(like);
                params.add(like);
                params.add(like);
            }

            List<JsonObject> countRow =
                    rows(
                            c,
                            "SELECT COUNT(*) n FROM ph_landmarks l" + where,
                            params.toArray());
            int total = countRow.isEmpty() ? 0 : optInt(countRow.get(0), "n");

            String orderBy =
                    switch (sort) {
                        case "notes" -> " ORDER BY public_count DESC,l.updated_at DESC,l.id ASC";
                        case "created" -> " ORDER BY l.created_at DESC,l.id ASC";
                        default -> " ORDER BY l.updated_at DESC,l.created_at DESC,l.id ASC";
                    };
            List<Object> pageParams = new ArrayList<>(params);
            pageParams.add(pageSize);
            pageParams.add(page * pageSize);

            List<JsonObject> itemRows =
                    rows(
                            c,
                            "SELECT l.*,a.name archive_name,a.version archive_version"
                                    + PUBLIC_COUNT
                                    + " FROM ph_landmarks l"
                                    + " JOIN pm_archives a ON a.id=l.archive_id AND a.instance_id=l.instance_id"
                                    + where
                                    + orderBy
                                    + " LIMIT ? OFFSET ?",
                            pageParams.toArray());
            JsonArray items = new JsonArray();
            for (JsonObject r : itemRows) items.add(landmarkCardJson(r, readOnly));

            return stamp(
                    obj(
                            "archive", archiveJson(targetArchive),
                            "readOnly", readOnly,
                            "page", page,
                            "pageSize", pageSize,
                            "total", total,
                            "hasMore", (long) (page + 1) * pageSize < total,
                            "dimensions", dimensions,
                            "items", items,
                            "quota", quotaJson(c, instanceId, activeId, viewer)));
        }
    }

    private JsonObject playerFeatured(String instanceId, UUID viewer, JsonObject p) throws Exception {
        String dayKey = LocalDate.now(clock.withZone(ZONE)).toString();
        try (Connection c = store.open()) {
            String activeId = resolveActiveArchive(c, instanceId);
            if (activeId == null) {
                return stamp(obj("dayKey", dayKey, "landmark", null, "totalActive", 0));
            }
            String scope =
                    " FROM ph_landmarks l JOIN pm_archives a ON a.id=l.archive_id AND a.instance_id=l.instance_id"
                            + " WHERE l.instance_id=? AND l.archive_id=? AND a.status='active'"
                            + " AND l.status='active' AND l.hidden=FALSE"
                            + PUBLIC_OWNER;
            String who = viewer.toString();
            var counts =
                    rows(
                                    c,
                                    "SELECT COUNT(*) n,SUM(l.owner_uuid<>?) others" + scope,
                                    who,
                                    instanceId,
                                    activeId)
                            .get(0);
            int total = optInt(counts, "n"), others = optInt(counts, "others");
            if (total == 0) return stamp(obj("dayKey", dayKey, "landmark", null, "totalActive", 0));
            // Select one card by stable rank across the entire volume without loading an arbitrary
            // prefix.
            int index =
                    deterministicIndex(
                            instanceId + "|" + activeId + "|" + dayKey,
                            others > 0 ? others : total);
            var selected =
                    rows(
                            c,
                            "SELECT l.*,a.name archive_name,a.version archive_version"
                                    + PUBLIC_COUNT
                                    + scope
                                    + " AND (?=0 OR l.owner_uuid<>?) ORDER BY l.id ASC LIMIT 1 OFFSET ?",
                            instanceId,
                            activeId,
                            others,
                            who,
                            index);
            // Return the public position in default list order, including the viewer's own
            // landmarks. A title search would need extra round trips and is ambiguous.
            if (selected.isEmpty())
                return stamp(obj("dayKey", dayKey, "landmark", null, "totalActive", 0));
            var card = selected.get(0);
            long updated = optLong(card, "updated_at"), created = optLong(card, "created_at");
            var before =
                    rows(
                                    c,
                                    "SELECT COUNT(*) n"
                                            + scope
                                            + " AND (l.updated_at>? OR (l.updated_at=? AND (l.created_at>? OR (l.created_at=? AND l.id<?))))",
                                    instanceId,
                                    activeId,
                                    updated,
                                    updated,
                                    created,
                                    created,
                                    optStr(card, "id"))
                            .get(0);
            return stamp(
                    obj(
                            "dayKey",
                            dayKey,
                            "landmark",
                            landmarkCardJson(card, false),
                            "listOffset",
                            optInt(before, "n"),
                            "totalActive",
                            total));
        }
    }

    private JsonObject playerDetail(String instanceId, JsonObject p) throws Exception {
        String landmarkId = uuid(text(p, "landmarkId", 36));
        int commentPageSize = (int) number(p, "commentPageSize", 10, 1, 50);
        try (Connection c = store.open()) {
            List<JsonObject> list =
                    rows(
                            c,
                            "SELECT l.*,a.name archive_name,a.version archive_version,a.status archive_status"
                                    + PUBLIC_COUNT
                                    + " FROM ph_landmarks l"
                                    + " JOIN pm_archives a ON a.id=l.archive_id AND a.instance_id=l.instance_id"
                                    + " WHERE l.id=? AND l.instance_id=? AND l.status='active'"
                                    + " AND l.hidden=FALSE AND a.status IN ('active','archived')"
                                    + PUBLIC_OWNER,
                            landmarkId,
                            instanceId);
            if (list.isEmpty()) throw new IllegalArgumentException("地标不存在或不可见");
            JsonObject row = list.get(0);
            boolean readOnly = !"active".equals(optStr(row, "archive_status"));
            JsonObject comments = loadCommentsPage(c, landmarkId, 0, commentPageSize);
            return stamp(
                    obj(
                            "landmark", landmarkCardJson(row, readOnly),
                            "comments", comments));
        }
    }

    private JsonObject playerComments(String instanceId, JsonObject p) throws Exception {
        String landmarkId = uuid(text(p, "landmarkId", 36));
        int page = (int) number(p, "page", 0, 0, 10000);
        int pageSize = (int) number(p, "pageSize", 10, 1, 50);
        try (Connection c = store.open()) {
            List<JsonObject> visible =
                    rows(
                            c,
                            "SELECT l.id,a.status archive_status FROM ph_landmarks l"
                                    + " JOIN pm_archives a ON a.id=l.archive_id AND a.instance_id=l.instance_id"
                                    + " WHERE l.id=? AND l.instance_id=? AND l.status='active'"
                                    + " AND l.hidden=FALSE AND a.status IN ('active','archived')"
                                    + PUBLIC_OWNER,
                            landmarkId,
                            instanceId);
            if (visible.isEmpty()) throw new IllegalArgumentException("地标不存在或不可见");
            JsonObject pageObj = loadCommentsPage(c, landmarkId, page, pageSize);
            pageObj.addProperty("landmarkId", landmarkId);
            pageObj.addProperty("readOnly", !"active".equals(optStr(visible.get(0), "archive_status")));
            return stamp(pageObj);
        }
    }

    private static JsonObject loadCommentsPage(Connection c, String landmarkId, int page, int pageSize)
            throws Exception {
        List<JsonObject> cnt =
                rows(
                        c,
                        "SELECT COUNT(*) n FROM ph_landmark_comments n WHERE landmark_id=?"
                                + PUBLIC_NOTE,
                        landmarkId);
        int total = cnt.isEmpty() ? 0 : optInt(cnt.get(0), "n");
        List<JsonObject> rows =
                rows(
                        c,
                        "SELECT id,author_uuid,author_name,body,created_at"
                                + " FROM ph_landmark_comments n"
                                + " WHERE landmark_id=?"
                                + PUBLIC_NOTE
                                + " ORDER BY created_at DESC,sort_order DESC,id DESC"
                                + " LIMIT ? OFFSET ?",
                        landmarkId,
                        pageSize,
                        page * pageSize);
        JsonArray items = new JsonArray();
        for (JsonObject r : rows) items.add(commentJson(r));
        return obj(
                "page", page,
                "pageSize", pageSize,
                "total", total,
                "hasMore", (long) (page + 1) * pageSize < total,
                "items", items);
    }

    /**
     * Trusted-server-only write &amp; sync RPC under {@code playerhub.landmarksServer}.
     *
     * <p>Authenticated by the Manager bridge bearer token for {@code instanceId}; never reachable
     * from client packets directly.
     */
    public JsonObject server(String instanceId, String action, JsonObject payload) throws Exception {
        String inst = id(instanceId);
        JsonObject p = payload == null ? new JsonObject() : payload;
        return switch (action) {
            case "ownerDesks" -> serverOwnerDesks(inst, p);
            case "register" -> serverRegister(inst, p);
            case "withdraw" -> serverWithdraw(inst, p);
            case "deskRemoved" -> serverDeskRemoved(inst, p);
            case "syncComments" -> serverSyncComments(inst, p);
            case "updatePhoto" -> serverUpdatePhoto(inst, p);
            case "authorizePhoto" -> serverAuthorizePhoto(inst, p);
            default -> throw new IllegalArgumentException("不支持的服务端地标操作");
        };
    }

    private JsonObject serverOwnerDesks(String instanceId, JsonObject p) throws Exception {
        String ownerUuid = uuid(text(p, "ownerUuid", 36));
        try (Connection c = store.open()) {
            String activeId = resolveActiveArchive(c, instanceId);
            if (activeId == null) {
                return stamp(
                        obj(
                                "activeArchiveId", null,
                                "readOnly", true,
                                "used", 0,
                                "limit", DEFAULT_MAX_PER_PLAYER,
                                "desks", new JsonArray()));
            }
            int limit = maxPerPlayer(c, instanceId, activeId);
            List<JsonObject> list =
                    rows(
                            c,
                            "SELECT l.*,a.name archive_name,a.version archive_version"
                                    + " FROM ph_landmarks l"
                                    + " JOIN pm_archives a ON a.id=l.archive_id AND a.instance_id=l.instance_id"
                                    + " WHERE l.instance_id=? AND l.archive_id=? AND l.owner_uuid=? AND l.status='active'"
                                    + " ORDER BY l.updated_at DESC,l.id ASC",
                            instanceId,
                            activeId,
                            ownerUuid);
            JsonArray desks = new JsonArray();
            for (JsonObject r : list) {
                JsonObject card = landmarkCardJson(r, false);
                card.addProperty("hidden", truth(r, "hidden"));
                desks.add(card);
            }
            return stamp(
                    obj(
                            "activeArchiveId", activeId,
                            "readOnly", false,
                            "used", list.size(),
                            "limit", limit,
                            "desks", desks));
        }
    }

    private JsonObject serverRegister(String instanceId, JsonObject p) throws Exception {
        String deskId = cleanDeskId(text(p, "deskId", 64));
        String ownerUuid = uuid(text(p, "ownerUuid", 36));
        String ownerNameInput = p.has("ownerName") && !p.get("ownerName").isJsonNull() ? p.get("ownerName").getAsString() : "";
        String title = cleanText(text(p, "title", 96), 1, MAX_TITLE_CP, false, "地标名");
        String message = cleanText(text(p, "message", 260), 1, MAX_MESSAGE_CP, true, "邀约寄语");
        String sign =
                p.has("sign") && !p.get("sign").isJsonNull()
                        ? cleanText(p.get("sign").getAsString(), 0, MAX_SIGN_CP, false, "传石路标")
                        : "";
        String stampName = cleanStamp(p.has("stamp") && !p.get("stamp").isJsonNull() ? p.get("stamp").getAsString() : "snow");
        String dimension = cleanDimension(text(p, "dimension", 128));
        int x = (int) number(p, "x", 0, -30_000_000, 30_000_000);
        int y = (int) number(p, "y", 64, -2048, 4096);
        int z = (int) number(p, "z", 0, -30_000_000, 30_000_000);
        String requestedArchive =
                p.has("archiveId") && !p.get("archiveId").isJsonNull() ? p.get("archiveId").getAsString() : null;
        long now = clock.millis();
        PhotoMeta photo = parsePhotoMeta(p, now);
        boolean hasCommentsPayload = p.has("comments") && p.get("comments").isJsonArray();
        List<CommentInput> parsedComments = hasCommentsPayload ? parseComments(p.getAsJsonArray("comments")) : List.of();
        Integer explicitNotesCount =
                p.has("notesCount") && !p.get("notesCount").isJsonNull()
                        ? (int) number(p, "notesCount", 0, 0, 1_000_000)
                        : null;

        JsonObject result =
                transaction(
                        c -> {
                            String activeArchiveId =
                                    resolveActiveArchiveForWrite(c, instanceId, requestedArchive);
                            int limit = maxPerPlayer(c, instanceId, activeArchiveId);
                            // Lock all rows for this owner in this archive to enforce cap
                            // atomically
                            List<JsonObject> ownerRows =
                                    rows(
                                            c,
                                            "SELECT id,desk_id,status FROM ph_landmarks"
                                                    + " WHERE instance_id=? AND archive_id=? AND owner_uuid=? FOR UPDATE",
                                            instanceId,
                                            activeArchiveId,
                                            ownerUuid);
                            int activeCount = 0;
                            for (JsonObject r : ownerRows) {
                                if ("active".equals(optStr(r, "status"))) activeCount++;
                            }

                            List<JsonObject> existingRows =
                                    rows(
                                            c,
                                            "SELECT id,owner_uuid,status,notes_count,created_at FROM ph_landmarks"
                                                    + " WHERE instance_id=? AND archive_id=? AND desk_id=? FOR UPDATE",
                                            instanceId,
                                            activeArchiveId,
                                            deskId);

                            String resolvedOwnerName =
                                    resolveOwnerName(c, activeArchiveId, ownerUuid, ownerNameInput);
                            String landmarkId;
                            boolean isUpdateExistingActive = false;
                            int nextNotesCount;
                            if (!existingRows.isEmpty()) {
                                JsonObject existing = existingRows.get(0);
                                if ("removed".equals(optStr(existing, "status")))
                                    throw new IllegalStateException("来客台已拆除");
                                String existingOwner = optStr(existing, "owner_uuid");
                                if (!existingOwner.equals(ownerUuid)) {
                                    throw new SecurityException("该来客台已被其他旅人登记，无法越权修改");
                                }
                                landmarkId = optStr(existing, "id");
                                isUpdateExistingActive =
                                        "active".equals(optStr(existing, "status"));
                                if (!isUpdateExistingActive && activeCount >= limit) {
                                    throw new IllegalStateException(
                                            "本档最多可登记 " + limit + " 处地标，请先撤下一处再登记");
                                }
                                nextNotesCount =
                                        explicitNotesCount != null
                                                ? explicitNotesCount
                                                : hasCommentsPayload
                                                        ? parsedComments.size()
                                                        : optInt(existing, "notes_count");
                                update(
                                        c,
                                        "UPDATE ph_landmarks SET"
                                                + " owner_name=?,title=?,message=?,waystone_sign=?,stamp=?,"
                                                + " dimension=?,pos_x=?,pos_y=?,pos_z=?,"
                                                + " photo_sha256=?,photo_mime=?,photo_updated_at=?,"
                                                + " status='active',withdrawn_at=NULL,notes_count=?,updated_at=?"
                                                + " WHERE id=?",
                                        resolvedOwnerName,
                                        title,
                                        message,
                                        sign,
                                        stampName,
                                        dimension,
                                        x,
                                        y,
                                        z,
                                        photo.sha256(),
                                        photo.mime(),
                                        photo.updatedAt(),
                                        nextNotesCount,
                                        now,
                                        landmarkId);
                                if (!isUpdateExistingActive) activeCount++;
                            } else {
                                if (activeCount >= limit) {
                                    throw new IllegalStateException(
                                            "本档最多可登记 " + limit + " 处地标，请先撤下一处再登记");
                                }
                                landmarkId = UUID.randomUUID().toString();
                                nextNotesCount =
                                        explicitNotesCount != null
                                                ? explicitNotesCount
                                                : parsedComments.size();
                                update(
                                        c,
                                        "INSERT INTO ph_landmarks("
                                                + "id,instance_id,archive_id,desk_id,owner_uuid,owner_name,"
                                                + "title,message,waystone_sign,stamp,dimension,pos_x,pos_y,pos_z,"
                                                + "photo_sha256,photo_mime,photo_updated_at,status,hidden,"
                                                + "notes_count,created_at,updated_at)"
                                                + " VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,'active',FALSE,?,?,?)",
                                        landmarkId,
                                        instanceId,
                                        activeArchiveId,
                                        deskId,
                                        ownerUuid,
                                        resolvedOwnerName,
                                        title,
                                        message,
                                        sign,
                                        stampName,
                                        dimension,
                                        x,
                                        y,
                                        z,
                                        photo.sha256(),
                                        photo.mime(),
                                        photo.updatedAt(),
                                        nextNotesCount,
                                        now,
                                        now);
                                activeCount++;
                            }

                            if (hasCommentsPayload) {
                                replaceComments(
                                        c,
                                        landmarkId,
                                        instanceId,
                                        activeArchiveId,
                                        ownerUuid,
                                        parsedComments);
                            }

                            List<JsonObject> savedRows =
                                    rows(
                                            c,
                                            "SELECT l.*,a.name archive_name,a.version archive_version"
                                                    + " FROM ph_landmarks l"
                                                    + " JOIN pm_archives a ON a.id=l.archive_id AND a.instance_id=l.instance_id"
                                                    + " WHERE l.id=?",
                                            landmarkId);
                            JsonObject saved = savedRows.get(0);
                            return obj(
                                    "updated", isUpdateExistingActive,
                                    "landmark", landmarkCardJson(saved, false),
                                    "quota",
                                            obj(
                                                    "used",
                                                    activeCount,
                                                    "limit",
                                                    limit,
                                                    "readOnly",
                                                    false));
                        });
        changed();
        return stamp(result);
    }

    private JsonObject serverWithdraw(String instanceId, JsonObject p) throws Exception {
        String deskId = cleanDeskId(text(p, "deskId", 64));
        String ownerUuid = uuid(text(p, "ownerUuid", 36));
        String requestedArchive =
                p.has("archiveId") && !p.get("archiveId").isJsonNull() ? p.get("archiveId").getAsString() : null;
        long now = clock.millis();

        JsonObject result =
                transaction(
                        c -> {
                            String activeArchiveId = resolveActiveArchiveForWrite(c, instanceId, requestedArchive);
                            int limit = maxPerPlayer(c, instanceId, activeArchiveId);
                            List<JsonObject> rows =
                                    rows(
                                            c,
                                            "SELECT id,owner_uuid,status FROM ph_landmarks"
                                                    + " WHERE instance_id=? AND archive_id=? AND desk_id=? FOR UPDATE",
                                            instanceId,
                                            activeArchiveId,
                                            deskId);
                            boolean withdrawnNow = false;
                            if (!rows.isEmpty()) {
                                JsonObject existing = rows.get(0);
                                if (!ownerUuid.equals(optStr(existing, "owner_uuid"))) {
                                    throw new SecurityException("只有来客台主人可以撤下该地标");
                                }
                                if ("active".equals(optStr(existing, "status"))) {
                                    update(
                                            c,
                                            "UPDATE ph_landmarks SET status='withdrawn',"
                                                    + " photo_sha256=NULL,photo_mime=NULL,photo_updated_at=0,"
                                                    + " withdrawn_at=?,updated_at=? WHERE id=?",
                                            now,
                                            now,
                                            optStr(existing, "id"));
                                    withdrawnNow = true;
                                }
                            }
                            List<JsonObject> cnt =
                                    rows(
                                            c,
                                            "SELECT COUNT(*) n FROM ph_landmarks"
                                                    + " WHERE instance_id=? AND archive_id=? AND owner_uuid=? AND status='active'",
                                            instanceId,
                                            activeArchiveId,
                                            ownerUuid);
                            int used = cnt.isEmpty() ? 0 : optInt(cnt.get(0), "n");
                            return obj(
                                    "withdrawn", withdrawnNow,
                                    "deskId", deskId,
                                    "quota", obj("used", used, "limit", limit, "readOnly", false));
                        });
        if (truth(result, "withdrawn")) changed();
        return stamp(result);
    }

    private JsonObject serverDeskRemoved(String instanceId, JsonObject p) throws Exception {
        String deskId = cleanDeskId(text(p, "deskId", 64));
        String requestedArchive =
                p.has("archiveId") && !p.get("archiveId").isJsonNull() ? p.get("archiveId").getAsString() : null;
        long now = clock.millis();

        JsonObject result =
                transaction(
                        c -> {
                            String activeArchiveId = resolveActiveArchiveForWrite(c, instanceId, requestedArchive);
                            List<JsonObject> existing =
                                    rows(
                                            c,
                                            "SELECT id,status FROM ph_landmarks"
                                                    + " WHERE instance_id=? AND archive_id=? AND desk_id=? FOR UPDATE",
                                            instanceId,
                                            activeArchiveId,
                                            deskId);
                            boolean changedRow = false;
                            if (!existing.isEmpty() && !"removed".equals(optStr(existing.get(0), "status"))) {
                                update(
                                        c,
                                        "UPDATE ph_landmarks SET status='removed',"
                                                + " photo_sha256=NULL,photo_mime=NULL,photo_updated_at=0,"
                                                + " withdrawn_at=COALESCE(withdrawn_at,?),updated_at=? WHERE id=?",
                                        now,
                                        now,
                                        optStr(existing.get(0), "id"));
                                changedRow = true;
                            }
                            return obj("removed", changedRow, "deskId", deskId);
                        });
        if (truth(result, "removed")) changed();
        return stamp(result);
    }

    private JsonObject serverSyncComments(String instanceId, JsonObject p) throws Exception {
        String deskId = cleanDeskId(text(p, "deskId", 64));
        String requestedArchive =
                p.has("archiveId") && !p.get("archiveId").isJsonNull() ? p.get("archiveId").getAsString() : null;
        int notesCount = (int) number(p, "notesCount", 0, 0, 1_000_000);
        boolean hasComments = p.has("comments") && p.get("comments").isJsonArray();
        List<CommentInput> comments = hasComments ? parseComments(p.getAsJsonArray("comments")) : List.of();
        long now = clock.millis();

        JsonObject result =
                transaction(
                        c -> {
                            String activeArchiveId = resolveActiveArchiveForWrite(c, instanceId, requestedArchive);
                            List<JsonObject> existing =
                                    rows(
                                            c,
                                            "SELECT id,owner_uuid,status FROM ph_landmarks"
                                                    + " WHERE instance_id=? AND archive_id=? AND desk_id=? FOR UPDATE",
                                            instanceId,
                                            activeArchiveId,
                                            deskId);
                            if (existing.isEmpty() || !"active".equals(optStr(existing.get(0), "status"))) {
                                // Unregistered or withdrawn desk: never fabricate a landmark entry
                                return obj("synced", false, "registered", false, "deskId", deskId);
                            }
                            String landmarkId = optStr(existing.get(0), "id");
                            String ownerUuid = optStr(existing.get(0), "owner_uuid");
                            if (hasComments) {
                                replaceComments(c, landmarkId, instanceId, activeArchiveId, ownerUuid, comments);
                            }
                            update(
                                    c,
                                    "UPDATE ph_landmarks SET notes_count=?,updated_at=? WHERE id=?",
                                    Math.max(notesCount, hasComments ? comments.size() : 0),
                                    now,
                                    landmarkId);
                            return obj(
                                    "synced", true,
                                    "registered", true,
                                    "landmarkId", landmarkId,
                                    "notesCount", Math.max(notesCount, hasComments ? comments.size() : 0));
                        });
        if (truth(result, "synced")) changed();
        return stamp(result);
    }

    private JsonObject serverUpdatePhoto(String instanceId, JsonObject p) throws Exception {
        String deskId = cleanDeskId(text(p, "deskId", 64));
        String ownerUuid = uuid(text(p, "ownerUuid", 36));
        String requestedArchive =
                p.has("archiveId") && !p.get("archiveId").isJsonNull() ? p.get("archiveId").getAsString() : null;
        long now = clock.millis();
        PhotoMeta photo = parsePhotoMeta(p, now);

        JsonObject result =
                transaction(
                        c -> {
                            String activeArchiveId =
                                    resolveActiveArchiveForWrite(c, instanceId, requestedArchive);
                            List<JsonObject> existing =
                                    rows(
                                            c,
                                            "SELECT id,owner_uuid,status,photo_sha256,photo_updated_at FROM ph_landmarks"
                                                    + " WHERE instance_id=? AND archive_id=? AND desk_id=? FOR UPDATE",
                                            instanceId,
                                            activeArchiveId,
                                            deskId);
                            if (existing.isEmpty()
                                    || !"active".equals(optStr(existing.get(0), "status"))) {
                                // Never publish photo metadata for an unregistered/withdrawn desk
                                return obj("updated", false, "registered", false, "deskId", deskId);
                            }
                            if (!ownerUuid.equals(optStr(existing.get(0), "owner_uuid"))) {
                                throw new SecurityException("只有来客台主人可以更新该地标照片");
                            }
                            // Binding a new photograph must not opt a text-only public entry into
                            // sharing.
                            // Only an explicit publish/edit may enable attachment for a desk.
                            JsonObject registered = existing.get(0);
                            if (optStr(registered, "photo_sha256").isBlank()
                                    || photo.sha256() == null
                                    || photo.sha256().isBlank()
                                    || optLong(registered, "photo_updated_at")
                                            > photo.updatedAt()) {
                                return obj("updated", false, "registered", true, "deskId", deskId);
                            }
                            String landmarkId = optStr(existing.get(0), "id");
                            update(
                                    c,
                                    "UPDATE ph_landmarks SET photo_sha256=?,photo_mime=?,photo_updated_at=?,updated_at=?"
                                            + " WHERE id=?",
                                    photo.sha256(),
                                    photo.mime(),
                                    photo.updatedAt(),
                                    now,
                                    landmarkId);
                            return obj(
                                    "updated",
                                    true,
                                    "registered",
                                    true,
                                    "landmarkId",
                                    landmarkId,
                                    "photoSha256",
                                    photo.sha256());
                        });
        if (truth(result, "updated")) changed();
        return stamp(result);
    }

    /**
     * Authoritative server-side photo read authorization for {@code Doorstep-Guestbook}.
     *
     * <p>Never trust raw client arguments to serve photos. This checks that the target landmark
     * belongs to this instance, sits in a public active or archived volume, is {@code active} and
     * not hidden, and matches {@code expectedSha256} exactly.
     */
    private JsonObject serverAuthorizePhoto(String instanceId, JsonObject p) throws Exception {
        String archiveId = uuid(text(p, "archiveId", 36));
        String landmarkId = uuid(text(p, "landmarkId", 36));
        String sha = text(p, "expectedSha256", 64).trim().toLowerCase(Locale.ROOT);
        if (!sha.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("照片哈希格式无效");
        }
        try (Connection c = store.open()) {
            List<JsonObject> rows =
                    rows(
                            c,
                            "SELECT l.desk_id,l.photo_sha256,l.photo_mime,a.status archive_status"
                                    + " FROM ph_landmarks l"
                                    + " JOIN pm_archives a ON a.id=l.archive_id AND a.instance_id=l.instance_id"
                                    + " WHERE l.id=? AND l.instance_id=? AND l.archive_id=?"
                                    + " AND l.status='active' AND l.hidden=FALSE"
                                    + PUBLIC_OWNER
                                    + " AND a.status IN ('active','archived')",
                            landmarkId,
                            instanceId,
                            archiveId);
            if (rows.isEmpty()) {
                return stamp(obj("authorized", false, "reason", "NOT_FOUND_OR_HIDDEN"));
            }
            JsonObject row = rows.get(0);
            String storedSha = optStr(row, "photo_sha256").toLowerCase(Locale.ROOT);
            if (storedSha.isEmpty() || !storedSha.equals(sha)) {
                return stamp(obj("authorized", false, "reason", "DIGEST_MISMATCH"));
            }
            return stamp(
                    obj(
                            "authorized", true,
                            "deskId", optStr(row, "desk_id"),
                            "archiveStatus", optStr(row, "archive_status"),
                            "photoMime", optStr(row, "photo_mime")));
        }
    }

    /** Admin HTTP entry point under {@code /api/playerhub/landmarks/*}. */
    public JsonObject admin(
            String instanceId, String method, String subPath, JsonObject payload, String actor)
            throws Exception {
        String inst = id(instanceId);
        JsonObject p = payload == null ? new JsonObject() : payload;
        if (subPath.equals("/config")) {
            if ("GET".equals(method)) return adminGetConfig(inst, p);
            if ("POST".equals(method) || "PUT".equals(method)) return adminSaveConfig(inst, p, actor);
        }
        if (subPath.equals("/list") && "GET".equals(method)) {
            return adminList(inst, p);
        }
        if (subPath.equals("/visibility") && "POST".equals(method)) {
            return adminSetVisibility(inst, p, actor);
        }
        throw new IllegalArgumentException("不支持的地标管理路由");
    }

    private JsonObject adminGetConfig(String instanceId, JsonObject p) throws Exception {
        try (Connection c = store.open()) {
            String archiveId =
                    p.has("archiveId") && !p.get("archiveId").isJsonNull() && !p.get("archiveId").getAsString().isBlank()
                            ? uuid(p.get("archiveId").getAsString())
                            : resolveActiveArchive(c, instanceId);
            if (archiveId == null) {
                return stamp(obj("archiveId", null, "maxPerPlayer", DEFAULT_MAX_PER_PLAYER));
            }
            return stamp(
                    obj(
                            "archiveId", archiveId,
                            "maxPerPlayer", maxPerPlayer(c, instanceId, archiveId)));
        }
    }

    private JsonObject adminSaveConfig(String instanceId, JsonObject p, String actor) throws Exception {
        int maxPerPlayer =
                (int) number(p, "maxPerPlayer", DEFAULT_MAX_PER_PLAYER, MIN_MAX_PER_PLAYER, MAX_MAX_PER_PLAYER);
        String reqArchive =
                p.has("archiveId") && !p.get("archiveId").isJsonNull() && !p.get("archiveId").getAsString().isBlank()
                        ? uuid(p.get("archiveId").getAsString())
                        : null;
        long now = clock.millis();
        JsonObject out =
                transaction(
                        c -> {
                            String archiveId =
                                    reqArchive != null ? reqArchive : resolveActiveArchive(c, instanceId);
                            if (archiveId == null) {
                                throw new IllegalStateException("当前实例没有可配置的周目档案");
                            }
                            List<JsonObject> arch =
                                    rows(
                                            c,
                                            "SELECT id FROM pm_archives WHERE id=? AND instance_id=?",
                                            archiveId,
                                            instanceId);
                            if (arch.isEmpty()) throw new IllegalArgumentException("周目档案不存在");
                            update(
                                    c,
                                    "INSERT INTO ph_landmark_configs(instance_id,archive_id,max_per_player,updated_by,updated_at)"
                                            + " VALUES(?,?,?,?,?)"
                                            + " ON DUPLICATE KEY UPDATE max_per_player=VALUES(max_per_player),"
                                            + " updated_by=VALUES(updated_by),updated_at=VALUES(updated_at)",
                                    instanceId,
                                    archiveId,
                                    maxPerPlayer,
                                    actor,
                                    now);
                            audit(
                                    c,
                                    actor,
                                    "LANDMARK_CONFIG_SAVE",
                                    obj(
                                            "instanceId", instanceId,
                                            "archiveId", archiveId,
                                            "maxPerPlayer", maxPerPlayer));
                            return obj("archiveId", archiveId, "maxPerPlayer", maxPerPlayer);
                        });
        changed();
        return stamp(out);
    }

    private JsonObject adminList(String instanceId, JsonObject p) throws Exception {
        int page = (int) number(p, "page", 0, 0, 10000);
        int pageSize = (int) number(p, "pageSize", 20, 1, 100);
        try (Connection c = store.open()) {
            String archiveId =
                    p.has("archiveId") && !p.get("archiveId").isJsonNull() && !p.get("archiveId").getAsString().isBlank()
                            ? uuid(p.get("archiveId").getAsString())
                            : resolveActiveArchive(c, instanceId);
            if (archiveId == null) {
                return stamp(obj("archiveId", null, "total", 0, "items", new JsonArray()));
            }
            List<JsonObject> cnt =
                    rows(
                            c,
                            "SELECT COUNT(*) n FROM ph_landmarks WHERE instance_id=? AND archive_id=?",
                            instanceId,
                            archiveId);
            int total = cnt.isEmpty() ? 0 : optInt(cnt.get(0), "n");
            List<JsonObject> list =
                    rows(
                            c,
                            "SELECT l.*,a.name archive_name,a.version archive_version,a.status archive_status"
                                    + " FROM ph_landmarks l"
                                    + " JOIN pm_archives a ON a.id=l.archive_id AND a.instance_id=l.instance_id"
                                    + " WHERE l.instance_id=? AND l.archive_id=?"
                                    + " ORDER BY l.updated_at DESC,l.id ASC LIMIT ? OFFSET ?",
                            instanceId,
                            archiveId,
                            pageSize,
                            page * pageSize);
            JsonArray items = new JsonArray();
            for (JsonObject r : list) {
                JsonObject card = landmarkCardJson(r, !"active".equals(optStr(r, "archive_status")));
                card.addProperty("status", optStr(r, "status"));
                card.addProperty("hidden", truth(r, "hidden"));
                items.add(card);
            }
            return stamp(obj("archiveId", archiveId, "total", total, "page", page, "pageSize", pageSize, "items", items));
        }
    }

    private JsonObject adminSetVisibility(String instanceId, JsonObject p, String actor) throws Exception {
        String landmarkId = uuid(text(p, "landmarkId", 36));
        boolean hidden = bool(p, "hidden", true);
        long now = clock.millis();
        JsonObject out =
                transaction(
                        c -> {
                            List<JsonObject> rows =
                                    rows(
                                            c,
                                            "SELECT id,hidden FROM ph_landmarks WHERE id=? AND instance_id=? FOR UPDATE",
                                            landmarkId,
                                            instanceId);
                            if (rows.isEmpty()) throw new IllegalArgumentException("地标不存在");
                            update(
                                    c,
                                    "UPDATE ph_landmarks SET hidden=?,hidden_by=?,hidden_at=?,updated_at=? WHERE id=?",
                                    hidden,
                                    hidden ? actor : null,
                                    hidden ? now : null,
                                    now,
                                    landmarkId);
                            audit(
                                    c,
                                    actor,
                                    hidden ? "LANDMARK_HIDE" : "LANDMARK_RESTORE",
                                    obj("instanceId", instanceId, "landmarkId", landmarkId, "hidden", hidden));
                            return obj("landmarkId", landmarkId, "hidden", hidden);
                        });
        changed();
        return stamp(out);
    }

    private record CommentInput(
            String id, String authorUuid, String authorName, String body, long createdAt, int sortOrder) {}

    private static List<CommentInput> parseComments(JsonArray raw) {
        if (raw.size() > MAX_SYNC_COMMENTS) {
            throw new IllegalArgumentException("单次同步留言数超过上限 " + MAX_SYNC_COMMENTS);
        }
        List<CommentInput> out = new ArrayList<>(raw.size());
        Set<String> seenIds = new HashSet<>();
        int index = 0;
        for (JsonElement el : raw) {
            if (!el.isJsonObject()) throw new IllegalArgumentException("留言条目格式无效");
            JsonObject c = el.getAsJsonObject();
            String cid = text(c, "id", 80).trim();
            if (cid.isEmpty() || !cid.matches("[A-Za-z0-9_.:-]+")) {
                throw new IllegalArgumentException("留言编号格式无效");
            }
            if (!seenIds.add(cid)) continue;
            String authorUuid = null;
            if (c.has("authorUuid") && !c.get("authorUuid").isJsonNull() && !c.get("authorUuid").getAsString().isBlank()) {
                authorUuid = uuid(c.get("authorUuid").getAsString());
            }
            String authorName =
                    cleanText(
                            c.has("authorName") && !c.get("authorName").isJsonNull()
                                    ? c.get("authorName").getAsString()
                                    : "访客",
                            1,
                            32,
                            false,
                            "留言作者");
            String body = cleanText(text(c, "body", 600), 1, MAX_COMMENT_BODY_CP, true, "留言正文");
            long createdAt = number(c, "createdAt", 0L, 0L, Long.MAX_VALUE);
            out.add(new CommentInput(cid, authorUuid, authorName, body, createdAt, index++));
        }
        return out;
    }

    private static void replaceComments(
            Connection c,
            String landmarkId,
            String instanceId,
            String archiveId,
            String ownerUuid,
            List<CommentInput> comments)
            throws Exception {
        update(c, "DELETE FROM ph_landmark_comments WHERE landmark_id=?", landmarkId);
        for (CommentInput item : comments) {
            update(
                    c,
                    "INSERT INTO ph_landmark_comments("
                            + "landmark_id,id,instance_id,archive_id,owner_uuid,"
                            + "author_uuid,author_name,body,created_at,sort_order)"
                            + " VALUES(?,?,?,?,?,?,?,?,?,?)",
                    landmarkId,
                    item.id(),
                    instanceId,
                    archiveId,
                    ownerUuid,
                    item.authorUuid(),
                    item.authorName(),
                    item.body(),
                    item.createdAt(),
                    item.sortOrder());
        }
    }

    private static String escapeLike(String s) {
        return s.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    private static int deterministicIndex(String seed, int bound) {
        if (bound <= 1) return 0;
        try {
            byte[] digest =
                    MessageDigest.getInstance("SHA-256")
                            .digest(seed.getBytes(StandardCharsets.UTF_8));
            long v =
                    ((digest[0] & 0xFFL) << 24)
                            | ((digest[1] & 0xFFL) << 16)
                            | ((digest[2] & 0xFFL) << 8)
                            | (digest[3] & 0xFFL);
            return (int) (Math.floorMod(v, bound));
        } catch (Exception fallback) {
            return Math.floorMod(seed.hashCode(), bound);
        }
    }
}
