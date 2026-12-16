package cn.iocoder.wx.module.dimensions.service;

import cn.iocoder.wx.framework.common.exception.ServiceException;
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import jakarta.annotation.Resource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** 发布读取票据服务。数据库只保存摘要，票据失效由状态、过期时间和发布状态共同决定。 */
@Service
public class ScenePublicationTicketService {
    public static final int MIN_SECONDS = 60;
    public static final int MAX_SECONDS = 3600;
    public static final int DEFAULT_SECONDS = 300;
    /** 授权凭证每次消费均验证原授权批次及当前发布，普通票据沿用原读取范围。 */
    private static final String READABLE_TICKET = """
            t.token_hash=? AND t.scope='READ' AND t.status='ACTIVE' AND t.expires_time>? AND p.status='PUBLISHED'
            AND (t.scene_grant_id IS NULL OR (p.current_flag=1 AND EXISTS (
                SELECT 1 FROM wx_3d_scene_grant g
                WHERE g.id=t.scene_grant_id AND g.scene_id=p.scene_id AND g.tenant_id=p.tenant_id AND g.status=1
            )))
            """;
    private static final SecureRandom RANDOM = new SecureRandom();
    @Resource private JdbcTemplate jdbc;
    @Resource private ArtResourceAccess access;

    /** 为当前租户的已发布记录签发短时只读票据。 */
    @Transactional
    public Map<String, Object> issue(String publicationId, int expiresInSeconds) {
        return issue(publicationId,expiresInSeconds,"WebGL");
    }

    /** 票据与签发平台同时持久化，后续匿名请求不得再次选择平台。 */
    @Transactional
    public Map<String, Object> issue(String publicationId, int expiresInSeconds,String platform) {
        if (!ArtResourceManifestVerifier.PLATFORMS.contains(platform)) throw new ServiceException(400,"平台无效");
        var actor = access.actor();
        if (expiresInSeconds < MIN_SECONDS || expiresInSeconds > MAX_SECONDS) throw new ServiceException(400, "票据有效期必须在60到3600秒之间");
        var publications = jdbc.queryForList("SELECT tenant_id,NULL grant_id FROM wx_3d_scene_publication WHERE publication_id=? AND tenant_id=? AND status='PUBLISHED'",
                publicationId, actor.tenant());
        if (publications.isEmpty()) {
            // 目标租户只能签发授权场景当前版本票据，发布与资源仍使用源租户身份。
            publications = jdbc.queryForList("""
                    SELECT p.tenant_id,g.id grant_id FROM wx_3d_scene_publication p
                    JOIN wx_3d_scene_grant g ON g.scene_id=p.scene_id AND g.tenant_id=p.tenant_id
                    WHERE p.publication_id=? AND p.current_flag=1 AND p.status='PUBLISHED' AND g.status=1 AND g.grant_tenant_id=?
                    """, publicationId, actor.tenant());
        }
        if (publications.size() != 1) throw new ServiceException(404, "发布记录不存在或已撤销");
        var publication = publications.get(0);
        long owner = ((Number) publication.get("tenant_id")).longValue();
        // 两个方向都要求目标平台覆盖全部固定资源。纯二维发布没有固定模型，仍按原规则签发。
        if (!jdbc.queryForList("""
                SELECT 1 FROM wx_3d_scene_publication_resource w
                WHERE w.publication_id=? AND w.tenant_id=? AND w.platform<>?
                  AND NOT EXISTS (SELECT 1 FROM wx_3d_scene_publication_resource d
                      WHERE d.publication_id=w.publication_id AND d.tenant_id=w.tenant_id
                      AND d.resource_key=w.resource_key AND d.platform=?)
                LIMIT 1
                """,publicationId,owner,platform,platform).isEmpty())
            throw new ServiceException(409,"WebGL".equals(platform)?"发布资源缺少网页平台固定版本":"发布资源缺少桌面平台固定版本");
        String raw = randomToken();
        String ticketId = "TKT-" + IdWorker.getId();
        jdbc.update("INSERT INTO wx_3d_scene_publication_ticket(id,ticket_id,publication_id,tenant_id,token_hash,scope,status,expires_time,created_by,scene_grant_id,platform) VALUES(?,?,?,?,?,?,?,?,?,?,?)",
                IdWorker.getId(), ticketId, publicationId, owner, sha256(raw), "READ", "ACTIVE",
                Timestamp.from(Instant.now().plusSeconds(expiresInSeconds)), actor.user(), publication.get("grant_id"),platform);
        audit(new ArtResourceAccess.Actor(actor.user(), owner), publicationId, ticketId, "TICKET_ISSUE", "");
        return Map.of("ticketId", ticketId, "token", raw, "publicationId", publicationId,
                "expiresInSeconds", expiresInSeconds, "scope", "READ","platform",platform);
    }

    /** 撤销票据。发布记录撤销时，即使票据仍在有效期内也无法通过校验。 */
    @Transactional
    public void revoke(String ticketId) {
        var actor = access.actor();
        var rows = jdbc.queryForList("SELECT publication_id FROM wx_3d_scene_publication_ticket WHERE ticket_id=? AND tenant_id=? AND status='ACTIVE'",
                ticketId, actor.tenant());
        int changed = jdbc.update("UPDATE wx_3d_scene_publication_ticket SET status='REVOKED',revoked_by=?,revoked_time=CURRENT_TIMESTAMP WHERE ticket_id=? AND tenant_id=? AND status='ACTIVE'",
                actor.user(), ticketId, actor.tenant());
        if (changed != 1) throw new ServiceException(404, "活动票据不存在");
        audit(actor, rows.get(0).get("publication_id").toString(), ticketId, "TICKET_REVOKE", "");
    }

    /** 有界标记已过期票据，保留历史行并为每行写入审计。 */
    @Transactional
    public int cleanupExpired(int limit) {
        if (limit < 1 || limit > 1000) throw new ServiceException(400, "清理批次无效");
        var actor = access.actor();
        var rows = jdbc.queryForList("SELECT ticket_id,publication_id FROM wx_3d_scene_publication_ticket WHERE tenant_id=? AND status='ACTIVE' AND expires_time<=? ORDER BY expires_time ASC LIMIT ?",
                actor.tenant(), Timestamp.from(Instant.now()), limit);
        int changed = 0;
        for (var row : rows) {
            int updated = jdbc.update("UPDATE wx_3d_scene_publication_ticket SET status='EXPIRED',revoked_by=?,revoked_time=CURRENT_TIMESTAMP WHERE ticket_id=? AND tenant_id=? AND status='ACTIVE'",
                    actor.user(), row.get("ticket_id"), actor.tenant());
            changed += updated;
            if (updated == 1) audit(actor, row.get("publication_id").toString(), row.get("ticket_id").toString(), "TICKET_EXPIRE", "");
        }
        return changed;
    }

    /** 校验票据并返回固定发布摘要。票据不接受客户端提交租户或发布编号覆盖。 */
    public Map<String, Object> verify(String token) {
        var rows = jdbc.queryForList("SELECT p.publication_id,p.scene_id,p.revision_no,p.source_hash FROM wx_3d_scene_publication_ticket t JOIN wx_3d_scene_publication p ON p.publication_id=t.publication_id AND p.tenant_id=t.tenant_id WHERE " + READABLE_TICKET,
                tokenHash(token), Timestamp.from(Instant.now()));
        if (rows.size() != 1) throw new ServiceException(401, "访问票据已失效");
        var row = rows.get(0);
        return Map.of("publicationId", row.get("publication_id"), "sceneId", row.get("scene_id").toString(),
                "revisionNo", row.get("revision_no"), "sourceHash", row.get("source_hash"));
    }

    /** 匿名消费只使用票据绑定的租户、发布和修订；一次查询避免校验后再读取的身份切换。 */
    public Map<String, Object> consumeSnapshot(String token) {
        return loadSnapshot(token, null, null).snapshot();
    }

    public record LiveSnapshot(String ticketId, Map<String, Object> snapshot) {}

    /** 实时读取同时绑定认证租户和指定发布；场景授权票据只可访问固定快照及文件。 */
    public LiveSnapshot consumeLiveSnapshot(String token, String publicationId, long tenant) {
        if (publicationId == null || !publicationId.matches("PUB-[1-9][0-9]{0,18}")) {
            throw new ServiceException(401, "访问票据无效");
        }
        return loadSnapshot(token, publicationId, tenant);
    }

    private LiveSnapshot loadSnapshot(String token, String publicationId, Long tenant) {
        String sql = "SELECT t.ticket_id,p.publication_id,p.scene_id,p.revision_no,p.source_hash,p.index_version,p.dependency_snapshot,"
                        + "r.schema_version,r.scene_json,r.three_d_json,r.two_d_json,r.dependencies_json "
                        + "FROM wx_3d_scene_publication_ticket t JOIN wx_3d_scene_publication p ON p.publication_id=t.publication_id AND p.tenant_id=t.tenant_id "
                        + "LEFT JOIN wx_3d_scene_revision r ON r.tenant_id=p.tenant_id AND r.scene_id=p.scene_id AND r.revision_no=p.revision_no "
                        + "WHERE " + READABLE_TICKET;
        String hash = tokenHash(token);
        Timestamp now = Timestamp.from(Instant.now());
        var rows = tenant == null ? jdbc.queryForList(sql, hash, now)
                : jdbc.queryForList(sql + " AND t.scene_grant_id IS NULL AND p.tenant_id=? AND p.publication_id=?", hash, now, tenant, publicationId);
        if (rows.size() != 1) throw new ServiceException(401, "访问票据已失效");
        var row = rows.get(0);
        if (!(row.get("schema_version") instanceof Number schema) || schema.intValue() < 1
                || !(row.get("scene_json") instanceof String scene)
                || !(row.get("three_d_json") instanceof String threeD)
                || !(row.get("two_d_json") instanceof String twoD)
                || !(row.get("dependencies_json") instanceof String dependencies))
            throw new ServiceException(409, "发布正文缺失");
        // 修订行仍是兼容期的四包原文，必须与发布摘要逐字节一致，不能回退最新草稿。
        String calculated = SceneRevisionContentHasher.sha256(schema.intValue(), scene, threeD, twoD, dependencies);
        if (!calculated.equals(row.get("source_hash")) || !dependencies.equals(row.get("dependency_snapshot")))
            throw new ServiceException(409, "发布正文与固定摘要不一致");
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("publicationId", row.get("publication_id"));
        result.put("sceneId", row.get("scene_id").toString());
        result.put("revisionNo", row.get("revision_no"));
        result.put("sourceHash", calculated);
        result.put("indexVersion", row.get("index_version"));
        result.put("schemaVersion", schema.intValue());
        result.put("sceneJson", scene);
        result.put("threeDJson", threeD);
        result.put("twoDJson", twoD);
        result.put("dependenciesJson", dependencies);
        return new LiveSnapshot(row.get("ticket_id").toString(), result);
    }

    /** 分批复核当前测点的发布订阅，避免逐会话查询，也不从 Redis 读取票据原文。 */
    public Set<String> activeLiveTickets(long tenant, Set<String> ticketIds) {
        if (ticketIds.isEmpty()) return Set.of();
        var batches = new ArrayList<>(ticketIds);
        var active = new HashSet<String>();
        var query = new NamedParameterJdbcTemplate(jdbc);
        Timestamp now = Timestamp.from(Instant.now());
        for (int start = 0; start < batches.size(); start += 100) {
            active.addAll(query.queryForList("SELECT t.ticket_id FROM wx_3d_scene_publication_ticket t "
                            + "JOIN wx_3d_scene_publication p ON p.publication_id=t.publication_id AND p.tenant_id=t.tenant_id "
                            + "WHERE t.tenant_id=:tenant AND t.ticket_id IN (:tickets) AND t.scope='READ' "
                            + "AND t.scene_grant_id IS NULL AND t.status='ACTIVE' AND t.expires_time>:now AND p.status='PUBLISHED'",
                    Map.of("tenant", tenant, "tickets", batches.subList(start, Math.min(start + 100, batches.size())),
                            "now", now), String.class));
        }
        return active;
    }

    private static String tokenHash(String token) {
        if (token == null || token.isBlank() || token.length() > 256) throw new ServiceException(401, "访问票据无效");
        return sha256(token);
    }

    public record ResourceGrant(String publicationId, long tenant, Instant expiresAt, String platform) {
        public ResourceGrant(String id,long tenant,Instant expiry) { this(id,tenant,expiry,"WebGL"); }
    }

    /** 资源准入仅由票据绑定推导，不读取登录角色或调用者传入的租户。 */
    public ResourceGrant authorizeResources(String token) {
        var rows = jdbc.query("SELECT p.publication_id,p.tenant_id,p.index_version,t.expires_time,t.platform FROM wx_3d_scene_publication_ticket t "
                + "JOIN wx_3d_scene_publication p ON p.publication_id=t.publication_id AND p.tenant_id=t.tenant_id "
                + "WHERE " + READABLE_TICKET,
                (result, number) -> {
                    if (result.getInt("index_version") != 2) throw new ServiceException(409, "发布缺少固定资源索引");
                    // 通过 JDBC 时间读取器兼容不同驱动对 DATETIME 的对象类型选择。
                    return new ResourceGrant(result.getString("publication_id"), result.getLong("tenant_id"), result.getTimestamp("expires_time").toInstant(),result.getString("platform"));
                }, tokenHash(token), Timestamp.from(Instant.now()));
        if (rows.size() != 1) throw new ServiceException(401, "访问票据已失效");
        return rows.get(0);
    }

    private static String randomToken() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("票据摘要算法不可用", error);
        }
    }

    private void audit(ArtResourceAccess.Actor actor, String publicationId, String ticketId,
                       String action, String reason) {
        jdbc.update("INSERT INTO wx_3d_scene_publication_audit(id,tenant_id,publication_id,ticket_id,action,reason,operator_id) VALUES(?,?,?,?,?,?,?)",
                IdWorker.getId(), actor.tenant(), publicationId, ticketId, action, reason, actor.user());
    }
}
