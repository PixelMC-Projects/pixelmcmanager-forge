package com.pixelmc.manager.service;

import static com.pixelmc.manager.service.ManagerStore.*;
import static com.pixelmc.manager.service.Wire.*;

import com.google.gson.*;

import java.sql.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Durable server-authoritative 1-to-1 player companion relationships and invite workflow.
 *
 * <p>Stores only relationship bindings and pending invites. Personal display poses stay strictly
 * client-local; partner snapshots expose only basic identity/online status and never private
 * community fields.
 */
public final class PlayerHubDuoStore {
    public static final List<String> TABLES = List.of("ph_duo_pairs", "ph_duo_invites");
    public static final long DEFAULT_INVITE_TTL_MS = 10L * 60_000L;
    private static final int MAX_INCOMING = 20;
    private static final int MAX_CANDIDATES = 200;

    private final ManagerStore store;
    private final String epoch = UUID.randomUUID().toString();
    private final AtomicLong sequence = new AtomicLong();
    private volatile long inviteTtlMs = DEFAULT_INVITE_TTL_MS;

    public PlayerHubDuoStore(ManagerStore store) {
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
                "CREATE TABLE IF NOT EXISTS ph_duo_pairs("
                        + "player_uuid CHAR(36) CHARACTER SET ascii PRIMARY KEY,"
                        + "partner_uuid CHAR(36) CHARACTER SET ascii NOT NULL,"
                        + "pair_id CHAR(36) CHARACTER SET ascii NOT NULL,"
                        + "bound_at BIGINT NOT NULL,"
                        + "updated_at BIGINT NOT NULL,"
                        + "UNIQUE KEY duo_partner(partner_uuid),"
                        + "KEY duo_pair_id(pair_id)"
                        + ") ENGINE=InnoDB",
                "CREATE TABLE IF NOT EXISTS ph_duo_invites("
                        + "id CHAR(36) CHARACTER SET ascii PRIMARY KEY,"
                        + "instance_id VARCHAR(64) CHARACTER SET ascii NOT NULL,"
                        + "from_uuid CHAR(36) CHARACTER SET ascii NOT NULL,"
                        + "to_uuid CHAR(36) CHARACTER SET ascii NOT NULL,"
                        + "status VARCHAR(16) CHARACTER SET ascii NOT NULL,"
                        + "created_at BIGINT NOT NULL,"
                        + "expires_at BIGINT NOT NULL,"
                        + "updated_at BIGINT NOT NULL,"
                        + "KEY duo_invite_from(from_uuid,status,expires_at),"
                        + "KEY duo_invite_to(to_uuid,status,expires_at)"
                        + ") ENGINE=InnoDB"
            };
            for (String sql : ddl)
                try (Statement s = c.createStatement()) {
                    s.execute(sql);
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

    private JsonObject stamp(JsonObject value) {
        value.addProperty("revision", revision());
        value.addProperty("serverTime", System.currentTimeMillis());
        return value;
    }

    private static JsonObject obj(Object... pairs) {
        JsonObject out = new JsonObject();
        for (int i = 0; i < pairs.length; i += 2)
            out.add(
                    pairs[i].toString(),
                    pairs[i + 1] == null
                            ? JsonNull.INSTANCE
                            : pairs[i + 1] instanceof JsonElement element
                                    ? element.deepCopy()
                                    : JSON.toJsonTree(pairs[i + 1]));
        return out;
    }

    private static String requiredUuidField(JsonObject payload, String key) {
        if (payload == null
                || !payload.has(key)
                || !payload.get(key).isJsonPrimitive()
                || !payload.getAsJsonPrimitive(key).isString())
            throw new IllegalArgumentException("缺少有效的 " + key);
        String raw = payload.get(key).getAsString();
        if (raw.length() != 36 || !UUID.fromString(raw).toString().equalsIgnoreCase(raw))
            throw new IllegalArgumentException("标识格式无效");
        return UUID.fromString(raw).toString();
    }

    private static void requireProfile(Connection c, String playerId, boolean forUpdate)
            throws Exception {
        String sql =
                "SELECT uuid FROM pm_profiles WHERE uuid=? AND uuid NOT IN(SELECT uuid FROM"
                        + " pm_profile_exclusions)"
                        + (forUpdate ? " FOR UPDATE" : "");
        if (rows(c, sql, playerId).isEmpty()) throw new IllegalArgumentException("玩家资料不存在或不可见");
    }

    /** Acquire profile locks in canonical lexicographical UUID order to prevent deadlocks. */
    private static void lockPlayers(Connection c, String... playerIds) throws Exception {
        TreeSet<String> ordered = new TreeSet<>();
        for (String id : playerIds) if (id != null && !id.isEmpty()) ordered.add(uuid(id));
        for (String id : ordered) requireProfile(c, id, true);
    }

    private static void lockPlayersAllowMissingPeer(
            Connection c, String requiredPlayer, String optionalPeer) throws Exception {
        TreeSet<String> ordered = new TreeSet<>();
        ordered.add(uuid(requiredPlayer));
        if (optionalPeer != null && !optionalPeer.isEmpty()) ordered.add(uuid(optionalPeer));
        for (String id : ordered) {
            if (id.equals(requiredPlayer)) requireProfile(c, id, true);
            else
                rows(
                        c,
                        "SELECT uuid FROM pm_profiles WHERE uuid=? AND uuid NOT IN(SELECT uuid FROM"
                                + " pm_profile_exclusions) FOR UPDATE",
                        id);
        }
    }

    /**
     * Remove only corrupted one-sided pair rows touching {@code playerId} that lack an exact
     * reciprocal mirror row. Never modifies any valid reciprocal pair.
     */
    private static void cleanOrphanForPlayer(Connection c, String playerId) throws Exception {
        List<JsonObject> touching =
                rows(
                        c,
                        "SELECT player_uuid,partner_uuid,pair_id FROM ph_duo_pairs WHERE"
                                + " player_uuid=? OR partner_uuid=? FOR UPDATE",
                        playerId,
                        playerId);
        for (JsonObject row : touching) {
            String p = text(row, "player_uuid", 36);
            String q = text(row, "partner_uuid", 36);
            String pairId = text(row, "pair_id", 36);
            if (p.equals(q)) {
                update(
                        c,
                        "DELETE FROM ph_duo_pairs WHERE player_uuid=? AND partner_uuid=? AND"
                                + " pair_id=?",
                        p,
                        q,
                        pairId);
                continue;
            }
            boolean mirrorExists =
                    !rows(
                                    c,
                                    "SELECT 1 x FROM ph_duo_pairs WHERE player_uuid=? AND"
                                            + " partner_uuid=? AND pair_id=?",
                                    q,
                                    p,
                                    pairId)
                            .isEmpty();
            if (!mirrorExists) {
                update(
                        c,
                        "DELETE FROM ph_duo_pairs WHERE player_uuid=? AND partner_uuid=? AND"
                                + " pair_id=?",
                        p,
                        q,
                        pairId);
            }
        }
    }

    private static void expirePendingTouching(Connection c, long now, String... playerIds)
            throws Exception {
        Set<String> unique = new LinkedHashSet<>();
        for (String id : playerIds) if (id != null && !id.isEmpty()) unique.add(id);
        for (String id : unique) {
            update(
                    c,
                    "UPDATE ph_duo_invites SET status='expired',updated_at=? WHERE status='pending'"
                            + " AND expires_at<=? AND (from_uuid=? OR to_uuid=?)",
                    now,
                    now,
                    id,
                    id);
        }
    }

    private static JsonObject activePair(Connection c, String playerId) throws Exception {
        List<JsonObject> list =
                rows(
                        c,
                        "SELECT a.partner_uuid partnerId,p.name name,a.pair_id pairId,a.bound_at"
                                + " boundAt FROM ph_duo_pairs a JOIN ph_duo_pairs b ON"
                                + " b.player_uuid=a.partner_uuid AND b.partner_uuid=a.player_uuid"
                                + " AND b.pair_id=a.pair_id JOIN pm_profiles p ON"
                                + " p.uuid=a.partner_uuid AND p.uuid NOT IN(SELECT uuid FROM"
                                + " pm_profile_exclusions) WHERE a.player_uuid=?",
                        playerId);
        return list.isEmpty() ? null : list.get(0);
    }

    private JsonObject buildSnapshot(
            Connection c, String viewerId, Set<UUID> admitted, Set<UUID> capablePeers)
            throws Exception {
        long now = System.currentTimeMillis();
        requireProfile(c, viewerId, false);
        JsonObject pairRow = activePair(c, viewerId);
        JsonObject partner = null;
        if (pairRow != null) {
            String partnerId = text(pairRow, "partnerId", 36);
            partner =
                    obj(
                            "playerId",
                            partnerId,
                            "name",
                            text(pairRow, "name", 64),
                            "online",
                            admitted.contains(UUID.fromString(partnerId)),
                            "boundAt",
                            pairRow.get("boundAt").getAsLong(),
                            "pairId",
                            text(pairRow, "pairId", 36));
            // Paired players have no invite picker. Never ship the roster on a home refresh.
            return obj(
                    "viewerId",
                    viewerId,
                    "partner",
                    partner,
                    "incoming",
                    new JsonArray(),
                    "outgoing",
                    JsonNull.INSTANCE,
                    "candidates",
                    new JsonArray());
        }

        List<JsonObject> incomingRows =
                rows(
                        c,
                        "SELECT i.id,i.from_uuid fromId,p.name fromName,i.created_at"
                                + " createdAt,i.expires_at expiresAt,"
                                + " EXISTS(SELECT 1 FROM ph_duo_pairs a JOIN ph_duo_pairs b"
                                + " ON b.player_uuid=a.partner_uuid AND b.partner_uuid=a.player_uuid"
                                + " AND b.pair_id=a.pair_id JOIN pm_profiles other ON other.uuid=a.partner_uuid"
                                + " WHERE a.player_uuid=i.from_uuid AND NOT EXISTS(SELECT 1"
                                + " FROM pm_profile_exclusions x WHERE x.uuid=other.uuid)) AS senderBound"
                                + " FROM ph_duo_invites i JOIN"
                                + " pm_profiles p ON p.uuid=i.from_uuid AND p.uuid NOT IN(SELECT"
                                + " uuid FROM pm_profile_exclusions) WHERE i.to_uuid=? AND"
                                + " i.status='pending' AND i.expires_at>? ORDER BY i.created_at"
                                + " DESC,i.id DESC LIMIT ?",
                        viewerId,
                        now,
                        MAX_INCOMING);
        JsonArray incoming = new JsonArray();
        Set<String> incomingSenders = new HashSet<>();
        for (JsonObject row : incomingRows) {
            String fromId = text(row, "fromId", 36);
            UUID fromUuid = UUID.fromString(fromId);
            incomingSenders.add(fromId);
            boolean senderOnline = admitted.contains(fromUuid);
            boolean senderCapable = capablePeers.contains(fromUuid);
            boolean senderBound = row.get("senderBound").getAsInt() == 1;
            incoming.add(
                    obj(
                            "id",
                            text(row, "id", 36),
                            "fromId",
                            fromId,
                            "fromName",
                            text(row, "fromName", 64),
                            "createdAt",
                            row.get("createdAt").getAsLong(),
                            "expiresAt",
                            row.get("expiresAt").getAsLong(),
                            "senderOnline",
                            senderOnline,
                            "senderCapable",
                            senderCapable,
                            "canAccept",
                            senderCapable && !senderBound));
        }

        List<JsonObject> outgoingRows =
                rows(
                        c,
                        "SELECT i.id,i.to_uuid toId,p.name toName,i.created_at"
                                + " createdAt,i.expires_at expiresAt FROM ph_duo_invites i JOIN"
                                + " pm_profiles p ON p.uuid=i.to_uuid AND p.uuid NOT IN(SELECT"
                                + " uuid FROM pm_profile_exclusions) WHERE i.from_uuid=? AND"
                                + " i.status='pending' AND i.expires_at>? ORDER BY i.created_at"
                                + " DESC,i.id DESC LIMIT 1",
                        viewerId,
                        now);
        JsonObject outgoing = null;
        String outgoingToId = null;
        if (!outgoingRows.isEmpty()) {
            JsonObject row = outgoingRows.get(0);
            outgoingToId = text(row, "toId", 36);
            UUID toUuid = UUID.fromString(outgoingToId);
            outgoing =
                    obj(
                            "id",
                            text(row, "id", 36),
                            "toId",
                            outgoingToId,
                            "toName",
                            text(row, "toName", 64),
                            "createdAt",
                            row.get("createdAt").getAsLong(),
                            "expiresAt",
                            row.get("expiresAt").getAsLong(),
                            "targetOnline",
                            admitted.contains(toUuid),
                            "targetCapable",
                            capablePeers.contains(toUuid));
        }

        List<String> candidateIds = new ArrayList<>();
        for (UUID peer : capablePeers) {
            if (peer == null) continue;
            String id = peer.toString();
            if (id.equals(viewerId)) continue;
            if (candidateIds.size() >= MAX_CANDIDATES) break;
            candidateIds.add(id);
        }
        JsonArray candidates = new JsonArray();
        if (!candidateIds.isEmpty()) {
            String placeholders = String.join(",", Collections.nCopies(candidateIds.size(), "?"));
            Object[] idArgs = candidateIds.toArray();
            List<JsonObject> profiles =
                    rows(
                            c,
                            "SELECT p.uuid,p.name,b.player_uuid AS partner FROM pm_profiles p"
                                    + " LEFT JOIN ph_duo_pairs a ON a.player_uuid=p.uuid"
                                    + " LEFT JOIN ph_duo_pairs b ON b.player_uuid=a.partner_uuid"
                                    + " AND b.partner_uuid=p.uuid AND b.pair_id=a.pair_id"
                                    + " WHERE p.uuid IN("
                                    + placeholders
                                    + ")"
                                    + " AND NOT EXISTS(SELECT 1 FROM pm_profile_exclusions x WHERE x.uuid=p.uuid)"
                                    + " ORDER BY LOWER(p.name),p.uuid",
                            idArgs);
            for (JsonObject p : profiles) {
                String peerId = text(p, "uuid", 36);
                String status;
                boolean canInvite = false;
                if (peerId.equals(outgoingToId)) {
                    status = "pending_out";
                } else if (incomingSenders.contains(peerId)) {
                    status = "pending_in";
                } else if (!p.get("partner").isJsonNull()) {
                    status = "target_bound";
                } else if (outgoing != null) {
                    status = "viewer_has_outgoing";
                } else {
                    status = "available";
                    canInvite = true;
                }
                candidates.add(
                        obj(
                                "playerId",
                                peerId,
                                "name",
                                text(p, "name", 64),
                                "online",
                                true,
                                "status",
                                status,
                                "canInvite",
                                canInvite));
            }
        }

        return obj(
                "viewerId",
                viewerId,
                "partner",
                partner,
                "incoming",
                incoming,
                "outgoing",
                outgoing,
                "candidates",
                candidates);
    }

    public JsonObject player(
            String instance,
            UUID player,
            String action,
            JsonObject payload,
            boolean actorCapable,
            Set<UUID> admitted,
            Set<UUID> capablePeers)
            throws Exception {
        String safeInstance = id(instance);
        if (player == null) throw new SecurityException("玩家会话已失效");
        if (!actorCapable) throw new SecurityException("当前客户端未启用同行关系能力，请更新手册后重试");
        if (action == null || payload == null) throw new IllegalArgumentException("同行关系请求无效");
        String viewerId = player.toString();
        Set<UUID> safeAdmitted = admitted == null ? Set.of() : Set.copyOf(admitted);
        Set<UUID> safeCapable = new LinkedHashSet<>();
        if (capablePeers != null) {
            for (UUID peer : capablePeers)
                if (peer != null && safeAdmitted.contains(peer)) safeCapable.add(peer);
        }
        Set<UUID> verifiedCapable = Set.copyOf(safeCapable);

        return switch (action) {
            case "snapshot" -> {
                if (payload.size() != 0) throw new IllegalArgumentException("查询参数无效");
                yield stamp(
                        transaction(c -> buildSnapshot(c, viewerId, safeAdmitted, verifiedCapable)));
            }
            case "invite" -> {
                String targetId = requiredUuidField(payload, "targetId");
                if (payload.size() != 1) throw new IllegalArgumentException("邀请参数无效");
                if (targetId.equals(viewerId)) throw new IllegalArgumentException("不能向自己发起同行邀请");
                UUID targetUuid = UUID.fromString(targetId);
                if (!safeAdmitted.contains(targetUuid) || !verifiedCapable.contains(targetUuid))
                    throw new IllegalStateException("对方当前不在线或客户端不支持同行关系");
                JsonObject result =
                        transaction(
                                c -> {
                                    long now = System.currentTimeMillis();
                                    lockPlayers(c, viewerId, targetId);
                                    cleanOrphanForPlayer(c, viewerId);
                                    cleanOrphanForPlayer(c, targetId);
                                    expirePendingTouching(c, now, viewerId, targetId);
                                    if (activePair(c, viewerId) != null)
                                        throw new IllegalStateException("你已有同行伙伴，请先解除当前关系");
                                    if (activePair(c, targetId) != null)
                                        throw new IllegalStateException("对方已有同行伙伴");
                                    if (!rows(
                                                    c,
                                                    "SELECT id FROM ph_duo_invites WHERE"
                                                            + " from_uuid=? AND status='pending'"
                                                            + " AND expires_at>? LIMIT 1",
                                                    viewerId,
                                                    now)
                                            .isEmpty())
                                        throw new IllegalStateException(
                                                "你已发出一条待处理的同行邀请，请先撤回或等待对方处理");
                                    if (!rows(
                                                    c,
                                                    "SELECT id FROM ph_duo_invites WHERE"
                                                            + " from_uuid=? AND to_uuid=? AND"
                                                            + " status='pending' AND expires_at>?"
                                                            + " LIMIT 1",
                                                    targetId,
                                                    viewerId,
                                                    now)
                                            .isEmpty())
                                        throw new IllegalStateException("对方已向你发出同行邀请，请直接接受或拒绝");
                                    String inviteId = UUID.randomUUID().toString();
                                    long expiresAt = now + inviteTtlMs;
                                    update(
                                            c,
                                            "INSERT INTO"
                                                    + " ph_duo_invites(id,instance_id,from_uuid,to_uuid,status,created_at,expires_at,updated_at)"
                                                    + " VALUES(?,?,?,?,'pending',?,?,?)",
                                            inviteId,
                                            safeInstance,
                                            viewerId,
                                            targetId,
                                            now,
                                            expiresAt,
                                            now);
                                    audit(
                                            c,
                                            viewerId,
                                            "DUO_INVITE",
                                            Map.of(
                                                    "inviteId",
                                                    inviteId,
                                                    "from",
                                                    viewerId,
                                                    "to",
                                                    targetId,
                                                    "instance",
                                                    safeInstance));
                                    JsonObject snap =
                                            buildSnapshot(
                                                    c, viewerId, safeAdmitted, verifiedCapable);
                                    snap.addProperty("inviteId", inviteId);
                                    return snap;
                                });
                changed();
                yield stamp(result);
            }
            case "withdraw" -> {
                String inviteId = requiredUuidField(payload, "inviteId");
                if (payload.size() != 1) throw new IllegalArgumentException("撤回参数无效");
                JsonObject result =
                        transaction(
                                c -> {
                                    long now = System.currentTimeMillis();
                                    lockPlayers(c, viewerId);
                                    List<JsonObject> found =
                                            rows(
                                                    c,
                                                    "SELECT id,from_uuid,to_uuid,status,expires_at"
                                                            + " FROM ph_duo_invites WHERE id=? FOR"
                                                            + " UPDATE",
                                                    inviteId);
                                    if (found.isEmpty()
                                            || !text(found.get(0), "from_uuid", 36)
                                                    .equals(viewerId))
                                        throw new IllegalArgumentException("邀请不存在或无权撤回");
                                    JsonObject row = found.get(0);
                                    String status = text(row, "status", 16);
                                    long expiresAt = row.get("expires_at").getAsLong();
                                    if (!status.equals("pending") || expiresAt <= now)
                                        throw new IllegalStateException("该邀请已失效或已处理");
                                    update(
                                            c,
                                            "UPDATE ph_duo_invites SET"
                                                    + " status='withdrawn',updated_at=? WHERE id=?",
                                            now,
                                            inviteId);
                                    audit(
                                            c,
                                            viewerId,
                                            "DUO_WITHDRAW",
                                            Map.of(
                                                    "inviteId",
                                                    inviteId,
                                                    "to",
                                                    text(row, "to_uuid", 36),
                                                    "instance",
                                                    safeInstance));
                                    return buildSnapshot(
                                            c, viewerId, safeAdmitted, verifiedCapable);
                                });
                changed();
                yield stamp(result);
            }
            case "decline" -> {
                String inviteId = requiredUuidField(payload, "inviteId");
                if (payload.size() != 1) throw new IllegalArgumentException("拒绝参数无效");
                JsonObject result =
                        transaction(
                                c -> {
                                    long now = System.currentTimeMillis();
                                    lockPlayers(c, viewerId);
                                    List<JsonObject> found =
                                            rows(
                                                    c,
                                                    "SELECT id,from_uuid,to_uuid,status,expires_at"
                                                            + " FROM ph_duo_invites WHERE id=? FOR"
                                                            + " UPDATE",
                                                    inviteId);
                                    if (found.isEmpty()
                                            || !text(found.get(0), "to_uuid", 36).equals(viewerId))
                                        throw new IllegalArgumentException("邀请不存在或无权处理");
                                    JsonObject row = found.get(0);
                                    String status = text(row, "status", 16);
                                    long expiresAt = row.get("expires_at").getAsLong();
                                    if (!status.equals("pending") || expiresAt <= now)
                                        throw new IllegalStateException("该邀请已失效或已处理");
                                    update(
                                            c,
                                            "UPDATE ph_duo_invites SET"
                                                    + " status='declined',updated_at=? WHERE id=?",
                                            now,
                                            inviteId);
                                    audit(
                                            c,
                                            viewerId,
                                            "DUO_DECLINE",
                                            Map.of(
                                                    "inviteId",
                                                    inviteId,
                                                    "from",
                                                    text(row, "from_uuid", 36),
                                                    "instance",
                                                    safeInstance));
                                    return buildSnapshot(
                                            c, viewerId, safeAdmitted, verifiedCapable);
                                });
                changed();
                yield stamp(result);
            }
            case "accept" -> {
                String inviteId = requiredUuidField(payload, "inviteId");
                if (payload.size() != 1) throw new IllegalArgumentException("接受参数无效");
                JsonObject result =
                        transaction(
                                c -> {
                                    long now = System.currentTimeMillis();
                                    List<JsonObject> preview =
                                            rows(
                                                    c,
                                                    "SELECT from_uuid,to_uuid FROM ph_duo_invites"
                                                            + " WHERE id=?",
                                                    inviteId);
                                    if (preview.isEmpty()
                                            || !text(preview.get(0), "to_uuid", 36)
                                                    .equals(viewerId))
                                        throw new IllegalArgumentException("邀请不存在或无权接受");
                                    String fromId = text(preview.get(0), "from_uuid", 36);
                                    UUID fromUuid = UUID.fromString(fromId);
                                    if (!safeAdmitted.contains(fromUuid)
                                            || !verifiedCapable.contains(fromUuid))
                                        throw new IllegalStateException(
                                                "发起方当前不在线或客户端不支持同行关系，暂时无法接受邀请");
                                    lockPlayers(c, viewerId, fromId);
                                    List<JsonObject> locked =
                                            rows(
                                                    c,
                                                    "SELECT id,from_uuid,to_uuid,status,expires_at"
                                                            + " FROM ph_duo_invites WHERE id=? FOR"
                                                            + " UPDATE",
                                                    inviteId);
                                    if (locked.isEmpty())
                                        throw new IllegalArgumentException("邀请不存在或无权接受");
                                    JsonObject row = locked.get(0);
                                    if (!text(row, "status", 16).equals("pending")
                                            || row.get("expires_at").getAsLong() <= now)
                                        throw new IllegalStateException("该邀请已失效或已处理");
                                    cleanOrphanForPlayer(c, viewerId);
                                    cleanOrphanForPlayer(c, fromId);
                                    if (activePair(c, viewerId) != null)
                                        throw new IllegalStateException("你已有同行伙伴，请先解除当前关系");
                                    if (activePair(c, fromId) != null)
                                        throw new IllegalStateException("对方已有同行伙伴，该邀请已失效");
                                    String pairId = UUID.randomUUID().toString();
                                    update(
                                            c,
                                            "INSERT INTO"
                                                    + " ph_duo_pairs(player_uuid,partner_uuid,pair_id,bound_at,updated_at)"
                                                    + " VALUES(?,?,?,?,?)",
                                            viewerId,
                                            fromId,
                                            pairId,
                                            now,
                                            now);
                                    update(
                                            c,
                                            "INSERT INTO"
                                                    + " ph_duo_pairs(player_uuid,partner_uuid,pair_id,bound_at,updated_at)"
                                                    + " VALUES(?,?,?,?,?)",
                                            fromId,
                                            viewerId,
                                            pairId,
                                            now,
                                            now);
                                    update(
                                            c,
                                            "UPDATE ph_duo_invites SET"
                                                    + " status='accepted',updated_at=? WHERE id=?",
                                            now,
                                            inviteId);
                                    update(
                                            c,
                                            "UPDATE ph_duo_invites SET"
                                                    + " status='superseded',updated_at=? WHERE"
                                                    + " status='pending' AND id<>? AND (from_uuid"
                                                    + " IN(?,?) OR to_uuid IN(?,?))",
                                            now,
                                            inviteId,
                                            viewerId,
                                            fromId,
                                            viewerId,
                                            fromId);
                                    audit(
                                            c,
                                            viewerId,
                                            "DUO_ACCEPT",
                                            Map.of(
                                                    "inviteId",
                                                    inviteId,
                                                    "pairId",
                                                    pairId,
                                                    "from",
                                                    fromId,
                                                    "to",
                                                    viewerId,
                                                    "instance",
                                                    safeInstance));
                                    JsonObject snap =
                                            buildSnapshot(
                                                    c, viewerId, safeAdmitted, verifiedCapable);
                                    snap.addProperty("pairId", pairId);
                                    return snap;
                                });
                changed();
                yield stamp(result);
            }
            case "unbind" -> {
                String requestedPairId = requiredUuidField(payload, "pairId");
                if (payload.size() != 1) throw new IllegalArgumentException("解除参数无效");
                JsonObject result =
                        transaction(
                                c -> {
                                    List<JsonObject> preview =
                                            rows(
                                                    c,
                                                    "SELECT partner_uuid,pair_id FROM ph_duo_pairs"
                                                            + " WHERE player_uuid=?",
                                                    viewerId);
                                    if (preview.isEmpty())
                                        throw new IllegalStateException("当前没有可解除的同行关系");
                                    String partnerId = text(preview.get(0), "partner_uuid", 36);
                                    String actualPairId = text(preview.get(0), "pair_id", 36);
                                    if (!actualPairId.equals(requestedPairId))
                                        throw new IllegalStateException("同行关系已变更，请刷新后重试");
                                    lockPlayersAllowMissingPeer(c, viewerId, partnerId);
                                    List<JsonObject> locked =
                                            rows(
                                                    c,
                                                    "SELECT partner_uuid,pair_id FROM ph_duo_pairs"
                                                            + " WHERE player_uuid=? FOR UPDATE",
                                                    viewerId);
                                    if (locked.isEmpty())
                                        throw new IllegalStateException("当前没有可解除的同行关系");
                                    String lockedPairId = text(locked.get(0), "pair_id", 36);
                                    String lockedPartnerId =
                                            text(locked.get(0), "partner_uuid", 36);
                                    if (!lockedPairId.equals(requestedPairId))
                                        throw new IllegalStateException("同行关系已变更，请刷新后重试");
                                    int deleted =
                                            update(
                                                    c,
                                                    "DELETE FROM ph_duo_pairs WHERE pair_id=? AND"
                                                            + " (player_uuid=? OR partner_uuid=?)",
                                                    requestedPairId,
                                                    viewerId,
                                                    viewerId);
                                    if (deleted <= 0)
                                        throw new IllegalStateException("当前没有可解除的同行关系");
                                    audit(
                                            c,
                                            viewerId,
                                            "DUO_UNBIND",
                                            Map.of(
                                                    "pairId",
                                                    requestedPairId,
                                                    "actor",
                                                    viewerId,
                                                    "partner",
                                                    lockedPartnerId,
                                                    "instance",
                                                    safeInstance));
                                    return buildSnapshot(
                                            c, viewerId, safeAdmitted, verifiedCapable);
                                });
                changed();
                yield stamp(result);
            }
            default -> throw new IllegalArgumentException("未知同行关系操作");
        };
    }
}
