package com.pixelmc.manager.service;

import static com.pixelmc.manager.service.ManagerStore.*;
import static com.pixelmc.manager.service.Wire.*;

import cn.pixelmc.dailyfortunes.service.FortuneBackend;
import cn.pixelmc.memorialtitles.domain.Model;
import cn.pixelmc.memorialtitles.service.TitleService;

import com.google.gson.*;

import java.sql.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Previous-season settlement snapshot, auditable explicit archive-to-campaign configuration, and
 * one-time player-initiated reward claim.
 *
 * <p>Never guesses the previous archive by date, never pulls earlier archives beyond the explicitly
 * configured frozen source archive, never fabricates missing stats as 0, and never pre-fills real
 * deployment values.
 */
public final class PlayerHubSettlementStore {
    public static final List<String> TABLES =
            List.of("ph_settlement_configs", "ph_settlement_claims");
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final String CAMPAIGN_PATTERN = "^(settlement|event):[a-z0-9][a-z0-9._-]{0,47}$";

    private final ManagerStore store;
    private final String epoch = UUID.randomUUID().toString();
    private final AtomicLong sequence = new AtomicLong();

    public PlayerHubSettlementStore(ManagerStore store) {
        this.store = store;
    }

    public String revision() {
        return epoch + ":" + sequence.get();
    }

    public void changed() {
        sequence.incrementAndGet();
    }

    public void migrate() throws Exception {
        try (Connection c = store.open()) {
            String[] ddl = {
                "CREATE TABLE IF NOT EXISTS ph_settlement_configs("
                        + "instance_id VARCHAR(64) CHARACTER SET ascii NOT NULL,"
                        + "current_archive_id CHAR(36) CHARACTER SET ascii NOT NULL,"
                        + "source_archive_id CHAR(36) CHARACTER SET ascii NOT NULL,"
                        + "campaign_key VARCHAR(64) CHARACTER SET ascii NOT NULL,"
                        + "reward_title_id VARCHAR(64) CHARACTER SET ascii NOT NULL DEFAULT '',"
                        + "min_online_ms BIGINT NOT NULL DEFAULT 0,"
                        + "enabled BOOLEAN NOT NULL DEFAULT TRUE,"
                        + "revision BIGINT NOT NULL DEFAULT 1,"
                        + "updated_by VARCHAR(64) NOT NULL DEFAULT '',"
                        + "updated_at BIGINT NOT NULL,"
                        + "PRIMARY KEY(instance_id,current_archive_id),"
                        + "KEY settlement_source(instance_id,source_archive_id)"
                        + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4",
                "CREATE TABLE IF NOT EXISTS ph_settlement_claims("
                        + "player_uuid CHAR(36) CHARACTER SET ascii NOT NULL,"
                        + "source_archive_id CHAR(36) CHARACTER SET ascii NOT NULL,"
                        + "campaign_key VARCHAR(64) CHARACTER SET ascii NOT NULL,"
                        + "instance_id VARCHAR(64) CHARACTER SET ascii NOT NULL,"
                        + "current_archive_id CHAR(36) CHARACTER SET ascii NOT NULL,"
                        + "reward_title_id VARCHAR(64) CHARACTER SET ascii NOT NULL,"
                        + "status VARCHAR(16) CHARACTER SET ascii NOT NULL,"
                        + "online_ms BIGINT NOT NULL,"
                        + "min_online_ms BIGINT NOT NULL,"
                        + "first_operation_id VARCHAR(96) CHARACTER SET ascii NOT NULL,"
                        + "last_operation_id VARCHAR(96) CHARACTER SET ascii NOT NULL,"
                        + "claimed_at BIGINT NOT NULL DEFAULT 0,"
                        + "updated_at BIGINT NOT NULL,"
                        + "PRIMARY KEY(player_uuid,source_archive_id,campaign_key),"
                        + "UNIQUE KEY settlement_player_archive(player_uuid,source_archive_id),"
                        + "KEY settlement_claim_player(player_uuid)"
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
        for (int i = 0; i < pairs.length; i += 2)
            out.add(
                    pairs[i].toString(),
                    pairs[i + 1] instanceof JsonElement el
                            ? el.deepCopy()
                            : JSON.toJsonTree(pairs[i + 1]));
        return out;
    }

    private JsonObject stamp(JsonObject value) {
        value.addProperty("revision", revision());
        value.addProperty("serverTime", System.currentTimeMillis());
        return value;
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
            throw new IllegalArgumentException("存档或请求标识无效");
        return uuid(value);
    }

    private static String validateCampaignKey(String raw) {
        if (raw == null || !raw.matches(CAMPAIGN_PATTERN))
            throw new IllegalArgumentException(
                    "活动标识须以 settlement: 或 event: 开头，仅允许小写字母、数字与 ._-");
        return raw;
    }

    private static String campaignKind(String campaignKey) {
        return campaignKey.startsWith("event:") ? "event" : "settlement";
    }

    private static long startAt(JsonObject archive) {
        return LocalDate.parse(text(archive, "startDate", 10))
                .atStartOfDay(ZONE)
                .toInstant()
                .toEpochMilli();
    }

    private static long endAt(JsonObject archive) {
        return archive.get("endAt").isJsonNull()
                ? System.currentTimeMillis()
                : archive.get("endAt").getAsLong();
    }

    private static JsonObject identity(Connection c, String player) throws Exception {
        List<JsonObject> list =
                rows(
                        c,
                        "SELECT p.uuid playerId,p.name,p.first_join joinedAt,p.last_seen lastLoginAt"
                                + " FROM pm_profiles p WHERE p.uuid=?"
                                + " AND NOT EXISTS(SELECT 1 FROM pm_profile_exclusions x WHERE x.uuid=p.uuid)",
                        uuid(player));
        if (list.isEmpty()) throw new SecurityException("玩家档案不存在或已排除");
        return list.get(0);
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

    private static JsonObject frozenArchive(Connection c, String instance, String archiveId)
            throws Exception {
        List<JsonObject> list =
                rows(
                        c,
                        "SELECT id,instance_id instanceId,name,version,CAST(start_date AS CHAR)"
                                + " startDate,end_at endAt,status,finalized FROM pm_archives WHERE"
                                + " id=? AND instance_id=?",
                        requiredUuid(archiveId),
                        id(instance));
        if (list.isEmpty()) return null;
        JsonObject row = list.get(0);
        if (!"archived".equals(text(row, "status", 16)) || !truth(row, "finalized")) return null;
        return row;
    }

    private static JsonObject configRow(Connection c, String instance, String currentArchive)
            throws Exception {
        List<JsonObject> list =
                rows(
                        c,
                        "SELECT instance_id instanceId,current_archive_id currentArchiveId,"
                                + "source_archive_id sourceArchiveId,campaign_key campaignKey,"
                                + "reward_title_id rewardTitleId,min_online_ms minOnlineMillis,"
                                + "enabled,revision,updated_by updatedBy,updated_at updatedAt"
                                + " FROM ph_settlement_configs"
                                + " WHERE instance_id=? AND current_archive_id=?",
                        id(instance),
                        requiredUuid(currentArchive));
        return list.isEmpty() ? null : list.get(0);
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

    /** Admin HTTP entry point under /api/playerhub/settlement/* (already auth/CSRF verified). */
    public JsonObject admin(
            String instance,
            String method,
            String route,
            JsonObject payload,
            String actor,
            TitleService titles)
            throws Exception {
        if (route.equals("/configs") && method.equals("GET")) {
            return transaction(
                    c -> {
                        List<JsonObject> configs =
                                rows(
                                        c,
                                        "SELECT instance_id instanceId,current_archive_id"
                                                + " currentArchiveId,source_archive_id"
                                                + " sourceArchiveId,campaign_key campaignKey,"
                                                + "reward_title_id rewardTitleId,min_online_ms"
                                                + " minOnlineMillis,enabled,revision,updated_by"
                                                + " updatedBy,updated_at updatedAt"
                                                + " FROM ph_settlement_configs WHERE instance_id=?"
                                                + " ORDER BY updated_at DESC,current_archive_id",
                                        id(instance));
                        for (JsonObject cfg : configs) {
                            cfg.addProperty("enabled", truth(cfg, "enabled"));
                            cfg.addProperty("revision", cfg.get("revision").getAsString());
                            cfg.addProperty(
                                    "campaignKind",
                                    campaignKind(text(cfg, "campaignKey", 64)));
                        }
                        List<JsonObject> frozenArchives =
                                rows(
                                        c,
                                        "SELECT id,name,version,CAST(start_date AS CHAR) startDate,"
                                                + "end_at endAt,status,finalized FROM pm_archives"
                                                + " WHERE instance_id=? AND status='archived' AND"
                                                + " finalized=TRUE ORDER BY created_at DESC",
                                        id(instance));
                        for (JsonObject a : frozenArchives)
                            a.addProperty("finalized", truth(a, "finalized"));
                        return stamp(
                                obj(
                                        "instanceId",
                                        id(instance),
                                        "activeArchiveId",
                                        activeArchiveId(c, instance),
                                        "configs",
                                        configs,
                                        "frozenArchives",
                                        frozenArchives));
                    });
        }
        if (route.equals("/config") && method.equals("POST")) {
            String inst = id(instance);
            String currentArchive = requiredUuid(nullable(payload, "currentArchiveId", 36));
            String sourceArchive = requiredUuid(nullable(payload, "sourceArchiveId", 36));
            if (currentArchive.equals(sourceArchive))
                throw new IllegalArgumentException("当前周目与上一周目归档不能相同");
            String campaignKey = validateCampaignKey(nullable(payload, "campaignKey", 64));
            String rewardTitleId =
                    Objects.requireNonNullElse(nullable(payload, "rewardTitleId", 64), "").trim();
            if (!rewardTitleId.isEmpty()
                    && !rewardTitleId.matches("[a-z0-9][a-z0-9_.-]{0,63}"))
                throw new IllegalArgumentException("奖励称号 ID 格式无效");
            long minOnlineMs = number(payload, "minOnlineMillis", -1, 0, Long.MAX_VALUE);
            boolean enabled = bool(payload, "enabled", true);
            String expectedRevision = nullable(payload, "expectedRevision", 64);
            if (expectedRevision == null)
                throw new IllegalArgumentException("缺少预期版本号 expectedRevision");
            if (!rewardTitleId.isEmpty()) {
                if (titles == null) throw new IllegalStateException("称号模块未启用，无法绑定奖励称号");
                if (!titles.healthy()) throw new IllegalStateException("称号服务暂不可用，请稍后重试");
                if (!titles.snapshot().titles().containsKey(rewardTitleId))
                    throw new IllegalArgumentException("奖励称号不存在：" + rewardTitleId);
            }
            JsonObject saved =
                    transaction(
                            c -> {
                                List<JsonObject> currRows =
                                        rows(
                                                c,
                                                "SELECT id FROM pm_archives WHERE id=? AND"
                                                        + " instance_id=?",
                                                currentArchive,
                                                inst);
                                if (currRows.isEmpty())
                                    throw new IllegalArgumentException("当前存档不属于该服务器实例");
                                JsonObject src = frozenArchive(c, inst, sourceArchive);
                                if (src == null)
                                    throw new IllegalArgumentException(
                                            "来源归档必须属于同一实例且已冻结归档（archived + finalized）");
                                List<JsonObject> existing =
                                        rows(
                                                c,
                                                "SELECT revision FROM ph_settlement_configs WHERE"
                                                        + " instance_id=? AND current_archive_id=?"
                                                        + " FOR UPDATE",
                                                inst,
                                                currentArchive);
                                long oldRev =
                                        existing.isEmpty()
                                                ? 0L
                                                : existing.get(0).get("revision").getAsLong();
                                if (!Long.toString(oldRev).equals(expectedRevision))
                                    throw new IllegalStateException("结算配置已被其他操作更新，请重新载入");
                                long nextRev = oldRev + 1;
                                long now = System.currentTimeMillis();
                                update(
                                        c,
                                        "INSERT INTO ph_settlement_configs(instance_id,"
                                                + "current_archive_id,source_archive_id,"
                                                + "campaign_key,reward_title_id,min_online_ms,"
                                                + "enabled,revision,updated_by,updated_at)"
                                                + " VALUES(?,?,?,?,?,?,?,?,?,?)"
                                                + " ON DUPLICATE KEY UPDATE"
                                                + " source_archive_id=VALUES(source_archive_id),"
                                                + "campaign_key=VALUES(campaign_key),"
                                                + "reward_title_id=VALUES(reward_title_id),"
                                                + "min_online_ms=VALUES(min_online_ms),"
                                                + "enabled=VALUES(enabled),"
                                                + "revision=VALUES(revision),"
                                                + "updated_by=VALUES(updated_by),"
                                                + "updated_at=VALUES(updated_at)",
                                        inst,
                                        currentArchive,
                                        sourceArchive,
                                        campaignKey,
                                        rewardTitleId,
                                        minOnlineMs,
                                        enabled,
                                        nextRev,
                                        actor,
                                        now);
                                JsonObject detail =
                                        obj(
                                                "instanceId",
                                                inst,
                                                "currentArchiveId",
                                                currentArchive,
                                                "sourceArchiveId",
                                                sourceArchive,
                                                "campaignKey",
                                                campaignKey,
                                                "rewardTitleId",
                                                rewardTitleId,
                                                "minOnlineMillis",
                                                minOnlineMs,
                                                "enabled",
                                                enabled,
                                                "revision",
                                                nextRev);
                                audit(c, actor, "settlement.config.save", detail);
                                detail.addProperty("revision", Long.toString(nextRev));
                                detail.addProperty("campaignKind", campaignKind(campaignKey));
                                detail.addProperty("updatedBy", actor);
                                detail.addProperty("updatedAt", now);
                                return detail;
                            });
            changed();
            return stamp(obj("config", saved));
        }
        throw new IllegalArgumentException("未知的结算管理操作");
    }

    /** Player-scoped RPC entry point (caller already verified admission & playerProof). */
    public JsonObject player(
            String instance,
            UUID player,
            String action,
            JsonObject payload,
            TitleService titles,
            FortuneBackend fortunes,
            PlayerHubCommunityStore community)
            throws Exception {
        String playerId = uuid(player.toString());
        if ("snapshot".equals(action)) {
            if (payload.size() != 0) throw new IllegalArgumentException("结算快照不接受额外参数");
            return snapshot(instance, playerId, titles, fortunes);
        }
        if ("claim".equals(action)) {
            return claim(instance, player, payload, titles, community);
        }
        throw new IllegalArgumentException("不支持的结算操作");
    }

    private JsonObject snapshot(
            String instance, String player, TitleService titles, FortuneBackend fortunes)
            throws Exception {
        return transaction(
                c -> {
                    JsonObject profile = identity(c, player);
                    String currentArchive = activeArchiveId(c, instance);
                    if (currentArchive == null) return unavailableSnapshot("no_active_archive");
                    JsonObject cfg = configRow(c, instance, currentArchive);
                    if (cfg == null || !truth(cfg, "enabled"))
                        return unavailableSnapshot("not_configured");
                    String sourceArchiveId = text(cfg, "sourceArchiveId", 36);
                    JsonObject archive = frozenArchive(c, instance, sourceArchiveId);
                    if (archive == null) return unavailableSnapshot("source_not_frozen");

                    String campaignKey = text(cfg, "campaignKey", 64);
                    String rewardTitleId = text(cfg, "rewardTitleId", 64);
                    long minOnlineMs = cfg.get("minOnlineMillis").getAsLong();

                    JsonObject archiveDto =
                            obj(
                                    "id",
                                    sourceArchiveId,
                                    "name",
                                    text(archive, "name", 256),
                                    "version",
                                    text(archive, "version", 128),
                                    "startedOn",
                                    text(archive, "startDate", 10),
                                    "endedAt",
                                    archive.get("endAt"),
                                    "status",
                                    "archived",
                                    "finalized",
                                    true);

                    List<JsonObject> memberRows =
                            rows(
                                    c,
                                    "SELECT join_count visits,first_join firstLoginAt,"
                                            + "last_join lastLoginAt,total_ms onlineMillis"
                                            + " FROM pm_players WHERE archive_id=? AND uuid=?"
                                            + " AND join_count>0",
                                    sourceArchiveId,
                                    player);
                    if (memberRows.isEmpty()) {
                        return stamp(
                                obj(
                                        "available",
                                        true,
                                        "participated",
                                        false,
                                        "eligible",
                                        false,
                                        "archive",
                                        archiveDto,
                                        "campaign",
                                        obj(
                                                "campaignKey",
                                                campaignKey,
                                                "campaignKind",
                                                campaignKind(campaignKey),
                                                "minOnlineMillis",
                                                minOnlineMs)));
                    }

                    JsonObject member = memberRows.get(0);
                    long visits = member.get("visits").getAsLong();
                    long onlineMillis = member.get("onlineMillis").getAsLong();
                    long firstJoin = member.get("firstLoginAt").getAsLong();
                    long lastJoin = member.get("lastLoginAt").getAsLong();
                    long from = startAt(archive);
                    long through = endAt(archive);

                    // World-level stats strictly for this frozen source archive only.
                    JsonObject worldSummary =
                            rows(
                                            c,
                                            "SELECT COUNT(*) participants,"
                                                    + "COALESCE(SUM(p.total_ms),0) totalOnlineMillis,"
                                                    + "COALESCE(SUM(p.join_count),0) totalVisits"
                                                    + " FROM pm_players p"
                                                    + " WHERE p.archive_id=? AND p.join_count>0"
                                                    + " AND NOT EXISTS(SELECT 1 FROM pm_profile_exclusions x WHERE x.uuid=p.uuid)",
                                            sourceArchiveId)
                                    .get(0);
                    JsonObject worldFood = worldFoodStats(c, sourceArchiveId);
                    JsonObject worldFortunes = worldFortuneStats(c, fortunes, from, through);
                    JsonObject worldDto =
                            obj(
                                    "participants",
                                    worldSummary.get("participants").getAsLong(),
                                    "totalOnlineMillis",
                                    worldSummary.get("totalOnlineMillis").getAsLong(),
                                    "totalVisits",
                                    worldSummary.get("totalVisits").getAsLong(),
                                    "food",
                                    worldFood,
                                    "fortunes",
                                    worldFortunes);

                    // Personal stats strictly for this player & this frozen source archive only.
                    JsonObject personalFood = personalFoodStats(c, sourceArchiveId, player);
                    JsonObject personalOnlineRank =
                            publishedRank(c, "online", sourceArchiveId, player);
                    JsonObject personalFortunes =
                            personalFortuneStats(c, fortunes, player, from, through);
                    JsonObject personalTitles = personalTitleStats(titles, player, from, through);
                    JsonObject personalDto =
                            obj(
                                    "playerId",
                                    player,
                                    "name",
                                    text(profile, "name", 64),
                                    "firstLoginAt",
                                    firstJoin > 0 ? firstJoin : JsonNull.INSTANCE,
                                    "lastLoginAt",
                                    lastJoin > 0 ? lastJoin : JsonNull.INSTANCE,
                                    "visits",
                                    visits,
                                    "onlineMillis",
                                    onlineMillis,
                                    "food",
                                    personalFood,
                                    "onlineRank",
                                    personalOnlineRank,
                                    "fortunes",
                                    personalFortunes,
                                    "titlesEarned",
                                    personalTitles);

                    // Reuse existing Journey Memory note & curated collections for sourceArchiveId.
                    JsonObject memoryDto =
                            readMemoryNoteAndCollections(c, player, archive, titles, fortunes);

                    // Authoritative claim eligibility & current status.
                    List<JsonObject> claimRows =
                            rows(
                                    c,
                                    "SELECT status,claimed_at claimedAt,campaign_key campaignKey,"
                                            + "reward_title_id rewardTitleId FROM ph_settlement_claims"
                                            + " WHERE player_uuid=? AND source_archive_id=?",
                                    player,
                                    sourceArchiveId);
                    boolean claimed =
                            !claimRows.isEmpty()
                                    && "claimed".equals(text(claimRows.get(0), "status", 16));
                    // Replaying a sealed archive shows what was actually granted, even if an
                    // administrator has since changed the configured reward for future claims.
                    if (claimed) {
                        campaignKey = text(claimRows.get(0), "campaignKey", 64);
                        rewardTitleId = text(claimRows.get(0), "rewardTitleId", 64);
                    }
                    long claimedAt = claimed ? claimRows.get(0).get("claimedAt").getAsLong() : 0L;
                    boolean hasReward = !rewardTitleId.isEmpty();
                    boolean eligible = hasReward && onlineMillis >= minOnlineMs;
                    String claimStatus =
                            !hasReward
                                    ? "no_reward"
                                    : claimed ? "claimed" : eligible ? "claimable" : "ineligible";
                    JsonObject rewardTitle =
                            hasReward ? titleProjection(titles, rewardTitleId) : null;
                    String rewardStatus =
                            !hasReward
                                    ? "none"
                                    : titles == null
                                            ? "unsupported"
                                            : !titles.healthy()
                                                    ? "unavailable"
                                                    : rewardTitle != null ? "ready" : "missing";

                    JsonObject campaignDto =
                            obj(
                                    "campaignKey",
                                    campaignKey,
                                    "campaignKind",
                                    campaignKind(campaignKey),
                                    "minOnlineMillis",
                                    minOnlineMs,
                                    "rewardTitleId",
                                    hasReward ? rewardTitleId : JsonNull.INSTANCE,
                                    "rewardStatus",
                                    rewardStatus,
                                    "rewardTitle",
                                    rewardTitle == null ? JsonNull.INSTANCE : rewardTitle);

                    JsonObject claimDto =
                            obj(
                                    "eligible",
                                    eligible,
                                    "status",
                                    claimStatus,
                                    "claimed",
                                    claimed,
                                    "claimedAt",
                                    claimed && claimedAt > 0 ? claimedAt : JsonNull.INSTANCE,
                                    "rewardTitleId",
                                    hasReward ? rewardTitleId : JsonNull.INSTANCE,
                                    "minOnlineMillis",
                                    minOnlineMs,
                                    "onlineMillis",
                                    onlineMillis);

                    return stamp(
                            obj(
                                    "available",
                                    true,
                                    "participated",
                                    true,
                                    "eligible",
                                    eligible,
                                    "archive",
                                    archiveDto,
                                    "campaign",
                                    campaignDto,
                                    "world",
                                    worldDto,
                                    "personal",
                                    personalDto,
                                    "memory",
                                    memoryDto,
                                    "claim",
                                    claimDto));
                });
    }

    private JsonObject unavailableSnapshot(String reason) {
        return stamp(
                obj(
                        "available",
                        false,
                        "participated",
                        false,
                        "eligible",
                        false,
                        "reason",
                        reason));
    }

    private static JsonObject worldFoodStats(Connection c, String archiveId) throws Exception {
        List<JsonObject> board =
                rows(
                        c,
                        "SELECT source_status status FROM ph_ranking_boards"
                                + " WHERE board='food' AND scope_id=?",
                        archiveId);
        if (board.isEmpty())
            return obj(
                    "status",
                    "absent",
                    "playersWithRecords",
                    JsonNull.INSTANCE,
                    "topValue",
                    JsonNull.INSTANCE,
                    "totalRecorded",
                    JsonNull.INSTANCE);
        String status = text(board.get(0), "status", 16);
        if (!"ready".equals(status))
            return obj(
                    "status",
                    status,
                    "playersWithRecords",
                    JsonNull.INSTANCE,
                    "topValue",
                    JsonNull.INSTANCE,
                    "totalRecorded",
                    JsonNull.INSTANCE);
        JsonObject agg =
                rows(
                                c,
                                "SELECT COUNT(*) players, MAX(metric_value) topVal,"
                                        + " SUM(metric_value) totalVal FROM ph_ranking_values v"
                                        + " WHERE v.board='food' AND v.scope_id=?"
                                        + " AND NOT EXISTS(SELECT 1 FROM pm_profile_exclusions x WHERE x.uuid=v.player_uuid)",
                                archiveId)
                        .get(0);
        long players = agg.get("players").getAsLong();
        if (players <= 0 || agg.get("topVal").isJsonNull())
            return obj(
                    "status",
                    "absent",
                    "playersWithRecords",
                    JsonNull.INSTANCE,
                    "topValue",
                    JsonNull.INSTANCE,
                    "totalRecorded",
                    JsonNull.INSTANCE);
        return obj(
                "status",
                "ready",
                "playersWithRecords",
                players,
                "topValue",
                agg.get("topVal").getAsLong(),
                "totalRecorded",
                agg.get("totalVal").getAsLong());
    }

    private static JsonObject worldFortuneStats(
            Connection c, FortuneBackend fortunes, long from, long through) throws Exception {
        if (fortunes == null)
            return obj(
                    "status",
                    "unsupported",
                    "archivedCount",
                    JsonNull.INSTANCE,
                    "playersWithRecords",
                    JsonNull.INSTANCE);
        JsonObject agg =
                rows(
                                c,
                                "SELECT COUNT(*) total, COUNT(DISTINCT r.player) players"
                                        + " FROM df_records r WHERE r.state='archived'"
                                        + " AND r.at_ms>=? AND r.at_ms<=?"
                                        + " AND NOT EXISTS(SELECT 1 FROM pm_profile_exclusions x WHERE x.uuid=r.player)",
                                from,
                                through)
                        .get(0);
        long total = agg.get("total").getAsLong();
        if (total <= 0)
            return obj(
                    "status",
                    "absent",
                    "archivedCount",
                    JsonNull.INSTANCE,
                    "playersWithRecords",
                    JsonNull.INSTANCE);
        return obj(
                "status",
                "ready",
                "archivedCount",
                total,
                "playersWithRecords",
                agg.get("players").getAsLong());
    }

    private static JsonObject personalFoodStats(Connection c, String archiveId, String player)
            throws Exception {
        List<JsonObject> board =
                rows(
                        c,
                        "SELECT source_status status FROM ph_ranking_boards"
                                + " WHERE board='food' AND scope_id=?",
                        archiveId);
        if (!board.isEmpty() && !"ready".equals(text(board.get(0), "status", 16)))
            return obj(
                    "status",
                    text(board.get(0), "status", 16),
                    "count",
                    JsonNull.INSTANCE,
                    "rank",
                    JsonNull.INSTANCE,
                    "totalRanked",
                    JsonNull.INSTANCE);
        List<JsonObject> value =
                rows(
                        c,
                        "SELECT metric_value val FROM ph_ranking_values"
                                + " WHERE board='food' AND scope_id=? AND player_uuid=?",
                        archiveId,
                        player);
        if (value.isEmpty())
            return obj(
                    "status",
                    "absent",
                    "count",
                    JsonNull.INSTANCE,
                    "rank",
                    JsonNull.INSTANCE,
                    "totalRanked",
                    JsonNull.INSTANCE);
        JsonObject rank = publishedRank(c, "food", archiveId, player);
        return obj(
                "status",
                "ready",
                "count",
                value.get(0).get("val").getAsLong(),
                "rank",
                rank.get("rank"),
                "totalRanked",
                rank.get("totalRanked"));
    }

    private static JsonObject publishedRank(
            Connection c, String board, String archiveId, String player) throws Exception {
        List<JsonObject> meta =
                rows(
                        c,
                        "SELECT revision FROM ph_ranking_boards"
                                + " WHERE board=? AND scope_id=? AND revision>0",
                        board,
                        archiveId);
        if (meta.isEmpty())
            return obj("status", "absent", "rank", JsonNull.INSTANCE, "totalRanked", JsonNull.INSTANCE);
        long rev = meta.get(0).get("revision").getAsLong();
        List<JsonObject> row =
                rows(
                        c,
                        "SELECT rank_value rankVal FROM ph_ranking_published"
                                + " WHERE board=? AND scope_id=? AND revision=? AND player_uuid=?",
                        board,
                        archiveId,
                        rev,
                        player);
        if (row.isEmpty())
            return obj("status", "absent", "rank", JsonNull.INSTANCE, "totalRanked", JsonNull.INSTANCE);
        long total =
                rows(
                                c,
                                "SELECT COUNT(*) n FROM ph_ranking_published"
                                        + " WHERE board=? AND scope_id=? AND revision=?",
                                board,
                                archiveId,
                                rev)
                        .get(0)
                        .get("n")
                        .getAsLong();
        return obj(
                "status",
                "ready",
                "rank",
                row.get(0).get("rankVal").getAsLong(),
                "totalRanked",
                total);
    }

    private static JsonObject personalFortuneStats(
            Connection c, FortuneBackend fortunes, String player, long from, long through)
            throws Exception {
        if (fortunes == null)
            return obj(
                    "status",
                    "unsupported",
                    "archivedCount",
                    JsonNull.INSTANCE,
                    "distinctKinds",
                    JsonNull.INSTANCE);
        JsonObject agg =
                rows(
                                c,
                                "SELECT COUNT(*) total, COUNT(DISTINCT fortune) kinds"
                                        + " FROM df_records WHERE player=? AND state='archived'"
                                        + " AND at_ms>=? AND at_ms<=?",
                                player,
                                from,
                                through)
                        .get(0);
        long total = agg.get("total").getAsLong();
        if (total <= 0)
            return obj(
                    "status",
                    "absent",
                    "archivedCount",
                    JsonNull.INSTANCE,
                    "distinctKinds",
                    JsonNull.INSTANCE);
        return obj(
                "status",
                "ready",
                "archivedCount",
                total,
                "distinctKinds",
                agg.get("kinds").getAsLong());
    }

    private static JsonObject personalTitleStats(
            TitleService titles, String player, long from, long through) {
        if (titles == null) return obj("status", "unsupported", "count", JsonNull.INSTANCE);
        if (!titles.healthy()) return obj("status", "unavailable", "count", JsonNull.INSTANCE);
        long count = 0;
        Model.Snapshot snap = titles.snapshot();
        for (Model.Owned owned : snap.owned().values()) {
            if (!owned.player().toString().equals(player)) continue;
            if (owned.acquiredAt() <= 0
                    || owned.acquiredAt() < from
                    || owned.acquiredAt() > through) continue;
            if (snap.titles().containsKey(owned.title())) count++;
        }
        if (count == 0) return obj("status", "absent", "count", JsonNull.INSTANCE);
        return obj("status", "ready", "count", count);
    }

    private static JsonObject readMemoryNoteAndCollections(
            Connection c,
            String player,
            JsonObject archive,
            TitleService titles,
            FortuneBackend fortunes)
            throws Exception {
        String archiveId = text(archive, "id", 36);
        List<JsonObject> noteRows =
                rows(
                        c,
                        "SELECT text,deleted,revision,updated_at updatedAt FROM ph_community_notes"
                                + " WHERE player_uuid=? AND archive_id=?",
                        player,
                        archiveId);
        JsonObject note =
                noteRows.isEmpty()
                        ? obj(
                                "text",
                                "",
                                "deleted",
                                false,
                                "revision",
                                "0",
                                "updatedAt",
                                JsonNull.INSTANCE)
                        : noteRows.get(0);
        note.addProperty("deleted", truth(note, "deleted"));
        note.addProperty("revision", note.get("revision").getAsString());

        List<JsonObject> colRows =
                rows(
                        c,
                        "SELECT title_event titleEventId,fortune_event fortuneEventId,revision,"
                                + "updated_at updatedAt FROM ph_community_collections"
                                + " WHERE player_uuid=? AND archive_id=?",
                        player,
                        archiveId);
        String titleEvent =
                colRows.isEmpty() ? null : nullable(colRows.get(0), "titleEventId", 128);
        String fortuneEvent =
                colRows.isEmpty() ? null : nullable(colRows.get(0), "fortuneEventId", 128);
        List<JsonObject> items = new ArrayList<>();
        long from = startAt(archive), through = endAt(archive);
        if (titleEvent != null && titles != null && titles.healthy()) {
            Model.Snapshot snap = titles.snapshot();
            for (Model.Owned owned : snap.owned().values()) {
                if (!owned.player().toString().equals(player)) continue;
                if (owned.acquiredAt() <= 0
                        || owned.acquiredAt() < from
                        || owned.acquiredAt() > through) continue;
                String eventId = "title:" + owned.title() + ":" + owned.acquiredAt();
                if (!titleEvent.equals(eventId)) continue;
                JsonObject proj = titleProjection(titles, owned.title());
                if (proj != null) {
                    proj.addProperty("obtainedAt", owned.acquiredAt());
                    proj.addProperty("eventId", eventId);
                    items.add(
                            obj(
                                    "eventId",
                                    eventId,
                                    "kind",
                                    "title",
                                    "obtainedAt",
                                    owned.acquiredAt(),
                                    "item",
                                    proj));
                }
                break;
            }
        }
        if (fortuneEvent != null && fortuneEvent.startsWith("fortune:") && fortunes != null) {
            JsonObject item =
                    fortunes.communityChoiceById(
                            c, UUID.fromString(player), fortuneEvent.substring(8), false);
            if (item != null
                    && item.get("obtainedAt").getAsLong() >= from
                    && item.get("obtainedAt").getAsLong() <= through) {
                items.add(
                        obj(
                                "eventId",
                                fortuneEvent,
                                "kind",
                                "fortune",
                                "obtainedAt",
                                item.get("obtainedAt").getAsLong(),
                                "item",
                                item));
            }
        }
        JsonObject collections =
                obj(
                        "selection",
                        obj(
                                "titleEventId",
                                titleEvent == null ? JsonNull.INSTANCE : titleEvent,
                                "fortuneEventId",
                                fortuneEvent == null ? JsonNull.INSTANCE : fortuneEvent),
                        "items",
                        items,
                        "revision",
                        colRows.isEmpty() ? "0" : colRows.get(0).get("revision").getAsString(),
                        "updatedAt",
                        colRows.isEmpty() ? JsonNull.INSTANCE : colRows.get(0).get("updatedAt"));
        return obj("note", note, "collections", collections);
    }

    private record PreparedClaim(
            boolean alreadyClaimed,
            long claimedAt,
            String sourceArchiveId,
            String currentArchiveId,
            String campaignKey,
            String rewardTitleId,
            long onlineMillis,
            long minOnlineMillis) {}

    /**
     * Player-initiated one-time settlement reward claim after review/seal.
     *
     * <p>Serialized per (player, sourceArchive) with MariaDB advisory lock + unique table key so
     * concurrent requests, retries, disconnects, or changing operationIds never grant twice, while
     * grant failures are never swallowed and leave the claim retryable.
     */
    private JsonObject claim(
            String instance,
            UUID player,
            JsonObject payload,
            TitleService titles,
            PlayerHubCommunityStore community)
            throws Exception {
        if (!Set.of("archiveId", "campaignKey", "operationId").equals(payload.keySet()))
            throw new IllegalArgumentException("领奖请求参数不完整或包含未知字段");
        String requestedArchive = requiredUuid(nullable(payload, "archiveId", 36));
        String requestedCampaign = validateCampaignKey(nullable(payload, "campaignKey", 64));
        String operationId = requiredUuid(nullable(payload, "operationId", 36));
        String playerId = uuid(player.toString());
        String lockName = "ph_settle:" + playerId + ":" + requestedArchive;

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
                // Phase 1: Validate frozen eligibility and reserve pending claim row atomically.
                PreparedClaim prepared =
                        transaction(
                                c -> {
                                    identity(c, playerId);
                                    String currentArchive = activeArchiveId(c, instance);
                                    if (currentArchive == null)
                                        throw new IllegalStateException("当前存档尚未就绪");
                                    JsonObject cfg = configRow(c, instance, currentArchive);
                                    if (cfg == null || !truth(cfg, "enabled"))
                                        throw new IllegalStateException("当前周目未开放结章领奖");
                                    String sourceArchiveId = text(cfg, "sourceArchiveId", 36);
                                    if (!sourceArchiveId.equals(requestedArchive))
                                        throw new SecurityException("仅可领取当前周目关联的上一周目结章奖励");
                                    String campaignKey = text(cfg, "campaignKey", 64);
                                    if (!campaignKey.equals(requestedCampaign))
                                        throw new IllegalArgumentException("活动标识与当前结算配置不一致");
                                    JsonObject archive =
                                            frozenArchive(c, instance, sourceArchiveId);
                                    if (archive == null)
                                        throw new IllegalStateException("上一周目归档尚未冻结，暂不可领取");
                                    String rewardTitleId = text(cfg, "rewardTitleId", 64);
                                    if (rewardTitleId.isEmpty())
                                        throw new IllegalStateException("该周目未配置结章奖励称号");
                                    long minOnlineMs = cfg.get("minOnlineMillis").getAsLong();

                                    List<JsonObject> member =
                                            rows(
                                                    c,
                                                    "SELECT join_count visits,total_ms onlineMillis"
                                                            + " FROM pm_players WHERE archive_id=?"
                                                            + " AND uuid=? AND join_count>0",
                                                    sourceArchiveId,
                                                    playerId);
                                    if (member.isEmpty())
                                        throw new SecurityException("未查询到你在该归档中的参与记录");
                                    long onlineMs = member.get(0).get("onlineMillis").getAsLong();

                                    // Check existing claim row (same player + archive, regardless
                                    // of operationId).
                                    List<JsonObject> existing =
                                            rows(
                                                    c,
                                                    "SELECT status,claimed_at claimedAt,"
                                                            + "reward_title_id rewardTitleId,"
                                                            + "campaign_key campaignKey"
                                                            + " FROM ph_settlement_claims"
                                                            + " WHERE player_uuid=?"
                                                            + " AND source_archive_id=? FOR UPDATE",
                                                    playerId,
                                                    sourceArchiveId);
                                    if (!existing.isEmpty()
                                            && "claimed"
                                                    .equals(text(existing.get(0), "status", 16))) {
                                        return new PreparedClaim(
                                                true,
                                                existing.get(0).get("claimedAt").getAsLong(),
                                                sourceArchiveId,
                                                currentArchive,
                                                text(existing.get(0), "campaignKey", 64),
                                                text(existing.get(0), "rewardTitleId", 64),
                                                onlineMs,
                                                minOnlineMs);
                                    }

                                    if (onlineMs < minOnlineMs)
                                        throw new SecurityException("未达到该周目结章奖励的在线时长门槛");

                                    long now = System.currentTimeMillis();
                                    if (existing.isEmpty()) {
                                        update(
                                                c,
                                                "INSERT INTO ph_settlement_claims(player_uuid,"
                                                        + "source_archive_id,campaign_key,"
                                                        + "instance_id,current_archive_id,"
                                                        + "reward_title_id,status,online_ms,"
                                                        + "min_online_ms,first_operation_id,"
                                                        + "last_operation_id,claimed_at,updated_at)"
                                                        + " VALUES(?,?,?,?,?,?,'pending',?,?,?,?,0,?)",
                                                playerId,
                                                sourceArchiveId,
                                                campaignKey,
                                                id(instance),
                                                currentArchive,
                                                rewardTitleId,
                                                onlineMs,
                                                minOnlineMs,
                                                operationId,
                                                operationId,
                                                now);
                                    } else {
                                        update(
                                                c,
                                                "UPDATE ph_settlement_claims SET"
                                                        + " last_operation_id=?,updated_at=?,"
                                                        + " current_archive_id=?,campaign_key=?,reward_title_id=?,"
                                                        + " min_online_ms=?,online_ms=?"
                                                        + " WHERE player_uuid=?"
                                                        + " AND source_archive_id=? AND status='pending'",
                                                operationId,
                                                now,
                                                currentArchive,
                                                campaignKey,
                                                rewardTitleId,
                                                minOnlineMs,
                                                onlineMs,
                                                playerId,
                                                sourceArchiveId);
                                    }
                                    return new PreparedClaim(
                                            false,
                                            0L,
                                            sourceArchiveId,
                                            currentArchive,
                                            campaignKey,
                                            rewardTitleId,
                                            onlineMs,
                                            minOnlineMs);
                                });

                if (prepared.alreadyClaimed()) {
                    return stamp(
                            obj(
                                    "claimed",
                                    false,
                                    "alreadyClaimed",
                                    true,
                                    "alreadyOwned",
                                    true,
                                    "status",
                                    "claimed",
                                    "archiveId",
                                    prepared.sourceArchiveId(),
                                    "campaignKey",
                                    prepared.campaignKey(),
                                    "rewardTitleId",
                                    prepared.rewardTitleId(),
                                    "claimedAt",
                                    prepared.claimedAt()));
                }

                // Manager's settlement RPC only runs with unified storage. Commit the entitlement,
                // title journal, notification, receipt and Manager audit together. A failed receipt
                // must not leave ownership behind or emit an unlock before a successful retry.
                if (titles == null || !titles.healthy())
                    throw new IllegalStateException("称号服务暂不可用，请稍后重试");
                long claimedAt = System.currentTimeMillis();
                boolean granted =
                        titles.grantWithReceipt(
                                        TitleService.Actor.api("pixelmcmanager"),
                                        player,
                                        prepared.rewardTitleId(),
                                        prepared.campaignKey() + ":" + prepared.sourceArchiveId(),
                                        (c, newGrant) -> {
                                            // Recheck the exact reservation and the current config
                                            // under write locks.
                                            // An earlier timed-out worker cannot finalize a
                                            // replacement operation.
                                            int written =
                                                    update(
                                                            c,
                                                            "UPDATE ph_settlement_claims r"
                                                                    + " JOIN pm_instances i ON i.id=r.instance_id AND i.active_archive=r.current_archive_id"
                                                                    + " JOIN ph_settlement_configs cfg ON cfg.instance_id=i.id"
                                                                    + " AND cfg.current_archive_id=i.active_archive AND cfg.enabled=TRUE"
                                                                    + " AND cfg.source_archive_id=r.source_archive_id AND cfg.campaign_key=r.campaign_key"
                                                                    + " AND cfg.reward_title_id=r.reward_title_id AND cfg.min_online_ms=r.min_online_ms"
                                                                    + " JOIN pm_archives a ON a.id=r.source_archive_id AND a.instance_id=i.id"
                                                                    + " AND a.status='archived' AND a.finalized=TRUE"
                                                                    + " JOIN pm_players p ON p.archive_id=a.id AND p.uuid=r.player_uuid"
                                                                    + " AND p.join_count>0 AND p.total_ms>=cfg.min_online_ms"
                                                                    + " SET r.status='claimed',r.claimed_at=?,r.updated_at=?"
                                                                    + " WHERE r.player_uuid=? AND r.source_archive_id=? AND r.status='pending'"
                                                                    + " AND r.last_operation_id=? AND r.campaign_key=? AND r.reward_title_id=?"
                                                                    + " AND r.instance_id=? AND r.current_archive_id=?"
                                                                    + " AND NOT EXISTS(SELECT 1 FROM pm_profile_exclusions x WHERE x.uuid=r.player_uuid)",
                                                            claimedAt,
                                                            claimedAt,
                                                            playerId,
                                                            prepared.sourceArchiveId(),
                                                            operationId,
                                                            prepared.campaignKey(),
                                                            prepared.rewardTitleId(),
                                                            id(instance),
                                                            prepared.currentArchiveId());
                                            if (written != 1)
                                                throw new IllegalStateException("结算配置已变更，请重新载入");
                                            audit(
                                                    c,
                                                    playerId,
                                                    "settlement.claim",
                                                    obj(
                                                            "instanceId",
                                                            id(instance),
                                                            "currentArchiveId",
                                                            prepared.currentArchiveId(),
                                                            "sourceArchiveId",
                                                            prepared.sourceArchiveId(),
                                                            "campaignKey",
                                                            prepared.campaignKey(),
                                                            "rewardTitleId",
                                                            prepared.rewardTitleId(),
                                                            "onlineMillis",
                                                            prepared.onlineMillis(),
                                                            "minOnlineMillis",
                                                            prepared.minOnlineMillis(),
                                                            "operationId",
                                                            operationId,
                                                            "grantedNew",
                                                            newGrant));
                                        })
                                .get(15, TimeUnit.SECONDS);
                changed();
                if (community != null) community.changed();
                return stamp(
                        obj(
                                "claimed",
                                granted,
                                "alreadyClaimed",
                                false,
                                "alreadyOwned",
                                !granted,
                                "status",
                                "claimed",
                                "archiveId",
                                prepared.sourceArchiveId(),
                                "campaignKey",
                                prepared.campaignKey(),
                                "rewardTitleId",
                                prepared.rewardTitleId(),
                                "claimedAt",
                                claimedAt));
            } finally {
                try (PreparedStatement release =
                        lockConn.prepareStatement("SELECT RELEASE_LOCK(CONCAT(DATABASE(),':',?))")) {
                    release.setString(1, lockName);
                    release.executeQuery().close();
                } catch (Exception ignored) {
                    // Connection close releases the MariaDB session lock automatically.
                }
            }
        }
    }
}
