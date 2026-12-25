package com.pixelmc.manager.service;

import static com.pixelmc.manager.service.Wire.*;
import static com.pixelmc.manager.service.ManagerStore.*;
import com.google.gson.*;
import java.nio.charset.StandardCharsets;
import java.sql.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;

/** Manager-owned changelog. No second player directory, HTML renderer, or background poller. */
public final class PlayerHubUpdatesStore {
    public static final List<String> TABLES =
            List.of(
                    "ph_settings",
                    "ph_packs",
                    "ph_instances",
                    "ph_entries",
                    "ph_update_reads",
                    "ph_likes",
                    "ph_comments",
                    "ph_replies",
                    "ph_operations",
                    "ph_ranking_values",
                    "ph_ranking_boards",
                    "ph_ranking_published",
                    "ph_community_profiles",
                    "ph_community_notes",
                    "ph_community_supplements",
                    "ph_community_collections",
                    "ph_settlement_configs",
                    "ph_settlement_claims",
                    "ph_duo_pairs",
                    "ph_duo_invites",
                    "ph_newyear_configs",
                    "ph_newyear_claims",
                    "ph_newyear_wishes",
                    "ph_newyear_reactions",
                    "ph_landmark_configs",
                    "ph_landmarks",
                    "ph_landmark_comments",
                    "ph_ranking_starlamp_matches",
                    "ph_ranking_fish_records",
                    "ph_chronicle_nodes",
                    "ph_chronicle_first_clears",
                    "ph_chronicle_first_clear_members",
                    "ph_chronicle_completions");
    private final ManagerStore store;
    private final String epoch = UUID.randomUUID().toString();
    private final AtomicLong changes = new AtomicLong();

    public PlayerHubUpdatesStore(ManagerStore store) {
        this.store = store;
    }

    public String revision() {
        return epoch + ":" + changes.get();
    }

    public void changed() {
        changes.incrementAndGet();
    }

    private JsonObject stamp(JsonObject value) {
        value.addProperty("revision", revision());
        return value;
    }

    private <T> T transaction(ManagerStore.Work<T> action) throws Exception {
        try (Connection c = store.open()) {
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

    private void mutate(ManagerStore.Work<Boolean> action) throws Exception {
        if (transaction(action)) changed();
    }

    public void migrate() throws Exception {
        try (Connection c = store.open()) {
            String[] ddl = {
                "CREATE TABLE IF NOT EXISTS ph_update_reads(player_uuid CHAR(36) CHARACTER SET"
                        + " ascii NOT NULL,entry_id CHAR(36) CHARACTER SET ascii NOT NULL,publication"
                        + " BIGINT NOT NULL,PRIMARY KEY(player_uuid,entry_id),KEY"
                        + " entry_reads(entry_id)) ENGINE=InnoDB",
                "CREATE TABLE IF NOT EXISTS ph_settings(id INT PRIMARY KEY,updates_enabled BOOLEAN"
                        + " NOT NULL DEFAULT TRUE,likes_enabled BOOLEAN NOT NULL DEFAULT"
                        + " TRUE,comments_enabled BOOLEAN NOT NULL DEFAULT TRUE,comment_limit INT NOT"
                        + " NULL DEFAULT 500,comment_cooldown INT NOT NULL DEFAULT 10,revision BIGINT"
                        + " NOT NULL DEFAULT 1) ENGINE=InnoDB",
                "CREATE TABLE IF NOT EXISTS ph_packs(id CHAR(36) CHARACTER SET ascii PRIMARY"
                        + " KEY,instance_id VARCHAR(64) CHARACTER SET ascii NOT NULL,name VARCHAR(256)"
                        + " COLLATE utf8mb4_bin NOT NULL,version VARCHAR(128) NOT NULL,current_pack"
                        + " BOOLEAN NOT NULL DEFAULT FALSE,visible BOOLEAN NOT NULL DEFAULT"
                        + " FALSE,revision BIGINT NOT NULL DEFAULT 1,created_at BIGINT NOT"
                        + " NULL,updated_at BIGINT NOT NULL,UNIQUE KEY"
                        + " pack_identity(instance_id,name),KEY"
                        + " pack_listing(instance_id,current_pack,created_at)) ENGINE=InnoDB DEFAULT"
                        + " CHARSET=utf8mb4",
                "CREATE TABLE IF NOT EXISTS ph_instances(instance_id VARCHAR(64) CHARACTER SET"
                        + " ascii PRIMARY KEY,current_pack_id CHAR(36) CHARACTER SET ascii NOT NULL)"
                        + " ENGINE=InnoDB",
                "CREATE TABLE IF NOT EXISTS ph_entries(id CHAR(36) CHARACTER SET ascii PRIMARY"
                        + " KEY,pack_id CHAR(36) CHARACTER SET ascii NOT NULL,pack_name VARCHAR(40) NOT"
                        + " NULL,pack_version VARCHAR(32) NOT NULL,update_version VARCHAR(32) NOT"
                        + " NULL,title VARCHAR(80) NOT NULL,summary VARCHAR(160) NOT NULL,category"
                        + " VARCHAR(32) NOT NULL,body LONGTEXT NOT NULL,body_document LONGTEXT"
                        + " NULL,pinned BOOLEAN NOT NULL DEFAULT FALSE,status VARCHAR(16) CHARACTER SET"
                        + " ascii NOT NULL,revision BIGINT NOT NULL DEFAULT 1,created_at BIGINT NOT"
                        + " NULL,updated_at BIGINT NOT NULL,published_at BIGINT NULL,KEY"
                        + " pack_status(pack_id,status,pinned,published_at),KEY updated(updated_at))"
                        + " ENGINE=InnoDB DEFAULT CHARSET=utf8mb4",
                "CREATE TABLE IF NOT EXISTS ph_likes(entry_id CHAR(36) CHARACTER SET ascii NOT"
                        + " NULL,player_uuid CHAR(36) CHARACTER SET ascii NOT NULL,created_at BIGINT"
                        + " NOT NULL,PRIMARY KEY(entry_id,player_uuid),KEY player_likes(player_uuid))"
                        + " ENGINE=InnoDB",
                "CREATE TABLE IF NOT EXISTS ph_comments(id CHAR(36) CHARACTER SET ascii PRIMARY"
                        + " KEY,entry_id CHAR(36) CHARACTER SET ascii NOT NULL,author_uuid CHAR(36)"
                        + " CHARACTER SET ascii NOT NULL,text VARCHAR(2000) NOT NULL,created_at BIGINT"
                        + " NOT NULL,KEY entry_comments(entry_id,created_at),KEY"
                        + " author_comments(author_uuid,created_at)) ENGINE=InnoDB DEFAULT"
                        + " CHARSET=utf8mb4",
                "CREATE TABLE IF NOT EXISTS ph_replies(id CHAR(36) CHARACTER SET ascii PRIMARY"
                        + " KEY,entry_id CHAR(36) CHARACTER SET ascii NOT NULL,comment_id CHAR(36)"
                        + " CHARACTER SET ascii NOT NULL,owner_uuid CHAR(36) CHARACTER SET ascii NOT"
                        + " NULL,admin_uuid CHAR(36) CHARACTER SET ascii NOT NULL,admin_name"
                        + " VARCHAR(64) NOT NULL,text VARCHAR(2000) NOT NULL,created_at BIGINT NOT"
                        + " NULL,KEY comment_replies(comment_id,created_at),KEY"
                        + " reply_owner(owner_uuid),KEY reply_admin(admin_uuid)) ENGINE=InnoDB DEFAULT"
                        + " CHARSET=utf8mb4",
                "CREATE TABLE IF NOT EXISTS ph_operations(player_uuid CHAR(36) CHARACTER SET ascii"
                        + " NOT NULL,operation_id CHAR(36) CHARACTER SET ascii NOT NULL,owner_uuid"
                        + " CHAR(36) CHARACTER SET ascii NOT NULL,kind VARCHAR(16) CHARACTER SET ascii"
                        + " NOT NULL,request_hash CHAR(64) CHARACTER SET ascii NOT NULL,entry_id"
                        + " CHAR(36) CHARACTER SET ascii NOT NULL,resource_id CHAR(36) CHARACTER SET"
                        + " ascii NOT NULL,created_at BIGINT NOT NULL,PRIMARY"
                        + " KEY(player_uuid,operation_id),KEY operation_entry(entry_id),KEY"
                        + " operation_resource(resource_id),KEY"
                        + " player_operations(player_uuid,kind,created_at),KEY"
                        + " operation_owner(owner_uuid)) ENGINE=InnoDB"
            };
            for (String sql : ddl)
                try (Statement s = c.createStatement()) {
                    s.execute(sql);
                }
            update(c, "INSERT IGNORE INTO ph_settings(id) VALUES(1)");
            new PlayerHubRankingsStore(store).migrate();
            new PlayerHubCommunityStore(store).migrate();
            new PlayerHubSettlementStore(store).migrate();
            new PlayerHubDuoStore(store).migrate();
            new PlayerHubNewYearStore(store).migrate();
            new PlayerHubLandmarkStore(store).migrate();
            new PlayerHubRankingsPlusStore(store, new PlayerHubRankingsStore(store)).migrate();
            new PlayerHubChronicleStore(store).migrate();
        }
    }

    public static JsonObject manifest() {
        JsonObject out =
                obj(
                        "version",
                        10,
                        "name",
                        "PlayerHub",
                        "displayName",
                        "PlayerHub",
                        "label",
                        "手册管理",
                        "preference",
                        "hub",
                        "page",
                        "hub-updates",
                        "scope",
                        "global",
                        "native",
                        true);
        out.add("tables", JSON.toJsonTree(TABLES));
        out.add(
                "fields",
                JSON.toJsonTree(
                        List.of(
                                obj(
                                        "id",
                                        "updates_seen",
                                        "type",
                                        "object",
                                        "scope",
                                        "global",
                                        "default",
                                        new JsonObject()))));
        out.add(
                "uiCapabilities",
                JSON.toJsonTree(List.of("玩家名片", "历史存档", "更新日志", "整合包归档", "私密留言", "玩家排行", "Hub设置")));
        JsonArray rules = new JsonArray();
        for (String[] pair :
                new String[][] {
                    {"ph_update_reads", "player_uuid"},
                    {"ph_likes", "player_uuid"},
                    {"ph_comments", "author_uuid"},
                    {"ph_replies", "owner_uuid"},
                    {"ph_replies", "admin_uuid"},
                    {"ph_operations", "player_uuid"},
                    {"ph_operations", "owner_uuid"},
                    {"ph_ranking_values", "player_uuid"},
                    {"ph_ranking_published", "player_uuid"},
                    {"ph_community_profiles", "player_uuid"},
                    {"ph_community_notes", "player_uuid"},
                    {"ph_community_supplements", "player_uuid"},
                    {"ph_community_collections", "player_uuid"},
                    {"ph_settlement_claims", "player_uuid"},
                    {"ph_duo_pairs", "player_uuid"},
                    {"ph_duo_pairs", "partner_uuid"},
                    {"ph_duo_invites", "from_uuid"},
                    {"ph_duo_invites", "to_uuid"},
                    {"ph_newyear_claims", "player_uuid"},
                    {"ph_newyear_wishes", "player_uuid"},
                    {"ph_newyear_reactions", "player_uuid"},
                    {"ph_newyear_reactions", "wish_owner_uuid"},
                    {"ph_landmarks", "owner_uuid"},
                    {"ph_landmark_comments", "owner_uuid"},
                    {"ph_landmark_comments", "author_uuid"},
                    {"ph_ranking_starlamp_matches", "winner_uuid"},
                    {"ph_ranking_fish_records", "player_uuid"},
                    {"ph_chronicle_first_clear_members", "player_uuid"},
                    {"ph_chronicle_completions", "player_uuid"}
                }) rules.add(obj("table", pair[0], "column", pair[1], "contains", false));
        out.add("playerTables", rules);
        return out;
    }

    /** Called at startup and Manager archive/hello mutations only, never by periodic snapshots. */
    public synchronized void syncPacks() throws Exception {
        mutate(
                c -> {
                    lockSettings(c);
                    List<JsonObject> archives =
                            rows(
                                    c,
                                    "SELECT a.id,a.instance_id"
                                            + " instanceId,a.name,a.version,a.created_at"
                                            + " createdAt,(i.active_archive=a.id AND a.status='active')"
                                            + " isCurrent FROM pm_archives a JOIN pm_instances i ON"
                                            + " i.id=a.instance_id ORDER BY a.created_at,a.id LIMIT"
                                            + " 10001");
                    if (archives.size() > 10000)
                        throw new IllegalStateException("整合包档案过多，请先整理档案后同步日志分组");
                    boolean any = false;
                    Map<String, String> current = new HashMap<>();
                    Set<String> seen = new HashSet<>();
                    Map<String, JsonObject> latest = new LinkedHashMap<>();
                    for (JsonObject a : archives) {
                        String key = text(a, "instanceId", 64) + "\n" + text(a, "name", 256);
                        JsonObject prior = latest.get(key);
                        if (prior == null
                                || !truth(prior.get("isCurrent"))
                                || truth(a.get("isCurrent"))) latest.put(key, a);
                    }
                    for (JsonObject a : latest.values()) {
                        String instance = text(a, "instanceId", 64),
                                name = text(a, "name", 256),
                                version = text(a, "version", 128);
                        String pack =
                                UUID.nameUUIDFromBytes(
                                                (instance + "\n" + name)
                                                        .getBytes(StandardCharsets.UTF_8))
                                        .toString();
                        boolean active = truth(a.get("isCurrent"));
                        if (active) current.put(instance, pack);
                        seen.add(instance);
                        var old =
                                rows(c, "SELECT version FROM ph_packs WHERE id=? FOR UPDATE", pack);
                        if (old.isEmpty()) {
                            update(
                                    c,
                                    "INSERT INTO"
                                            + " ph_packs(id,instance_id,name,version,current_pack,visible,created_at,updated_at)"
                                            + " VALUES(?,?,?,?,?,?,?,?)",
                                    pack,
                                    instance,
                                    name,
                                    version,
                                    active,
                                    active,
                                    a.get("createdAt").getAsLong(),
                                    System.currentTimeMillis());
                            any = true;
                        } else if (!text(old.get(0), "version", 128).equals(version)) {
                            update(
                                    c,
                                    "UPDATE ph_packs SET version=?,revision=revision+1,updated_at=?"
                                            + " WHERE id=?",
                                    version,
                                    System.currentTimeMillis(),
                                    pack);
                            any = true;
                        }
                    }
                    for (String instance : seen) {
                        String active = current.getOrDefault(instance, "");
                        var before =
                                rows(
                                        c,
                                        "SELECT current_pack_id FROM ph_instances WHERE"
                                                + " instance_id=? FOR UPDATE",
                                        instance);
                        if (!active.isEmpty()
                                && !before.isEmpty()
                                && !text(before.get(0), "current_pack_id", 36).equals(active)) {
                            any |=
                                    update(
                                                    c,
                                                    "UPDATE ph_packs SET"
                                                            + " visible=FALSE,revision=revision+1 WHERE"
                                                            + " id=? AND visible=TRUE",
                                                    text(before.get(0), "current_pack_id", 36))
                                            > 0;
                        }
                        if (!active.isEmpty())
                            update(
                                    c,
                                    "INSERT INTO ph_instances(instance_id,current_pack_id)"
                                            + " VALUES(?,?) ON DUPLICATE KEY UPDATE"
                                            + " current_pack_id=VALUES(current_pack_id)",
                                    instance,
                                    active);
                        any |=
                                update(
                                                c,
                                                "UPDATE ph_packs SET"
                                                        + " current_pack=(id=?),revision=revision+1"
                                                        + " WHERE instance_id=? AND"
                                                        + " current_pack<>(id=?)",
                                                active,
                                                instance,
                                                active)
                                        > 0;
                    }
                    return any;
                });
    }

    private static boolean truth(JsonElement value) {
        return value != null
                && !value.isJsonNull()
                && (value.getAsJsonPrimitive().isBoolean()
                        ? value.getAsBoolean()
                        : value.getAsInt() != 0);
    }

    private static JsonElement tree(Object value) {
        if (value instanceof JsonElement element) return element.deepCopy();
        if (value instanceof Collection<?> values) {
            JsonArray out = new JsonArray();
            for (Object item : values) out.add(tree(item));
            return out;
        }
        return JSON.toJsonTree(value);
    }

    private static JsonObject obj(Object... pairs) {
        JsonObject out = new JsonObject();
        for (int i = 0; i < pairs.length; i += 2) out.add(pairs[i].toString(), tree(pairs[i + 1]));
        return out;
    }

    private static String shortName(String name) {
        String shortName = name.split(" · |：|: ", 2)[0].strip();
        return shortName.substring(0, Math.min(40, shortName.length()));
    }

    private static JsonObject one(Connection c, String sql, Object... args) throws Exception {
        var r = rows(c, sql, args);
        if (r.isEmpty()) throw new IllegalArgumentException("记录不存在或不可见");
        return r.get(0);
    }

    private static void lockSettings(Connection c) throws Exception {
        one(c, "SELECT id FROM ph_settings WHERE id=1 FOR UPDATE");
    }

    private static void expected(JsonObject row, JsonObject payload) {
        long expected = number(payload, "expectedRevision", -1, 0, Long.MAX_VALUE);
        if (expected < 0 || row.get("revision").getAsLong() != expected)
            throw new IllegalStateException("内容已被修改，请刷新后重试");
    }

    private static boolean strictBool(JsonObject payload, String key) {
        if (!payload.has(key)
                || !payload.get(key).isJsonPrimitive()
                || !payload.getAsJsonPrimitive(key).isBoolean())
            throw new IllegalArgumentException(key + "须为布尔值");
        return payload.get(key).getAsBoolean();
    }

    private static JsonObject profile(Connection c, String player) throws Exception {
        return one(
                c,
                "SELECT uuid,name FROM pm_profiles WHERE uuid=? AND uuid NOT IN(SELECT uuid FROM"
                        + " pm_profile_exclusions) FOR UPDATE",
                uuid(player));
    }

    private static void playerRevision(Connection c, String player) throws Exception {
        update(c, "UPDATE pm_profile_revisions SET revision=revision+1 WHERE uuid=?", player);
    }

    private JsonObject settings(Connection c) throws Exception {
        return one(
                c,
                "SELECT updates_enabled updatesEnabled,likes_enabled likesEnabled,comments_enabled"
                        + " commentsEnabled,comment_limit commentLimit,comment_cooldown"
                        + " commentCooldown,revision FROM ph_settings WHERE id=1");
    }

    private static String visibleWhere() {
        return "e.status='published' AND p.visible=TRUE";
    }

    private static String summaryColumns(String player) {
        return "e.id,e.pack_id packId,e.pack_name packName,e.pack_version"
                + " packVersion,e.update_version"
                + " updateVersion,e.title,e.summary,e.category,e.pinned,e.status,e.revision,e.created_at"
                + " createdAt,e.updated_at updatedAt,e.published_at publishedAt,(SELECT COUNT(*)"
                + " FROM ph_likes l WHERE l.entry_id=e.id) likesCount,(SELECT COUNT(*) FROM"
                + " ph_comments x WHERE x.entry_id=e.id"
                + (player == null ? "" : " AND x.author_uuid='" + uuid(player) + "'")
                + ") commentsCount,"
                + (player == null
                        ? "FALSE"
                        : "EXISTS(SELECT 1 FROM ph_likes me WHERE me.entry_id=e.id AND"
                                + " me.player_uuid='"
                                + uuid(player)
                                + "')")
                + " liked"
                + (player == null
                        ? ""
                        : ",NOT EXISTS(SELECT 1 FROM ph_update_reads r WHERE r.entry_id=e.id AND"
                                + " r.player_uuid='"
                                + uuid(player)
                                + "' AND r.publication>=e.published_at) unread,"
                                + "EXISTS(SELECT 1 FROM ph_comments mine JOIN ph_replies answer"
                                + " ON answer.comment_id=mine.id WHERE mine.entry_id=e.id"
                                + " AND mine.author_uuid='"
                                + uuid(player)
                                + "') hasReply");
    }

    private static void normalizeSummary(JsonObject entry) {
        entry.addProperty("pinned", truth(entry.get("pinned")));
        entry.addProperty("liked", truth(entry.get("liked")));
        if (entry.has("unread")) entry.addProperty("unread", truth(entry.get("unread")));
        if (entry.has("hasReply")) entry.addProperty("hasReply", truth(entry.get("hasReply")));
    }

    private JsonObject pack(Connection c, String pack) throws Exception {
        return one(
                c,
                "SELECT id,instance_id instanceId,name,version,current_pack"
                        + " current,visible,revision,created_at createdAt FROM ph_packs WHERE id=?",
                uuid(pack));
    }

    private List<JsonObject> packs(Connection c, String instance, String player, int page)
            throws Exception {
        String scope = player == null ? "" : " WHERE instance_id=? AND visible=TRUE";
        var out =
                rows(
                        c,
                        "SELECT id,instance_id instanceId,name,version,current_pack"
                                + " current,visible,revision,created_at createdAt,(SELECT COUNT(*) FROM"
                                + " ph_entries e WHERE e.pack_id=ph_packs.id"
                                + (player == null ? "" : " AND e.status='published'")
                                + ") entriesCount,(SELECT COUNT(*) FROM ph_comments x JOIN"
                                + " ph_entries e ON e.id=x.entry_id WHERE e.pack_id=ph_packs.id"
                                + (player == null
                                        ? ""
                                        : " AND x.author_uuid='"
                                                + uuid(player)
                                                + "' AND e.status='published'")
                                + ") commentsCount FROM ph_packs"
                                + scope
                                + " ORDER BY current_pack DESC,created_at DESC,id LIMIT 100 OFFSET"
                                + " ?",
                        player == null
                                ? new Object[] {(long) page * 100}
                                : new Object[] {id(instance), (long) page * 100});
        for (JsonObject p : out) p.addProperty("shortName", shortName(text(p, "name", 256)));
        return out;
    }

    private JsonObject packPage(Connection c, String instance, String player, int page)
            throws Exception {
        if (player != null && !settings(c).get("updatesEnabled").getAsBoolean())
            return obj("rows", List.of(), "total", 0, "page", page, "size", 100, "hasMore", false);
        long total =
                one(
                                c,
                                "SELECT COUNT(*) n FROM ph_packs"
                                        + (player == null
                                                ? ""
                                                : " WHERE instance_id=? AND visible=TRUE"),
                                player == null ? new Object[] {} : new Object[] {id(instance)})
                        .get("n")
                        .getAsLong();
        return obj(
                "rows",
                packs(c, instance, player, page),
                "total",
                total,
                "page",
                page,
                "size",
                100,
                "hasMore",
                (long) (page + 1) * 100 < total);
    }

    public synchronized JsonObject packs(String instance, String player, int page)
            throws Exception {
        return transaction(c -> stamp(packPage(c, instance, player, page)));
    }

    private JsonObject list(Connection c, String instance, String player, Map<String, String> q)
            throws Exception {
        int page = integer(q, "page", 0, 0, 100000),
                size = player == null ? integer(q, "size", 12, 1, 50) : 12;
        String selected = q.getOrDefault("packId", "");
        if (!selected.isEmpty()) selected = uuid(selected);
        String status = player == null ? q.getOrDefault("status", "all") : "published";
        if (!Set.of("all", "draft", "published", "withdrawn").contains(status))
            throw new IllegalArgumentException("日志状态无效");
        String search = q.getOrDefault("search", "").strip();
        if (search.length() > 160) throw new IllegalArgumentException("搜索文本过长");
        String pattern =
                "%" + search.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
        String countBase =
                "1=1"
                        + (selected.isEmpty() ? "" : " AND e.pack_id=?")
                        + (player == null ? "" : " AND p.instance_id=? AND " + visibleWhere());
        String base =
                countBase
                        + " AND CONCAT(e.title,' ',e.pack_name,' ',e.pack_version,'"
                        + " ',e.update_version) LIKE ?";
        List<Object> args = new ArrayList<>();
        if (!selected.isEmpty()) args.add(selected);
        if (player != null) args.add(id(instance));
        Object[] countArgs = args.toArray();
        args.add(pattern);
        JsonObject counts = obj("all", 0, "published", 0, "draft", 0, "withdrawn", 0);
        for (JsonObject count :
                rows(
                        c,
                        "SELECT e.status,COUNT(*) n FROM ph_entries e JOIN ph_packs p ON"
                                + " p.id=e.pack_id WHERE "
                                + countBase
                                + " GROUP BY e.status",
                        countArgs)) {
            long n = count.get("n").getAsLong();
            counts.addProperty(text(count, "status", 16), n);
            counts.addProperty("all", counts.get("all").getAsLong() + n);
        }
        String where = base + (status.equals("all") ? "" : " AND e.status=?");
        if (!status.equals("all")) args.add(status);
        long total =
                one(
                                c,
                                "SELECT COUNT(*) n FROM ph_entries e JOIN ph_packs p ON"
                                        + " p.id=e.pack_id WHERE "
                                        + where,
                                args.toArray())
                        .get("n")
                        .getAsLong();
        String key = q.getOrDefault("sort", "time"),
                sort =
                        switch (key) {
                            case "title" -> "e.title";
                            case "likes" -> "likesCount";
                            case "comments" -> "commentsCount";
                            case "time" -> "COALESCE(e.published_at,e.updated_at)";
                            default -> throw new IllegalArgumentException("排序字段无效");
                        };
        String direction = q.getOrDefault("direction", "desc").equals("asc") ? "ASC" : "DESC";
        args.add(size);
        args.add((long) page * size);
        var entries =
                rows(
                        c,
                        "SELECT "
                                + summaryColumns(player)
                                + " FROM ph_entries e JOIN ph_packs p ON p.id=e.pack_id WHERE "
                                + where
                                + " ORDER BY e.pinned DESC,"
                                + sort
                                + " "
                                + direction
                                + ",e.id LIMIT ? OFFSET ?",
                        args.toArray());
        entries.forEach(PlayerHubUpdatesStore::normalizeSummary);
        JsonObject result =
                obj("rows", entries, "total", total, "page", page, "size", size, "counts", counts);
        if (player != null) {
            var latest =
                    rows(
                            c,
                            "SELECT e.id FROM ph_entries e JOIN ph_packs p ON p.id=e.pack_id WHERE "
                                    + countBase
                                    + " ORDER BY e.pinned"
                                    + " DESC,COALESCE(e.published_at,e.updated_at) DESC,e.id LIMIT"
                                    + " 1",
                            countArgs);
            result.addProperty("latestId", latest.isEmpty() ? "" : text(latest.get(0), "id", 36));
        }
        return result;
    }

    private JsonObject entry(
            Connection c, String instance, String player, String entry, boolean full)
            throws Exception {
        String where = player == null ? "" : " AND p.instance_id=? AND " + visibleWhere();
        JsonObject out =
                one(
                        c,
                        "SELECT "
                                + summaryColumns(player)
                                + (full ? ",e.body,e.body_document bodyDocument" : "")
                                + " FROM ph_entries e JOIN ph_packs p ON p.id=e.pack_id WHERE"
                                + " e.id=?"
                                + where,
                        player == null
                                ? new Object[] {uuid(entry)}
                                : new Object[] {uuid(entry), id(instance)});
        normalizeSummary(out);
        if (full && !out.get("bodyDocument").isJsonNull())
            out.add("bodyDocument", JsonParser.parseString(out.get("bodyDocument").getAsString()));
        return out;
    }

    private void playerEnabled(Connection c) throws Exception {
        if (!settings(c).get("updatesEnabled").getAsBoolean())
            throw new IllegalStateException("更新日志入口暂未开放");
    }

    private long latestPublication(Connection c, String instance) throws Exception {
        return one(
                        c,
                        "SELECT COALESCE(MAX(e.published_at),0) stamp FROM ph_entries e JOIN"
                                + " ph_packs p ON p.id=e.pack_id WHERE p.instance_id=? AND "
                                + visibleWhere(),
                        instance)
                .get("stamp")
                .getAsLong();
    }

    private long nextPublication(Connection c, long now) throws Exception {
        return Math.max(
                now,
                one(c, "SELECT COALESCE(MAX(published_at),0)+1 stamp FROM ph_entries")
                        .get("stamp")
                        .getAsLong());
    }

    private JsonObject markSeen(String instance, String player, JsonObject payload, boolean article)
            throws Exception {
        long publication = number(payload, "publication", 0, 1, Long.MAX_VALUE);
        if (publication <= 0) throw new IllegalArgumentException("缺少发布版本");
        return transaction(
                c -> {
                    profile(c, player);
                    playerEnabled(c);
                    if (article) {
                        String entryId = uuid(text(payload, "id", 36));
                        JsonObject edition =
                                one(
                                        c,
                                        "SELECT e.published_at stamp FROM ph_entries e JOIN"
                                                + " ph_packs p ON p.id=e.pack_id WHERE e.id=? AND"
                                                + " p.instance_id=? AND "
                                                + visibleWhere(),
                                        entryId,
                                        instance);
                        if (edition.get("stamp").getAsLong() != publication)
                            throw new IllegalStateException("这篇日志的发布版本已更新");
                        update(
                                c,
                                "INSERT INTO ph_update_reads(player_uuid,entry_id,publication)"
                                        + " VALUES(?,?,?) ON DUPLICATE KEY UPDATE"
                                        + " publication=GREATEST(publication,VALUES(publication))",
                                player,
                                entryId,
                                publication);
                        return obj("id", entryId, "publication", publication);
                    }
                    long through = Math.min(publication, latestPublication(c, instance));
                    JsonObject request = obj("player", player, "field", "updates_seen");
                    JsonObject current =
                            PlatformStore.valueInTransaction(c, "playerhub", request, false);
                    JsonObject visits = current.getAsJsonObject("value");
                    long previous = number(visits, instance, 0, 0, Long.MAX_VALUE);
                    if (through > previous) {
                        visits.addProperty(instance, through);
                        request.add("expectedRevision", current.get("revision"));
                        request.add("value", visits);
                        PlatformStore.valueInTransaction(c, "playerhub", request, true);
                    }
                    return obj("publication", Math.max(through, previous));
                });
    }

    private List<JsonObject> stationNotices(Connection c, String instance, String currentPack)
            throws Exception {
        return rows(
                c,
                "SELECT e.id,e.pack_id packId,e.pack_name packName,e.pack_version"
                        + " packVersion,e.update_version"
                        + " updateVersion,e.title,e.summary,e.category,e.published_at publishedAt FROM"
                        + " ph_entries e JOIN ph_packs p ON p.id=e.pack_id WHERE e.pack_id=? AND"
                        + " p.instance_id=? AND p.current_pack=TRUE AND "
                        + visibleWhere()
                        + " AND e.published_at IS NOT NULL ORDER BY e.published_at DESC,e.id LIMIT"
                        + " 2",
                currentPack,
                id(instance));
    }

    public synchronized JsonObject snapshot(String instance, String player) throws Exception {
        return transaction(
                c -> {
                    JsonObject settings = settings(c), packPage = packPage(c, instance, player, 0);
                    JsonArray packs = packPage.getAsJsonArray("rows");
                    String selected =
                            packs.isEmpty() ? "" : text(packs.get(0).getAsJsonObject(), "id", 36);
                    JsonObject list =
                            packs.isEmpty()
                                    ? obj(
                                            "rows",
                                            List.of(),
                                            "total",
                                            0,
                                            "page",
                                            0,
                                            "size",
                                            12,
                                            "counts",
                                            obj(
                                                    "all",
                                                    0,
                                                    "published",
                                                    0,
                                                    "draft",
                                                    0,
                                                    "withdrawn",
                                                    0))
                                    : list(c, instance, player, Map.of("packId", selected));
                    if (player != null) {
                        if (packs.isEmpty()) list.addProperty("latestId", "");
                        list.addProperty(
                                "publication",
                                packs.isEmpty() ? 0 : latestPublication(c, instance));
                        JsonObject visits =
                                PlatformStore.valueInTransaction(
                                                c,
                                                "playerhub",
                                                obj("player", player, "field", "updates_seen"),
                                                false)
                                        .getAsJsonObject("value");
                        list.addProperty(
                                "seenThrough", number(visits, instance, 0, 0, Long.MAX_VALUE));
                    }
                    JsonObject result =
                            obj(
                                    "settings",
                                    settings,
                                    "packs",
                                    packs,
                                    "packsTotal",
                                    packPage.get("total"),
                                    "packsPage",
                                    0,
                                    "packsHasMore",
                                    packPage.get("hasMore"),
                                    "selectedPackId",
                                    selected,
                                    "list",
                                    list);
                    if (player != null) {
                        boolean current =
                                !packs.isEmpty()
                                        && truth(packs.get(0).getAsJsonObject().get("current"));
                        JsonArray notices = new JsonArray();
                        if (current) stationNotices(c, instance, selected).forEach(notices::add);
                        result.add("stationNotices", notices);
                    }
                    return stamp(result);
                });
    }

    public synchronized JsonObject list(String instance, String player, Map<String, String> query)
            throws Exception {
        return transaction(
                c -> {
                    if (player != null) playerEnabled(c);
                    return stamp(list(c, instance, player, query));
                });
    }

    private JsonObject replies(Connection c, String comment, int page) throws Exception {
        long total =
                one(c, "SELECT COUNT(*) n FROM ph_replies WHERE comment_id=?", comment)
                        .get("n")
                        .getAsLong();
        var replies =
                rows(
                        c,
                        "SELECT id,comment_id commentId,text,created_at createdAt,admin_name"
                                + " adminName FROM ph_replies WHERE comment_id=? ORDER BY created_at"
                                + " DESC,id DESC LIMIT 20 OFFSET ?",
                        comment,
                        (long) page * 20);
        Collections.reverse(replies);
        return obj(
                "rows",
                replies,
                "total",
                total,
                "page",
                page,
                "size",
                20,
                "hasMore",
                (long) (page + 1) * 20 < total);
    }

    private JsonObject comments(
            Connection c,
            String player,
            String entry,
            int page,
            String filter,
            JsonObject replyPages)
            throws Exception {
        if (!Set.of("all", "pending").contains(filter))
            throw new IllegalArgumentException("留言分类无效");
        String base = "x.entry_id=?" + (player == null ? "" : " AND x.author_uuid=?");
        Object[] args = player == null ? new Object[] {entry} : new Object[] {entry, player};
        long
                all =
                        one(c, "SELECT COUNT(*) n FROM ph_comments x WHERE " + base, args)
                                .get("n")
                                .getAsLong(),
                pending =
                        one(
                                        c,
                                        "SELECT COUNT(*) n FROM ph_comments x WHERE "
                                                + base
                                                + " AND NOT EXISTS(SELECT 1 FROM ph_replies r WHERE"
                                                + " r.comment_id=x.id)",
                                        args)
                                .get("n")
                                .getAsLong();
        String where =
                base
                        + (filter.equals("pending")
                                ? " AND NOT EXISTS(SELECT 1 FROM ph_replies r WHERE"
                                        + " r.comment_id=x.id)"
                                : "");
        List<Object> paged = new ArrayList<>(Arrays.asList(args));
        paged.add((long) page * 12);
        var out =
                rows(
                        c,
                        "SELECT x.id,x.entry_id entryId,x.author_uuid"
                                + " authorId,COALESCE(p.name,'玩家') authorName,x.text,x.created_at"
                                + " createdAt FROM ph_comments x LEFT JOIN pm_profiles p ON"
                                + " p.uuid=x.author_uuid WHERE "
                                + where
                                + " ORDER BY x.created_at DESC,x.id DESC LIMIT 12 OFFSET ?",
                        paged.toArray());
        for (JsonObject comment : out) {
            String commentId = text(comment, "id", 36);
            int replyPage = (int) number(replyPages, commentId, 0, 0, 100000);
            JsonObject r = replies(c, commentId, replyPage);
            comment.add("replies", r.get("rows"));
            comment.add("replyCount", r.get("total"));
            comment.addProperty("repliesPage", replyPage);
            comment.addProperty("repliesSize", 20);
            comment.add("repliesHasMore", r.get("hasMore"));
        }
        return obj(
                "rows",
                out,
                "total",
                filter.equals("pending") ? pending : all,
                "page",
                page,
                "size",
                12,
                "counts",
                obj("all", all, "pending", pending));
    }

    public synchronized JsonObject read(
            String instance,
            String player,
            String entry,
            int commentsPage,
            int likesPage,
            String commentsFilter,
            JsonObject replyPages)
            throws Exception {
        return transaction(
                c -> {
                    if (player != null) playerEnabled(c);
                    JsonObject data = entry(c, instance, player, entry, true);
                    JsonObject out =
                            obj(
                                    "entry",
                                    data,
                                    "comments",
                                    comments(
                                            c,
                                            player,
                                            entry,
                                            commentsPage,
                                            commentsFilter,
                                            replyPages));
                    if (player == null) {
                        long total = data.get("likesCount").getAsLong();
                        out.add(
                                "likes",
                                obj(
                                        "rows",
                                        rows(
                                                c,
                                                "SELECT l.player_uuid"
                                                        + " playerId,COALESCE(p.name,'玩家')"
                                                        + " name,l.created_at createdAt FROM ph_likes l"
                                                        + " LEFT JOIN pm_profiles p ON"
                                                        + " p.uuid=l.player_uuid WHERE l.entry_id=?"
                                                        + " ORDER BY l.created_at DESC,l.player_uuid"
                                                        + " LIMIT 20 OFFSET ?",
                                                entry,
                                                (long) likesPage * 20),
                                        "total",
                                        total,
                                        "page",
                                        likesPage,
                                        "size",
                                        20));
                    }
                    return stamp(out);
                });
    }

    public synchronized JsonObject adminReplies(String entry, String comment, int page)
            throws Exception {
        return transaction(
                c -> {
                    one(
                            c,
                            "SELECT id FROM ph_comments WHERE id=? AND entry_id=?",
                            uuid(comment),
                            uuid(entry));
                    return stamp(replies(c, comment, page));
                });
    }

    private JsonObject lockedEntry(Connection c, String entry) throws Exception {
        return one(
                c,
                "SELECT id,title,status,pinned,revision,published_at publishedAt FROM ph_entries"
                        + " WHERE id=? FOR UPDATE",
                uuid(entry));
    }

    public synchronized JsonObject save(String actor, JsonObject payload) throws Exception {
        return save(actor, payload, false);
    }

    public synchronized JsonObject save(String actor, JsonObject payload, boolean draftOnly)
            throws Exception {
        String inputId = text(payload, "id", 36),
                entryId = inputId.isBlank() ? UUID.randomUUID().toString() : uuid(inputId),
                packId = uuid(text(payload, "packId", 36));
        String title = text(payload, "title", 80).strip(),
                summary = text(payload, "summary", 160).strip(),
                category = text(payload, "category", 32).strip(),
                packName = text(payload, "packName", 40).strip(),
                packVersion = text(payload, "packVersion", 32).strip(),
                updateVersion = text(payload, "updateVersion", 32).strip(),
                body = text(payload, "body", 20000);
        if (title.isEmpty()) throw new IllegalArgumentException("标题必填");
        if (category.isEmpty()) throw new IllegalArgumentException("更新分类必填");
        JsonObject document =
                payload.has("bodyDocument") && !payload.get("bodyDocument").isJsonNull()
                        ? document(payload.get("bodyDocument"))
                        : null;
        if (document != null) body = documentText(document);
        if (body.isBlank()) throw new IllegalArgumentException("更新内容必填");
        if (body.length() > 20000) throw new IllegalArgumentException("正文超过20000字");
        String content = body;
        boolean publish = payload.has("publish") && strictBool(payload, "publish"),
                pinned = strictBool(payload, "pinned");
        if (draftOnly && publish) {
            throw new SecurityException("当前API令牌仅允许保存草稿，无权发布");
        }
        mutate(
                c -> {
                    lockSettings(c);
                    pack(c, packId);
                    long now = System.currentTimeMillis();
                    if (inputId.isBlank()) {
                        if (number(payload, "expectedRevision", -1, 0, Long.MAX_VALUE) != 0)
                            throw new IllegalStateException("新日志修订号应为0");
                        update(
                                c,
                                "INSERT INTO"
                                        + " ph_entries(id,pack_id,pack_name,pack_version,update_version,title,summary,category,body,body_document,pinned,status,created_at,updated_at,published_at)"
                                        + " VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                                entryId,
                                packId,
                                packName,
                                packVersion,
                                updateVersion,
                                title,
                                summary,
                                category,
                                content,
                                document == null ? null : document.toString(),
                                pinned,
                                publish ? "published" : "draft",
                                now,
                                now,
                                publish ? nextPublication(c, now) : null);
                    } else {
                        JsonObject old = lockedEntry(c, entryId);
                        if (draftOnly && !text(old, "status", 16).equals("draft")) {
                            throw new SecurityException("当前API令牌仅允许编辑未发布的草稿");
                        }
                        expected(old, payload);
                        String status = publish ? "published" : text(old, "status", 16);
                        Object published = null;
                        if (publish && !text(old, "status", 16).equals("published"))
                            published = nextPublication(c, now);
                        else if (!old.get("publishedAt").isJsonNull())
                            published = old.get("publishedAt").getAsLong();
                        else if (publish) published = now;
                        update(
                                c,
                                "UPDATE ph_entries SET"
                                        + " pack_id=?,pack_name=?,pack_version=?,update_version=?,title=?,summary=?,category=?,body=?,body_document=?,pinned=?,status=?,updated_at=?,published_at=?,revision=revision+1"
                                        + " WHERE id=?",
                                packId,
                                packName,
                                packVersion,
                                updateVersion,
                                title,
                                summary,
                                category,
                                content,
                                document == null ? null : document.toString(),
                                pinned,
                                status,
                                now,
                                published,
                                entryId);
                    }
                    audit(c, actor, "PLAYERHUB_ENTRY_SAVE", obj("id", entryId, "publish", publish));
                    return true;
                });
        return stamp(
                obj("entry", read("", null, entryId, 0, 0, "all", new JsonObject()).get("entry")));
    }

    public synchronized JsonObject status(String actor, JsonObject payload, boolean pin)
            throws Exception {
        String entryId = uuid(text(payload, "id", 36));
        mutate(
                c -> {
                    lockSettings(c);
                    JsonObject old = lockedEntry(c, entryId);
                    expected(old, payload);
                    if (pin) {
                        boolean value = strictBool(payload, "pinned");
                        if (truth(old.get("pinned")) == value) return false;
                        update(
                                c,
                                "UPDATE ph_entries SET pinned=?,revision=revision+1,updated_at=?"
                                        + " WHERE id=?",
                                value,
                                System.currentTimeMillis(),
                                entryId);
                    } else {
                        String status = text(payload, "status", 16);
                        if (!Set.of("published", "withdrawn").contains(status))
                            throw new IllegalArgumentException("发布状态无效");
                        if (text(old, "status", 16).equals(status)) return false;
                        update(
                                c,
                                "UPDATE ph_entries SET"
                                        + " status=?,published_at=IF(?='published',?,published_at),updated_at=?,revision=revision+1"
                                        + " WHERE id=?",
                                status,
                                status,
                                status.equals("published")
                                        ? nextPublication(c, System.currentTimeMillis())
                                        : 0,
                                System.currentTimeMillis(),
                                entryId);
                    }
                    audit(
                            c,
                            actor,
                            pin ? "PLAYERHUB_ENTRY_PIN" : "PLAYERHUB_ENTRY_STATUS",
                            payload);
                    return true;
                });
        return stamp(
                obj("entry", read("", null, entryId, 0, 0, "all", new JsonObject()).get("entry")));
    }

    public synchronized JsonObject deleteEntry(String actor, JsonObject payload) throws Exception {
        String entryId = uuid(text(payload, "id", 36));
        mutate(
                c -> {
                    lockSettings(c);
                    JsonObject old = lockedEntry(c, entryId);
                    expected(old, payload);
                    if (!text(old, "title", 80).equals(text(payload, "confirmTitle", 80)))
                        throw new IllegalStateException("请输入已保存的完整日志标题");
                    for (String table :
                            List.of(
                                    "ph_likes",
                                    "ph_comments",
                                    "ph_replies",
                                    "ph_operations",
                                    "ph_update_reads"))
                        update(c, "DELETE FROM " + table + " WHERE entry_id=?", entryId);
                    update(c, "DELETE FROM ph_entries WHERE id=?", entryId);
                    audit(
                            c,
                            actor,
                            "PLAYERHUB_ENTRY_DELETE",
                            obj("id", entryId, "title", text(old, "title", 80)));
                    return true;
                });
        return stamp(obj("ok", true));
    }

    public synchronized JsonObject saveSettings(String actor, JsonObject payload) throws Exception {
        boolean updates = strictBool(payload, "updatesEnabled"),
                likes = strictBool(payload, "likesEnabled"),
                comments = strictBool(payload, "commentsEnabled");
        long limit = number(payload, "commentLimit", -1, 50, 2000),
                cooldown = number(payload, "commentCooldown", -1, 0, 300);
        if (limit < 50 || cooldown < 0) throw new IllegalArgumentException("留言限制必填");
        mutate(
                c -> {
                    lockSettings(c);
                    JsonObject old = settings(c);
                    expected(old, payload);
                    if (old.get("updatesEnabled").getAsBoolean() == updates
                            && old.get("likesEnabled").getAsBoolean() == likes
                            && old.get("commentsEnabled").getAsBoolean() == comments
                            && old.get("commentLimit").getAsInt() == limit
                            && old.get("commentCooldown").getAsInt() == cooldown) return false;
                    update(
                            c,
                            "UPDATE ph_settings SET"
                                    + " updates_enabled=?,likes_enabled=?,comments_enabled=?,comment_limit=?,comment_cooldown=?,revision=revision+1"
                                    + " WHERE id=1",
                            updates,
                            likes,
                            comments,
                            limit,
                            cooldown);
                    audit(c, actor, "PLAYERHUB_SETTINGS", payload);
                    return true;
                });
        try (Connection c = store.open()) {
            return stamp(obj("settings", settings(c)));
        }
    }

    public synchronized JsonObject visibility(String actor, JsonObject payload) throws Exception {
        String packId = uuid(text(payload, "packId", 36));
        boolean visible = strictBool(payload, "visible");
        mutate(
                c -> {
                    lockSettings(c);
                    JsonObject old = pack(c, packId);
                    expected(old, payload);
                    if (old.get("visible").getAsBoolean() == visible) return false;
                    update(
                            c,
                            "UPDATE ph_packs SET visible=?,revision=revision+1 WHERE id=?",
                            visible,
                            packId);
                    audit(c, actor, "PLAYERHUB_PACK_VISIBILITY", payload);
                    return true;
                });
        try (Connection c = store.open()) {
            return stamp(obj("pack", pack(c, packId)));
        }
    }

    public synchronized JsonObject like(String instance, String player, JsonObject payload)
            throws Exception {
        String entryId = uuid(text(payload, "id", 36));
        boolean liked = strictBool(payload, "liked");
        mutate(
                c -> {
                    lockSettings(c);
                    profile(c, player);
                    playerEnabled(c);
                    entry(c, instance, player, entryId, false);
                    if (!settings(c).get("likesEnabled").getAsBoolean())
                        throw new IllegalStateException("点赞暂未开放");
                    int changed =
                            liked
                                    ? update(
                                            c,
                                            "INSERT IGNORE INTO"
                                                    + " ph_likes(entry_id,player_uuid,created_at)"
                                                    + " VALUES(?,?,?)",
                                            entryId,
                                            player,
                                            System.currentTimeMillis())
                                    : update(
                                            c,
                                            "DELETE FROM ph_likes WHERE entry_id=? AND"
                                                    + " player_uuid=?",
                                            entryId,
                                            player);
                    if (changed > 0) playerRevision(c, player);
                    return changed > 0;
                });
        try (Connection c = store.open()) {
            return stamp(
                    obj(
                            "id",
                            entryId,
                            "liked",
                            liked,
                            "likesCount",
                            one(c, "SELECT COUNT(*) n FROM ph_likes WHERE entry_id=?", entryId)
                                    .get("n")));
        }
    }

    private static String commentText(JsonObject payload, int max) {
        String value = text(payload, "text", 2000).strip();
        if (value.isEmpty() || value.codePointCount(0, value.length()) > max)
            throw new IllegalArgumentException("留言须为1至" + max + "字");
        return value;
    }

    private static boolean duplicate(
            Connection c, String player, String operation, String kind, String hash)
            throws Exception {
        var old =
                rows(
                        c,
                        "SELECT kind,request_hash FROM ph_operations WHERE player_uuid=? AND"
                                + " operation_id=? FOR UPDATE",
                        player,
                        operation);
        if (old.isEmpty()) return false;
        if (!text(old.get(0), "kind", 16).equals(kind)
                || !text(old.get(0), "request_hash", 64).equals(hash))
            throw new IllegalStateException("同一操作标识不能用于不同留言");
        return true;
    }

    public synchronized JsonObject comment(String instance, String player, JsonObject payload)
            throws Exception {
        String entryId = uuid(text(payload, "id", 36)),
                operation = uuid(text(payload, "operationId", 36));
        mutate(
                c -> {
                    lockSettings(c);
                    profile(c, player);
                    playerEnabled(c);
                    entry(c, instance, player, entryId, false);
                    JsonObject settings = settings(c);
                    String text = commentText(payload, settings.get("commentLimit").getAsInt()),
                            hash = digest(entryId + "\n" + text);
                    if (duplicate(c, player, operation, "comment", hash)) return false;
                    if (!settings.get("commentsEnabled").getAsBoolean())
                        throw new IllegalStateException("新留言暂未开放");
                    long now = System.currentTimeMillis(),
                            cooldown = settings.get("commentCooldown").getAsLong() * 1000;
                    var prior =
                            rows(
                                    c,
                                    "SELECT created_at FROM ph_operations WHERE player_uuid=? AND"
                                            + " kind='comment' ORDER BY created_at DESC LIMIT 1",
                                    player);
                    if (!prior.isEmpty()
                            && now - prior.get(0).get("created_at").getAsLong() < cooldown)
                        throw new IllegalStateException("发送过快，请稍后再试");
                    String comment = UUID.randomUUID().toString();
                    update(
                            c,
                            "INSERT INTO ph_comments(id,entry_id,author_uuid,text,created_at)"
                                    + " VALUES(?,?,?,?,?)",
                            comment,
                            entryId,
                            player,
                            text,
                            now);
                    update(
                            c,
                            "INSERT INTO"
                                    + " ph_operations(player_uuid,operation_id,owner_uuid,kind,request_hash,entry_id,resource_id,created_at)"
                                    + " VALUES(?,?,?,'comment',?,?,?,?)",
                            player,
                            operation,
                            player,
                            hash,
                            entryId,
                            comment,
                            now);
                    playerRevision(c, player);
                    return true;
                });
        return read(instance, player, entryId, 0, 0, "all", new JsonObject());
    }

    public synchronized JsonObject reply(String actor, String adminName, JsonObject payload)
            throws Exception {
        String entryId = uuid(text(payload, "id", 36)),
                commentId = uuid(text(payload, "commentId", 36)),
                operation = uuid(text(payload, "operationId", 36));
        mutate(
                c -> {
                    lockSettings(c);
                    lockedEntry(c, entryId);
                    String text = commentText(payload, 2000),
                            hash = digest(entryId + "\n" + commentId + "\n" + text);
                    if (duplicate(c, actor, operation, "reply", hash)) return false;
                    JsonObject comment =
                            one(
                                    c,
                                    "SELECT author_uuid FROM ph_comments WHERE id=? AND entry_id=?"
                                            + " FOR UPDATE",
                                    commentId,
                                    entryId);
                    String owner = text(comment, "author_uuid", 36),
                            reply = UUID.randomUUID().toString();
                    long now = System.currentTimeMillis();
                    update(
                            c,
                            "INSERT INTO"
                                    + " ph_replies(id,entry_id,comment_id,owner_uuid,admin_uuid,admin_name,text,created_at)"
                                    + " VALUES(?,?,?,?,?,?,?,?)",
                            reply,
                            entryId,
                            commentId,
                            owner,
                            actor,
                            adminName,
                            text,
                            now);
                    update(
                            c,
                            "INSERT INTO"
                                    + " ph_operations(player_uuid,operation_id,owner_uuid,kind,request_hash,entry_id,resource_id,created_at)"
                                    + " VALUES(?,?,?,'reply',?,?,?,?)",
                            actor,
                            operation,
                            owner,
                            hash,
                            entryId,
                            reply,
                            now);
                    playerRevision(c, owner);
                    return true;
                });
        return read("", null, entryId, 0, 0, "all", new JsonObject());
    }

    public synchronized JsonObject deleteComment(
            String instance, String player, String actor, JsonObject payload) throws Exception {
        String entryId = uuid(text(payload, "id", 36)),
                commentId = uuid(text(payload, "commentId", 36));
        mutate(
                c -> {
                    lockSettings(c);
                    if (player != null) {
                        profile(c, player);
                        playerEnabled(c);
                    }
                    entry(c, instance, player, entryId, false);
                    var selected =
                            rows(
                                    c,
                                    "SELECT author_uuid FROM ph_comments WHERE id=? AND entry_id=?"
                                            + " FOR UPDATE",
                                    commentId,
                                    entryId);
                    if (selected.isEmpty()) return false;
                    String author = text(selected.get(0), "author_uuid", 36);
                    if (player != null && !author.equals(player))
                        throw new SecurityException("只能删除自己的留言");
                    update(c, "DELETE FROM ph_replies WHERE comment_id=?", commentId);
                    update(c, "DELETE FROM ph_comments WHERE id=?", commentId);
                    playerRevision(c, author);
                    if (player == null)
                        audit(
                                c,
                                actor,
                                "PLAYERHUB_COMMENT_DELETE",
                                obj("entryId", entryId, "commentId", commentId));
                    return true;
                });
        return read(instance, player, entryId, 0, 0, "all", new JsonObject());
    }

    public synchronized JsonObject player(
            String instance, String player, String action, JsonObject payload) throws Exception {
        uuid(player);
        try (Connection c = store.open()) {
            profile(c, player);
        }
        return switch (action) {
            case "markSectionSeen", "markEntrySeen" ->
                    markSeen(instance, player, payload, action.equals("markEntrySeen"));
            case "snapshot" -> snapshot(instance, player);
            case "packs" -> packs(instance, player, (int) number(payload, "page", 0, 0, 100000));
            case "list" ->
                    list(
                            instance,
                            player,
                            stringQuery(payload, Set.of("packId", "page", "search")));
            case "read" -> {
                JsonObject pages = object(payload, "replyPages");
                if (pages.size() > 12) throw new IllegalArgumentException("回复分页数量过多");
                yield read(
                        instance,
                        player,
                        uuid(text(payload, "id", 36)),
                        (int) number(payload, "commentsPage", 0, 0, 100000),
                        0,
                        "all",
                        pages);
            }
            case "like" -> like(instance, player, payload);
            case "comment" -> comment(instance, player, payload);
            case "deleteComment" -> deleteComment(instance, player, player, payload);
            default -> throw new IllegalArgumentException("玩家更新日志操作未注册");
        };
    }

    private static Map<String, String> stringQuery(JsonObject payload, Set<String> keys) {
        Map<String, String> query = new HashMap<>();
        for (String key : keys)
            if (payload.has(key) && !payload.get(key).isJsonNull())
                query.put(key, payload.get(key).getAsString());
        return query;
    }

    public synchronized JsonObject admin(
            String method,
            String path,
            JsonObject payload,
            Map<String, String> query,
            String actor,
            String adminName)
            throws Exception {
        boolean post = method.equals("POST");
        if (!post && !method.equals("GET")) throw new IllegalArgumentException("仅支持 GET / POST");
        if (!post)
            return switch (path) {
                case "/state" -> snapshot("", null);
                case "/packs" -> packs("", null, integer(query, "page", 0, 0, 100000));
                case "/entries" -> list("", null, query);
                case "/entry" ->
                        read(
                                "",
                                null,
                                uuid(query.getOrDefault("id", "")),
                                integer(query, "commentsPage", 0, 0, 100000),
                                integer(query, "likesPage", 0, 0, 100000),
                                query.getOrDefault("commentsFilter", "all"),
                                new JsonObject());
                case "/replies" ->
                        adminReplies(
                                uuid(query.getOrDefault("id", "")),
                                uuid(query.getOrDefault("commentId", "")),
                                integer(query, "page", 0, 0, 100000));
                default -> throw new IllegalArgumentException("更新日志接口不存在");
            };
        return switch (path) {
            case "/entry/save" -> save(actor, payload);
            case "/entry/status" -> status(actor, payload, false);
            case "/entry/pin" -> status(actor, payload, true);
            case "/entry/delete" -> deleteEntry(actor, payload);
            case "/settings" -> saveSettings(actor, payload);
            case "/pack/visibility" -> visibility(actor, payload);
            case "/comment/reply" -> reply(actor, adminName, payload);
            case "/comment/delete" -> deleteComment("", null, actor, payload);
            default -> throw new IllegalArgumentException("更新日志接口不存在");
        };
    }

    /**
     * Strict route and scope allowlist for loopback API tokens. Never exposes deletion, global
     * settings, pack visibility, or comment moderation.
     */
    public synchronized JsonObject tokenAdmin(
            String method,
            String path,
            JsonObject payload,
            Map<String, String> query,
            String actor,
            boolean allowPublish)
            throws Exception {
        boolean post = method.equals("POST");
        if (!post && !method.equals("GET")) {
            throw new IllegalArgumentException("仅支持 GET / POST");
        }
        if (!post) {
            return switch (path) {
                case "/state" -> snapshot("", null);
                case "/packs" -> packs("", null, integer(query, "page", 0, 0, 100000));
                case "/entries" -> list("", null, query);
                case "/entry" ->
                        read(
                                "",
                                null,
                                uuid(query.getOrDefault("id", "")),
                                integer(query, "commentsPage", 0, 0, 100000),
                                integer(query, "likesPage", 0, 0, 100000),
                                query.getOrDefault("commentsFilter", "all"),
                                new JsonObject());
                default -> throw new SecurityException("当前API令牌无权访问此接口");
            };
        }
        return switch (path) {
            case "/entry/save" -> save(actor, payload, !allowPublish);
            case "/entry/status" -> {
                if (!allowPublish) {
                    throw new SecurityException("当前API令牌无权变更发布状态");
                }
                yield status(actor, payload, false);
            }
            case "/entry/pin" -> {
                if (!allowPublish) {
                    throw new SecurityException("当前API令牌无权变更置顶状态");
                }
                yield status(actor, payload, true);
            }
            default -> throw new SecurityException("当前API令牌无权访问此接口");
        };
    }

    /** Strict ProseMirror subset shared with the approved editor. Unknown nodes/attributes are rejected. */
    private static JsonObject document(JsonElement raw) {
        if (!raw.isJsonObject() || raw.toString().getBytes(StandardCharsets.UTF_8).length > 160000)
            throw new IllegalArgumentException("正文文档无效或过大");
        int[] count = {0};
        JsonObject doc = node(raw.getAsJsonObject(), null, 0, count);
        if (!text(doc, "type", 16).equals("doc")) throw new IllegalArgumentException("正文须为doc文档");
        return doc;
    }

    private static JsonObject node(JsonObject in, String parent, int depth, int[] count) {
        if (depth > 16 || ++count[0] > 4000) throw new IllegalArgumentException("正文结构过于复杂");
        String type = text(in, "type", 16);
        if (!Set.of("doc", "paragraph", "heading", "bulletList", "listItem", "hardBreak", "text")
                .contains(type)) throw new IllegalArgumentException("正文包含不支持的节点");
        if (parent == null && !type.equals("doc")
                || parent != null && type.equals("doc")
                || Set.of("paragraph", "heading").contains(Objects.toString(parent, ""))
                        && !Set.of("text", "hardBreak").contains(type)
                || "bulletList".equals(parent) && !type.equals("listItem")
                || "listItem".equals(parent) && !Set.of("paragraph", "bulletList").contains(type)
                || "doc".equals(parent)
                        && !Set.of("paragraph", "heading", "bulletList").contains(type))
            throw new IllegalArgumentException("正文节点层级无效");
        Set<String> keys =
                switch (type) {
                    case "text" -> Set.of("type", "text", "marks");
                    case "heading" -> Set.of("type", "content", "attrs");
                    case "hardBreak" -> Set.of("type");
                    default -> Set.of("type", "content");
                };
        if (!keys.containsAll(in.keySet())) throw new IllegalArgumentException("正文包含不支持的属性");
        JsonObject out = obj("type", type);
        if (type.equals("text")) {
            String text = text(in, "text", 20000);
            if (text.isEmpty()) throw new IllegalArgumentException("正文文本节点为空");
            out.addProperty("text", text);
            if (in.has("marks")) {
                if (!in.get("marks").isJsonArray()) throw new IllegalArgumentException("正文标记无效");
                JsonArray marks = array(in, "marks", 1);
                for (JsonElement mark : marks)
                    if (!mark.isJsonObject()
                            || !mark.getAsJsonObject().keySet().equals(Set.of("type"))
                            || !text(mark.getAsJsonObject(), "type", 16).equals("bold"))
                        throw new IllegalArgumentException("正文仅支持加粗标记");
                if (!marks.isEmpty()) out.add("marks", marks.deepCopy());
            }
        }
        if (type.equals("heading")) {
            JsonObject attrs = object(in, "attrs");
            if (!attrs.keySet().equals(Set.of("level")) || number(attrs, "level", -1, 3, 3) != 3)
                throw new IllegalArgumentException("正文仅支持三级标题");
            out.add("attrs", obj("level", 3));
        }
        if (in.has("content")) {
            if (!in.get("content").isJsonArray()) throw new IllegalArgumentException("正文子节点无效");
            JsonArray children = array(in, "content", 4000), clean = new JsonArray();
            for (JsonElement child : children) {
                if (!child.isJsonObject()) throw new IllegalArgumentException("正文节点无效");
                clean.add(node(child.getAsJsonObject(), type, depth + 1, count));
            }
            if (!clean.isEmpty()) out.add("content", clean);
        }
        return out;
    }

    private static String documentText(JsonObject node) {
        String type = text(node, "type", 16);
        if (type.equals("text")) return text(node, "text", 20000);
        if (type.equals("hardBreak")) return "\n";
        List<String> pieces = new ArrayList<>();
        for (JsonElement child : array(node, "content", 4000))
            pieces.add(documentText(child.getAsJsonObject()));
        return String.join(
                Set.of("doc", "bulletList", "listItem").contains(type) ? "\n" : "", pieces);
    }
}
