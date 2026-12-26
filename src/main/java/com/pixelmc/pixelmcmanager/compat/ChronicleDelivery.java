package com.pixelmc.pixelmcmanager.compat;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.pixelmc.pixelmcmanager.config.ChronicleConfigManager.MilestoneRule;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.saveddata.SavedData;

/**
 * World-side outbox for actual FTB completion events. No guessed first clears on login. Every
 * queued record is bound to the archive at capture. Delivery and NBT mutations are confined to the
 * server thread. A new archive can never adopt a pending event.
 */
public final class ChronicleDelivery extends SavedData {
    private static final String KEY = "pixelmcmanager_chronicle_pending";
    private final LinkedHashMap<String, ArrayDeque<String>> chapters = new LinkedHashMap<>();
    private final Map<String, Long> retryAt = new HashMap<>();
    private CompletableFuture<String> receipt;
    private String sending = "";
    // One world/volume, at most the first hundred distinct settled orders per player.
    private final Map<java.util.UUID, java.util.Set<String>> orders = new HashMap<>();

    int orderCount(java.util.UUID owner) { return orders.getOrDefault(owner, java.util.Set.of()).size(); }

    public boolean hundred(java.util.UUID owner) {
        return orders.getOrDefault(owner, java.util.Set.of()).size() >= 100;
    }

    public boolean completeOrder(String archive, java.util.UUID owner, String id) {
        if (scope.isEmpty()
                || !scope.equals(archive)
                || owner == null
                || id == null
                || id.isBlank()
                || id.length() > 128
                || hundred(owner)) return false;
        var seen = orders.computeIfAbsent(owner, k -> new java.util.HashSet<>());
        if (!seen.add(id)) return false;
        setDirty();
        return seen.size() == 100;
    }

    private String scope = "";
    private int count;

    public static ChronicleDelivery get(MinecraftServer server) {
        if (!server.isSameThread())
            throw new IllegalStateException("Chronicle delivery requires server thread");
        return server.overworld()
                .getDataStorage()
                .computeIfAbsent(ChronicleDelivery::load, ChronicleDelivery::new, KEY);
    }

    public int size() {
        return count;
    }

    public void select(String archive) {
        if (archive == null || archive.isBlank() || archive.equals(scope)) return;
        UUID.fromString(archive);
        // A world rebound to a different archive has no authority to replay old events.
        if (!scope.isEmpty()) {
            chapters.clear();
            orders.clear();
            retryAt.clear();
            sending = "";
            receipt = null;
            count = 0;
            setDirty();
        }
        scope = archive;
    }

    public boolean offer(String archive, JsonObject event) {
        if (scope.isBlank() || !scope.equals(archive) || event == null || !event.has("milestoneId"))
            return false;
        if (event.has("archiveId") && !scope.equals(event.get("archiveId").getAsString()))
            return false;
        String chapter = event.get("milestoneId").getAsString();
        if (!chapter.matches("[a-z0-9][a-z0-9_-]{0,47}")) return false;
        var payload = event.deepCopy();
        payload.addProperty("archiveId", scope);
        String value = payload.toString();
        // NBT strings use modified UTF. Keep a hard byte bound, never silently truncate a team.
        if (value.length() > 21300 || count >= 8192) return false;
        var q = chapters.computeIfAbsent(chapter, k -> new ArrayDeque<>());
        if (value.equals(q.peekLast())) return true;
        q.addLast(value);
        count++;
        setDirty();
        return true;
    }

    private static boolean matchesActive(JsonObject p, List<MilestoneRule> rules) {
        try {
            String id = p.get("milestoneId").getAsString();
            String source = p.get("sourceRef").getAsString();
            return rules.stream()
                    .anyMatch(
                            rule ->
                                    rule.enabled()
                                            && rule.id().equals(id)
                                            && rule.matchTargets().stream()
                                                    .anyMatch(
                                                            hex ->
                                                                    source.equals(
                                                                            rule.matchType()
                                                                                    + ":"
                                                                                    + hex)));
        } catch (RuntimeException invalid) {
            return false;
        }
    }

    public void pump(
            long tick,
            Function<String, CompletableFuture<String>> sender,
            List<MilestoneRule> rules) {
        if (!sending.isEmpty()) {
            if (receipt != null && !receipt.isDone()) return;
            boolean accepted = false;
            try {
                String raw = receipt == null ? null : receipt.getNow(null);
                if (raw != null) {
                    JsonObject response = JsonParser.parseString(raw).getAsJsonObject();
                    accepted =
                            scope.equals(response.get("archiveId").getAsString())
                                    && sending.equals(response.get("milestoneId").getAsString())
                                    && response.getAsJsonPrimitive("recordedFirstClear")
                                            .isBoolean();
                }
            } catch (RuntimeException unavailable) {
                /* keep the original event */
            }
            var q = chapters.remove(sending);
            if (accepted) {
                q.removeFirst();
                count--;
                retryAt.remove(sending);
                setDirty();
            } else retryAt.put(sending, tick + 200);
            if (!q.isEmpty()) chapters.put(sending, q);
            receipt = null;
            sending = "";
        }
        // FIFO within one chapter, round-robin across chapters. A failed request must not let
        // a later team claim the same first clear, nor starve unrelated chapters.
        for (var it = chapters.entrySet().iterator(); it.hasNext(); ) {
            var entry = it.next();
            if (tick < retryAt.getOrDefault(entry.getKey(), 0L)) continue;
            var q = entry.getValue();
            // After a confirmed admin reconfiguration, an obsolete trigger cannot be delivered.
            // Do not let it block new, valid first clears for the same milestone.
            while (!q.isEmpty()
                    && !matchesActive(
                            JsonParser.parseString(q.getFirst()).getAsJsonObject(), rules)) {
                q.removeFirst();
                count--;
                setDirty();
            }
            if (q.isEmpty()) {
                it.remove();
                retryAt.remove(entry.getKey());
                continue;
            }
            sending = entry.getKey();
            try {
                receipt = sender.apply(entry.getValue().getFirst());
            } catch (RuntimeException unavailable) {
                receipt = null;
            }
            return;
        }
    }

    public static ChronicleDelivery load(CompoundTag root) {
        var out = new ChronicleDelivery();
        try {
            out.select(root.getString("Archive"));
        } catch (IllegalArgumentException invalid) {
            return out;
        }
        for (Tag t : root.getList("Pending", Tag.TAG_STRING)) {
            try {
                JsonObject item = JsonParser.parseString(t.getAsString()).getAsJsonObject();
                out.offer(out.scope, item);
            } catch (RuntimeException invalid) {
                /* corrupt row */
            }
        }
        CompoundTag orders = root.getCompound("Orders");
        for (String owner : orders.getAllKeys()) {
            try {
                var player = java.util.UUID.fromString(owner);
                for (Tag t : orders.getList(owner, Tag.TAG_STRING))
                    out.completeOrder(out.scope, player, t.getAsString());
            } catch (IllegalArgumentException invalid) {
                /* Ignore malformed owners. */
            }
        }
        out.setDirty(false);
        return out;
    }

    @Override
    public CompoundTag save(CompoundTag root) {
        root.putString("Archive", scope);
        ListTag list = new ListTag();
        for (var q : chapters.values())
            for (String item : q) list.add(net.minecraft.nbt.StringTag.valueOf(item));
        root.put("Pending", list);
        CompoundTag savedOrders = new CompoundTag();
        orders.forEach(
                (owner, seen) -> {
                    ListTag items = new ListTag();
                    for (String id : seen) items.add(net.minecraft.nbt.StringTag.valueOf(id));
                    savedOrders.put(owner.toString(), items);
                });
        root.put("Orders", savedOrders);
        return root;
    }
}
