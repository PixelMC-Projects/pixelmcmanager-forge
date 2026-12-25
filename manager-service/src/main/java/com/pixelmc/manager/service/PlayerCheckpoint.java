package com.pixelmc.manager.service;

import static com.pixelmc.manager.service.ManagerStore.rows;
import static com.pixelmc.manager.service.ManagerStore.update;
import static com.pixelmc.manager.service.Wire.*;

import com.google.gson.*;

import java.sql.*;
import java.text.Collator;
import java.util.*;

/** Runs inside the existing instance/archive transaction, after login admissions. No cross-request state. */
final class PlayerCheckpoint {
    private static final int BATCH = 250;
    private static final String UPSERT =
            "INSERT INTO pm_players(archive_id,uuid,name,name_sort,join_count,first_join,last_join,total_ms,online,payload)"
                    + " VALUES(?,?,?,?,?,?,?,?,?,?) ON DUPLICATE KEY UPDATE"
                    + " counter_warning=(join_count>VALUES(join_count) OR total_ms>VALUES(total_ms)+1000),"
                    + "name=VALUES(name),name_sort=VALUES(name_sort),join_count=GREATEST(join_count,VALUES(join_count)),"
                    + "first_join=IF(first_join=0,VALUES(first_join),IF(VALUES(first_join)=0,first_join,LEAST(first_join,VALUES(first_join)))),"
                    + "last_join=GREATEST(last_join,VALUES(last_join)),total_ms=GREATEST(total_ms,VALUES(total_ms)),"
                    + "online=VALUES(online),payload=IF(VALUES(online),VALUES(payload),payload)";

    private record Entry(String id, String name, JsonObject value, boolean online) {}

    static void ingest(
            Connection c,
            String archive,
            JsonArray history,
            JsonArray players,
            Set<String> fakes,
            boolean platform)
            throws Exception {
        Set<String> live = new LinkedHashSet<>();
        write(c, archive, history, false, fakes, platform, live);
        write(c, archive, players, true, fakes, platform, live);
        // Mark departures only. Resetting every present row first churned the online index twice.
        String sql = "UPDATE pm_players SET online=FALSE WHERE archive_id=? AND online=TRUE";
        if (live.isEmpty()) {
            update(c, sql, archive);
        } else {
            List<Object> args = new ArrayList<>(live.size() + 1);
            args.add(archive);
            args.addAll(live);
            update(c, sql + " AND uuid NOT IN (" + marks(live.size()) + ")", args.toArray());
        }
    }

    static void importHistory(Connection c, String archive, JsonArray history, boolean platform)
            throws Exception {
        write(c, archive, history, false, Set.of(), platform, Set.of());
    }

    private static String marks(int n) {
        return String.join(",", Collections.nCopies(n, "?"));
    }

    private static void write(
            Connection c,
            String archive,
            JsonArray input,
            boolean online,
            Set<String> fakes,
            boolean platform,
            Set<String> live)
            throws Exception {
        if (input.isEmpty()) return;
        Collator order = Collator.getInstance(Locale.CHINA);
        order.setStrength(Collator.PRIMARY);
        try (PreparedStatement people = c.prepareStatement(UPSERT);
                PreparedStatement profiles =
                        platform ? c.prepareStatement(PlatformStore.UPSERT_PROFILE) : null;
                PreparedStatement revisions =
                        platform
                                ? c.prepareStatement(
                                        "INSERT IGNORE INTO pm_profile_revisions(uuid,revision) VALUES(?,1)")
                                : null) {
            for (int offset = 0; offset < input.size(); offset += BATCH) {
                List<Entry> entries = new ArrayList<>(BATCH);
                Set<String> ids = new LinkedHashSet<>();
                for (int i = offset; i < Math.min(input.size(), offset + BATCH); i++) {
                    JsonObject p = input.get(i).getAsJsonObject();
                    if (bool(p, "fake", false)) continue;
                    String id = uuid(text(p, "id", 36));
                    if (fakes.contains(id)) continue;
                    String name = text(p, "name", 64);
                    if (name.isBlank()) throw new IllegalArgumentException("玩家名称为空");
                    entries.add(new Entry(id, name, p, online));
                    ids.add(id);
                }
                if (entries.isEmpty()) continue;
                Set<String> blocked = new HashSet<>();
                Map<String, JsonObject> resets = new HashMap<>();
                boolean hasNewRevision = false;
                if (platform) {
                    // The bridge holds the module read lock (deletion/restore take its write side).
                    // Load all three filters after admission; never reuse them across heartbeats.
                    String in = " WHERE uuid IN (" + marks(ids.size()) + ")";
                    Object[] keys = ids.toArray();
                    Set<String> missing = new LinkedHashSet<>(ids);
                    for (JsonObject row :
                            rows(c, "SELECT uuid,deleted FROM pm_profile_revisions" + in, keys)) {
                        String id = row.get("uuid").getAsString();
                        if (row.get("deleted").getAsBoolean()) blocked.add(id);
                        missing.remove(id);
                    }
                    for (JsonObject row :
                            rows(c, "SELECT uuid FROM pm_profile_exclusions" + in, keys))
                        blocked.add(row.get("uuid").getAsString());
                    Object[] scoped = Arrays.copyOf(keys, keys.length + 1);
                    scoped[keys.length] = archive;
                    for (JsonObject row :
                            rows(
                                    c,
                                    "SELECT uuid,total_base,join_base FROM pm_player_resets"
                                            + in
                                            + " AND archive_id=?",
                                    scoped)) resets.put(row.get("uuid").getAsString(), row);
                    missing.removeAll(blocked);
                    hasNewRevision = !missing.isEmpty();
                    for (String id : missing) {
                        revisions.setString(1, id);
                        revisions.addBatch();
                    }
                }
                int count = 0;
                long seen = System.currentTimeMillis();
                for (Entry e : entries) {
                    if (blocked.contains(e.id)) continue;
                    add(e, archive, order, people, profiles, resets.get(e.id), seen);
                    if (online) live.add(e.id);
                    count++;
                }
                if (count == 0) continue;
                if (platform) {
                    profiles.executeBatch();
                    profiles.clearBatch();
                    if (hasNewRevision) {
                        revisions.executeBatch();
                        revisions.clearBatch();
                    }
                }
                people.executeBatch();
                people.clearBatch();
            }
        }
    }

    private static void add(
            Entry e,
            String archive,
            Collator order,
            PreparedStatement people,
            PreparedStatement profiles,
            JsonObject reset,
            long seen)
            throws Exception {
        JsonObject p = e.value;
        long total = number(p, "totalOnlineMillis", 0, 0, Long.MAX_VALUE);
        long joins = number(p, "joinCount", 0, 0, Long.MAX_VALUE);
        long first = number(p, "firstJoinEpochMillis", 0, 0, Long.MAX_VALUE);
        long last = number(p, "lastJoinEpochMillis", 0, 0, Long.MAX_VALUE);
        if (profiles != null) {
            if (reset != null) {
                total = Math.max(0, total - reset.get("total_base").getAsLong());
                joins = Math.max(0, joins - reset.get("join_base").getAsLong());
                first = last;
            }
            p.addProperty("totalOnlineMillis", total);
            p.addProperty("joinCount", joins);
            p.addProperty("firstJoinEpochMillis", first);
            profiles.setString(1, e.id);
            profiles.setString(2, e.name);
            profiles.setLong(3, first);
            profiles.setLong(4, e.online ? seen : last);
            profiles.addBatch();
        }
        String sort =
                HexFormat.of()
                        .formatHex(
                                order.getCollationKey(e.name.toLowerCase(Locale.ROOT))
                                        .toByteArray());
        people.setString(1, archive);
        people.setString(2, e.id);
        people.setString(3, e.name);
        people.setString(4, sort);
        people.setLong(5, joins);
        people.setLong(6, first);
        people.setLong(7, last);
        people.setLong(8, total);
        people.setBoolean(9, e.online);
        people.setString(10, JSON.toJson(p));
        people.addBatch();
    }
}
