package com.pixelmc.manager.service;

import static com.pixelmc.manager.service.ManagerStore.*;
import static com.pixelmc.manager.service.Wire.*;

import cn.pixelmc.dailyfortunes.service.FortuneBackend;

import com.google.gson.*;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Extended six-board leaderboard projection backend ({@code rankings.six.v1}, module {@code
 * rankingsPlus}).
 *
 * <p>Preserves the legacy 3-board contract ({@code food}, {@code fortunes}, {@code online})
 * untouched while adding three real server-verified projections:
 *
 * <ul>
 *   <li>{@code fishing} (archive scope, unit {@code species}) + verifiable {@code fishRecord}
 *       (never fabricates length or weight when missing)
 *   <li>{@code treats} (archive scope, unit {@code treats}) sourced from Share-a-Bite first-taste
 *       counts (never exposes recipients or food history)
 *   <li>{@code starlamp} (instance-scoped cross-archive global, unit {@code wins}) sourced from
 *       real multi-human StarlampCards matches (&gt;= 2 distinct real humans, winner not AI),
 *       deduplicated idempotently by {@code match_id}
 * </ul>
 *
 * <p>Boards whose upstream data source is absent or unready strictly report {@code unsupported} or
 * {@code unavailable} with {@code rows: []}, {@code total: null}, {@code self: null} — never fake
 * zero scores.
 */
public final class PlayerHubRankingsPlusStore {
    public static final List<String> TABLES =
            List.of("ph_ranking_starlamp_matches", "ph_ranking_fish_records");
    public static final List<String> SIX_BOARDS =
            List.of("food", "fishing", "treats", "online", "fortunes", "starlamp");
    private static final List<String> EXTRA_BOARDS = List.of("fishing", "treats", "starlamp");
    private static final long MAX_VALUE = 9_007_199_254_740_991L;
    private static final String GLOBAL_FORTUNES_SCOPE = "dailyfortunes";
    private static final String UPSERT_VALUE =
            "INSERT INTO"
                + " ph_ranking_values(board,scope_id,player_uuid,player_name,metric_value,updated_at)"
                + " VALUES(?,?,?,?,?,?) ON DUPLICATE KEY UPDATE"
                + " player_name=VALUES(player_name),metric_value=VALUES(metric_value),updated_at=VALUES(updated_at)";
    private static final String BETTER_FISH_SQL =
            "(CASE WHEN ABS(COALESCE(VALUES(weight_kg),-1)-COALESCE(weight_kg,-1))>1e-6"
                    + " THEN COALESCE(VALUES(weight_kg),-1)>COALESCE(weight_kg,-1)"
                    + " ELSE COALESCE(VALUES(length_cm),-1)>COALESCE(length_cm,-1)+1e-6 END)";
    private static final String UPSERT_FISH_RECORD =
            "INSERT INTO ph_ranking_fish_records("
                + "archive_id,player_uuid,fish_id,fish_name,length_cm,weight_kg,percentile,golden,dimension,caught_at,updated_at)"
                + " VALUES(?,?,?,?,?,?,?,?,?,?,?) ON DUPLICATE KEY UPDATE fish_id=IF("
                    + BETTER_FISH_SQL
                    + ",VALUES(fish_id),fish_id),"
                    + " fish_name=IF("
                    + BETTER_FISH_SQL
                    + ",VALUES(fish_name),fish_name),"
                    + " percentile=IF("
                    + BETTER_FISH_SQL
                    + ",VALUES(percentile),percentile),"
                    + " golden=IF("
                    + BETTER_FISH_SQL
                    + ",VALUES(golden),golden),"
                    + " dimension=IF("
                    + BETTER_FISH_SQL
                    + ",VALUES(dimension),dimension),"
                    + " caught_at=IF("
                    + BETTER_FISH_SQL
                    + ",VALUES(caught_at),caught_at),"
                    + " updated_at=IF("
                    + BETTER_FISH_SQL
                    + ",VALUES(updated_at),updated_at),"
                    + " length_cm=IF("
                    + BETTER_FISH_SQL
                    + ",VALUES(length_cm),length_cm),"
                    + " weight_kg=IF(COALESCE(VALUES(weight_kg),-1)>COALESCE(weight_kg,-1)+1e-6,VALUES(weight_kg),weight_kg)";

    private final ManagerStore store;
    private final PlayerHubRankingsStore baseRankings;
    private final String epoch = UUID.randomUUID().toString();
    private final AtomicLong changes = new AtomicLong();
    private final Object starlampWriteLock = new Object();

    public PlayerHubRankingsPlusStore(ManagerStore store, PlayerHubRankingsStore baseRankings) {
        this.store = store;
        this.baseRankings = baseRankings;
    }

    public String revision() {
        return epoch + ":" + changes.get();
    }

    public void changed() {
        changes.incrementAndGet();
    }

    public void migrate() throws Exception {
        try (Connection c = store.open()) {
            update(
                    c,
                    "CREATE TABLE IF NOT EXISTS ph_ranking_starlamp_matches("
                            + "instance_id VARCHAR(64) CHARACTER SET ascii NOT NULL,"
                            + "match_id CHAR(36) CHARACTER SET ascii NOT NULL,"
                            + "winner_uuid CHAR(36) CHARACTER SET ascii NOT NULL,"
                            + "human_count INT NOT NULL,"
                            + "recorded_at BIGINT NOT NULL,"
                            + "PRIMARY KEY(instance_id,match_id),"
                            + "KEY winner_idx(instance_id,winner_uuid),"
                            + "KEY winner_global_idx(winner_uuid)"
                            + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
            update(
                    c,
                    "CREATE TABLE IF NOT EXISTS ph_ranking_fish_records("
                            + "archive_id CHAR(36) CHARACTER SET ascii NOT NULL,"
                            + "player_uuid CHAR(36) CHARACTER SET ascii NOT NULL,"
                            + "fish_id VARCHAR(128) CHARACTER SET ascii NOT NULL,"
                            + "fish_name VARCHAR(96) NOT NULL,"
                            + "length_cm DOUBLE NULL,"
                            + "weight_kg DOUBLE NULL,"
                            + "percentile DOUBLE NULL,"
                            + "golden BOOLEAN NOT NULL DEFAULT FALSE,"
                            + "dimension VARCHAR(128) CHARACTER SET ascii NULL,"
                            + "caught_at BIGINT NULL,"
                            + "updated_at BIGINT NOT NULL,"
                            + "PRIMARY KEY(archive_id,player_uuid),"
                            + "KEY archive_weight(archive_id,weight_kg,length_cm),"
                            + "KEY player_idx(player_uuid)"
                            + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
        }
    }

    public static String starlampScope(String instanceId) {
        return "starlamp:" + id(instanceId);
    }

    private static boolean setSourceStatus(Connection c, String board, String scope, String status)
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

    private static String normalizeCompatStatus(JsonObject snap, String key) {
        if (snap == null || !snap.has(key) || !snap.get(key).isJsonObject()) return "unsupported";
        JsonObject meta = snap.getAsJsonObject(key);
        String raw =
                meta.has("status") && meta.get("status").isJsonPrimitive()
                        ? meta.get("status").getAsString()
                        : "unsupported";
        return Set.of("ready", "unsupported", "unavailable").contains(raw) ? raw : "unavailable";
    }

    /**
     * Ingests extended real metrics ({@code fishing}, {@code treats}, {@code
     * starlampCompatibility}, and verifiable {@code bestFish}) inside the authenticated bridge
     * snapshot transaction.
     */
    public boolean ingestExtended(
            Connection c, String instanceId, String archive, JsonObject packet) throws Exception {
        String inst = id(instanceId);
        JsonObject snapshot = object(packet, "snapshot");
        String fishingStatus = normalizeCompatStatus(snapshot, "fishingCompatibility");
        String treatsStatus = normalizeCompatStatus(snapshot, "treatsCompatibility");
        String starlampStatus = normalizeCompatStatus(snapshot, "starlampCompatibility");

        boolean anyChanged = false;
        if (setSourceStatus(c, "fishing", archive, fishingStatus)) anyChanged = true;
        if (setSourceStatus(c, "treats", archive, treatsStatus)) anyChanged = true;

        String starlampScope = starlampScope(inst);
        if ("ready".equals(starlampStatus)) {
            if (setSourceStatus(c, "starlamp", starlampScope, "ready")) anyChanged = true;
        } else {
            // Preserve cross-archive starlamp visibility if this instance already recorded real
            // matches; otherwise reflect honest unsupported/unavailable status without fake zeroes.
            long existingMatches =
                    rows(
                                    c,
                                    "SELECT COUNT(*) n FROM ph_ranking_starlamp_matches WHERE"
                                            + " instance_id=?",
                                    inst)
                            .get(0)
                            .get("n")
                            .getAsLong();
            if (existingMatches > 0) {
                if (setSourceStatus(c, "starlamp", starlampScope, "ready")) anyChanged = true;
            } else {
                if (setSourceStatus(c, "starlamp", starlampScope, starlampStatus))
                    anyChanged = true;
            }
        }

        // Collect observed real (non-fake) players from stats/players + treatsTotals map
        Map<String, JsonObject> observed = new LinkedHashMap<>();
        for (String key : List.of("stats", "players")) {
            for (JsonElement raw : array(packet, key, 10000)) {
                JsonObject entry = raw.getAsJsonObject();
                if (!bool(entry, "fake", false)) observed.put(uuid(text(entry, "id", 36)), entry);
            }
        }

        Map<String, Long> treatsTotals = new LinkedHashMap<>();
        if ("ready".equals(treatsStatus)
                && snapshot.has("treatsTotals")
                && snapshot.get("treatsTotals").isJsonObject()) {
            JsonObject totalsObj = snapshot.getAsJsonObject("treatsTotals");
            int cap = 0;
            for (var e : totalsObj.entrySet()) {
                if (++cap > 10000) break;
                if (e.getValue() == null || !e.getValue().isJsonPrimitive()) continue;
                try {
                    String pid = uuid(e.getKey());
                    long v = e.getValue().getAsBigDecimal().longValueExact();
                    if (v >= 0 && v <= MAX_VALUE) treatsTotals.put(pid, v);
                } catch (RuntimeException ignored) {
                    // Skip malformed entries safely.
                }
            }
        }

        Set<String> allIds = new LinkedHashSet<>(observed.keySet());
        allIds.addAll(treatsTotals.keySet());
        if (allIds.isEmpty()) return anyChanged;

        List<String> ids = new ArrayList<>(allIds);
        boolean fishingChanged = false, treatsChanged = false, fishRecordChanged = false;
        long now = System.currentTimeMillis();

        try (PreparedStatement write = c.prepareStatement(UPSERT_VALUE)) {
            for (int offset = 0; offset < ids.size(); offset += 250) {
                List<String> batch = ids.subList(offset, Math.min(ids.size(), offset + 250));
                List<Object> params = new ArrayList<>();
                params.add(archive);
                params.addAll(batch);
                String placeholders = String.join(",", Collections.nCopies(batch.size(), "?"));
                List<JsonObject> accepted =
                        rows(
                                c,
                                "SELECT p.uuid,p.name,fi.metric_value old_fish,fi.player_name"
                                    + " fish_name,tr.metric_value old_treats,tr.player_name"
                                    + " treats_name,fr.fish_id old_fish_id,fr.weight_kg"
                                    + " old_fish_weight,fr.length_cm old_fish_length FROM"
                                    + " pm_players p JOIN pm_profiles g ON g.uuid=p.uuid LEFT JOIN"
                                    + " ph_ranking_values fi ON fi.board='fishing' AND"
                                    + " fi.scope_id=p.archive_id AND fi.player_uuid=p.uuid LEFT"
                                    + " JOIN ph_ranking_values tr ON tr.board='treats' AND"
                                    + " tr.scope_id=p.archive_id AND tr.player_uuid=p.uuid LEFT"
                                    + " JOIN ph_ranking_fish_records fr ON"
                                    + " fr.archive_id=p.archive_id AND fr.player_uuid=p.uuid WHERE"
                                    + " p.archive_id=? AND p.uuid IN("
                                        + placeholders
                                        + ") AND NOT EXISTS(SELECT 1 FROM pm_profile_exclusions e"
                                        + " WHERE e.uuid=p.uuid)",
                                params.toArray());

                TreeMap<String, ParsedFish> fishCandidates = null;
                for (JsonObject row : accepted) {
                    String pid = row.get("uuid").getAsString();
                    String pname = row.get("name").getAsString();
                    JsonObject incoming = observed.get(pid);

                    if ("ready".equals(fishingStatus) && incoming != null) {
                        if (incoming.has("fishingSpecies")
                                && incoming.get("fishingSpecies").isJsonPrimitive()) {
                            long species = number(incoming, "fishingSpecies", -1, 0, MAX_VALUE);
                            if (different(row, "old_fish", "fish_name", species, pname)) {
                                addValue(write, "fishing", archive, pid, pname, species, now);
                                fishingChanged = true;
                            }
                        }
                        if (incoming.has("bestFish") && incoming.get("bestFish").isJsonObject()) {
                            ParsedFish parsed =
                                    parseFishRecord(incoming.getAsJsonObject("bestFish"));
                            if (parsed != null) {
                                boolean hasExisting =
                                        row.has("old_fish_id")
                                                && !row.get("old_fish_id").isJsonNull();
                                Double oldWeight =
                                        row.get("old_fish_weight").isJsonNull()
                                                ? null
                                                : row.get("old_fish_weight").getAsDouble();
                                Double oldLength =
                                        row.get("old_fish_length").isJsonNull()
                                                ? null
                                                : row.get("old_fish_length").getAsDouble();
                                if (!hasExisting
                                        || isBetterFish(
                                                parsed.weightKg(),
                                                parsed.lengthCm(),
                                                oldWeight,
                                                oldLength)) {
                                    if (fishCandidates == null) fishCandidates = new TreeMap<>();
                                    fishCandidates.put(pid, parsed);
                                }
                            }
                        }
                    }

                    if ("ready".equals(treatsStatus)) {
                        Long treatsVal = treatsTotals.get(pid);
                        if (treatsVal == null
                                && incoming != null
                                && incoming.has("treatsCount")
                                && incoming.get("treatsCount").isJsonPrimitive()) {
                            treatsVal = number(incoming, "treatsCount", -1, 0, MAX_VALUE);
                        }
                        if (treatsVal != null
                                && different(row, "old_treats", "treats_name", treatsVal, pname)) {
                            addValue(write, "treats", archive, pid, pname, treatsVal, now);
                            treatsChanged = true;
                        }
                    }
                }
                write.executeBatch();
                write.clearBatch();

                if (fishCandidates != null && !fishCandidates.isEmpty()) {
                    if (upsertFishRecordsBatch(c, archive, fishCandidates, now)) {
                        fishRecordChanged = true;
                    }
                }
            }
        }

        if (fishingChanged) {
            update(
                    c,
                    "UPDATE ph_ranking_boards SET dirty=TRUE WHERE board='fishing' AND scope_id=?",
                    archive);
        }
        if (treatsChanged) {
            update(
                    c,
                    "UPDATE ph_ranking_boards SET dirty=TRUE WHERE board='treats' AND scope_id=?",
                    archive);
        }
        return anyChanged || fishingChanged || treatsChanged || fishRecordChanged;
    }

    private record ParsedFish(
            String fishId,
            String fishName,
            Double lengthCm,
            Double weightKg,
            Double percentile,
            boolean golden,
            String dimension,
            Long caughtAt) {}

    private static ParsedFish parseFishRecord(JsonObject fish) {
        if (!fish.has("fishId") || !fish.get("fishId").isJsonPrimitive()) return null;
        String fishId = fish.get("fishId").getAsString().trim().toLowerCase(Locale.ROOT);
        if (fishId.isEmpty()
                || fishId.length() > 128
                || !fishId.matches("[a-z0-9_.-]+:[a-z0-9_./-]+")) {
            return null;
        }
        String fishName =
                fish.has("fishName") && fish.get("fishName").isJsonPrimitive()
                        ? fish.get("fishName").getAsString().trim()
                        : fishId;
        if (fishName.isEmpty()) fishName = fishId;
        if (fishName.codePointCount(0, fishName.length()) > 96)
            fishName = fishName.substring(0, fishName.offsetByCodePoints(0, 96));

        Double lengthCm = optPositiveDouble(fish, "lengthCm", 100_000.0);
        Double weightKg = optPositiveDouble(fish, "weightKg", 100_000.0);
        // Never fabricate missing measurements: require at least one real positive length or weight
        if (lengthCm == null && weightKg == null) {
            return null;
        }
        Double percentile = optBoundedDouble(fish, "percentile", 0.0, 100.0);
        boolean golden = bool(fish, "golden", false);
        String dim = null;
        if (fish.has("dimension") && fish.get("dimension").isJsonPrimitive()) {
            String rawDim = fish.get("dimension").getAsString().trim().toLowerCase(Locale.ROOT);
            if (!rawDim.isEmpty()
                    && rawDim.length() <= 128
                    && rawDim.matches("[a-z0-9_.-]+:[a-z0-9_./-]+")) {
                dim = rawDim;
            }
        }
        Long caughtAt =
                fish.has("caughtAt")
                                && !fish.get("caughtAt").isJsonNull()
                                && fish.get("caughtAt").isJsonPrimitive()
                        ? number(fish, "caughtAt", 0L, 1L, Long.MAX_VALUE)
                        : null;
        return new ParsedFish(
                fishId, fishName, lengthCm, weightKg, percentile, golden, dim, caughtAt);
    }

    /**
     * Batch-locks and upserts candidate fish records in deterministic player_uuid order. Existing
     * records are re-checked under FOR UPDATE, and ON DUPLICATE KEY UPDATE also enforces the same
     * monotonic weight/length guard to prevent concurrent first-insert regressions under READ
     * COMMITTED.
     */
    private static boolean upsertFishRecordsBatch(
            Connection c, String archive, NavigableMap<String, ParsedFish> candidates, long now)
            throws Exception {
        List<Object> params = new ArrayList<>(1 + candidates.size());
        params.add(archive);
        params.addAll(candidates.keySet());
        String placeholders = String.join(",", Collections.nCopies(candidates.size(), "?"));
        Map<String, JsonObject> locked = new HashMap<>(candidates.size() * 2);
        for (JsonObject existing :
                rows(
                        c,
                        "SELECT player_uuid,weight_kg,length_cm FROM ph_ranking_fish_records"
                                + " WHERE archive_id=? AND player_uuid IN("
                                + placeholders
                                + ") ORDER BY player_uuid ASC FOR UPDATE",
                        params.toArray())) {
            locked.put(existing.get("player_uuid").getAsString(), existing);
        }

        boolean queued = false;
        try (PreparedStatement write = c.prepareStatement(UPSERT_FISH_RECORD)) {
            for (var entry : candidates.entrySet()) {
                String pid = entry.getKey();
                ParsedFish fish = entry.getValue();
                JsonObject old = locked.get(pid);
                if (old != null) {
                    Double oldWeight =
                            old.get("weight_kg").isJsonNull()
                                    ? null
                                    : old.get("weight_kg").getAsDouble();
                    Double oldLength =
                            old.get("length_cm").isJsonNull()
                                    ? null
                                    : old.get("length_cm").getAsDouble();
                    if (!isBetterFish(fish.weightKg(), fish.lengthCm(), oldWeight, oldLength)) {
                        continue;
                    }
                }
                write.setString(1, archive);
                write.setString(2, pid);
                write.setString(3, fish.fishId());
                write.setString(4, fish.fishName());
                write.setObject(5, fish.lengthCm());
                write.setObject(6, fish.weightKg());
                write.setObject(7, fish.percentile());
                write.setBoolean(8, fish.golden());
                write.setObject(9, fish.dimension());
                write.setObject(10, fish.caughtAt());
                write.setLong(11, now);
                write.addBatch();
                queued = true;
            }
            if (!queued) return false;
            int[] counts = write.executeBatch();
            for (int count : counts) {
                if (count > 0 || count == java.sql.Statement.SUCCESS_NO_INFO) return true;
            }
            return false;
        }
    }

    private static boolean isBetterFish(
            Double newWeight, Double newLength, Double oldWeight, Double oldLength) {
        double nw = newWeight != null ? newWeight : -1.0;
        double ow = oldWeight != null ? oldWeight : -1.0;
        if (Math.abs(nw - ow) > 1e-6) return nw > ow;
        double nl = newLength != null ? newLength : -1.0;
        double ol = oldLength != null ? oldLength : -1.0;
        return nl > ol + 1e-6;
    }

    private static Double optPositiveDouble(JsonObject obj, String key, double max) {
        if (!obj.has(key) || obj.get(key).isJsonNull() || !obj.get(key).isJsonPrimitive())
            return null;
        double v = obj.get(key).getAsDouble();
        if (!Double.isFinite(v) || v <= 0.0 || v > max) return null;
        return Math.round(v * 100.0) / 100.0;
    }

    private static Double optBoundedDouble(JsonObject obj, String key, double min, double max) {
        if (!obj.has(key) || obj.get(key).isJsonNull() || !obj.get(key).isJsonPrimitive())
            return null;
        double v = obj.get(key).getAsDouble();
        if (!Double.isFinite(v) || v < min || v > max) return null;
        return Math.round(v * 100.0) / 100.0;
    }

    /**
     * Trusted-server-only RPC under {@code playerhub.rankingsPlusServer}.
     *
     * <p>Records an idempotent StarlampCards real-human match win (&gt;= 2 real humans, non-AI
     * winner). Accumulates globally across archives for the same server instance without cross-
     * instance bleed.
     */
    public JsonObject server(String instanceId, String action, JsonObject payload)
            throws Exception {
        synchronized (starlampWriteLock) {
            return recordStarlampWinLocked(instanceId, action, payload);
        }
    }

    private JsonObject recordStarlampWinLocked(String instanceId, String action, JsonObject payload)
            throws Exception {
        String inst = id(instanceId);
        if (!"recordStarlampWin".equals(action)) {
            throw new IllegalArgumentException("不支持的服务端排行上报操作");
        }
        JsonObject p = payload == null ? new JsonObject() : payload;
        String matchId = uuid(text(p, "matchId", 36));
        String winnerUuid = uuid(text(p, "winnerUuid", 36));
        int humanCount = (int) number(p, "humanCount", 0, 2, 16);
        long now = System.currentTimeMillis();
        String scope = starlampScope(inst);

        try (Connection c = store.open()) {
            c.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
            c.setAutoCommit(false);
            try {
                // Verify winner is a known real non-excluded player on this platform
                List<JsonObject> profile =
                        rows(
                                c,
                                "SELECT name FROM pm_profiles WHERE uuid=? AND uuid NOT IN(SELECT"
                                        + " uuid FROM pm_profile_exclusions)",
                                winnerUuid);
                if (profile.isEmpty()) {
                    throw new SecurityException("胜者资料尚未确认或已排除");
                }
                String winnerName = profile.get(0).get("name").getAsString();

                // Ensure matchId is recorded idempotently
                List<JsonObject> dup =
                        rows(
                                c,
                                "SELECT winner_uuid,human_count FROM ph_ranking_starlamp_matches"
                                        + " WHERE instance_id=? AND match_id=? FOR UPDATE",
                                inst,
                                matchId);
                if (!dup.isEmpty()
                        && (!winnerUuid.equals(dup.get(0).get("winner_uuid").getAsString())
                                || humanCount != dup.get(0).get("human_count").getAsInt()))
                    throw new IllegalArgumentException("同一场对局的结算信息不一致");
                boolean recordedNow = false;
                if (dup.isEmpty()) {
                    update(
                            c,
                            "INSERT INTO"
                                + " ph_ranking_starlamp_matches(instance_id,match_id,winner_uuid,human_count,recorded_at)"
                                + " VALUES(?,?,?,?,?)",
                            inst,
                            matchId,
                            winnerUuid,
                            humanCount,
                            now);
                    recordedNow = true;
                }

                // Recompute authoritative win total from ph_ranking_starlamp_matches so
                // deletes/restores stay exact
                long totalWins =
                        rows(
                                        c,
                                        "SELECT COUNT(*) n FROM ph_ranking_starlamp_matches WHERE"
                                                + " instance_id=? AND winner_uuid=?",
                                        inst,
                                        winnerUuid)
                                .get(0)
                                .get("n")
                                .getAsLong();

                // An identical retry must not publish an empty delta and destroy the last rank
                // comparison.
                if (recordedNow) {
                    setSourceStatus(c, "starlamp", scope, "ready");
                    update(
                            c,
                            UPSERT_VALUE,
                            "starlamp",
                            scope,
                            winnerUuid,
                            winnerName,
                            totalWins,
                            now);
                    update(
                            c,
                            "UPDATE ph_ranking_boards SET dirty=TRUE WHERE board='starlamp' AND"
                                    + " scope_id=?",
                            scope);
                }
                c.commit();

                if (recordedNow) changed();
                JsonObject out = new JsonObject();
                out.addProperty("recorded", recordedNow);
                out.addProperty("matchId", matchId);
                out.addProperty("winnerUuid", winnerUuid);
                out.addProperty("wins", totalWins);
                out.addProperty("revision", revision());
                return out;
            } catch (Exception err) {
                c.rollback();
                throw err;
            }
        }
    }

    /**
     * Rebuilds starlamp win counts from authoritative match rows (called after player
     * delete/restore).
     */
    public void rebuildStarlampValues() throws Exception {
        synchronized (starlampWriteLock) {
            rebuildStarlampValuesLocked();
        }
    }

    private void rebuildStarlampValuesLocked() throws Exception {
        long now = System.currentTimeMillis();
        try (Connection c = store.open()) {
            c.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
            c.setAutoCommit(false);
            try {
                update(c, "DELETE FROM ph_ranking_values WHERE board='starlamp'");
                List<JsonObject> totals =
                        rows(
                                c,
                                "SELECT m.instance_id,m.winner_uuid,p.name,COUNT(*) wins FROM"
                                    + " ph_ranking_starlamp_matches m JOIN pm_profiles p ON"
                                    + " p.uuid=m.winner_uuid WHERE p.uuid NOT IN(SELECT uuid FROM"
                                    + " pm_profile_exclusions) GROUP BY"
                                    + " m.instance_id,m.winner_uuid,p.name");
                for (JsonObject row : totals) {
                    String scope = starlampScope(row.get("instance_id").getAsString());
                    update(
                            c,
                            UPSERT_VALUE,
                            "starlamp",
                            scope,
                            row.get("winner_uuid").getAsString(),
                            row.get("name").getAsString(),
                            row.get("wins").getAsLong(),
                            now);
                    setSourceStatus(c, "starlamp", scope, "ready");
                }
                update(
                        c,
                        "UPDATE ph_ranking_boards SET dirty=TRUE WHERE board"
                                + " IN('fishing','treats','starlamp')");
                c.commit();
            } catch (Exception err) {
                c.rollback();
                throw err;
            }
        }
        changed();
    }

    /**
     * Player-facing six-board RPC under {@code playerhub.rankingsPlus} ({@code rankings.six.v1}).
     */
    public JsonObject player(
            String instance, UUID viewer, String action, JsonObject query, FortuneBackend fortunes)
            throws Exception {
        if (!Set.of("snapshot", "page", "aroundMe", "window", "fishRecord").contains(action))
            throw new IllegalArgumentException("六榜排行操作无效");
        Set<String> allowed =
                switch (action) {
                    case "snapshot", "fishRecord" -> Set.of();
                    case "page" -> Set.of("board", "page", "revision");
                    case "window" -> Set.of("board", "page", "count");
                    default -> Set.of("board", "revision");
                };
        if (!allowed.containsAll(query.keySet()))
            throw new IllegalArgumentException("六榜请求包含不支持的字段");

        if (action.equals("snapshot")
                || (!action.equals("fishRecord") && board(query).equals("fortunes"))) {
            baseRankings.refreshFortunesIfNeeded(fortunes);
        }

        try (Connection c = PlayerHubRankingsStore.openReadSnapshot(store)) {
            try {
                String viewerUuid = viewer.toString();
                String viewerName = PlayerHubRankingsStore.lookupActiveViewerName(c, viewerUuid);
                if (viewerName == null) throw new SecurityException("玩家资料尚未完成入服确认");

                String activeArchive = activeArchiveOrNull(c, instance);
                JsonObject result;
                if (action.equals("fishRecord")) {
                    result = new JsonObject();
                    result.addProperty("schemaVersion", 2);
                    result.add("fishRecord", loadFishRecord(c, activeArchive));
                    result.addProperty("revision", revision());
                } else if (action.equals("snapshot")) {
                    result =
                            readSixSnapshot(
                                    c, instance, activeArchive, viewer, viewerUuid, viewerName);
                } else if (action.equals("window")) {
                    String b = board(query);
                    int first = (int) number(query, "page", 0, 0, 100000);
                    int count = (int) number(query, "count", 1, 1, 5);
                    result =
                            readWindow(
                                    c,
                                    instance,
                                    activeArchive,
                                    viewer,
                                    viewerUuid,
                                    viewerName,
                                    b,
                                    first,
                                    count);
                } else {
                    String b = board(query);
                    int page = (int) number(query, "page", 0, 0, 100000);
                    String expected = text(query, "revision", 160);
                    boolean locate = action.equals("aroundMe");
                    result =
                            readSinglePage(
                                    c,
                                    instance,
                                    activeArchive,
                                    viewer,
                                    viewerUuid,
                                    viewerName,
                                    b,
                                    page,
                                    20,
                                    expected,
                                    locate);
                }
                c.commit();
                return result;
            } catch (Exception err) {
                c.rollback();
                throw err;
            }
        }
    }

    private static String scopeFor(String board, String instance, String activeArchive) {
        if ("fortunes".equals(board)) return GLOBAL_FORTUNES_SCOPE;
        if ("starlamp".equals(board)) return starlampScope(instance);
        return activeArchive;
    }

    private static String defaultMissingStatus(String board) {
        return EXTRA_BOARDS.contains(board) ? "unsupported" : "unavailable";
    }

    private record EffectiveRevision(
            String status, long revision, long previous, long publishedAt) {}

    private static EffectiveRevision resolveRevision(
            PlayerHubRankingsStore.BoardState state, String board, String scope, String expected) {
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

    private JsonObject readSixSnapshot(
            Connection c,
            String instance,
            String activeArchive,
            UUID viewer,
            String viewerUuid,
            String viewerName)
            throws Exception {
        List<PlayerHubRankingsStore.BoardKey> keys = new ArrayList<>(SIX_BOARDS.size());
        Map<String, PlayerHubRankingsStore.BoardKey> keyByBoard = new LinkedHashMap<>();
        for (String b : SIX_BOARDS) {
            String scope = scopeFor(b, instance, activeArchive);
            if (scope != null && !scope.isBlank()) {
                var key = new PlayerHubRankingsStore.BoardKey(b, scope);
                keys.add(key);
                keyByBoard.put(b, key);
            }
        }

        PlayerHubRankingsStore.CleanBoards clean =
                PlayerHubRankingsStore.ensureCleanBoards(
                        store, c, keys, PlayerHubRankingsPlusStore::defaultMissingStatus);
        Map<PlayerHubRankingsStore.BoardKey, PlayerHubRankingsStore.BoardState> states =
                clean.states();
        if (clean.reopened()) {
            viewerName = PlayerHubRankingsStore.lookupActiveViewerName(c, viewerUuid);
            if (viewerName == null) throw new SecurityException("玩家资料尚未完成入服确认");
        }

        List<PlayerHubRankingsStore.ReadyTarget> readyTargets = new ArrayList<>();
        Map<PlayerHubRankingsStore.BoardKey, EffectiveRevision> revisions = new LinkedHashMap<>();
        for (var key : keys) {
            EffectiveRevision rev = resolveRevision(states.get(key), key.board(), key.scope(), "");
            revisions.put(key, rev);
            if ("ready".equals(rev.status())) {
                readyTargets.add(
                        new PlayerHubRankingsStore.ReadyTarget(
                                key.board(), key.scope(), rev.revision(), rev.previous()));
            }
        }

        Map<PlayerHubRankingsStore.BoardKey, JsonObject> ownMap =
                PlayerHubRankingsStore.loadOwnRows(c, readyTargets, viewerUuid);
        Map<PlayerHubRankingsStore.BoardKey, Long> totalMap =
                PlayerHubRankingsStore.loadTotals(c, readyTargets);

        List<PlayerHubRankingsStore.BoardKey> unrankedKeys = new ArrayList<>();
        for (var target : readyTargets) {
            var k = new PlayerHubRankingsStore.BoardKey(target.board(), target.scope());
            if (!ownMap.containsKey(k) && totalMap.getOrDefault(k, 0L) > 0L) unrankedKeys.add(k);
        }
        Map<PlayerHubRankingsStore.BoardKey, Long> unrankedValues =
                PlayerHubRankingsStore.loadUnrankedSelfValues(c, unrankedKeys, viewerUuid);

        JsonElement fishRecord = loadFishRecord(c, activeArchive);
        JsonObject boards = new JsonObject();
        JsonArray availableBoards = new JsonArray();
        for (String b : SIX_BOARDS) {
            var key = keyByBoard.get(b);
            JsonObject proj;
            if (key == null) {
                proj = buildUnavailableDto(b, viewer, viewerName, 0, 20);
            } else {
                EffectiveRevision rev = revisions.get(key);
                long total = totalMap.getOrDefault(key, 0L);
                List<JsonObject> slice =
                        "ready".equals(rev.status()) && total > 0L
                                ? PlayerHubRankingsStore.loadRankedSlice(
                                        c,
                                        key.board(),
                                        key.scope(),
                                        rev.revision(),
                                        rev.previous(),
                                        20,
                                        0)
                                : List.of();
                proj =
                        buildBoardDto(
                                key.board(),
                                key.scope(),
                                viewer,
                                viewerName,
                                rev,
                                0,
                                20,
                                total,
                                slice,
                                ownMap.get(key),
                                unrankedValues.get(key));
            }
            String st = proj.get("status").getAsString();
            if ("fishing".equals(b)) {
                proj.add(
                        "fishRecord",
                        "ready".equals(st) || "empty".equals(st)
                                ? fishRecord.deepCopy()
                                : JsonNull.INSTANCE);
            }
            boards.add(b, proj);
            if ("ready".equals(st) || "empty".equals(st)) {
                availableBoards.add(b);
            }
        }

        JsonObject result = new JsonObject();
        result.addProperty("schemaVersion", 2);
        result.add("availableBoards", availableBoards);
        result.add("boards", boards);
        result.add("fishRecord", fishRecord);
        result.addProperty("revision", revision());
        return result;
    }

    private JsonObject readWindow(
            Connection c,
            String instance,
            String activeArchive,
            UUID viewer,
            String viewerUuid,
            String viewerName,
            String b,
            int first,
            int count)
            throws Exception {
        String scope = scopeFor(b, instance, activeArchive);
        if (scope == null || scope.isBlank()) {
            JsonObject header = buildUnavailableDto(b, viewer, viewerName, 0, 20);
            if ("fishing".equals(b)) header.add("fishRecord", JsonNull.INSTANCE);
            JsonObject result = new JsonObject();
            result.add("header", header);
            result.add("pages", new JsonArray());
            return result;
        }

        var key = new PlayerHubRankingsStore.BoardKey(b, scope);
        PlayerHubRankingsStore.CleanBoards clean =
                PlayerHubRankingsStore.ensureCleanBoards(
                        store, c, List.of(key), PlayerHubRankingsPlusStore::defaultMissingStatus);
        if (clean.reopened()) {
            viewerName = PlayerHubRankingsStore.lookupActiveViewerName(c, viewerUuid);
            if (viewerName == null) throw new SecurityException("玩家资料尚未完成入服确认");
        }

        EffectiveRevision rev = resolveRevision(clean.states().get(key), b, scope, "");
        long total = 0L;
        JsonObject ownRow = null;
        Long unrankedVal = null;
        List<JsonObject> headerRows = List.of();
        JsonArray pages = new JsonArray();

        if ("ready".equals(rev.status())) {
            var target =
                    new PlayerHubRankingsStore.ReadyTarget(
                            b, scope, rev.revision(), rev.previous());
            ownRow = PlayerHubRankingsStore.loadOwnRows(c, List.of(target), viewerUuid).get(key);
            total = PlayerHubRankingsStore.loadTotals(c, List.of(target)).getOrDefault(key, 0L);
            if (ownRow == null && total > 0L) {
                unrankedVal =
                        PlayerHubRankingsStore.loadUnrankedSelfValues(c, List.of(key), viewerUuid)
                                .get(key);
            }
            if (total > 0L) {
                int last = (int) ((total - 1) / 20);
                int startPage = Math.min(first, last);
                int endPage = Math.min(last, startPage + count - 1);
                if (startPage == 0) {
                    List<JsonObject> combined =
                            PlayerHubRankingsStore.loadRankedSlice(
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
                            PlayerHubRankingsStore.loadRankedSlice(
                                    c, b, scope, rev.revision(), rev.previous(), 20, 0);
                    int pageCount = endPage - startPage + 1;
                    List<JsonObject> windowRows =
                            PlayerHubRankingsStore.loadRankedSlice(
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
                        rev,
                        0,
                        20,
                        total,
                        headerRows,
                        ownRow,
                        unrankedVal);
        if ("fishing".equals(b)) {
            String st = header.get("status").getAsString();
            header.add(
                    "fishRecord",
                    "ready".equals(st) || "empty".equals(st)
                            ? loadFishRecord(c, activeArchive)
                            : JsonNull.INSTANCE);
        }
        JsonObject result = new JsonObject();
        result.add("header", header);
        result.add("pages", pages);
        return result;
    }

    private JsonObject readSinglePage(
            Connection c,
            String instance,
            String activeArchive,
            UUID viewer,
            String viewerUuid,
            String viewerName,
            String b,
            int page,
            int size,
            String expected,
            boolean locate)
            throws Exception {
        String scope = scopeFor(b, instance, activeArchive);
        if (scope == null || scope.isBlank()) {
            JsonObject result = buildUnavailableDto(b, viewer, viewerName, page, size);
            if ("fishing".equals(b)) result.add("fishRecord", JsonNull.INSTANCE);
            return result;
        }

        var key = new PlayerHubRankingsStore.BoardKey(b, scope);
        PlayerHubRankingsStore.CleanBoards clean =
                PlayerHubRankingsStore.ensureCleanBoards(
                        store, c, List.of(key), PlayerHubRankingsPlusStore::defaultMissingStatus);
        if (clean.reopened()) {
            viewerName = PlayerHubRankingsStore.lookupActiveViewerName(c, viewerUuid);
            if (viewerName == null) throw new SecurityException("玩家资料尚未完成入服确认");
        }

        EffectiveRevision rev = resolveRevision(clean.states().get(key), b, scope, expected);
        long total = 0L;
        JsonObject ownRow = null;
        Long unrankedVal = null;
        List<JsonObject> slice = List.of();
        if ("ready".equals(rev.status())) {
            var target =
                    new PlayerHubRankingsStore.ReadyTarget(
                            b, scope, rev.revision(), rev.previous());
            ownRow = PlayerHubRankingsStore.loadOwnRows(c, List.of(target), viewerUuid).get(key);
            if (locate && ownRow != null) {
                page = (int) ((ownRow.get("position_value").getAsLong() - 1) / size);
            }
            total = PlayerHubRankingsStore.loadTotals(c, List.of(target)).getOrDefault(key, 0L);
            if (ownRow == null && total > 0L) {
                unrankedVal =
                        PlayerHubRankingsStore.loadUnrankedSelfValues(c, List.of(key), viewerUuid)
                                .get(key);
            }
            if (total > 0L) {
                slice =
                        PlayerHubRankingsStore.loadRankedSlice(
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
                        rev,
                        page,
                        size,
                        total,
                        slice,
                        ownRow,
                        unrankedVal);
        if ("fishing".equals(b)) {
            String st = result.get("status").getAsString();
            result.add(
                    "fishRecord",
                    "ready".equals(st) || "empty".equals(st)
                            ? loadFishRecord(c, activeArchive)
                            : JsonNull.INSTANCE);
        }
        return result;
    }

    private static String board(JsonObject query) {
        String b = text(query, "board", 16);
        if (!SIX_BOARDS.contains(b)) throw new IllegalArgumentException("排行类别无效");
        return b;
    }

    private static String activeArchiveOrNull(Connection c, String instance) throws Exception {
        List<JsonObject> active =
                rows(
                        c,
                        "SELECT a.id FROM pm_instances i JOIN pm_archives a ON"
                            + " a.id=i.active_archive AND a.world_id=i.world_id WHERE i.id=? AND"
                            + " a.status='active'",
                        id(instance));
        return active.isEmpty() ? null : active.get(0).get("id").getAsString();
    }

    private static JsonElement loadFishRecord(Connection c, String archiveId) throws Exception {
        if (archiveId == null || archiveId.isBlank()) return JsonNull.INSTANCE;
        List<JsonObject> top =
                rows(
                        c,
                        "SELECT r.player_uuid,p.name"
                            + " angler,r.fish_id,r.fish_name,r.length_cm,r.weight_kg,r.percentile,r.golden,r.dimension,r.caught_at,r.updated_at"
                            + " FROM ph_ranking_fish_records r JOIN pm_players p ON"
                            + " p.uuid=r.player_uuid AND p.archive_id=r.archive_id JOIN pm_profiles"
                            + " g ON g.uuid=p.uuid WHERE r.archive_id=? AND (r.weight_kg IS NOT"
                            + " NULL OR r.length_cm IS NOT NULL) AND NOT EXISTS(SELECT 1 FROM"
                            + " pm_profile_exclusions e WHERE e.uuid=p.uuid) ORDER BY r.weight_kg"
                            + " DESC,r.length_cm DESC, (r.percentile IS NULL) ASC,r.percentile"
                            + " ASC,r.updated_at ASC,r.player_uuid ASC LIMIT 1",
                        archiveId);
        if (top.isEmpty()) return JsonNull.INSTANCE;
        JsonObject r = top.get(0);
        JsonObject out = new JsonObject();
        out.addProperty("fishId", r.get("fish_id").getAsString());
        out.addProperty("name", r.get("fish_name").getAsString());
        out.addProperty("anglerUuid", r.get("player_uuid").getAsString());
        out.addProperty("angler", r.get("angler").getAsString());
        if (r.get("length_cm").isJsonNull()) out.add("lengthCm", JsonNull.INSTANCE);
        else out.addProperty("lengthCm", r.get("length_cm").getAsDouble());
        if (r.get("weight_kg").isJsonNull()) out.add("weightKg", JsonNull.INSTANCE);
        else out.addProperty("weightKg", r.get("weight_kg").getAsDouble());
        if (r.get("percentile").isJsonNull()) out.add("percentile", JsonNull.INSTANCE);
        else out.addProperty("percentile", r.get("percentile").getAsDouble());
        out.addProperty("golden", truth(r, "golden"));
        if (r.get("dimension").isJsonNull()) out.add("dimension", JsonNull.INSTANCE);
        else out.addProperty("dimension", r.get("dimension").getAsString());
        if (r.get("caught_at").isJsonNull()) out.add("caughtAt", JsonNull.INSTANCE);
        else out.addProperty("caughtAt", r.get("caught_at").getAsLong());
        return out;
    }

    private static boolean isGlobalBoard(String board) {
        return "fortunes".equals(board) || "starlamp".equals(board);
    }

    private static String unitFor(String board) {
        return switch (board) {
            case "food" -> "foods";
            case "fishing" -> "species";
            case "treats" -> "treats";
            case "online" -> "ms";
            case "fortunes" -> "fortunes";
            case "starlamp" -> "wins";
            default -> throw new IllegalArgumentException("未知榜单");
        };
    }

    private static String scopeLabelFor(String board) {
        return switch (board) {
            case "fortunes" -> "全局收藏";
            case "starlamp" -> "本服跨档";
            default -> "本存档";
        };
    }

    private static String token(String board, String scope, long revision) {
        return board + ":" + scope + ":" + revision;
    }

    private static JsonObject buildUnavailableDto(
            String board, UUID viewer, String viewerName, int page, int size) {
        boolean global = isGlobalBoard(board);
        JsonObject result = new JsonObject();
        result.addProperty("schemaVersion", 1);
        result.addProperty("board", board);
        result.addProperty("period", "all");
        result.addProperty("ranking", "competition");
        result.add(
                "scope",
                JSON.toJsonTree(
                        Map.of(
                                "kind",
                                global ? "global" : "archive",
                                "id",
                                "unbound",
                                "label",
                                scopeLabelFor(board))));
        result.addProperty("unit", unitFor(board));
        result.add(
                "viewer",
                JSON.toJsonTree(Map.of("playerId", viewer.toString(), "name", viewerName)));
        result.add("rows", new JsonArray());
        result.add("self", JsonNull.INSTANCE);
        result.add("total", JsonNull.INSTANCE);
        result.add("updatedAt", JsonNull.INSTANCE);
        result.add("revision", JsonNull.INSTANCE);
        result.add("comparisonRevision", JsonNull.INSTANCE);
        result.addProperty("supported", false);
        result.addProperty("status", "unavailable");
        result.addProperty("page", page);
        result.addProperty("size", size);
        return result;
    }

    private static JsonObject buildBoardDto(
            String board,
            String scope,
            UUID viewer,
            String viewerName,
            EffectiveRevision rev,
            int page,
            int size,
            long total,
            List<JsonObject> pageRows,
            JsonObject ownRow,
            Long unrankedSelfValue) {
        boolean global = isGlobalBoard(board);
        String status = rev.status();
        JsonObject result = new JsonObject();
        result.addProperty("schemaVersion", 1);
        result.addProperty("board", board);
        result.addProperty("period", "all");
        result.addProperty("ranking", "competition");
        result.add(
                "scope",
                JSON.toJsonTree(
                        Map.of(
                                "kind",
                                global ? "global" : "archive",
                                "id",
                                scope,
                                "label",
                                scopeLabelFor(board))));
        result.addProperty("unit", unitFor(board));
        result.add(
                "viewer",
                JSON.toJsonTree(Map.of("playerId", viewer.toString(), "name", viewerName)));
        result.add("rows", new JsonArray());
        result.add("self", JsonNull.INSTANCE);
        result.add("total", JsonNull.INSTANCE);
        result.add("updatedAt", JsonNull.INSTANCE);
        result.add("revision", JsonNull.INSTANCE);
        result.add("comparisonRevision", JsonNull.INSTANCE);
        result.addProperty("supported", !"unsupported".equals(status));

        if ("ready".equals(status)) {
            JsonArray entries = new JsonArray();
            for (JsonObject row : pageRows) entries.add(publicRow(row));
            result.add("rows", entries);
            result.addProperty("total", total);
            result.addProperty("updatedAt", rev.publishedAt());
            result.addProperty("revision", token(board, scope, rev.revision()));
            if (rev.previous() > 0)
                result.addProperty("comparisonRevision", token(board, scope, rev.previous()));
            if (ownRow != null) {
                result.add("self", publicRow(ownRow));
            } else {
                JsonObject self = new JsonObject();
                self.addProperty("playerId", viewer.toString());
                self.addProperty("name", viewerName);
                self.add("rank", JsonNull.INSTANCE);
                self.add("rankDelta", JsonNull.INSTANCE);
                self.add("value", JsonNull.INSTANCE);
                if (unrankedSelfValue != null) self.addProperty("value", unrankedSelfValue);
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
        JsonObject out = new JsonObject();
        String player = row.get("player_uuid").getAsString();
        out.addProperty("playerId", player);
        out.add("name", row.get("name"));
        out.add("rank", row.get("rank_value"));
        out.add("value", row.get("metric_value"));
        if (row.get("previous_rank").isJsonNull()) out.add("rankDelta", JsonNull.INSTANCE);
        else
            out.addProperty(
                    "rankDelta",
                    row.get("previous_rank").getAsLong() - row.get("rank_value").getAsLong());
        out.add(
                "avatar",
                JSON.toJsonTree(
                        Map.of("url", "/api/avatars/" + player + ".png", "version", "platform")));
        return out;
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
            long value,
            long now)
            throws Exception {
        if (value < 0 || value > MAX_VALUE) throw new IllegalArgumentException("排行数值超出范围");
        write.setString(1, board);
        write.setString(2, scope);
        write.setString(3, player);
        write.setString(4, name);
        write.setLong(5, value);
        write.setLong(6, now);
        write.addBatch();
    }

    private static boolean truth(JsonObject row, String key) {
        if (row == null || !row.has(key) || row.get(key).isJsonNull()) return false;
        JsonElement el = row.get(key);
        return el.isJsonPrimitive()
                && (el.getAsJsonPrimitive().isBoolean() ? el.getAsBoolean() : el.getAsLong() != 0L);
    }
}
