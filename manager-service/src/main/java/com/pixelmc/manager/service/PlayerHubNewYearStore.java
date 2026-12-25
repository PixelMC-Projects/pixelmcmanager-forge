package com.pixelmc.manager.service;

import static com.pixelmc.manager.service.ManagerStore.*;
import static com.pixelmc.manager.service.Wire.*;

import cn.pixelmc.dailyfortunes.service.FortuneBackend;
import cn.pixelmc.memorialtitles.domain.Model;
import cn.pixelmc.memorialtitles.service.TitleService;

import com.google.gson.*;

import java.sql.*;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * Server-authoritative backend for the 2027 New Year Winter Station event ({@code newyear-2027}).
 *
 * <p>Default closed ({@code off}) per (instance, archive). Pre-window strictly stays {@code off};
 * post-window automatically degrades to {@code readonly}; admin may explicitly force {@code off} or
 * {@code readonly}. Reward claims go through {@link TitleService#grantWithReceipt} in one SQL
 * transaction with {@code ph_newyear_claims} and never depend on writing a wish (and vice versa).
 * Admin-hidden wishes never unhide when edited by the author. Missing ledger figures return JSON
 * {@code null} rather than fabricated zeros.
 */
public final class PlayerHubNewYearStore {
    public static final String EVENT_ID = "newyear-2027";
    public static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    public static final long DEFAULT_START_AT =
            ZonedDateTime.of(2026, 12, 31, 0, 0, 0, 0, ZONE).toInstant().toEpochMilli();
    public static final long DEFAULT_END_AT =
            ZonedDateTime.of(2027, 1, 5, 0, 0, 0, 0, ZONE).toInstant().toEpochMilli();
    public static final int MAX_WISH_CODE_POINTS = 60;
    public static final int DEFAULT_PAGE_SIZE = 20;
    public static final int MAX_PAGE_SIZE = 50;
    public static final Set<String> PAPERS = Set.of("snow", "frost", "pine", "plum");
    public static final List<String> REACTIONS = List.of("snow", "lantern", "bowl", "star");
    public static final Set<String> REACTION_SET = Set.copyOf(REACTIONS);
    public static final Set<String> CONFIG_MODES = Set.of("off", "auto", "readonly");
    public static final List<String> TABLES =
            List.of(
                    "ph_newyear_configs",
                    "ph_newyear_claims",
                    "ph_newyear_wishes",
                    "ph_newyear_reactions");

    private static final DateTimeFormatter CLAIM_DATE =
            DateTimeFormatter.ofPattern("yyyy.MM.dd").withZone(ZONE);
    private static final DateTimeFormatter WINDOW_DATE =
            DateTimeFormatter.ofPattern("yyyy.MM.dd").withZone(ZONE);

    private record AvailabilityEntry(
            boolean available, String mode, long expiresAt, long revisionSeq) {}

    private final ManagerStore store;
    private final String epoch = UUID.randomUUID().toString();
    private final AtomicLong sequence = new AtomicLong();
    private final Map<String, AvailabilityEntry> availabilityCache = new ConcurrentHashMap<>();
    private final Map<String, Long> wishWriteCooldown = new ConcurrentHashMap<>();
    private volatile LongSupplier clock = System::currentTimeMillis;

    public PlayerHubNewYearStore(ManagerStore store) {
        this.store = store;
    }

    public String revision() {
        return epoch + ":" + sequence.get();
    }

    public void changed() {
        sequence.incrementAndGet();
        availabilityCache.clear();
    }

    long nowMillis() {
        return clock.getAsLong();
    }

    public void migrate() throws Exception {
        try (Connection c = store.open()) {
            String[] ddl = {
                "CREATE TABLE IF NOT EXISTS ph_newyear_configs("
                        + "instance_id VARCHAR(64) CHARACTER SET ascii NOT NULL,"
                        + "archive_id CHAR(36) CHARACTER SET ascii NOT NULL,"
                        + "event_id VARCHAR(64) CHARACTER SET ascii NOT NULL,"
                        + "mode VARCHAR(16) CHARACTER SET ascii NOT NULL DEFAULT 'off',"
                        + "start_at BIGINT NOT NULL,"
                        + "end_at BIGINT NOT NULL,"
                        + "reward_title_id VARCHAR(64) CHARACTER SET ascii NOT NULL DEFAULT '',"
                        + "serial_seq BIGINT NOT NULL DEFAULT 0,"
                        + "revision BIGINT NOT NULL DEFAULT 1,"
                        + "updated_by VARCHAR(64) NOT NULL DEFAULT '',"
                        + "updated_at BIGINT NOT NULL,"
                        + "PRIMARY KEY(instance_id,archive_id,event_id)"
                        + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4",
                "CREATE TABLE IF NOT EXISTS ph_newyear_claims("
                        + "instance_id VARCHAR(64) CHARACTER SET ascii NOT NULL,"
                        + "archive_id CHAR(36) CHARACTER SET ascii NOT NULL,"
                        + "event_id VARCHAR(64) CHARACTER SET ascii NOT NULL,"
                        + "player_uuid CHAR(36) CHARACTER SET ascii NOT NULL,"
                        + "reward_title_id VARCHAR(64) CHARACTER SET ascii NOT NULL,"
                        + "status VARCHAR(16) CHARACTER SET ascii NOT NULL,"
                        + "serial_no VARCHAR(32) CHARACTER SET ascii NOT NULL DEFAULT '',"
                        + "first_operation_id VARCHAR(96) CHARACTER SET ascii NOT NULL,"
                        + "last_operation_id VARCHAR(96) CHARACTER SET ascii NOT NULL,"
                        + "claimed_at BIGINT NOT NULL DEFAULT 0,"
                        + "updated_at BIGINT NOT NULL,"
                        + "PRIMARY KEY(instance_id,archive_id,event_id,player_uuid),"
                        + "KEY ny_claim_player(player_uuid)"
                        + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4",
                "CREATE TABLE IF NOT EXISTS ph_newyear_wishes("
                        + "id CHAR(36) CHARACTER SET ascii PRIMARY KEY,"
                        + "instance_id VARCHAR(64) CHARACTER SET ascii NOT NULL,"
                        + "archive_id CHAR(36) CHARACTER SET ascii NOT NULL,"
                        + "event_id VARCHAR(64) CHARACTER SET ascii NOT NULL,"
                        + "player_uuid CHAR(36) CHARACTER SET ascii NOT NULL,"
                        + "paper VARCHAR(16) CHARACTER SET ascii NOT NULL,"
                        + "content VARCHAR(320) NOT NULL,"
                        + "created_at BIGINT NOT NULL,"
                        + "updated_at BIGINT NOT NULL,"
                        + "hidden BOOLEAN NOT NULL DEFAULT FALSE,"
                        + "hidden_by VARCHAR(64) NOT NULL DEFAULT '',"
                        + "hidden_reason VARCHAR(200) NOT NULL DEFAULT '',"
                        + "hidden_at BIGINT NOT NULL DEFAULT 0,"
                        + "UNIQUE KEY ny_wish_unique(instance_id,archive_id,event_id,player_uuid),"
                        + "KEY ny_wish_wall(instance_id,archive_id,event_id,hidden,created_at,id),"
                        + "KEY ny_wish_player(player_uuid)"
                        + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4",
                "CREATE TABLE IF NOT EXISTS ph_newyear_reactions("
                        + "wish_id CHAR(36) CHARACTER SET ascii NOT NULL,"
                        + "player_uuid CHAR(36) CHARACTER SET ascii NOT NULL,"
                        + "wish_owner_uuid CHAR(36) CHARACTER SET ascii NOT NULL,"
                        + "reaction VARCHAR(16) CHARACTER SET ascii NOT NULL,"
                        + "created_at BIGINT NOT NULL,"
                        + "PRIMARY KEY(wish_id,player_uuid,reaction),"
                        + "KEY ny_react_player(player_uuid),"
                        + "KEY ny_react_owner(wish_owner_uuid)"
                        + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4"
            };
            for (String sql : ddl)
                try (Statement st = c.createStatement()) {
                    st.execute(sql);
                }
        }
    }

    private <T> T transaction(ManagerStore.Work<T> work) throws Exception {
        try (Connection c = store.open()) {
            c.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
            c.setAutoCommit(false);
            try {
                T result = work.run(c);
                c.commit();
                return result;
            } catch (Exception failure) {
                c.rollback();
                throw failure;
            }
        }
    }

    private static JsonObject obj(Object... pairs) {
        JsonObject out = new JsonObject();
        for (int i = 0; i < pairs.length; i += 2) {
            out.add(
                    pairs[i].toString(),
                    pairs[i + 1] instanceof JsonElement el
                            ? el.deepCopy()
                            : JSON.toJsonTree(pairs[i + 1]));
        }
        return out;
    }

    private static boolean truth(JsonObject row, String key) {
        JsonElement value = row.get(key);
        return value != null
                && !value.isJsonNull()
                && (value.getAsJsonPrimitive().isBoolean()
                        ? value.getAsBoolean()
                        : value.getAsLong() != 0);
    }

    private static String nullable(JsonObject value, String key, int max) {
        if (!value.has(key) || value.get(key).isJsonNull()) return null;
        if (!value.get(key).isJsonPrimitive() || !value.getAsJsonPrimitive(key).isString())
            throw new IllegalArgumentException("字段类型无效：" + key);
        return text(value, key, max);
    }

    private static String requiredUuid(String value) {
        if (value == null || !value.matches("[0-9a-fA-F-]{36}"))
            throw new IllegalArgumentException("请求标识无效");
        return uuid(value);
    }

    static String effectiveMode(JsonObject cfg, long now) {
        if (cfg == null) return "off";
        String configured = text(cfg, "mode", 16);
        if ("off".equals(configured)) return "off";
        if ("readonly".equals(configured)) return "readonly";
        long startAt = cfg.get("startAt").getAsLong();
        long endAt = cfg.get("endAt").getAsLong();
        // Pre-window strictly remains off; post-window automatically degrades to readonly.
        if (now < startAt) return "off";
        if (now >= endAt) return "readonly";
        return "open";
    }

    private static String formatWindowLabel(long startAt, long endAt) {
        String start = WINDOW_DATE.format(Instant.ofEpochMilli(startAt));
        long inclusiveEnd = endAt > startAt ? endAt - 1L : endAt;
        String end = WINDOW_DATE.format(Instant.ofEpochMilli(inclusiveEnd));
        return start + " — " + end;
    }

    private static JsonObject windowProjection(long startAt, long endAt) {
        return obj(
                "startAt",
                startAt,
                "endAt",
                endAt,
                "timezone",
                ZONE.getId(),
                "label",
                formatWindowLabel(startAt, endAt));
    }

    private static String activeArchiveId(Connection c, String instance) throws Exception {
        List<JsonObject> list =
                rows(
                        c,
                        "SELECT active_archive activeArchive FROM pm_instances WHERE id=?",
                        id(instance));
        if (list.isEmpty() || list.get(0).get("activeArchive").isJsonNull()) return null;
        return list.get(0).get("activeArchive").getAsString();
    }

    private static JsonObject configRow(Connection c, String instance, String archiveId)
            throws Exception {
        if (archiveId == null || archiveId.isBlank()) return null;
        List<JsonObject> list =
                rows(
                        c,
                        "SELECT instance_id instanceId,archive_id archiveId,event_id eventId,"
                                + "mode,start_at startAt,end_at endAt,"
                                + "reward_title_id rewardTitleId,serial_seq serialSeq,"
                                + "revision,updated_by updatedBy,updated_at updatedAt"
                                + " FROM ph_newyear_configs"
                                + " WHERE instance_id=? AND archive_id=? AND event_id=?",
                        id(instance),
                        requiredUuid(archiveId),
                        EVENT_ID);
        return list.isEmpty() ? null : list.get(0);
    }

    private static JsonObject identity(Connection c, String player) throws Exception {
        List<JsonObject> list =
                rows(
                        c,
                        "SELECT p.uuid playerId,p.name FROM pm_profiles p WHERE p.uuid=?"
                                + " AND NOT EXISTS(SELECT 1 FROM pm_profile_exclusions x WHERE x.uuid=p.uuid)",
                        uuid(player));
        if (list.isEmpty()) throw new SecurityException("玩家档案不存在或已排除");
        return list.get(0);
    }

    private static JsonObject titleProjection(TitleService titles, String titleId) {
        if (titleId == null || titleId.isEmpty() || titles == null || !titles.healthy())
            return null;
        Model.Title title = titles.snapshot().titles().get(titleId);
        if (title == null) return null;
        return obj(
                "id",
                title.id(),
                "name",
                title.name().plain(),
                "richName",
                JSON.toJsonTree(title.name()),
                "description",
                title.description(),
                "rarity",
                title.presentation().rarity(),
                "style",
                title.presentation().theme(),
                "icon",
                title.presentation().badge(),
                "sourceLabel",
                title.presentation().sourceLabel(),
                "issuable",
                title.issuable());
    }

    private static void audit(Connection c, String actor, String action, JsonObject detail)
            throws Exception {
        update(
                c,
                "INSERT INTO pm_audit(at_ms,actor,action,detail) VALUES(?,?,?,?)",
                System.currentTimeMillis(),
                actor,
                action,
                detail.toString());
    }

    /**
     * Fast cached availability check for Manager hello/snapshot telemetry. Returns {@code true}
     * only when the instance's active archive has a configured event in effective {@code open} or
     * {@code readonly} mode.
     */
    public boolean availableForInstance(String instance) {
        if (instance == null || instance.isBlank()) return false;
        long now = nowMillis();
        long rev = sequence.get();
        AvailabilityEntry cached = availabilityCache.get(instance);
        if (cached != null && cached.revisionSeq() == rev && now < cached.expiresAt()) {
            return cached.available();
        }
        try {
            AvailabilityEntry computed =
                    transaction(
                            c -> {
                                String archive = activeArchiveId(c, instance);
                                JsonObject cfg = configRow(c, instance, archive);
                                String mode = effectiveMode(cfg, now);
                                boolean avail = "open".equals(mode) || "readonly".equals(mode);
                                long nextBoundary = now + 15_000L;
                                if (cfg != null && "auto".equals(text(cfg, "mode", 16))) {
                                    long startAt = cfg.get("startAt").getAsLong();
                                    long endAt = cfg.get("endAt").getAsLong();
                                    if (now < startAt)
                                        nextBoundary = Math.min(nextBoundary, startAt);
                                    else if (now < endAt)
                                        nextBoundary = Math.min(nextBoundary, endAt);
                                }
                                return new AvailabilityEntry(avail, mode, nextBoundary, rev);
                            });
            AvailabilityEntry prior = availabilityCache.put(instance, computed);
            if (prior != null && !prior.mode().equals(computed.mode())) {
                // Window transition (off -> open or open -> readonly) bumps revision so BridgeAgent
                // notifies Hub without polling overhead.
                sequence.incrementAndGet();
            }
            return computed.available();
        } catch (Exception unavailable) {
            return false;
        }
    }

    public String effectiveModeForInstance(String instance) {
        if (instance == null || instance.isBlank()) return "off";
        availableForInstance(instance);
        AvailabilityEntry entry = availabilityCache.get(instance);
        return entry == null ? "off" : entry.mode();
    }

    /** Player RPC entry point under playerhub.newyear (already admitted & playerProof verified). */
    public JsonObject player(
            String instance,
            UUID player,
            String action,
            JsonObject payload,
            TitleService titles,
            FortuneBackend fortunes,
            PlayerHubCommunityStore community)
            throws Exception {
        if (action == null) throw new IllegalArgumentException("活动操作无效");
        return switch (action) {
            case "snapshot" -> {
                int page = parsePage(payload, true);
                int pageSize = parsePageSize(payload, true);
                yield buildSnapshot(instance, player, page, pageSize, titles, fortunes, null, null);
            }
            case "wall" -> {
                int page = parsePage(payload, false);
                int pageSize = parsePageSize(payload, true);
                yield buildSnapshot(instance, player, page, pageSize, titles, fortunes, null, null);
            }
            case "claim" -> claim(instance, player, payload, titles, fortunes, community);
            case "saveWish" -> saveWish(instance, player, payload, titles, fortunes);
            case "setReaction" -> setReaction(instance, player, payload, titles, fortunes);
            default -> throw new IllegalArgumentException("不支持的元旦活动操作");
        };
    }

    private static int parsePage(JsonObject payload, boolean optional) {
        if (payload == null || !payload.has("page") || payload.get("page").isJsonNull()) {
            if (optional) return 0;
            throw new IllegalArgumentException("缺少页码参数");
        }
        return (int) number(payload, "page", 0, 0, 10000);
    }

    private static int parsePageSize(JsonObject payload, boolean optional) {
        if (payload == null || !payload.has("pageSize") || payload.get("pageSize").isJsonNull()) {
            if (optional) return DEFAULT_PAGE_SIZE;
            throw new IllegalArgumentException("缺少每页数量参数");
        }
        return (int) number(payload, "pageSize", DEFAULT_PAGE_SIZE, 1, MAX_PAGE_SIZE);
    }

    static String normalizeWishContent(String raw) {
        if (raw == null) throw new IllegalArgumentException("请填写一句 2027 寄语");
        String normalized = raw.replace("\r\n", "\n").replace('\r', '\n').trim();
        if (normalized
                .codePoints()
                .allMatch(c -> Character.isWhitespace(c) || Character.isSpaceChar(c)))
            throw new IllegalArgumentException("寄语内容不能为空");
        for (int i = 0; i < normalized.length(); ) {
            int cp = normalized.codePointAt(i);
            if (cp == '\n') {
                i += Character.charCount(cp);
                continue;
            }
            if (Character.isISOControl(cp)
                    || Character.getType(cp) == Character.FORMAT
                    || Character.getType(cp) == Character.SURROGATE) {
                throw new IllegalArgumentException("寄语包含不支持的控制字符");
            }
            i += Character.charCount(cp);
        }
        int codePoints = normalized.codePointCount(0, normalized.length());
        if (codePoints > MAX_WISH_CODE_POINTS) {
            throw new IllegalArgumentException("寄语最多 " + MAX_WISH_CODE_POINTS + " 个字");
        }
        return normalized;
    }

    private JsonObject buildSnapshot(
            String instance,
            UUID player,
            int page,
            int pageSize,
            TitleService titles,
            FortuneBackend fortunes,
            JsonObject extraFields,
            String focusedNoteId)
            throws Exception {
        String playerId = uuid(player.toString());
        long now = nowMillis();
        return transaction(
                c -> {
                    identity(c, playerId);
                    String archiveId = activeArchiveId(c, instance);
                    JsonObject cfg = configRow(c, instance, archiveId);
                    String mode = effectiveMode(cfg, now);
                    String configuredMode = cfg == null ? "off" : text(cfg, "mode", 16);
                    long startAt = cfg == null ? DEFAULT_START_AT : cfg.get("startAt").getAsLong();
                    long endAt = cfg == null ? DEFAULT_END_AT : cfg.get("endAt").getAsLong();
                    String rewardTitleId = cfg == null ? "" : text(cfg, "rewardTitleId", 64);

                    JsonObject out = new JsonObject();
                    out.addProperty("revision", revision());
                    out.addProperty("serverTime", now);
                    out.addProperty("eventId", EVENT_ID);
                    out.addProperty("mode", mode);
                    out.addProperty("configuredMode", configuredMode);
                    out.add("window", windowProjection(startAt, endAt));

                    JsonObject rewardTitle = titleProjection(titles, rewardTitleId);
                    out.add("rewardTitle", rewardTitle == null ? JsonNull.INSTANCE : rewardTitle);

                    // Off mode: stable non-failing projection so connected clients degrade cleanly
                    // without forcing disconnect or reconnect.
                    if ("off".equals(mode) || archiveId == null) {
                        out.add(
                                "ticket",
                                obj(
                                        "claimed",
                                        false,
                                        "claimedAt",
                                        0L,
                                        "claimedDate",
                                        "",
                                        "serialNo",
                                        "",
                                        "canClaim",
                                        false));
                        out.add(
                                "ledger",
                                obj(
                                        "onlineMillis",
                                        JsonNull.INSTANCE,
                                        "foodsTasted",
                                        JsonNull.INSTANCE,
                                        "fortunesCollected",
                                        JsonNull.INSTANCE,
                                        "titlesOwned",
                                        JsonNull.INSTANCE));
                        out.add("selfWish", JsonNull.INSTANCE);
                        out.add(
                                "wall",
                                obj(
                                        "page",
                                        0,
                                        "pageSize",
                                        pageSize,
                                        "total",
                                        0,
                                        "hasMore",
                                        false,
                                        "items",
                                        new JsonArray()));
                        if (extraFields != null) {
                            for (var entry : extraFields.entrySet())
                                out.add(entry.getKey(), entry.getValue().deepCopy());
                        }
                        return out;
                    }

                    // Claim / ticket state
                    List<JsonObject> claimRows =
                            rows(
                                    c,
                                    "SELECT status,serial_no serialNo,claimed_at claimedAt,"
                                            + "reward_title_id rewardTitleId"
                                            + " FROM ph_newyear_claims"
                                            + " WHERE instance_id=? AND archive_id=?"
                                            + " AND event_id=? AND player_uuid=?",
                                    id(instance),
                                    archiveId,
                                    EVENT_ID,
                                    playerId);
                    boolean claimed =
                            !claimRows.isEmpty()
                                    && "claimed".equals(text(claimRows.get(0), "status", 16));
                    long claimedAt = claimed ? claimRows.get(0).get("claimedAt").getAsLong() : 0L;
                    String serialNo = claimed ? text(claimRows.get(0), "serialNo", 32) : "";
                    String claimedDate =
                            claimed && claimedAt > 0
                                    ? CLAIM_DATE.format(Instant.ofEpochMilli(claimedAt))
                                    : "";
                    boolean canClaim =
                            "open".equals(mode)
                                    && !claimed
                                    && rewardTitle != null
                                    && rewardTitle.get("issuable").getAsBoolean();
                    out.add(
                            "ticket",
                            obj(
                                    "claimed",
                                    claimed,
                                    "claimedAt",
                                    claimedAt,
                                    "claimedDate",
                                    claimedDate,
                                    "serialNo",
                                    serialNo,
                                    "canClaim",
                                    canClaim));

                    // Honest 4-metric ledger (missing -> null, never fabricated as 0)
                    out.add("ledger", buildLedger(c, archiveId, playerId, titles, fortunes));

                    // Self wish (visible to author even if admin-hidden, marked hidden=true)
                    JsonObject selfWishRow = loadSelfWishRow(c, instance, archiveId, playerId);
                    JsonObject selfWish =
                            selfWishRow == null
                                    ? null
                                    : projectNotes(
                                                    c,
                                                    List.of(selfWishRow),
                                                    playerId,
                                                    titles,
                                                    rewardTitleId)
                                            .get(0);
                    out.add("selfWish", selfWish == null ? JsonNull.INSTANCE : selfWish);

                    // Wall pagination (self pinned at top of page 0 when visible)
                    out.add(
                            "wall",
                            loadWallPage(
                                    c,
                                    instance,
                                    archiveId,
                                    playerId,
                                    page,
                                    pageSize,
                                    selfWish,
                                    titles,
                                    rewardTitleId));

                    if (focusedNoteId != null && !focusedNoteId.isBlank()) {
                        JsonObject noteRow = loadWishRowById(c, instance, archiveId, focusedNoteId);
                        if (noteRow != null) {
                            out.add(
                                    "note",
                                    projectNotes(
                                                    c,
                                                    List.of(noteRow),
                                                    playerId,
                                                    titles,
                                                    rewardTitleId)
                                            .get(0));
                        }
                    }
                    if (extraFields != null) {
                        for (var entry : extraFields.entrySet())
                            out.add(entry.getKey(), entry.getValue().deepCopy());
                    }
                    return out;
                });
    }

    private static JsonObject buildLedger(
            Connection c,
            String archiveId,
            String playerId,
            TitleService titles,
            FortuneBackend fortunes)
            throws Exception {
        JsonObject ledger = new JsonObject();
        // 1. onlineMillis from current active archive pm_players
        List<JsonObject> play =
                rows(
                        c,
                        "SELECT total_ms totalMs FROM pm_players WHERE archive_id=? AND uuid=?",
                        archiveId,
                        playerId);
        if (play.isEmpty() || play.get(0).get("totalMs").isJsonNull()) {
            ledger.add("onlineMillis", JsonNull.INSTANCE);
        } else {
            ledger.addProperty(
                    "onlineMillis", Math.max(0L, play.get(0).get("totalMs").getAsLong()));
        }

        // 2. foodsTasted from current active archive food ranking values
        List<JsonObject> foodBoard =
                rows(
                        c,
                        "SELECT source_status status FROM ph_ranking_boards"
                                + " WHERE board='food' AND scope_id=?",
                        archiveId);
        if (!foodBoard.isEmpty() && !"ready".equals(text(foodBoard.get(0), "status", 16))) {
            ledger.add("foodsTasted", JsonNull.INSTANCE);
        } else {
            List<JsonObject> foodVal =
                    rows(
                            c,
                            "SELECT metric_value val FROM ph_ranking_values"
                                    + " WHERE board='food' AND scope_id=? AND player_uuid=?",
                            archiveId,
                            playerId);
            if (foodVal.isEmpty() || foodVal.get(0).get("val").isJsonNull()) {
                ledger.add("foodsTasted", JsonNull.INSTANCE);
            } else {
                ledger.addProperty(
                        "foodsTasted", Math.max(0L, foodVal.get(0).get("val").getAsLong()));
            }
        }

        // 3. fortunesCollected from df_records when FortuneBackend is enabled
        if (fortunes == null || !PlatformStore.tableExists(c, "df_records")) {
            ledger.add("fortunesCollected", JsonNull.INSTANCE);
        } else {
            List<JsonObject> fort =
                    rows(
                            c,
                            "SELECT COUNT(*) total FROM df_records WHERE player=? AND state='archived'",
                            playerId);
            if (fort.isEmpty() || fort.get(0).get("total").isJsonNull()) {
                ledger.add("fortunesCollected", JsonNull.INSTANCE);
            } else {
                ledger.addProperty("fortunesCollected", fort.get(0).get("total").getAsLong());
            }
        }

        // 4. titlesOwned from TitleService live snapshot
        if (titles == null || !titles.healthy()) {
            ledger.add("titlesOwned", JsonNull.INSTANCE);
        } else {
            long count = 0;
            for (Model.Owned owned : titles.snapshot().owned().values()) {
                if (owned.player().toString().equals(playerId)) count++;
            }
            ledger.addProperty("titlesOwned", count);
        }
        return ledger;
    }

    private static JsonObject loadSelfWishRow(
            Connection c, String instance, String archiveId, String playerId) throws Exception {
        List<JsonObject> list =
                rows(
                        c,
                        "SELECT w.id,w.instance_id instanceId,w.archive_id archiveId,"
                                + "w.player_uuid playerId,COALESCE(p.name,w.player_uuid) playerName,"
                                + "w.paper,w.content,w.created_at createdAt,w.updated_at updatedAt,"
                                + "w.hidden"
                                + " FROM ph_newyear_wishes w"
                                + " LEFT JOIN pm_profiles p ON p.uuid=w.player_uuid"
                                + " WHERE w.instance_id=? AND w.archive_id=? AND w.event_id=?"
                                + " AND w.player_uuid=?",
                        id(instance),
                        archiveId,
                        EVENT_ID,
                        playerId);
        return list.isEmpty() ? null : list.get(0);
    }

    private static JsonObject loadWishRowById(
            Connection c, String instance, String archiveId, String wishId) throws Exception {
        List<JsonObject> list =
                rows(
                        c,
                        "SELECT w.id,w.instance_id instanceId,w.archive_id archiveId,"
                                + "w.player_uuid playerId,COALESCE(p.name,w.player_uuid) playerName,"
                                + "w.paper,w.content,w.created_at createdAt,w.updated_at updatedAt,"
                                + "w.hidden"
                                + " FROM ph_newyear_wishes w"
                                + " LEFT JOIN pm_profiles p ON p.uuid=w.player_uuid"
                                + " WHERE w.id=? AND w.instance_id=? AND w.archive_id=? AND w.event_id=? AND w.hidden=FALSE"
                                + " AND NOT EXISTS(SELECT 1 FROM pm_profile_exclusions x WHERE x.uuid=w.player_uuid)",
                        requiredUuid(wishId),
                        id(instance),
                        archiveId,
                        EVENT_ID);
        return list.isEmpty() ? null : list.get(0);
    }

    /** Aggregate reactions and claims once per page, keeping authors with no reactions. */
    private static List<JsonObject> projectNotes(
            Connection c,
            List<JsonObject> notes,
            String viewerId,
            TitleService titles,
            String rewardTitleId)
            throws Exception {
        if (notes.isEmpty()) return List.of();
        List<Object> params = new ArrayList<>();
        params.add(viewerId);
        for (JsonObject note : notes) params.add(text(note, "id", 36));
        String marks = String.join(",", Collections.nCopies(notes.size(), "?"));
        Map<String, List<JsonObject>> perWish = new HashMap<>();
        for (JsonObject agg :
                rows(
                        c,
                        "SELECT w.id, t.status, r.reaction, COUNT(r.reaction) cnt,"
                                + "MAX(CASE WHEN r.player_uuid=? THEN 1 ELSE 0 END) mine"
                                + " FROM ph_newyear_wishes w"
                                + " LEFT JOIN ph_newyear_reactions r ON r.wish_id=w.id"
                                + " LEFT JOIN ph_newyear_claims t ON t.instance_id=w.instance_id"
                                + " AND t.archive_id=w.archive_id AND t.event_id=w.event_id"
                                + " AND t.player_uuid=w.player_uuid"
                                + " WHERE w.id IN ("
                                + marks
                                + ") GROUP BY w.id,t.status,r.reaction",
                        params.toArray())) {
            perWish.computeIfAbsent(text(agg, "id", 36), k -> new ArrayList<>()).add(agg);
        }
        boolean canCheck =
                rewardTitleId != null
                        && !rewardTitleId.isEmpty()
                        && titles != null
                        && titles.healthy();
        var catalog = canCheck ? titles.snapshot() : null;
        List<JsonObject> result = new ArrayList<>(notes.size());
        for (JsonObject row : notes) {
            String wishId = text(row, "id", 36);
            String authorId = text(row, "playerId", 36);
            boolean isSelf = viewerId.equals(authorId);
            boolean hasTitle =
                    catalog != null
                            && catalog.ownership(UUID.fromString(authorId), rewardTitleId) != null;
            JsonObject reactionsObj = new JsonObject();
            for (String key : REACTIONS) reactionsObj.addProperty(key, 0L);
            Set<String> mine = new HashSet<>();
            for (JsonObject agg : perWish.getOrDefault(wishId, List.of())) {
                if (!agg.get("status").isJsonNull() && "claimed".equals(text(agg, "status", 16)))
                    hasTitle = true;
                if (agg.get("reaction").isJsonNull()) continue;
                String key = text(agg, "reaction", 16);
                if (!REACTION_SET.contains(key)) continue;
                reactionsObj.addProperty(key, agg.get("cnt").getAsLong());
                if (truth(agg, "mine")) mine.add(key);
            }
            JsonArray mineArr = new JsonArray();
            for (String r : REACTIONS) if (mine.contains(r)) mineArr.add(r);
            result.add(
                    obj(
                            "id",
                            wishId,
                            "playerId",
                            authorId,
                            "playerName",
                            text(row, "playerName", 64),
                            "isSelf",
                            isSelf,
                            "hasEventTitle",
                            hasTitle,
                            "paper",
                            text(row, "paper", 16),
                            "content",
                            row.get("content").getAsString(),
                            "createdAt",
                            row.get("createdAt").getAsLong(),
                            "updatedAt",
                            row.get("updatedAt").getAsLong(),
                            "hidden",
                            truth(row, "hidden"),
                            "reactions",
                            reactionsObj,
                            "myReactions",
                            mineArr));
        }
        return result;
    }

    private static JsonObject loadWallPage(
            Connection c,
            String instance,
            String archiveId,
            String viewerId,
            int page,
            int pageSize,
            JsonObject selfWish,
            TitleService titles,
            String rewardTitleId)
            throws Exception {
        // Count all visible wishes (excluding excluded profiles)
        long totalVisible =
                rows(
                                c,
                                "SELECT COUNT(*) n FROM ph_newyear_wishes w"
                                        + " WHERE w.instance_id=? AND w.archive_id=? AND w.event_id=?"
                                        + " AND w.hidden=FALSE"
                                        + " AND NOT EXISTS(SELECT 1 FROM pm_profile_exclusions x WHERE x.uuid=w.player_uuid)",
                                id(instance),
                                archiveId,
                                EVENT_ID)
                        .get(0)
                        .get("n")
                        .getAsLong();

        boolean pinSelf = selfWish != null && !truth(selfWish, "hidden");
        long otherTotal = pinSelf ? Math.max(0L, totalVisible - 1L) : totalVisible;

        List<JsonObject> items = new ArrayList<>();
        int otherOffset;
        int otherLimit;
        if (pinSelf) {
            if (page == 0) {
                items.add(selfWish.deepCopy());
                otherOffset = 0;
                otherLimit = Math.max(0, pageSize - 1);
            } else {
                otherOffset = page * pageSize - 1;
                otherLimit = pageSize;
            }
        } else {
            otherOffset = page * pageSize;
            otherLimit = pageSize;
        }

        if (otherLimit > 0 && otherOffset < otherTotal) {
            List<JsonObject> peerRows =
                    rows(
                            c,
                            "SELECT w.id,w.instance_id instanceId,w.archive_id archiveId,"
                                    + "w.player_uuid playerId,COALESCE(p.name,w.player_uuid) playerName,"
                                    + "w.paper,w.content,w.created_at createdAt,w.updated_at updatedAt,"
                                    + "w.hidden"
                                    + " FROM ph_newyear_wishes w"
                                    + " LEFT JOIN pm_profiles p ON p.uuid=w.player_uuid"
                                    + " WHERE w.instance_id=? AND w.archive_id=? AND w.event_id=?"
                                    + " AND w.hidden=FALSE"
                                    + " AND w.player_uuid<>?"
                                    + " AND NOT EXISTS(SELECT 1 FROM pm_profile_exclusions x WHERE x.uuid=w.player_uuid)"
                                    + " ORDER BY w.created_at DESC, w.id DESC"
                                    + " LIMIT ? OFFSET ?",
                            id(instance),
                            archiveId,
                            EVENT_ID,
                            viewerId,
                            otherLimit,
                            otherOffset);
            items.addAll(projectNotes(c, peerRows, viewerId, titles, rewardTitleId));
        }

        long consumed = (long) (page + 1) * pageSize;
        boolean hasMore = consumed < totalVisible;
        JsonArray arr = new JsonArray();
        for (JsonObject item : items) arr.add(item);
        return obj(
                "page",
                page,
                "pageSize",
                pageSize,
                "total",
                totalVisible,
                "hasMore",
                hasMore,
                "items",
                arr);
    }

    private record PreparedClaim(
            boolean alreadyClaimed,
            String archiveId,
            String rewardTitleId,
            long claimedAt,
            String serialNo) {}

    private JsonObject claim(
            String instance,
            UUID player,
            JsonObject payload,
            TitleService titles,
            FortuneBackend fortunes,
            PlayerHubCommunityStore community)
            throws Exception {
        if (payload == null || !Set.of("operationId").equals(payload.keySet())) {
            throw new IllegalArgumentException("领奖请求参数不完整或包含未知字段");
        }
        String operationId = requiredUuid(nullable(payload, "operationId", 36));
        String playerId = uuid(player.toString());
        String lockName = "ph_ny_claim:" + id(instance) + ":" + playerId;

        try (Connection lockConn = store.open()) {
            try (PreparedStatement acquire =
                    lockConn.prepareStatement("SELECT GET_LOCK(CONCAT(DATABASE(),':',?), 10)")) {
                acquire.setString(1, lockName);
                try (ResultSet rs = acquire.executeQuery()) {
                    if (!rs.next() || rs.getInt(1) != 1)
                        throw new IllegalStateException("领奖操作处理中，请稍后重试");
                }
            }
            try {
                long now = nowMillis();
                PreparedClaim prepared =
                        transaction(
                                c -> {
                                    identity(c, playerId);
                                    String archiveId = activeArchiveId(c, instance);
                                    if (archiveId == null)
                                        throw new IllegalStateException("当前存档尚未就绪");
                                    JsonObject cfg = configRow(c, instance, archiveId);
                                    String mode = effectiveMode(cfg, now);
                                    if ("off".equals(mode))
                                        throw new IllegalStateException("当前元旦活动未开放");
                                    if ("readonly".equals(mode))
                                        throw new IllegalStateException("活动已进入只读留念阶段，暂不支持盖章领取");
                                    String rewardTitleId = text(cfg, "rewardTitleId", 64);
                                    if (rewardTitleId.isEmpty())
                                        throw new IllegalStateException("活动尚未配置限定称号");

                                    List<JsonObject> existing =
                                            rows(
                                                    c,
                                                    "SELECT status,serial_no serialNo,claimed_at claimedAt,"
                                                            + "reward_title_id rewardTitleId"
                                                            + " FROM ph_newyear_claims"
                                                            + " WHERE instance_id=? AND archive_id=?"
                                                            + " AND event_id=? AND player_uuid=? FOR UPDATE",
                                                    id(instance),
                                                    archiveId,
                                                    EVENT_ID,
                                                    playerId);
                                    if (!existing.isEmpty()
                                            && "claimed"
                                                    .equals(text(existing.get(0), "status", 16))) {
                                        return new PreparedClaim(
                                                true,
                                                archiveId,
                                                text(existing.get(0), "rewardTitleId", 64),
                                                existing.get(0).get("claimedAt").getAsLong(),
                                                text(existing.get(0), "serialNo", 32));
                                    }

                                    if (existing.isEmpty()) {
                                        update(
                                                c,
                                                "INSERT INTO ph_newyear_claims(instance_id,archive_id,"
                                                        + "event_id,player_uuid,reward_title_id,status,"
                                                        + "serial_no,first_operation_id,last_operation_id,"
                                                        + "claimed_at,updated_at)"
                                                        + " VALUES(?,?,?,?,?,'pending','',?,?,0,?)",
                                                id(instance),
                                                archiveId,
                                                EVENT_ID,
                                                playerId,
                                                rewardTitleId,
                                                operationId,
                                                operationId,
                                                now);
                                    } else {
                                        update(
                                                c,
                                                "UPDATE ph_newyear_claims SET"
                                                        + " last_operation_id=?,updated_at=?,"
                                                        + " reward_title_id=?"
                                                        + " WHERE instance_id=? AND archive_id=?"
                                                        + " AND event_id=? AND player_uuid=?"
                                                        + " AND status='pending'",
                                                operationId,
                                                now,
                                                rewardTitleId,
                                                id(instance),
                                                archiveId,
                                                EVENT_ID,
                                                playerId);
                                    }
                                    return new PreparedClaim(
                                            false, archiveId, rewardTitleId, 0L, "");
                                });

                if (prepared.alreadyClaimed()) {
                    JsonObject extra =
                            obj("claimedNow", false, "alreadyClaimed", true, "action", "claim");
                    return buildSnapshot(
                            instance, player, 0, DEFAULT_PAGE_SIZE, titles, fortunes, extra, null);
                }

                if (titles == null || !titles.healthy())
                    throw new IllegalStateException("称号服务暂不可用，请稍后重试");
                Model.Title exactTitle = titles.snapshot().titles().get(prepared.rewardTitleId());
                if (exactTitle == null)
                    throw new IllegalStateException("配置的活动限定称号不存在，请联系管理员核对称号目录");
                if (!exactTitle.issuable()) throw new IllegalStateException("该活动限定称号当前已停发");

                titles.grantWithReceipt(
                                TitleService.Actor.api("pixelmcmanager"),
                                player,
                                prepared.rewardTitleId(),
                                "event:" + EVENT_ID + ":" + prepared.archiveId(),
                                (c, newGrant) -> {
                                    // Lock config row to allocate monotonic serial number & verify
                                    // window/config are still open under write lock.
                                    List<JsonObject> cfgRows =
                                            rows(
                                                    c,
                                                    "SELECT mode,start_at startAt,end_at endAt,"
                                                            + "reward_title_id rewardTitleId,serial_seq serialSeq"
                                                            + " FROM ph_newyear_configs"
                                                            + " WHERE instance_id=? AND archive_id=? AND event_id=?"
                                                            + " FOR UPDATE",
                                                    id(instance),
                                                    prepared.archiveId(),
                                                    EVENT_ID);
                                    long claimedAt = nowMillis();
                                    if (cfgRows.isEmpty()
                                            || !prepared.archiveId()
                                                    .equals(activeArchiveId(c, instance))
                                            || !"open"
                                                    .equals(
                                                            effectiveMode(
                                                                    cfgRows.get(0), claimedAt))
                                            || !prepared.rewardTitleId()
                                                    .equals(
                                                            text(
                                                                    cfgRows.get(0),
                                                                    "rewardTitleId",
                                                                    64))) {
                                        throw new IllegalStateException("活动状态或限定称号配置已变更，请重试");
                                    }
                                    long nextSerial =
                                            cfgRows.get(0).get("serialSeq").getAsLong() + 1L;
                                    String serialNo =
                                            String.format(Locale.ROOT, "NO.2027-%04d", nextSerial);
                                    update(
                                            c,
                                            "UPDATE ph_newyear_configs SET serial_seq=?"
                                                    + " WHERE instance_id=? AND archive_id=? AND event_id=?",
                                            nextSerial,
                                            id(instance),
                                            prepared.archiveId(),
                                            EVENT_ID);
                                    int written =
                                            update(
                                                    c,
                                                    "UPDATE ph_newyear_claims"
                                                            + " SET status='claimed',serial_no=?,"
                                                            + " claimed_at=?,updated_at=?"
                                                            + " WHERE instance_id=? AND archive_id=?"
                                                            + " AND event_id=? AND player_uuid=?"
                                                            + " AND status='pending' AND last_operation_id=?",
                                                    serialNo,
                                                    claimedAt,
                                                    claimedAt,
                                                    id(instance),
                                                    prepared.archiveId(),
                                                    EVENT_ID,
                                                    playerId,
                                                    operationId);
                                    if (written != 1)
                                        throw new IllegalStateException("领奖状态已变更，请重新检查");
                                    audit(
                                            c,
                                            "player:" + playerId,
                                            "newyear.claim",
                                            obj(
                                                    "instanceId",
                                                    id(instance),
                                                    "archiveId",
                                                    prepared.archiveId(),
                                                    "eventId",
                                                    EVENT_ID,
                                                    "rewardTitleId",
                                                    prepared.rewardTitleId(),
                                                    "serialNo",
                                                    serialNo,
                                                    "operationId",
                                                    operationId,
                                                    "newGrant",
                                                    newGrant));
                                })
                        .get(15, TimeUnit.SECONDS);

                changed();
                if (community != null) community.changed();
                JsonObject extra =
                        obj("claimedNow", true, "alreadyClaimed", false, "action", "claim");
                return buildSnapshot(
                        instance, player, 0, DEFAULT_PAGE_SIZE, titles, fortunes, extra, null);
            } finally {
                try (PreparedStatement release =
                        lockConn.prepareStatement(
                                "SELECT RELEASE_LOCK(CONCAT(DATABASE(),':',?))")) {
                    release.setString(1, lockName);
                    release.executeQuery().close();
                } catch (Exception ignored) {
                }
            }
        }
    }

    private JsonObject saveWish(
            String instance,
            UUID player,
            JsonObject payload,
            TitleService titles,
            FortuneBackend fortunes)
            throws Exception {
        if (payload == null || !Set.of("paper", "content").equals(payload.keySet())) {
            throw new IllegalArgumentException("寄语请求参数不完整或包含未知字段");
        }
        String paper = nullable(payload, "paper", 16);
        if (paper == null || !PAPERS.contains(paper))
            throw new IllegalArgumentException("不支持的信笺纸张样式");
        if (!payload.get("content").isJsonPrimitive()
                || !payload.getAsJsonPrimitive("content").isString()) {
            throw new IllegalArgumentException("寄语内容格式无效");
        }
        String content = normalizeWishContent(payload.get("content").getAsString());
        String playerId = uuid(player.toString());

        // Independent per-player write cooldown (rejecting does NOT advance timestamp).
        long now = nowMillis();
        String rateKey = id(instance) + ":" + playerId;
        Long lastWrite = wishWriteCooldown.get(rateKey);
        if (lastWrite != null && now - lastWrite < 1_000L) {
            throw new IllegalStateException("寄语提交过于频繁，请稍后再试");
        }

        boolean isUpdate =
                transaction(
                        c -> {
                            identity(c, playerId);
                            String archiveId = activeArchiveId(c, instance);
                            if (archiveId == null) throw new IllegalStateException("当前存档尚未就绪");
                            JsonObject cfg = configRow(c, instance, archiveId);
                            String mode = effectiveMode(cfg, now);
                            if ("off".equals(mode)) throw new IllegalStateException("当前元旦活动未开放");
                            if ("readonly".equals(mode))
                                throw new IllegalStateException("活动已进入只读留念阶段，暂不支持修改寄语");

                            List<JsonObject> existing =
                                    rows(
                                            c,
                                            "SELECT id,hidden FROM ph_newyear_wishes"
                                                    + " WHERE instance_id=? AND archive_id=?"
                                                    + " AND event_id=? AND player_uuid=? FOR UPDATE",
                                            id(instance),
                                            archiveId,
                                            EVENT_ID,
                                            playerId);
                            if (existing.isEmpty()) {
                                String wishId = UUID.randomUUID().toString();
                                update(
                                        c,
                                        "INSERT INTO ph_newyear_wishes(id,instance_id,archive_id,"
                                                + "event_id,player_uuid,paper,content,created_at,"
                                                + "updated_at,hidden,hidden_by,hidden_reason,hidden_at)"
                                                + " VALUES(?,?,?,?,?,?,?,?,?,FALSE,'','',0)",
                                        wishId,
                                        id(instance),
                                        archiveId,
                                        EVENT_ID,
                                        playerId,
                                        paper,
                                        content,
                                        now,
                                        now);
                                return false;
                            }
                            // Preserve original created_at, all reactions, AND admin hidden flag!
                            update(
                                    c,
                                    "UPDATE ph_newyear_wishes SET paper=?,content=?,updated_at=?"
                                            + " WHERE id=?",
                                    paper,
                                    content,
                                    now,
                                    text(existing.get(0), "id", 36));
                            return true;
                        });

        wishWriteCooldown.put(rateKey, now);
        changed();
        JsonObject extra = obj("isUpdate", isUpdate, "action", "saveWish");
        return buildSnapshot(instance, player, 0, DEFAULT_PAGE_SIZE, titles, fortunes, extra, null);
    }

    private JsonObject setReaction(
            String instance,
            UUID player,
            JsonObject payload,
            TitleService titles,
            FortuneBackend fortunes)
            throws Exception {
        if (payload == null || !Set.of("noteId", "reaction", "active").equals(payload.keySet())) {
            throw new IllegalArgumentException("印章操作参数不完整或包含未知字段");
        }
        String noteId = requiredUuid(nullable(payload, "noteId", 36));
        String reaction = nullable(payload, "reaction", 16);
        if (reaction == null || !REACTION_SET.contains(reaction))
            throw new IllegalArgumentException("不支持的祝福印章类型");
        if (!payload.get("active").isJsonPrimitive()
                || !payload.getAsJsonPrimitive("active").isBoolean()) {
            throw new IllegalArgumentException("印章开关状态无效");
        }
        boolean active = payload.get("active").getAsBoolean();
        String playerId = uuid(player.toString());
        long now = nowMillis();

        boolean mutated =
                transaction(
                        c -> {
                            identity(c, playerId);
                            String archiveId = activeArchiveId(c, instance);
                            if (archiveId == null) throw new IllegalStateException("当前存档尚未就绪");
                            JsonObject cfg = configRow(c, instance, archiveId);
                            String mode = effectiveMode(cfg, now);
                            if ("off".equals(mode)) throw new IllegalStateException("当前元旦活动未开放");
                            if ("readonly".equals(mode))
                                throw new IllegalStateException("活动已进入只读留念阶段，暂不支持盖章回应");

                            List<JsonObject> target =
                                    rows(
                                            c,
                                            "SELECT id,player_uuid ownerId,hidden"
                                                    + " FROM ph_newyear_wishes"
                                                    + " WHERE id=? AND instance_id=? AND archive_id=?"
                                                    + " AND event_id=? AND NOT EXISTS(SELECT 1 FROM pm_profile_exclusions x"
                                                    + " WHERE x.uuid=ph_newyear_wishes.player_uuid) FOR UPDATE",
                                            noteId,
                                            id(instance),
                                            archiveId,
                                            EVENT_ID);
                            if (target.isEmpty() || truth(target.get(0), "hidden")) {
                                throw new IllegalArgumentException("该寄语不存在或已隐藏");
                            }
                            String ownerId = text(target.get(0), "ownerId", 36);
                            if (active) {
                                int inserted =
                                        update(
                                                c,
                                                "INSERT IGNORE INTO ph_newyear_reactions("
                                                        + "wish_id,player_uuid,wish_owner_uuid,"
                                                        + "reaction,created_at) VALUES(?,?,?,?,?)",
                                                noteId,
                                                playerId,
                                                ownerId,
                                                reaction,
                                                now);
                                return inserted > 0;
                            } else {
                                int deleted =
                                        update(
                                                c,
                                                "DELETE FROM ph_newyear_reactions"
                                                        + " WHERE wish_id=? AND player_uuid=? AND reaction=?",
                                                noteId,
                                                playerId,
                                                reaction);
                                return deleted > 0;
                            }
                        });

        if (mutated) changed();
        JsonObject extra = obj("active", active, "reaction", reaction, "action", "setReaction");
        return buildSnapshot(
                instance, player, 0, DEFAULT_PAGE_SIZE, titles, fortunes, extra, noteId);
    }

    /** Admin HTTP entry point under /api/playerhub/newyear/* (already auth/CSRF verified). */
    public JsonObject admin(
            String instance,
            String method,
            String route,
            JsonObject payload,
            String actor,
            TitleService titles)
            throws Exception {
        long now = nowMillis();
        if (route.equals("/configs") && method.equals("GET")) {
            return transaction(
                    c -> {
                        String activeArchive = activeArchiveId(c, instance);
                        List<JsonObject> configs =
                                rows(
                                        c,
                                        "SELECT instance_id instanceId,archive_id archiveId,"
                                                + "event_id eventId,mode,start_at startAt,end_at endAt,"
                                                + "reward_title_id rewardTitleId,serial_seq serialSeq,"
                                                + "revision,updated_by updatedBy,updated_at updatedAt"
                                                + " FROM ph_newyear_configs"
                                                + " WHERE instance_id=? AND event_id=?"
                                                + " ORDER BY updated_at DESC,archive_id",
                                        id(instance),
                                        EVENT_ID);
                        for (JsonObject cfg : configs) {
                            cfg.addProperty("effectiveMode", effectiveMode(cfg, now));
                            cfg.addProperty("revision", cfg.get("revision").getAsString());
                            cfg.add(
                                    "window",
                                    windowProjection(
                                            cfg.get("startAt").getAsLong(),
                                            cfg.get("endAt").getAsLong()));
                        }
                        List<JsonObject> archives =
                                rows(
                                        c,
                                        "SELECT id,name,version,status,finalized FROM pm_archives"
                                                + " WHERE instance_id=? ORDER BY created_at DESC",
                                        id(instance));
                        for (JsonObject a : archives)
                            a.addProperty("finalized", truth(a, "finalized"));
                        List<JsonObject> availableTitles = new ArrayList<>();
                        if (titles != null && titles.healthy()) {
                            for (Model.Title t : titles.snapshot().titles().values()) {
                                availableTitles.add(
                                        obj(
                                                "id",
                                                t.id(),
                                                "name",
                                                t.name().plain(),
                                                "style",
                                                t.presentation().theme(),
                                                "issuable",
                                                t.issuable()));
                            }
                        }
                        return obj(
                                "revision",
                                revision(),
                                "serverTime",
                                now,
                                "eventId",
                                EVENT_ID,
                                "instanceId",
                                id(instance),
                                "activeArchiveId",
                                activeArchive == null ? JsonNull.INSTANCE : activeArchive,
                                "defaultWindow",
                                windowProjection(DEFAULT_START_AT, DEFAULT_END_AT),
                                "configs",
                                configs,
                                "archives",
                                archives,
                                "titles",
                                availableTitles);
                    });
        }

        if (route.equals("/configs") && method.equals("POST")) {
            if (payload == null) throw new IllegalArgumentException("配置参数不能为空");
            String archiveId = nullable(payload, "archiveId", 36);
            String rawMode = nullable(payload, "mode", 16);
            if ("open".equals(rawMode)) rawMode = "auto";
            final String mode = rawMode == null ? "off" : rawMode;
            if (!CONFIG_MODES.contains(mode))
                throw new IllegalArgumentException("活动状态仅支持 off / auto / readonly");
            long startAt =
                    payload.has("startAt") && !payload.get("startAt").isJsonNull()
                            ? number(payload, "startAt", DEFAULT_START_AT, 0L, Long.MAX_VALUE)
                            : DEFAULT_START_AT;
            long endAt =
                    payload.has("endAt") && !payload.get("endAt").isJsonNull()
                            ? number(payload, "endAt", DEFAULT_END_AT, 0L, Long.MAX_VALUE)
                            : DEFAULT_END_AT;
            if (endAt <= startAt) throw new IllegalArgumentException("结束时间必须晚于开始时间");
            String rawTitle = nullable(payload, "rewardTitleId", 64);
            final String rewardTitleId = rawTitle == null ? "" : rawTitle.trim();
            if (!rewardTitleId.isEmpty() && "auto".equals(mode)) {
                if (titles == null || !titles.healthy())
                    throw new IllegalStateException("称号服务暂不可用，无法校验限定称号 ID");
                if (!titles.snapshot().titles().containsKey(rewardTitleId))
                    throw new IllegalArgumentException("称号目录中不存在精确 ID：" + rewardTitleId);
                if (!titles.snapshot().titles().get(rewardTitleId).issuable())
                    throw new IllegalArgumentException("该限定称号已停发");
            } else if ("auto".equals(mode)) {
                throw new IllegalArgumentException("启用活动前请先配置精确的活动限定称号 ID");
            }

            long expected = number(payload, "expectedRevision", -1, 0, Long.MAX_VALUE);
            if (expected < 0) throw new IllegalArgumentException("请先读取当前配置");
            JsonObject saved =
                    transaction(
                            c -> {
                                String targetArchive =
                                        archiveId == null || archiveId.isBlank()
                                                ? activeArchiveId(c, instance)
                                                : requiredUuid(archiveId);
                                if (targetArchive == null)
                                    throw new IllegalStateException("目标实例尚未绑定存档");
                                List<JsonObject> exists =
                                        rows(
                                                c,
                                                "SELECT id FROM pm_archives WHERE id=? AND instance_id=? FOR UPDATE",
                                                targetArchive,
                                                id(instance));
                                if (exists.isEmpty())
                                    throw new IllegalArgumentException("存档不属于当前实例");
                                JsonObject prior = configRow(c, instance, targetArchive);
                                if (expected
                                        != (prior == null ? 0L : prior.get("revision").getAsLong()))
                                    throw new IllegalStateException("活动配置已被更新。");
                                if (!"auto".equals(mode)
                                        && !rewardTitleId.isEmpty()
                                        && (prior == null
                                                || !rewardTitleId.equals(
                                                        text(prior, "rewardTitleId", 64)))
                                        && (titles == null
                                                || !titles.healthy()
                                                || !titles.snapshot()
                                                        .titles()
                                                        .containsKey(rewardTitleId)))
                                    throw new IllegalArgumentException("称号目录中不存在该 ID");
                                update(
                                        c,
                                        "INSERT INTO ph_newyear_configs(instance_id,archive_id,"
                                                + "event_id,mode,start_at,end_at,reward_title_id,"
                                                + "serial_seq,revision,updated_by,updated_at)"
                                                + " VALUES(?,?,?,?,?,?,?,0,1,?,?)"
                                                + " ON DUPLICATE KEY UPDATE"
                                                + " mode=VALUES(mode),start_at=VALUES(start_at),"
                                                + " end_at=VALUES(end_at),reward_title_id=VALUES(reward_title_id),"
                                                + " revision=revision+1,updated_by=VALUES(updated_by),"
                                                + " updated_at=VALUES(updated_at)",
                                        id(instance),
                                        targetArchive,
                                        EVENT_ID,
                                        mode,
                                        startAt,
                                        endAt,
                                        rewardTitleId,
                                        actor == null ? "admin" : actor,
                                        now);
                                JsonObject row = configRow(c, instance, targetArchive);
                                audit(
                                        c,
                                        actor == null ? "admin" : actor,
                                        "newyear.config.save",
                                        obj(
                                                "instanceId",
                                                id(instance),
                                                "archiveId",
                                                targetArchive,
                                                "mode",
                                                mode,
                                                "startAt",
                                                startAt,
                                                "endAt",
                                                endAt,
                                                "rewardTitleId",
                                                rewardTitleId));
                                row.addProperty("effectiveMode", effectiveMode(row, now));
                                row.addProperty("revision", row.get("revision").getAsString());
                                row.add("window", windowProjection(startAt, endAt));
                                return row;
                            });
            changed();
            return obj("ok", true, "revision", revision(), "config", saved);
        }

        if (route.equals("/wishes") && method.equals("GET")) {
            int page = parsePage(payload, true);
            int pageSize = parsePageSize(payload, true);
            String filterArchive = payload == null ? null : nullable(payload, "archiveId", 36);
            String queryText = payload == null ? null : nullable(payload, "q", 64);
            String hiddenFilter = payload == null ? null : nullable(payload, "hidden", 16);
            return transaction(
                    c -> {
                        String archiveId =
                                filterArchive == null || filterArchive.isBlank()
                                        ? activeArchiveId(c, instance)
                                        : requiredUuid(filterArchive);
                        if (archiveId == null) {
                            return obj(
                                    "revision",
                                    revision(),
                                    "page",
                                    page,
                                    "pageSize",
                                    pageSize,
                                    "total",
                                    0,
                                    "hasMore",
                                    false,
                                    "items",
                                    new JsonArray());
                        }
                        StringBuilder where =
                                new StringBuilder(
                                        " WHERE w.instance_id=? AND w.archive_id=? AND w.event_id=?");
                        List<Object> params = new ArrayList<>();
                        params.add(id(instance));
                        params.add(archiveId);
                        params.add(EVENT_ID);
                        if ("true".equals(hiddenFilter)) where.append(" AND w.hidden=TRUE");
                        else if ("false".equals(hiddenFilter)) where.append(" AND w.hidden=FALSE");
                        if (queryText != null && !queryText.isBlank()) {
                            where.append(" AND (w.content LIKE ? OR COALESCE(p.name,'') LIKE ?)");
                            String like = "%" + queryText.trim() + "%";
                            params.add(like);
                            params.add(like);
                        }
                        long total =
                                rows(
                                                c,
                                                "SELECT COUNT(*) n FROM ph_newyear_wishes w"
                                                        + " LEFT JOIN pm_profiles p ON p.uuid=w.player_uuid"
                                                        + where,
                                                params.toArray())
                                        .get(0)
                                        .get("n")
                                        .getAsLong();
                        List<Object> pageParams = new ArrayList<>(params);
                        pageParams.add(pageSize);
                        pageParams.add(page * pageSize);
                        List<JsonObject> rows =
                                rows(
                                        c,
                                        "SELECT w.id,w.player_uuid playerId,COALESCE(p.name,w.player_uuid) playerName,"
                                                + "w.paper,w.content,w.created_at createdAt,w.updated_at updatedAt,"
                                                + "w.hidden,w.hidden_by hiddenBy,w.hidden_reason hiddenReason,"
                                                + "w.hidden_at hiddenAt"
                                                + " FROM ph_newyear_wishes w"
                                                + " LEFT JOIN pm_profiles p ON p.uuid=w.player_uuid"
                                                + where
                                                + " ORDER BY w.created_at DESC, w.id DESC"
                                                + " LIMIT ? OFFSET ?",
                                        pageParams.toArray());
                        for (JsonObject r : rows) {
                            r.addProperty("hidden", truth(r, "hidden"));
                        }
                        return obj(
                                "revision",
                                revision(),
                                "archiveId",
                                archiveId,
                                "page",
                                page,
                                "pageSize",
                                pageSize,
                                "total",
                                total,
                                "hasMore",
                                (long) (page + 1) * pageSize < total,
                                "items",
                                rows);
                    });
        }

        if (route.equals("/wishes/moderate") && method.equals("POST")) {
            if (payload == null) throw new IllegalArgumentException("审核参数不能为空");
            String wishId = requiredUuid(nullable(payload, "wishId", 36));
            if (!payload.has("hidden")
                    || !payload.get("hidden").isJsonPrimitive()
                    || !payload.getAsJsonPrimitive("hidden").isBoolean()) {
                throw new IllegalArgumentException("请指定隐藏状态");
            }
            boolean hidden = payload.get("hidden").getAsBoolean();
            String reason = nullable(payload, "reason", 200);
            String cleanReason = reason == null ? "" : reason.trim();

            JsonObject updated =
                    transaction(
                            c -> {
                                List<JsonObject> target =
                                        rows(
                                                c,
                                                "SELECT id,archive_id archiveId,player_uuid playerId,hidden"
                                                        + " FROM ph_newyear_wishes"
                                                        + " WHERE id=? AND instance_id=? AND event_id=? FOR UPDATE",
                                                wishId,
                                                id(instance),
                                                EVENT_ID);
                                if (target.isEmpty()) throw new IllegalArgumentException("未找到指定寄语");
                                update(
                                        c,
                                        "UPDATE ph_newyear_wishes SET hidden=?,hidden_by=?,"
                                                + "hidden_reason=?,hidden_at=? WHERE id=?",
                                        hidden,
                                        hidden ? (actor == null ? "admin" : actor) : "",
                                        hidden ? cleanReason : "",
                                        hidden ? now : 0L,
                                        wishId);
                                audit(
                                        c,
                                        actor == null ? "admin" : actor,
                                        hidden ? "newyear.wish.hide" : "newyear.wish.restore",
                                        obj(
                                                "instanceId",
                                                id(instance),
                                                "archiveId",
                                                text(target.get(0), "archiveId", 36),
                                                "wishId",
                                                wishId,
                                                "playerId",
                                                text(target.get(0), "playerId", 36),
                                                "reason",
                                                cleanReason));
                                return obj(
                                        "wishId",
                                        wishId,
                                        "hidden",
                                        hidden,
                                        "hiddenBy",
                                        hidden ? (actor == null ? "admin" : actor) : "",
                                        "hiddenReason",
                                        hidden ? cleanReason : "",
                                        "hiddenAt",
                                        hidden ? now : 0L);
                            });
            changed();
            return obj("ok", true, "revision", revision(), "wish", updated);
        }

        throw new IllegalArgumentException("未知的元旦活动管理路由：" + route);
    }
}
