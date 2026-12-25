package com.pixelmc.pixelmcmanager.config;

import com.google.gson.*;

import org.slf4j.Logger;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/**
 * Configuration-driven loader for Chronicle ("方寸史诗") milestone rules.
 *
 * <p>Reads {@code config/pixelmc-manager-chronicle.json}. If absent on first run, seeds it from
 * the bundled {@code /chronicle-beta280-preset.json} (verified against real Beta 2.8.0 FTB Quests
 * chapter files). Owners can edit the JSON file or override via Manager admin API without
 * recompiling.
 */
public final class ChronicleConfigManager {
    public static final String FILE_NAME = "pixelmc-manager-chronicle.json";
    public static final String PRESET_RESOURCE = "/chronicle-beta280-preset.json";
    public static final Set<String> MATCH_TYPES =
            Set.of("quest", "chapter", "quest_all", "quest_any", "advancement_all", "order_count");

    public record MilestoneRule(
            String id,
            String title,
            String relic,
            String story,
            boolean major,
            int order,
            String matchType,
            List<String> matchTargets,
            Set<Long> targetLongIds,
            String elapsedFrom,
            boolean enabled) {

        public JsonObject toSyncJson() {
            JsonObject o = new JsonObject();
            o.addProperty("id", id);
            o.addProperty("title", title);
            o.addProperty("relic", relic);
            o.addProperty("story", story);
            o.addProperty("major", major);
            o.addProperty("order", order);
            o.addProperty("matchType", matchType);
            JsonArray targets = new JsonArray();
            matchTargets.forEach(targets::add);
            o.add("matchTargets", targets);
            if (elapsedFrom != null && !elapsedFrom.isEmpty()) {
                o.addProperty("elapsedFrom", elapsedFrom);
            }
            o.addProperty("enabled", enabled);
            return o;
        }
    }

    private final Logger logger;
    private volatile List<MilestoneRule> rules = List.of();
    private volatile boolean loaded;

    public ChronicleConfigManager(Logger logger) {
        this.logger = logger;
    }

    public List<MilestoneRule> rules() {
        return rules;
    }

    public boolean loaded() {
        return loaded;
    }

    public synchronized List<MilestoneRule> loadOrCreate(Path configDir) {
        Path file = configDir.resolve(FILE_NAME);
        try {
            if (!Files.exists(file)) {
                String preset = readBundledPreset();
                if (preset != null) {
                    Files.createDirectories(file.getParent());
                    Files.writeString(file, preset, StandardCharsets.UTF_8);
                }
            }
            if (!Files.exists(file)) {
                rules = List.of();
                loaded = true;
                return rules;
            }
            String raw = Files.readString(file, StandardCharsets.UTF_8);
            rules = parse(raw);
            loaded = true;
            if (logger != null) {
                logger.info(
                        "Loaded {} chronicle milestone rules from {}",
                        rules.size(),
                        file.getFileName());
            }
            return rules;
        } catch (Exception e) {
            if (logger != null) {
                logger.warn("Failed to load chronicle config {}: {}", file, e.getMessage());
            }
            rules = List.of();
            loaded = false;
            return rules;
        }
    }

    public JsonObject buildSyncPayload(String archiveId) {
        JsonObject out = new JsonObject();
        if (archiveId != null && !archiveId.isBlank()) {
            out.addProperty("archiveId", archiveId);
        }
        JsonArray arr = new JsonArray();
        for (MilestoneRule rule : rules) {
            arr.add(rule.toSyncJson());
        }
        out.add("milestones", arr);
        return out;
    }

    public static String readBundledPreset() {
        try (InputStream in = ChronicleConfigManager.class.getResourceAsStream(PRESET_RESOURCE)) {
            if (in == null) return null;
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (Exception ignored) {
            return null;
        }
    }

    public static List<MilestoneRule> parse(String json) {
        JsonElement rootEl = JsonParser.parseString(json);
        if (!rootEl.isJsonObject())
            throw new IllegalArgumentException("Chronicle config must be JSON object");
        JsonObject root = rootEl.getAsJsonObject();
        if (!root.has("milestones") || !root.get("milestones").isJsonArray()) {
            throw new IllegalArgumentException("Chronicle config missing milestones array");
        }
        JsonArray arr = root.getAsJsonArray("milestones");
        if (arr.size() > 64) throw new IllegalArgumentException("Too many chronicle milestones");
        List<MilestoneRule> out = new ArrayList<>();
        Set<String> seenIds = new HashSet<>();
        int index = 0;
        for (JsonElement el : arr) {
            if (!el.isJsonObject())
                throw new IllegalArgumentException("Milestone entry must be object");
            JsonObject m = el.getAsJsonObject();
            String id = requireStr(m, "id").trim().toLowerCase(Locale.ROOT);
            if (id.isEmpty() || id.length() > 48 || !id.matches("[a-z0-9][a-z0-9_-]*")) {
                throw new IllegalArgumentException("Invalid milestone id: " + id);
            }
            if (!seenIds.add(id))
                throw new IllegalArgumentException("Duplicate milestone id: " + id);
            String title = requireStr(m, "title").trim();
            String story = requireStr(m, "story").trim();
            String relic =
                    m.has("relic") && !m.get("relic").isJsonNull()
                            ? m.get("relic").getAsString().trim().toLowerCase(Locale.ROOT)
                            : "inn";
            boolean major =
                    m.has("major")
                            && m.get("major").isJsonPrimitive()
                            && m.get("major").getAsBoolean();
            int order =
                    m.has("order") && m.get("order").isJsonPrimitive()
                            ? m.get("order").getAsInt()
                            : (index + 1);
            String matchType =
                    m.has("matchType") && !m.get("matchType").isJsonNull()
                            ? m.get("matchType").getAsString().trim().toLowerCase(Locale.ROOT)
                            : "quest";
            if (!MATCH_TYPES.contains(matchType)) {
                throw new IllegalArgumentException("Unsupported matchType: " + matchType);
            }
            List<String> targets = new ArrayList<>();
            Set<Long> longIds = new LinkedHashSet<>();
            if (m.has("matchTargets") && m.get("matchTargets").isJsonArray()) {
                for (JsonElement t : m.getAsJsonArray("matchTargets")) {
                    String hex = parseTarget(matchType, t.getAsString());
                    if (!targets.contains(hex)) {
                        targets.add(hex);
                        if (!matchType.equals("advancement_all")
                                && !matchType.equals("order_count"))
                            longIds.add(Long.parseUnsignedLong(hex, 16));
                    }
                }
            } else if (matchType.equals("quest")
                    && m.has("questId")
                    && !m.get("questId").isJsonNull()) {
                String hex = parseHex(m.get("questId").getAsString());
                targets.add(hex);
                longIds.add(Long.parseUnsignedLong(hex, 16));
            }
            if (targets.size() > 80)
                throw new IllegalArgumentException("Too many chronicle targets");
            if (targets.isEmpty()) {
                throw new IllegalArgumentException("Milestone " + id + " has no FTB target IDs");
            }
            if ((matchType.equals("quest") || matchType.equals("chapter")) && targets.size() != 1) {
                throw new IllegalArgumentException(
                        "Milestone " + id + " (" + matchType + ") must have exactly 1 target");
            }
            String elapsedFrom =
                    m.has("elapsedFrom") && !m.get("elapsedFrom").isJsonNull()
                            ? m.get("elapsedFrom").getAsString().trim().toLowerCase(Locale.ROOT)
                            : null;
            if (elapsedFrom != null && elapsedFrom.isEmpty()) elapsedFrom = null;
            boolean enabled =
                    !m.has("enabled")
                            || !m.get("enabled").isJsonPrimitive()
                            || m.get("enabled").getAsBoolean();
            out.add(
                    new MilestoneRule(
                            id,
                            title,
                            relic,
                            story,
                            major,
                            order,
                            matchType,
                            List.copyOf(targets),
                            Set.copyOf(longIds),
                            elapsedFrom,
                            enabled));
            index++;
        }
        return List.copyOf(out);
    }

    private static String requireStr(JsonObject obj, String key) {
        JsonElement el = obj.get(key);
        if (el == null || !el.isJsonPrimitive() || !el.getAsJsonPrimitive().isString()) {
            throw new IllegalArgumentException("Missing string field: " + key);
        }
        return el.getAsString();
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
        return parseHex(value);
    }

    private static String parseHex(String raw) {
        if (raw == null) throw new IllegalArgumentException("Null FTB ID");
        String hex = raw.trim().toUpperCase(Locale.ROOT);
        if (!hex.matches("[0-9A-F]{16}")) {
            throw new IllegalArgumentException("Invalid 16-hex FTB ID: " + raw);
        }
        return hex;
    }

    public static String formatHex(long id) {
        return String.format(Locale.ROOT, "%016X", id);
    }
}
