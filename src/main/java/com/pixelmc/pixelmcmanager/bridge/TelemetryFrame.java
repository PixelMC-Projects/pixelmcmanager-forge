package com.pixelmc.pixelmcmanager.bridge;

import com.google.gson.*;
import com.pixelmc.pixelmcmanager.stats.PlayerStats;
import com.pixelmc.pixelmcmanager.stats.PlayerStatsEntry;

import java.util.*;

/**
 * A server-thread snapshot. Only detached stats copies, read-only JSON and an immutable tally may
 * cross onto the single bridge worker. The worker owns wire construction and receipt state.
 */
record TelemetryFrame(
        JsonObject packet, List<PlayerStatsEntry> offline, Map<UUID, Integer> treats) {
    static JsonObject stats(PlayerStatsEntry entry) {
        PlayerStats p = entry.stats();
        JsonObject out = new JsonObject();
        out.addProperty("name", p.name);
        out.addProperty("joinCount", p.joinCount);
        out.addProperty("firstJoinEpochMillis", p.firstJoinEpochMillis);
        out.addProperty("lastJoinEpochMillis", p.lastJoinEpochMillis);
        out.addProperty("totalOnlineMillis", p.totalOnlineMillis);
        out.addProperty("id", entry.uuid().toString());
        return out;
    }

    // A newer live sample can replace a waiting one, but must not silently drop its 30s checkpoint.
    static TelemetryFrame coalesce(TelemetryFrame old, TelemetryFrame fresh) {
        return fresh.offline == null && old != null && old.offline != null
                ? new TelemetryFrame(fresh.packet, old.offline, fresh.treats)
                : fresh;
    }

    // The metric queue can lag behind HTTP. Do not retain up to 64 player rosters with it.
    JsonObject sample() {
        JsonObject frame = new JsonObject();
        frame.add("metric", packet.get("metric"));
        frame.add("longTicks", packet.get("longTicks"));
        return frame;
    }

    private static JsonObject copyFields(JsonObject value) {
        JsonObject out = new JsonObject();
        value.entrySet().forEach(e -> out.add(e.getKey(), e.getValue()));
        return out;
    }

    JsonObject info() {
        // Hello has a separate description limit; live players and tallies follow in snapshot.
        return copyFields(packet.getAsJsonObject("snapshot"));
    }

    TelemetryFrame stopped(List<PlayerStatsEntry> all, long at) {
        JsonObject end = copyFields(packet);
        end.addProperty("stopped", true);
        end.addProperty("at", at);
        end.add("players", new JsonArray());
        return new TelemetryFrame(end, all, treats);
    }

    static final class Writer {
        private boolean compact;
        private Map<UUID, Integer> acknowledged;
        private Map<UUID, Integer> pending;

        void hello(JsonObject hello) {
            compact = versionOne(hello, "platformStorage") && versionOne(hello, "telemetryCompact");
            acknowledged = pending = null;
        }

        private static boolean versionOne(JsonObject hello, String key) {
            JsonElement v = hello.get(key);
            return v != null
                    && v.isJsonPrimitive()
                    && v.getAsJsonPrimitive().isNumber()
                    && "1".equals(v.getAsString());
        }

        void acknowledge() {
            acknowledged = pending;
            pending = null;
        }

        JsonObject encode(TelemetryFrame frame) {
            JsonObject out = copyFields(frame.packet);
            JsonObject snapshot = frame.info();
            out.add("snapshot", snapshot);
            JsonArray players = out.getAsJsonArray("players");
            JsonArray history = new JsonArray();
            Set<String> live = frame.offline == null ? null : new HashSet<>();
            if (!compact) snapshot.add("players", players);
            if (!compact || live != null) {
                for (JsonElement raw : players) {
                    JsonObject player = raw.getAsJsonObject();
                    if (live != null) live.add(player.get("id").getAsString());
                    if (!compact && !(player.has("fake") && player.get("fake").getAsBoolean())) {
                        JsonObject stats = copyFields(player);
                        stats.remove("world");
                        stats.remove("dimensionId");
                        stats.remove("ping");
                        stats.remove("sessionMillis");
                        stats.remove("isOnline");
                        history.add(stats);
                    }
                }
            }
            if (frame.offline != null) {
                for (PlayerStatsEntry entry : frame.offline) {
                    if (!live.contains(entry.uuid().toString())) history.add(stats(entry));
                }
            }
            out.add("stats", history);

            // Only a receipt advances this comparison. While awaiting it BridgeAgent retries the
            // identical immutable payload. A new hello and every checkpoint force reconciliation.
            pending = frame.treats;
            if (!pending.isEmpty()
                    && (!compact || frame.offline != null || !pending.equals(acknowledged))) {
                JsonObject totals = new JsonObject();
                for (var e : pending.entrySet()) {
                    if (totals.size() >= 5000) break;
                    if (e.getValue() >= 0) totals.addProperty(e.getKey().toString(), e.getValue());
                }
                snapshot.add("treatsTotals", totals);
            }
            return out;
        }
    }
}
