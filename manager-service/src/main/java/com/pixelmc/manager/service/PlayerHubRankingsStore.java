package com.pixelmc.manager.service;

import static com.pixelmc.manager.service.ManagerStore.*;
import static com.pixelmc.manager.service.Wire.*;

import cn.pixelmc.dailyfortunes.service.FortuneBackend;

import com.google.gson.*;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;

/** Public, scoped read projections. Sources remain owned by their existing modules. */
public final class PlayerHubRankingsStore {
    public static final List<String> TABLES =
            List.of("ph_ranking_values", "ph_ranking_boards", "ph_ranking_published");
    private static final List<String> BOARDS = List.of("food", "fortunes", "online");
    private static final long MAX_VALUE = 9_007_199_254_740_991L;
    private static final String GLOBAL_SCOPE = "dailyfortunes";
    private static final String UPSERT_VALUE =
            "INSERT INTO"
                + " ph_ranking_values(board,scope_id,player_uuid,player_name,metric_value,updated_at)"
                + " VALUES(?,?,?,?,?,?) ON DUPLICATE KEY UPDATE"
                + " player_name=VALUES(player_name),metric_value=VALUES(metric_value),updated_at=VALUES(updated_at)";
    private static final int PUBLISH_STRIPES = 64;
    private static final Object[] PUBLISH_LOCKS = createPublishLocks();
    private final ManagerStore store;
    private final String epoch = UUID.randomUUID().toString();
    private final AtomicLong changes = new AtomicLong();
    private final AtomicLong[] boardChanges = {
        new AtomicLong(), new AtomicLong(), new AtomicLong()
    };
    private final Object fortuneLock = new Object();
    private final Object fortuneRefreshLock = new Object();
    private final Set<UUID> fortunePlayers = new LinkedHashSet<>();
    private boolean fortuneBaseline = true;
    private long fortuneEpoch;
    private volatile boolean fortuneDirty = true;
    private volatile String syncedFortuneStatus = "";

    private static Object[] createPublishLocks() {
        Object[] locks = new Object[PUBLISH_STRIPES];
        for (int i = 0; i < locks.length; i++) locks[i] = new Object();
        return locks;
    }

    static Object publishLock(String board, String scope) {
        int h = (board + "\0" + scope).hashCode();
        h ^= (h >>> 16);
        return PUBLISH_LOCKS[h & (PUBLISH_STRIPES - 1)];
    }

    public PlayerHubRankingsStore(ManagerStore store) {
        this.store = store;
    }

    public String revision() {
        return epoch + ":" + changes.get();
    }

    public void changed() {
        changed(7);
    }

    public void changed(int mask) {
        changes.incrementAndGet();
        for (int index = 0; index < BOARDS.size(); index++)
            if ((mask & (1 << index)) != 0) boardChanges[index].incrementAndGet();
    }

    public JsonObject revisions() {
        JsonObject result = new JsonObject();
        for (int index = 0; index < BOARDS.size(); index++)
            result.addProperty(BOARDS.get(index), epoch + ":" + boardChanges[index].get());
        return result;
    }

    public void migrate() throws Exception {
        try (Connection connection = store.open()) {
            update(
                    connection,
                    "CREATE TABLE IF NOT EXISTS ph_ranking_values(board VARCHAR(16) CHARACTER SET"
                        + " ascii NOT NULL,scope_id VARCHAR(64) CHARACTER SET ascii NOT"
                        + " NULL,player_uuid CHAR(36) CHARACTER SET ascii NOT NULL,player_name"
                        + " VARCHAR(64) NOT NULL,metric_value BIGINT NOT NULL,updated_at BIGINT NOT"
                        + " NULL,PRIMARY KEY(board,scope_id,player_uuid),KEY"
                        + " ranking_value(board,scope_id,metric_value,player_uuid),KEY"
                        + " ranking_player(player_uuid)) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
            update(
                    connection,
                    "CREATE TABLE IF NOT EXISTS ph_ranking_boards(board VARCHAR(16) CHARACTER SET"
                        + " ascii NOT NULL,scope_id VARCHAR(64) CHARACTER SET ascii NOT"
                        + " NULL,source_status VARCHAR(16) NOT NULL,revision BIGINT NOT NULL"
                        + " DEFAULT 0,previous_revision BIGINT NOT NULL DEFAULT 0,previous_at"
                        + " BIGINT NOT NULL DEFAULT 0,dirty BOOLEAN NOT NULL DEFAULT"
                        + " TRUE,published_at BIGINT NOT NULL DEFAULT 0,PRIMARY"
                        + " KEY(board,scope_id)) ENGINE=InnoDB");
            update(
                    connection,
                    "CREATE TABLE IF NOT EXISTS ph_ranking_published(board VARCHAR(16) CHARACTER"
                        + " SET ascii NOT NULL,scope_id VARCHAR(64) CHARACTER SET ascii NOT"
                        + " NULL,revision BIGINT NOT NULL,player_uuid CHAR(36) CHARACTER SET ascii"
                        + " NOT NULL,metric_value BIGINT NOT NULL,rank_value BIGINT NOT"
                        + " NULL,position_value BIGINT NOT NULL,PRIMARY"
                        + " KEY(board,scope_id,revision,player_uuid),KEY"
                        + " ranking_page(board,scope_id,revision,position_value),KEY"
                        + " ranking_owner(player_uuid)) ENGINE=InnoDB");
        }
    }

    private static boolean source(Connection c, String board, String scope, String status)
            throws Exception {
        List<JsonObject> existing =
                rows(
                        c,
                        "SELECT source_status FROM ph_ranking_boards WHERE board=? AND scope_id=?"
                            + " FOR UPDATE",
                        board,
                        scope);
        if (!existing.isEmpty() && text(existing.get(0), "source_status", 16).equals(status))
            return false;
        update(
                c,
                "INSERT INTO ph_ranking_boards(board,scope_id,source_status) VALUES(?,?,?) "
                        + "ON DUPLICATE KEY UPDATE source_status=VALUES(source_status),dirty=TRUE",
                board,
                scope,
                status);
        return true;
    }

    /** Called inside the existing authenticated telemetry transaction, after stats acceptance. */
    public int ingest(Connection c, String archive, JsonObject packet) throws Exception {
        JsonObject metadata = object(object(packet, "snapshot"), "foodCompatibility");
        String foodStatus = metadata.has("status") ? text(metadata, "status", 16) : "unsupported";
        if (!Set.of("ready", "unsupported", "unavailable").contains(foodStatus))
            foodStatus = "unavailable";
        // Match the snapshot publication lock order across simultaneous telemetry and reads.
        int changedMask = source(c, "food", archive, foodStatus) ? 1 : 0;
        if (source(c, "online", archive, "ready")) changedMask |= 4;
        Map<String, JsonObject> observed = new LinkedHashMap<>();
        for (String key : List.of("stats", "players"))
            for (JsonElement raw : array(packet, key, 10000)) {
                JsonObject entry = raw.getAsJsonObject();
                if (!bool(entry, "fake", false)) observed.put(uuid(text(entry, "id", 36)), entry);
            }
        List<String> ids = new ArrayList<>(observed.keySet());
        boolean onlineChanged = false, foodChanged = false;
        try (PreparedStatement write = c.prepareStatement(UPSERT_VALUE)) {
            for (int offset = 0; offset < ids.size(); offset += 250) {
                List<String> batch = ids.subList(offset, Math.min(ids.size(), offset + 250));
                List<Object> parameters = new ArrayList<>();
                parameters.add(archive);
                parameters.addAll(batch);
                String placeholders = String.join(",", Collections.nCopies(batch.size(), "?"));
                List<JsonObject> accepted =
                        rows(
                                c,
                                "SELECT p.uuid,p.name,p.total_ms,o.metric_value"
                                    + " old_online,o.player_name online_name,f.metric_value"
                                    + " old_food,f.player_name food_name FROM pm_players p JOIN"
                                    + " pm_profiles g ON g.uuid=p.uuid LEFT JOIN ph_ranking_values"
                                    + " o ON o.board='online' AND o.scope_id=p.archive_id AND"
                                    + " o.player_uuid=p.uuid LEFT JOIN ph_ranking_values f ON"
                                    + " f.board='food' AND f.scope_id=p.archive_id AND"
                                    + " f.player_uuid=p.uuid WHERE p.archive_id=? AND p.uuid IN("
                                        + placeholders
                                        + ") AND p.uuid NOT IN(SELECT uuid FROM"
                                        + " pm_profile_exclusions)",
                                parameters.toArray());
                for (JsonObject stats : accepted) {
                    String player = stats.get("uuid").getAsString(),
                            name = stats.get("name").getAsString();
                    long online = stats.get("total_ms").getAsLong();
                    if (different(stats, "old_online", "online_name", online, name)) {
                        addValue(write, "online", archive, player, name, online);
                        onlineChanged = true;
                    }
                    JsonObject incoming = observed.get(player);
                    if (foodStatus.equals("ready") && incoming.has("effectiveFoods")) {
                        long count = number(incoming, "effectiveFoods", -1, 0, MAX_VALUE);
                        if (different(stats, "old_food", "food_name", count, name)) {
                            addValue(write, "food", archive, player, name, count);
                            foodChanged = true;
                        }
                    }
                }
                write.executeBatch();
                write.clearBatch();
            }
        }
        if (onlineChanged)
            update(
                    c,
                    "UPDATE ph_ranking_boards SET dirty=TRUE WHERE board='online' AND scope_id=?",
                    archive);
        if (foodChanged)
            update(
                    c,
                    "UPDATE ph_ranking_boards SET dirty=TRUE WHERE board='food' AND scope_id=?",
                    archive);
        return changedMask | (onlineChanged ? 4 : 0) | (foodChanged ? 1 : 0);
    }

    private static boolean different(
            JsonObject row, String valueKey, String nameKey, long value, String name) {
        return row.get(valueKey).isJsonNull()
                || row.get(valueKey).getAsLong() != value
                || !name.equals(row.get(nameKey).getAsString());
    }

    private static void addValue(
            PreparedStatement write,
            String board,
            String scope,
            String player,
            String name,
            long value)
            throws Exception {
        if (value < 0 || value > MAX_VALUE) throw new IllegalArgumentException("排行数值超出范围");
        write.setString(1, board);
        write.setString(2, scope);
        write.setString(3, player);
        write.setString(4, name);
        write.setLong(5, value);
        write.setLong(6, System.currentTimeMillis());
        write.addBatch();
    }

    public void fortuneChanged(UUID player) {
        synchronized (fortuneLock) {
            if (fortunePlayers.size() >= 10000) {
                fortunePlayers.clear();
                fortuneBaseline = true;
            } else fortunePlayers.add(player);
            fortuneEpoch++;
            fortuneDirty = true;
        }
        changed(2);
    }

    public void invalidateAll() throws Exception {
        synchronized (fortuneLock) {
            fortuneBaseline = true;
            fortunePlayers.clear();
            fortuneEpoch++;
            fortuneDirty = true;
            syncedFortuneStatus = "";
        }
        try (Connection c = store.open()) {
            update(c, "UPDATE ph_ranking_boards SET dirty=TRUE");
        }
        changed();
    }

    void refreshFortunesIfNeeded(FortuneBackend fortunes) throws Exception {
        String expected = fortunes == null ? "unsupported" : "ready";
        if (fortunes == null && "unsupported".equals(syncedFortuneStatus)) return;
        if (fortunes != null && !fortuneDirty && expected.equals(syncedFortuneStatus)) return;
        refreshFortunes(fortunes);
    }

    private void refreshFortunes(FortuneBackend fortunes) throws Exception {
        synchronized (fortuneRefreshLock) {
            boolean doBaseline;
            List<UUID> pendingPlayers;
            synchronized (fortuneLock) {
                if (fortunes == null && "unsupported".equals(syncedFortuneStatus)) return;
                if (fortunes != null && !fortuneDirty && "ready".equals(syncedFortuneStatus))
                    return;
                doBaseline = fortuneBaseline;
                if (fortunes != null) {
                    pendingPlayers = doBaseline ? List.of() : new ArrayList<>(fortunePlayers);
                    fortuneBaseline = false;
                    fortunePlayers.clear();
                } else {
                    pendingPlayers = List.of();
                }
            }

            boolean committedReady = false;
            try {
                String status = fortunes == null ? "unsupported" : "ready";
                Map<UUID, Long> values = Map.of();
                try {
                    if (status.equals("ready")) {
                        if (doBaseline) values = fortunes.archivedKindCounts();
                        else if (!pendingPlayers.isEmpty()) {
                            Map<UUID, Long> selected = new LinkedHashMap<>();
                            for (UUID player : pendingPlayers)
                                selected.put(player, fortunes.archivedKindCount(player));
                            values = selected;
                        }
                    }
                } catch (RuntimeException unavailable) {
                    status = "unavailable";
                }

                try (Connection c = store.open()) {
                    c.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
                    c.setAutoCommit(false);
                    try {
                        source(c, "fortunes", GLOBAL_SCOPE, status);
                        if (status.equals("ready")) {
                            boolean dataChanged = doBaseline;
                            if (doBaseline) {
                                update(
                                        c,
                                        "DELETE FROM ph_ranking_values WHERE board='fortunes' AND"
                                            + " scope_id=?",
                                        GLOBAL_SCOPE);
                                update(
                                        c,
                                        "UPDATE ph_ranking_boards SET dirty=TRUE WHERE"
                                            + " board='fortunes' AND scope_id=?",
                                        GLOBAL_SCOPE);
                            }
                            List<UUID> ids = new ArrayList<>(values.keySet());
                            try (PreparedStatement write = c.prepareStatement(UPSERT_VALUE)) {
                                for (int offset = 0; offset < ids.size(); offset += 250) {
                                    List<UUID> batch =
                                            ids.subList(offset, Math.min(ids.size(), offset + 250));
                                    String placeholders =
                                            String.join(
                                                    ",", Collections.nCopies(batch.size(), "?"));
                                    List<JsonObject> profiles =
                                            rows(
                                                    c,
                                                    "SELECT p.uuid,p.name,v.metric_value"
                                                        + " old_value,v.player_name old_name FROM"
                                                        + " pm_profiles p LEFT JOIN"
                                                        + " ph_ranking_values v ON"
                                                        + " v.board='fortunes' AND"
                                                        + " v.scope_id='dailyfortunes' AND"
                                                        + " v.player_uuid=p.uuid WHERE p.uuid IN("
                                                            + placeholders
                                                            + ") AND NOT EXISTS(SELECT 1 FROM"
                                                            + " pm_profile_exclusions e WHERE"
                                                            + " e.uuid=p.uuid)",
                                                    batch.stream().map(UUID::toString).toArray());
                                    for (JsonObject profile : profiles) {
                                        UUID player =
                                                UUID.fromString(profile.get("uuid").getAsString());
                                        String name = profile.get("name").getAsString();
                                        if (different(
                                                profile,
                                                "old_value",
                                                "old_name",
                                                values.get(player),
                                                name)) {
                                            addValue(
                                                    write,
                                                    "fortunes",
                                                    GLOBAL_SCOPE,
                                                    player.toString(),
                                                    name,
                                                    values.get(player));
                                            dataChanged = true;
                                        }
                                    }
                                    write.executeBatch();
                                    write.clearBatch();
                                }
                            }
                            if (dataChanged)
                                update(
                                        c,
                                        "UPDATE ph_ranking_boards SET dirty=TRUE WHERE"
                                            + " board='fortunes' AND scope_id=?",
                                        GLOBAL_SCOPE);
                        }
                        c.commit();
                        committedReady = status.equals("ready");
                        synchronized (fortuneLock) {
                            if (committedReady) {
                                fortuneDirty = fortuneBaseline || !fortunePlayers.isEmpty();
                                syncedFortuneStatus = "ready";
                            } else if (status.equals("unsupported")) {
                                syncedFortuneStatus = "unsupported";
                            } else {
                                restorePendingFortunesLocked(doBaseline, pendingPlayers);
                                syncedFortuneStatus = "";
                            }
                        }
                    } catch (Exception error) {
                        c.rollback();
                        throw error;
                    }
                }
            } catch (Exception | Error failure) {
                if (fortunes != null && !committedReady) {
                    synchronized (fortuneLock) {
                        restorePendingFortunesLocked(doBaseline, pendingPlayers);
                        syncedFortuneStatus = "";
                    }
                }
                throw failure;
            }
        }
    }

    private void restorePendingFortunesLocked(boolean doBaseline, List<UUID> pendingPlayers) {
        if (doBaseline) {
            fortuneBaseline = true;
            fortunePlayers.clear();
        } else if (!fortuneBaseline && !pendingPlayers.isEmpty()) {
            if (fortunePlayers.size() + pendingPlayers.size() >= 10000) {
                fortunePlayers.clear();
                fortuneBaseline = true;
            } else {
                fortunePlayers.addAll(pendingPlayers);
            }
        }
        fortuneEpoch++;
        fortuneDirty = true;
    }

    static record BoardKey(String board, String scope) {}

    static record BoardState(
            String board,
            String scope,
            String status,
            long revision,
            long previousRevision,
            long previousAt,
            boolean dirty,
            long publishedAt) {
        boolean needsPublish() {
            return "ready".equals(status) && dirty;
        }
    }

    static boolean rowTruth(JsonObject row, String key) {
        if (row == null || !row.has(key) || row.get(key).isJsonNull()) return false;
        JsonElement el = row.get(key);
        return el.isJsonPrimitive()
                && (el.getAsJsonPrimitive().isBoolean() ? el.getAsBoolean() : el.getAsLong() != 0L);
    }

    private static BoardState toBoardState(JsonObject row) {
        return new BoardState(
                row.get("board").getAsString(),
                row.get("scope_id").getAsString(),
                row.get("source_status").getAsString(),
                row.get("revision").getAsLong(),
                row.get("previous_revision").getAsLong(),
                row.get("previous_at").getAsLong(),
                rowTruth(row, "dirty"),
                row.get("published_at").getAsLong());
    }

    static Map<BoardKey, BoardState> loadBoardStates(Connection c, List<BoardKey> keys)
            throws Exception {
        Map<BoardKey, BoardState> map = new LinkedHashMap<>();
        if (keys.isEmpty()) return map;
        StringBuilder sql =
                new StringBuilder(
                        "SELECT"
                            + " board,scope_id,source_status,revision,previous_revision,previous_at,dirty,published_at"
                            + " FROM ph_ranking_boards WHERE ");
        List<Object> args = new ArrayList<>(keys.size() * 2);
        for (int i = 0; i < keys.size(); i++) {
            if (i > 0) sql.append(" OR ");
            sql.append("(board=? AND scope_id=?)");
            args.add(keys.get(i).board());
            args.add(keys.get(i).scope());
        }
        for (JsonObject row : rows(c, sql.toString(), args.toArray())) {
            BoardState st = toBoardState(row);
            map.put(new BoardKey(st.board(), st.scope()), st);
        }
        return map;
    }

    /**
     * Publishes a single (board, scope) inside its own short READ COMMITTED transaction under a
     * per-board striped JVM lock + single-row FOR UPDATE, guaranteeing zero deadlock with ingest
     * and zero lost dirty flags.
     */
    static BoardState publishIfDirty(
            ManagerStore store, String board, String scope, String defaultMissingStatus)
            throws Exception {
        synchronized (publishLock(board, scope)) {
            try (Connection c = store.open()) {
                c.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
                c.setAutoCommit(false);
                try {
                    List<JsonObject> states =
                            rows(
                                    c,
                                    "SELECT"
                                        + " board,scope_id,source_status,revision,previous_revision,previous_at,dirty,published_at"
                                        + " FROM ph_ranking_boards WHERE board=? AND scope_id=? FOR"
                                        + " UPDATE",
                                    board,
                                    scope);
                    if (states.isEmpty()) {
                        update(
                                c,
                                "INSERT IGNORE INTO ph_ranking_boards(board,scope_id,source_status)"
                                    + " VALUES(?,?,?)",
                                board,
                                scope,
                                defaultMissingStatus);
                        states =
                                rows(
                                        c,
                                        "SELECT"
                                            + " board,scope_id,source_status,revision,previous_revision,previous_at,dirty,published_at"
                                            + " FROM ph_ranking_boards WHERE board=? AND scope_id=?"
                                            + " FOR UPDATE",
                                        board,
                                        scope);
                    }
                    BoardState state = toBoardState(states.get(0));
                    if (!state.needsPublish()) {
                        c.commit();
                        return state;
                    }
                    long previous = state.revision();
                    long next = Math.addExact(previous, 1);
                    update(
                            c,
                            "INSERT INTO"
                                + " ph_ranking_published(board,scope_id,revision,player_uuid,metric_value,rank_value,position_value)"
                                + " SELECT ?,?,?,v.player_uuid,v.metric_value,RANK() OVER(ORDER BY"
                                + " v.metric_value DESC),ROW_NUMBER() OVER(ORDER BY v.metric_value"
                                + " DESC,v.player_uuid ASC) FROM ph_ranking_values v JOIN"
                                + " pm_profiles p ON p.uuid=v.player_uuid WHERE v.board=? AND"
                                + " v.scope_id=? AND v.metric_value>0 AND NOT EXISTS(SELECT 1 FROM"
                                + " pm_profile_exclusions e WHERE e.uuid=p.uuid)",
                            board,
                            scope,
                            next,
                            board,
                            scope);
                    long at = System.currentTimeMillis();
                    long previousAt = state.publishedAt();
                    update(
                            c,
                            "UPDATE ph_ranking_boards SET"
                                + " revision=?,previous_revision=?,previous_at=?,dirty=FALSE,published_at=?"
                                + " WHERE board=? AND scope_id=?",
                            next,
                            previous,
                            previousAt,
                            at,
                            board,
                            scope);
                    update(
                            c,
                            "DELETE FROM ph_ranking_published WHERE board=? AND scope_id=? AND"
                                + " revision<?",
                            board,
                            scope,
                            Math.max(0, previous - 1));
                    c.commit();
                    return new BoardState(
                            board, scope, state.status(), next, previous, previousAt, false, at);
                } catch (Exception error) {
                    c.rollback();
                    throw error;
                }
            }
        }
    }

    static record ReadyTarget(String board, String scope, long revision, long previous) {}

    static Map<BoardKey, JsonObject> loadOwnRows(
            Connection c, List<ReadyTarget> targets, String viewerUuid) throws Exception {
        Map<BoardKey, JsonObject> map = new LinkedHashMap<>();
        if (targets.isEmpty()) return map;
        StringBuilder sql = new StringBuilder();
        List<Object> args = new ArrayList<>(targets.size() * 5);
        for (int i = 0; i < targets.size(); i++) {
            ReadyTarget t = targets.get(i);
            if (i > 0) sql.append(" UNION ALL ");
            if (t.previous() > 0) {
                sql.append(
                        "SELECT"
                            + " r.board,r.scope_id,r.player_uuid,p.name,r.metric_value,r.rank_value,r.position_value,old.rank_value"
                            + " AS previous_rank FROM ph_ranking_published r JOIN pm_profiles p ON"
                            + " p.uuid=r.player_uuid LEFT JOIN ph_ranking_published old ON"
                            + " old.board=r.board AND old.scope_id=r.scope_id AND old.revision=?"
                            + " AND old.player_uuid=r.player_uuid WHERE r.board=? AND r.scope_id=?"
                            + " AND r.revision=? AND r.player_uuid=? AND NOT EXISTS(SELECT 1 FROM"
                            + " pm_profile_exclusions e WHERE e.uuid=p.uuid)");
                args.add(t.previous());
                args.add(t.board());
                args.add(t.scope());
                args.add(t.revision());
                args.add(viewerUuid);
            } else {
                sql.append(
                        "SELECT"
                            + " r.board,r.scope_id,r.player_uuid,p.name,r.metric_value,r.rank_value,r.position_value,NULL"
                            + " AS previous_rank FROM ph_ranking_published r JOIN pm_profiles p ON"
                            + " p.uuid=r.player_uuid WHERE r.board=? AND r.scope_id=? AND"
                            + " r.revision=? AND r.player_uuid=? AND NOT EXISTS(SELECT 1 FROM"
                            + " pm_profile_exclusions e WHERE e.uuid=p.uuid)");
                args.add(t.board());
                args.add(t.scope());
                args.add(t.revision());
                args.add(viewerUuid);
            }
        }
        for (JsonObject row : rows(c, sql.toString(), args.toArray())) {
            map.put(
                    new BoardKey(row.get("board").getAsString(), row.get("scope_id").getAsString()),
                    row);
        }
        return map;
    }

    static Map<BoardKey, Long> loadTotals(Connection c, List<ReadyTarget> targets)
            throws Exception {
        Map<BoardKey, Long> map = new LinkedHashMap<>();
        if (targets.isEmpty()) return map;
        StringBuilder sql = new StringBuilder();
        List<Object> args = new ArrayList<>(targets.size() * 5);
        for (int i = 0; i < targets.size(); i++) {
            ReadyTarget t = targets.get(i);
            if (i > 0) sql.append(" UNION ALL ");
            sql.append(
                    "SELECT ? AS board,? AS scope_id,COUNT(*) AS count_value FROM"
                        + " ph_ranking_published r JOIN pm_profiles p ON p.uuid=r.player_uuid WHERE"
                        + " r.board=? AND r.scope_id=? AND r.revision=? AND NOT EXISTS(SELECT 1"
                        + " FROM pm_profile_exclusions e WHERE e.uuid=p.uuid)");
            args.add(t.board());
            args.add(t.scope());
            args.add(t.board());
            args.add(t.scope());
            args.add(t.revision());
        }
        for (JsonObject row : rows(c, sql.toString(), args.toArray())) {
            map.put(
                    new BoardKey(row.get("board").getAsString(), row.get("scope_id").getAsString()),
                    row.get("count_value").getAsLong());
        }
        return map;
    }

    static Map<BoardKey, Long> loadUnrankedSelfValues(
            Connection c, List<BoardKey> keys, String viewerUuid) throws Exception {
        Map<BoardKey, Long> map = new LinkedHashMap<>();
        if (keys.isEmpty()) return map;
        StringBuilder sql =
                new StringBuilder(
                        "SELECT board,scope_id,metric_value FROM ph_ranking_values WHERE"
                            + " player_uuid=? AND (");
        List<Object> args = new ArrayList<>(1 + keys.size() * 2);
        args.add(viewerUuid);
        for (int i = 0; i < keys.size(); i++) {
            if (i > 0) sql.append(" OR ");
            sql.append("(board=? AND scope_id=?)");
            args.add(keys.get(i).board());
            args.add(keys.get(i).scope());
        }
        sql.append(')');
        for (JsonObject row : rows(c, sql.toString(), args.toArray())) {
            map.put(
                    new BoardKey(row.get("board").getAsString(), row.get("scope_id").getAsString()),
                    row.get("metric_value").getAsLong());
        }
        return map;
    }

    static List<JsonObject> loadRankedSlice(
            Connection c,
            String board,
            String scope,
            long revision,
            long previous,
            int limit,
            int offset)
            throws Exception {
        if (limit <= 0) return List.of();
        if (previous > 0) {
            return rows(
                    c,
                    "SELECT"
                        + " t.player_uuid,t.name,t.metric_value,t.rank_value,t.position_value,old.rank_value"
                        + " AS previous_rank FROM (SELECT"
                        + " r.board,r.scope_id,r.player_uuid,p.name,r.metric_value,r.rank_value,r.position_value"
                        + " FROM ph_ranking_published r JOIN pm_profiles p ON p.uuid=r.player_uuid"
                        + " WHERE r.board=? AND r.scope_id=? AND r.revision=? AND NOT EXISTS(SELECT"
                        + " 1 FROM pm_profile_exclusions e WHERE e.uuid=p.uuid) ORDER BY"
                        + " r.position_value LIMIT ? OFFSET ?) t LEFT JOIN ph_ranking_published old"
                        + " ON old.board=t.board AND old.scope_id=t.scope_id AND old.revision=? AND"
                        + " old.player_uuid=t.player_uuid ORDER BY t.position_value",
                    board,
                    scope,
                    revision,
                    limit,
                    offset,
                    previous);
        }
        return rows(
                c,
                "SELECT r.player_uuid,p.name,r.metric_value,r.rank_value,r.position_value,NULL AS"
                    + " previous_rank FROM ph_ranking_published r JOIN pm_profiles p ON"
                    + " p.uuid=r.player_uuid WHERE r.board=? AND r.scope_id=? AND r.revision=? AND"
                    + " NOT EXISTS(SELECT 1 FROM pm_profile_exclusions e WHERE e.uuid=p.uuid) ORDER"
                    + " BY r.position_value LIMIT ? OFFSET ?",
                board,
                scope,
                revision,
                limit,
                offset);
    }

    static String lookupActiveViewerName(Connection c, String viewerUuid) throws Exception {
        List<JsonObject> profile =
                rows(
                        c,
                        "SELECT name FROM pm_profiles WHERE uuid=? AND NOT EXISTS(SELECT 1 FROM"
                            + " pm_profile_exclusions e WHERE e.uuid=pm_profiles.uuid)",
                        viewerUuid);
        return profile.isEmpty() ? null : profile.get(0).get("name").getAsString();
    }

    static Connection openReadSnapshot(ManagerStore store) throws Exception {
        Connection c = store.open();
        try {
            c.setReadOnly(true);
            c.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            c.setAutoCommit(false);
            return c;
        } catch (Exception err) {
            c.close();
            throw err;
        }
    }

    static record CleanBoards(Map<BoardKey, BoardState> states, boolean reopened) {}

    static CleanBoards ensureCleanBoards(
            ManagerStore store,
            Connection readConn,
            List<BoardKey> keys,
            java.util.function.Function<String, String> defaultStatusForBoard)
            throws Exception {
        Map<BoardKey, BoardState> states = loadBoardStates(readConn, keys);
        List<BoardKey> toPublish = null;
        for (BoardKey key : keys) {
            BoardState st = states.get(key);
            if (st == null || st.needsPublish()) {
                if (toPublish == null) toPublish = new ArrayList<>();
                toPublish.add(key);
            }
        }
        if (toPublish == null) return new CleanBoards(states, false);

        // End the initial read snapshot before publishing so the reopened snapshot observes
        // every committed publication atomically without ever holding read+write locks together.
        readConn.rollback();
        toPublish.sort(Comparator.comparing(BoardKey::board).thenComparing(BoardKey::scope));
        for (BoardKey key : toPublish) {
            publishIfDirty(
                    store, key.board(), key.scope(), defaultStatusForBoard.apply(key.board()));
        }
        return new CleanBoards(loadBoardStates(readConn, keys), true);
    }

    private static String activeArchive(Connection c, String instance) throws Exception {
        List<JsonObject> active =
                rows(
                        c,
                        "SELECT a.id FROM pm_instances i JOIN pm_archives a ON"
                            + " a.id=i.active_archive AND a.world_id=i.world_id WHERE i.id=? AND"
                            + " a.status='active'",
                        id(instance));
        if (active.isEmpty()) throw new IllegalStateException("当前服务器尚未绑定活动存档");
        return active.get(0).get("id").getAsString();
    }

    private static String token(String board, String scope, long revision) {
        return board + ":" + scope + ":" + revision;
    }

    private static String board(JsonObject query) {
        String result = text(query, "board", 16);
        if (!BOARDS.contains(result)) throw new IllegalArgumentException("排行类别无效");
        return result;
    }

    private record EffectiveRevision(
            String status, long revision, long previous, long publishedAt) {}

    private static EffectiveRevision resolveRevision(
            BoardState state, String board, String scope, String expected) {
        String status = state.status();
        long revision = state.revision();
        long previous = state.previousRevision();
        long publishedAt = state.publishedAt();
        if (!expected.isEmpty() && !expected.equals(token(board, scope, revision))) {
            if (previous <= 0 || !expected.equals(token(board, scope, previous)))
                throw new IllegalStateException("排行已更新，请重新读取当前榜单");
            revision = previous;
            previous = Math.max(0, revision - 1);
            publishedAt = state.previousAt();
        }
        return new EffectiveRevision(status, revision, previous, publishedAt);
    }

    private static JsonObject buildBoardDto(
            String board,
            String scope,
            UUID viewer,
            String viewerName,
            boolean hasProfile,
            EffectiveRevision rev,
            int page,
            int size,
            long total,
            List<JsonObject> pageRows,
            JsonObject ownRow,
            Long unrankedSelfValue) {
        String status = rev.status();
        JsonObject result = new JsonObject();
        result.addProperty("schemaVersion", 1);
        result.addProperty("board", board);
        result.addProperty("supported", !status.equals("unsupported"));
        result.addProperty("period", "all");
        result.addProperty("ranking", "competition");
        result.add(
                "scope",
                JSON.toJsonTree(
                        Map.of(
                                "kind",
                                board.equals("fortunes") ? "global" : "archive",
                                "id",
                                scope,
                                "label",
                                board.equals("fortunes") ? "全局收藏" : "本存档")));
        result.addProperty(
                "unit",
                board.equals("food") ? "foods" : board.equals("fortunes") ? "fortunes" : "ms");
        result.add(
                "viewer",
                JSON.toJsonTree(Map.of("playerId", viewer.toString(), "name", viewerName)));
        result.add("rows", new JsonArray());
        result.add("self", JsonNull.INSTANCE);
        result.add("total", JsonNull.INSTANCE);
        result.add("updatedAt", JsonNull.INSTANCE);
        result.add("revision", JsonNull.INSTANCE);
        result.add("comparisonRevision", JsonNull.INSTANCE);
        if (status.equals("ready")) {
            JsonArray entries = new JsonArray();
            for (JsonObject row : pageRows) entries.add(publicRow(row));
            result.add("rows", entries);
            result.addProperty("total", total);
            result.addProperty("updatedAt", rev.publishedAt());
            result.addProperty("revision", token(board, scope, rev.revision()));
            if (rev.previous() > 0)
                result.addProperty("comparisonRevision", token(board, scope, rev.previous()));
            if (ownRow != null) result.add("self", publicRow(ownRow));
            else if (hasProfile) {
                JsonObject self = new JsonObject();
                self.addProperty("playerId", viewer.toString());
                self.addProperty("name", viewerName);
                self.add("rank", JsonNull.INSTANCE);
                self.add("rankDelta", JsonNull.INSTANCE);
                self.add("value", JsonNull.INSTANCE);
                if (unrankedSelfValue != null) self.addProperty("value", unrankedSelfValue);
                else if (board.equals("fortunes")) self.addProperty("value", 0);
                result.add("self", self);
            }
            if (total == 0) {
                status = "empty";
                result.add("self", JsonNull.INSTANCE);
                result.add("comparisonRevision", JsonNull.INSTANCE);
            }
        }
        result.addProperty("status", status);
        result.addProperty("page", page);
        result.addProperty("size", size);
        return result;
    }

    private static JsonObject publicRow(JsonObject row) {
        JsonObject result = new JsonObject();
        String player = row.get("player_uuid").getAsString();
        result.addProperty("playerId", player);
        result.add("name", row.get("name"));
        result.add("rank", row.get("rank_value"));
        result.add("value", row.get("metric_value"));
        if (row.get("previous_rank").isJsonNull()) result.add("rankDelta", JsonNull.INSTANCE);
        else
            result.addProperty(
                    "rankDelta",
                    row.get("previous_rank").getAsLong() - row.get("rank_value").getAsLong());
        result.add(
                "avatar",
                JSON.toJsonTree(
                        Map.of("url", "/api/avatars/" + player + ".png", "version", "platform")));
        return result;
    }

    public JsonObject player(
            String instance, UUID viewer, String action, JsonObject query, FortuneBackend fortunes)
            throws Exception {
        if (!Set.of("snapshot", "page", "aroundMe", "window").contains(action))
            throw new IllegalArgumentException("排行操作无效");
        Set<String> allowed =
                switch (action) {
                    case "snapshot" -> Set.of();
                    case "page" -> Set.of("board", "page", "revision");
                    case "window" -> Set.of("board", "page", "count");
                    default -> Set.of("board", "revision");
                };
        if (!allowed.containsAll(query.keySet()))
            throw new IllegalArgumentException("排行请求包含不支持的字段");
        if (action.equals("snapshot") || board(query).equals("fortunes"))
            refreshFortunesIfNeeded(fortunes);

        try (Connection c = openReadSnapshot(store)) {
            try {
                String viewerUuid = viewer.toString();
                String viewerName = lookupActiveViewerName(c, viewerUuid);
                if (viewerName == null) throw new SecurityException("玩家资料尚未完成入服确认");

                JsonObject result;
                if (action.equals("snapshot")) {
                    String archive = activeArchive(c, instance);
                    List<BoardKey> keys = new ArrayList<>(BOARDS.size());
                    for (String b : BOARDS)
                        keys.add(new BoardKey(b, b.equals("fortunes") ? GLOBAL_SCOPE : archive));
                    CleanBoards clean = ensureCleanBoards(store, c, keys, b -> "unavailable");
                    Map<BoardKey, BoardState> states = clean.states();
                    if (clean.reopened()) {
                        viewerName = lookupActiveViewerName(c, viewerUuid);
                        if (viewerName == null) throw new SecurityException("玩家资料尚未完成入服确认");
                    }

                    List<ReadyTarget> readyTargets = new ArrayList<>();
                    Map<BoardKey, EffectiveRevision> revisions = new LinkedHashMap<>();
                    for (BoardKey key : keys) {
                        EffectiveRevision rev =
                                resolveRevision(states.get(key), key.board(), key.scope(), "");
                        revisions.put(key, rev);
                        if ("ready".equals(rev.status())) {
                            readyTargets.add(
                                    new ReadyTarget(
                                            key.board(),
                                            key.scope(),
                                            rev.revision(),
                                            rev.previous()));
                        }
                    }

                    Map<BoardKey, JsonObject> ownMap = loadOwnRows(c, readyTargets, viewerUuid);
                    Map<BoardKey, Long> totalMap = loadTotals(c, readyTargets);
                    List<BoardKey> unrankedKeys = new ArrayList<>();
                    for (ReadyTarget t : readyTargets) {
                        BoardKey k = new BoardKey(t.board(), t.scope());
                        if (!ownMap.containsKey(k) && totalMap.getOrDefault(k, 0L) > 0L)
                            unrankedKeys.add(k);
                    }
                    Map<BoardKey, Long> unrankedValues =
                            loadUnrankedSelfValues(c, unrankedKeys, viewerUuid);

                    JsonObject boards = new JsonObject();
                    for (BoardKey key : keys) {
                        EffectiveRevision rev = revisions.get(key);
                        long total = totalMap.getOrDefault(key, 0L);
                        List<JsonObject> slice =
                                "ready".equals(rev.status()) && total > 0L
                                        ? loadRankedSlice(
                                                c,
                                                key.board(),
                                                key.scope(),
                                                rev.revision(),
                                                rev.previous(),
                                                20,
                                                0)
                                        : List.of();
                        boards.add(
                                key.board(),
                                buildBoardDto(
                                        key.board(),
                                        key.scope(),
                                        viewer,
                                        viewerName,
                                        true,
                                        rev,
                                        0,
                                        20,
                                        total,
                                        slice,
                                        ownMap.get(key),
                                        unrankedValues.get(key)));
                    }
                    result = new JsonObject();
                    result.addProperty("schemaVersion", 1);
                    result.add("boards", boards);
                } else if (action.equals("window")) {
                    String b = board(query);
                    int first = (int) number(query, "page", 0, 0, 100000);
                    int count = (int) number(query, "count", 1, 1, 5);
                    String scope = b.equals("fortunes") ? GLOBAL_SCOPE : activeArchive(c, instance);
                    BoardKey key = new BoardKey(b, scope);
                    CleanBoards clean =
                            ensureCleanBoards(store, c, List.of(key), ignored -> "unavailable");
                    Map<BoardKey, BoardState> states = clean.states();
                    if (clean.reopened()) {
                        viewerName = lookupActiveViewerName(c, viewerUuid);
                        if (viewerName == null) throw new SecurityException("玩家资料尚未完成入服确认");
                    }

                    EffectiveRevision rev = resolveRevision(states.get(key), b, scope, "");
                    long total = 0L;
                    JsonObject ownRow = null;
                    Long unrankedVal = null;
                    List<JsonObject> headerRows = List.of();
                    JsonArray pages = new JsonArray();

                    if ("ready".equals(rev.status())) {
                        ReadyTarget target =
                                new ReadyTarget(b, scope, rev.revision(), rev.previous());
                        ownRow = loadOwnRows(c, List.of(target), viewerUuid).get(key);
                        total = loadTotals(c, List.of(target)).getOrDefault(key, 0L);
                        if (ownRow == null && total > 0L) {
                            unrankedVal =
                                    loadUnrankedSelfValues(c, List.of(key), viewerUuid).get(key);
                        }
                        if (total > 0L) {
                            int last = (int) ((total - 1) / 20);
                            int startPage = Math.min(first, last);
                            int endPage = Math.min(last, startPage + count - 1);
                            if (startPage == 0) {
                                List<JsonObject> combined =
                                        loadRankedSlice(
                                                c,
                                                b,
                                                scope,
                                                rev.revision(),
                                                rev.previous(),
                                                (endPage + 1) * 20,
                                                0);
                                headerRows = combined.subList(0, Math.min(20, combined.size()));
                                for (int pg = 0; pg <= endPage; pg++) {
                                    int fromIdx = Math.min(pg * 20, combined.size());
                                    int toIdx = Math.min(fromIdx + 20, combined.size());
                                    pages.add(
                                            buildBoardDto(
                                                    b,
                                                    scope,
                                                    viewer,
                                                    viewerName,
                                                    true,
                                                    rev,
                                                    pg,
                                                    20,
                                                    total,
                                                    combined.subList(fromIdx, toIdx),
                                                    ownRow,
                                                    unrankedVal));
                                }
                            } else {
                                headerRows =
                                        loadRankedSlice(
                                                c, b, scope, rev.revision(), rev.previous(), 20, 0);
                                int pageCount = endPage - startPage + 1;
                                List<JsonObject> windowRows =
                                        loadRankedSlice(
                                                c,
                                                b,
                                                scope,
                                                rev.revision(),
                                                rev.previous(),
                                                pageCount * 20,
                                                Math.multiplyExact(startPage, 20));
                                for (int pg = startPage; pg <= endPage; pg++) {
                                    int rel = (pg - startPage) * 20;
                                    int fromIdx = Math.min(rel, windowRows.size());
                                    int toIdx = Math.min(fromIdx + 20, windowRows.size());
                                    pages.add(
                                            buildBoardDto(
                                                    b,
                                                    scope,
                                                    viewer,
                                                    viewerName,
                                                    true,
                                                    rev,
                                                    pg,
                                                    20,
                                                    total,
                                                    windowRows.subList(fromIdx, toIdx),
                                                    ownRow,
                                                    unrankedVal));
                                }
                            }
                        }
                    }

                    JsonObject header =
                            buildBoardDto(
                                    b,
                                    scope,
                                    viewer,
                                    viewerName,
                                    true,
                                    rev,
                                    0,
                                    20,
                                    total,
                                    headerRows,
                                    ownRow,
                                    unrankedVal);
                    result = new JsonObject();
                    result.add("header", header);
                    result.add("pages", pages);
                } else {
                    String b = board(query);
                    int page = (int) number(query, "page", 0, 0, 100000);
                    String expected = text(query, "revision", 160);
                    boolean locate = action.equals("aroundMe");
                    String scope = b.equals("fortunes") ? GLOBAL_SCOPE : activeArchive(c, instance);
                    BoardKey key = new BoardKey(b, scope);
                    CleanBoards clean =
                            ensureCleanBoards(store, c, List.of(key), ignored -> "unavailable");
                    Map<BoardKey, BoardState> states = clean.states();
                    if (clean.reopened()) {
                        viewerName = lookupActiveViewerName(c, viewerUuid);
                        if (viewerName == null) throw new SecurityException("玩家资料尚未完成入服确认");
                    }

                    EffectiveRevision rev = resolveRevision(states.get(key), b, scope, expected);
                    long total = 0L;
                    JsonObject ownRow = null;
                    Long unrankedVal = null;
                    List<JsonObject> slice = List.of();
                    if ("ready".equals(rev.status())) {
                        ReadyTarget target =
                                new ReadyTarget(b, scope, rev.revision(), rev.previous());
                        ownRow = loadOwnRows(c, List.of(target), viewerUuid).get(key);
                        if (locate && ownRow != null)
                            page = (int) ((ownRow.get("position_value").getAsLong() - 1) / 20);
                        total = loadTotals(c, List.of(target)).getOrDefault(key, 0L);
                        if (ownRow == null && total > 0L) {
                            unrankedVal =
                                    loadUnrankedSelfValues(c, List.of(key), viewerUuid).get(key);
                        }
                        if (total > 0L) {
                            slice =
                                    loadRankedSlice(
                                            c,
                                            b,
                                            scope,
                                            rev.revision(),
                                            rev.previous(),
                                            20,
                                            Math.multiplyExact(page, 20));
                        }
                    }
                    result =
                            buildBoardDto(
                                    b,
                                    scope,
                                    viewer,
                                    viewerName,
                                    true,
                                    rev,
                                    page,
                                    20,
                                    total,
                                    slice,
                                    ownRow,
                                    unrankedVal);
                }
                c.commit();
                return result;
            } catch (Exception error) {
                c.rollback();
                throw error;
            }
        }
    }

    public JsonObject admin(
            String instance, UUID viewer, Map<String, String> query, FortuneBackend fortunes)
            throws Exception {
        JsonObject body = new JsonObject();
        body.addProperty("board", query.getOrDefault("board", "food"));
        if (!query.getOrDefault("period", "all").equals("all"))
            throw new IllegalArgumentException("排行时间范围无效");
        int page = Integer.parseInt(query.getOrDefault("page", "0")),
                size = Integer.parseInt(query.getOrDefault("size", "20"));
        if (page < 0 || page > 100000 || size < 1 || size > 100)
            throw new IllegalArgumentException("排行分页无效");
        String b = board(body);
        if (b.equals("fortunes")) refreshFortunesIfNeeded(fortunes);

        try (Connection c = openReadSnapshot(store)) {
            try {
                String scope = b.equals("fortunes") ? GLOBAL_SCOPE : activeArchive(c, instance);
                BoardKey key = new BoardKey(b, scope);
                Map<BoardKey, BoardState> states =
                        ensureCleanBoards(store, c, List.of(key), ignored -> "unavailable")
                                .states();
                String viewerUuid = viewer.toString();
                String profileName = lookupActiveViewerName(c, viewerUuid);
                boolean hasProfile = profileName != null;
                String viewerName = hasProfile ? profileName : "管理员";

                EffectiveRevision rev = resolveRevision(states.get(key), b, scope, "");
                long total = 0L;
                JsonObject ownRow = null;
                Long unrankedVal = null;
                List<JsonObject> slice = List.of();
                if ("ready".equals(rev.status())) {
                    ReadyTarget target = new ReadyTarget(b, scope, rev.revision(), rev.previous());
                    ownRow = loadOwnRows(c, List.of(target), viewerUuid).get(key);
                    total = loadTotals(c, List.of(target)).getOrDefault(key, 0L);
                    if (ownRow == null && hasProfile && total > 0L) {
                        unrankedVal = loadUnrankedSelfValues(c, List.of(key), viewerUuid).get(key);
                    }
                    if (total > 0L) {
                        slice =
                                loadRankedSlice(
                                        c,
                                        b,
                                        scope,
                                        rev.revision(),
                                        rev.previous(),
                                        size,
                                        Math.multiplyExact(page, size));
                    }
                }
                JsonObject result =
                        buildBoardDto(
                                b,
                                scope,
                                viewer,
                                viewerName,
                                hasProfile,
                                rev,
                                page,
                                size,
                                total,
                                slice,
                                ownRow,
                                unrankedVal);
                c.commit();
                return result;
            } catch (Exception error) {
                c.rollback();
                throw error;
            }
        }
    }
}
