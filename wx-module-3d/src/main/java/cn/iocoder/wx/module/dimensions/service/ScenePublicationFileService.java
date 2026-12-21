package cn.iocoder.wx.module.dimensions.service;

import cn.iocoder.wx.framework.common.exception.ServiceException;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.annotation.Resource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.sql.Clob;
import java.util.*;

/** 按票据冻结绑定读取资源，不创建后台身份，不追随资源当前修订。 */
@Service
public class ScenePublicationFileService {
    @Resource private JdbcTemplate jdbc;
    @Resource private ArtResourceAccess access;
    @Resource private ScenePublicationTicketService tickets;
    @Resource private ArtResourceService resources;
    @Resource private ArtResourceManifestVerifier parser;
    @Resource private ArtResourceObjectStore store;
    @Resource private ArtResourceDownloadSigner signer;
    @Resource private ArtSharedArtifactStore shared;
    // 冻结绑定使用发布时获准的范围。目录调整归属后，已发布场景仍可访问原快照。
    private static final String SELECT = "SELECT b.*,r.id AS visible_id,o.id AS committed_id,o.after_snapshot AS committed_snapshot "
            + "FROM wx_3d_scene_publication_resource b LEFT JOIN wx_3d_resource r ON r.id=b.resource_id "
            + "AND (r.resource_type='MODEL' OR (r.resource_scope=b.resource_scope AND r.tenant_id=b.resource_tenant_id)) "
            + "AND r.del_flag='0' AND r.content_state='READY' "
            + "LEFT JOIN wx_3d_resource_operation o ON o.id=b.operation_id AND o.resource_id=b.resource_id AND o.committed_revision=b.resource_revision "
            + "AND o.resource_scope=b.resource_scope AND o.tenant_id=b.resource_tenant_id AND o.status='COMMITTED' "
            + "WHERE b.publication_id=? AND b.tenant_id=? AND b.platform=?";

    /** 只投影消费者需要的固定身份，内部前缀和操作快照不出现在响应中。 */
    public Map<String, Object> list(String token) {
        var grant = tickets.authorizeResources(token);
        var rows = jdbc.queryForList(SELECT + " ORDER BY b.resource_key LIMIT 257", grant.publicationId(), grant.tenant(),grant.platform());
        if (rows.size() > 256) throw invalid();
        return Map.of("publicationId", grant.publicationId(), "resources", project(rows, grant.tenant()));
    }

    /** 按首次激活需要的资源键查询，保留固定版本和消费者必须的完整性字段。 */
    public List<Map<String, Object>> batch(ScenePublicationTicketService.ResourceGrant grant, Set<String> keys) {
        if (keys.isEmpty()) return List.of();
        if (keys.size() > 256) throw invalid();
        String sql = SELECT.replace("b.publication_id=? AND b.tenant_id=? AND b.platform=?",
                "b.publication_id=:publication AND b.tenant_id=:tenant AND b.platform=:platform") + " AND b.resource_key IN (:keys) ORDER BY b.resource_key";
        var rows = new NamedParameterJdbcTemplate(jdbc).queryForList(sql,
                Map.of("publication", grant.publicationId(), "tenant", grant.tenant(), "keys", keys,"platform",grant.platform()));
        if (rows.size() != keys.size()) throw invalid();
        return project(rows, grant.tenant());
    }

    private List<Map<String, Object>> project(List<Map<String, Object>> rows, long tenant) {
        List<Map<String, Object>> list = new ArrayList<>(rows.size());
        for (var row : rows) {
            JsonNode snapshot = binding(row, tenant);
            Map<String, Object> value = new LinkedHashMap<>();
            value.put("resourceKey", row.get("resource_key"));
            value.put("resourceId", row.get("resource_id").toString());
            value.put("assetId", row.get("resource_id").toString());
            value.put("kind", ArtResourceManifestVerifier.LIGHTING.equals(snapshot.path("content_format").asText()) ? "LIGHTING" : "unity-model");
            value.put("revision", row.get("resource_revision").toString());
            value.put("contentHash", row.get("content_hash"));
            value.put("manifestSha256", row.get("manifest_sha256"));
            for (String key : List.of("content_format", "platform", "app_compatibility", "manifest_path")) {
                String target = switch (key) { case "content_format" -> "contentFormat"; case "app_compatibility" -> "appCompatibility";
                    case "manifest_path" -> "manifestPath"; default -> key; };
                value.put(target, snapshot.path(key).asText());
            }
            list.add(value);
        }
        return list;
    }

    /** 清单 IO 不持有数据库事务，结束后再校验准入，撤销后不得继续签发新地址。 */
    public Map<String, String> file(String token, String resourceKey, String path) {
        var grant = tickets.authorizeResources(token);
        if (resourceKey == null || resourceKey.isBlank() || resourceKey.length() > 160) throw new ServiceException(400, "资源键无效");
        ArtResourceManifestVerifier.requirePath(path);
        var rows = jdbc.queryForList(SELECT + " AND b.resource_key=?", grant.publicationId(), grant.tenant(),grant.platform(), resourceKey);
        if (rows.size() != 1) throw new ServiceException(404, "发布中不存在该资源");
        var row = rows.get(0);
        return signFixed(row,grant.tenant(),path,token,grant,null);
    }

    /** 登录草稿只读取已登记的平台修订。场景未删除、租户及资源授权每次都重新核验。 */
    private List<Map<String,Object>> draftRows(JsonNode body,long tenant,Set<String> keys) {
        var scene=body.path("sceneId");var revision=body.path("revisionNo");String platform=body.path("platform").asText();
        if (!scene.isTextual() || !ArtResourceManifestVerifier.positiveId(scene.asText()) || !revision.isInt() || revision.asInt()<1
                || keys.isEmpty() || keys.size()>256 || !ArtResourceManifestVerifier.PLATFORMS.contains(platform)) throw invalid();
        String sql="""
                SELECT b.*,o.resource_scope,o.tenant_id resource_tenant_id,o.after_snapshot snapshot_json,
                       o.after_snapshot committed_snapshot,r.id visible_id,o.id committed_id,
                       r.resource_scope visible_scope,r.tenant_id visible_tenant
                FROM wx_3d_scene_revision_resource b
                JOIN wx_3d_scene s ON s.tenant_id=b.tenant_id AND s.id=b.scene_id AND s.deleted=0
                JOIN wx_3d_scene_revision v ON v.tenant_id=b.tenant_id AND v.scene_id=b.scene_id AND v.revision_no=b.revision_no
                JOIN wx_3d_resource_operation o ON o.id=b.operation_id AND o.resource_id=b.resource_id
                     AND o.committed_revision=b.resource_revision AND o.status='COMMITTED'
                JOIN wx_3d_resource r ON r.id=b.resource_id
                     AND r.del_flag='0' AND r.content_state='READY'
                WHERE b.tenant_id=:tenant AND b.scene_id=:scene AND b.revision_no=:revision AND b.platform=:platform
                     AND b.resource_key IN (:keys) ORDER BY b.resource_key
                """;
        var rows=new NamedParameterJdbcTemplate(jdbc).queryForList(sql,Map.of("tenant",tenant,"scene",scene.asText(),
                "revision",revision.asInt(),"platform",platform,"keys",keys));
        if (rows.size()!=keys.size()) throw invalid();
        for (var row:rows) {
            // 历史资源表和操作表的文本排序规则不同。按资源主键关联，在读取快照和签发前逐字核对归属。
            if (row.get("resource_scope")==null || !row.get("resource_scope").equals(row.get("visible_scope"))
                    || row.get("resource_tenant_id")==null || !row.get("resource_tenant_id").equals(row.get("visible_tenant"))) throw invalid();
            try {
                var snapshot=parser.parse(text(row.get("snapshot_json")).getBytes(StandardCharsets.UTF_8)).path("resource");
                row.put("content_hash",snapshot.path("content_hash").asText());
                row.put("manifest_sha256",snapshot.path("manifest_sha256").asText());
            } catch (Exception e) { throw invalid(); }
        }
        return rows;
    }

    public Map<String,Object> draftResources(JsonNode body) {
        var actor=access.actor();
        var input=body.path("resourceKeys");
        if (!input.isArray() || input.size()>256) throw invalid();
        Set<String> keys=new LinkedHashSet<>();
        for (var key:input) if (!key.isTextual() || key.asText().isBlank() || !keys.add(key.asText())) throw invalid();
        return Map.of("sceneId",body.path("sceneId").asText(),"revisionNo",body.path("revisionNo").asInt(),
                "platform",body.path("platform").asText(),"resources",project(draftRows(body,actor.tenant(),keys),actor.tenant()));
    }

    public Map<String,String> draftFile(JsonNode body) {
        var actor=access.actor();
        String path=body.path("path").asText(); ArtResourceManifestVerifier.requirePath(path);
        var row=draftRows(body,actor.tenant(),Set.of(body.path("resourceKey").asText())).get(0);
        if (!row.get("resource_id").toString().equals(body.path("resourceId").textValue())
                || !row.get("resource_revision").toString().equals(body.path("revision").textValue())
                || !row.get("manifest_sha256").equals(body.path("manifestSha256").textValue())) throw invalid();
        return signFixed(row,actor.tenant(),path,null,null,body);
    }

    /** 票据与登录草稿共用主清单、共享包位置和文件白名单校验。 */
    private Map<String,String> signFixed(Map<String,Object> row,long tenant,String path,String token,
                                         ScenePublicationTicketService.ResourceGrant grant,JsonNode draft) {
        JsonNode snapshot = binding(row, tenant);
        String prefix = snapshot.path("storage_prefix").asText(), manifest = snapshot.path("manifest_path").asText();
        // 主清单请求一次返回同一操作的全部逻辑清单，并签发真实入口包。其他请求仅能访问物理包。
        String inline=null;
        List<ArtResourceManifestVerifier.FileSpec> files;
        if (ArtResourceManifestVerifier.LIGHTING.equals(snapshot.path("content_format").asText())) {
            var metadata=store.lighting(prefix);
            var main=resources.verifiedLighting(snapshot,metadata);
            if (snapshot.has("lightingProfile") && !snapshot.path("lightingProfile").path("resourceKey").asText()
                    .equals(row.get("resource_key"))) throw invalid();
            files=metadata.packages(main);
            if (path.equals(manifest)) {
                inline=metadata.response();
                path=main.entry().get("packagePath");
            }
        } else files = resources.verifiedSnapshotFiles(snapshot, row.get("resource_id").toString(), row.get("content_hash").toString(), prefix, manifest);
        // 两类共享存储均按冻结清单授权，签名映射到该修订实际引用的对象路径。
        String objectPath = path;
        if (!path.equals(manifest)) {
            String requested=path;
            var member = files.stream().filter(file -> file.path().equals(requested)).findFirst()
                    .orElseThrow(() -> new ServiceException(404, "文件不属于发布资源清单"));
            if (ArtResourceBindingManifest.isSharedFormat(snapshot.path("content_format").asText())) {
                String domain = shared.revisionDomain(row.get("resource_id").toString(), row.get("resource_revision").toString(),
                        row.get("resource_scope").toString(), row.get("resource_tenant_id").toString(), snapshot);
                var location = shared.location(domain, member);
                prefix = location.prefix();
                objectPath = location.path();
            } else {
                var sharedPackage = resources.sharedPackageForPath(snapshot, path, files);
                if (sharedPackage != null) {
                    prefix = sharedPackage.prefix();
                    objectPath = sharedPackage.objectPath();
                    member = new ArtResourceManifestVerifier.FileSpec(objectPath, member.size(), member.sha256());
                }
                store.verifyAvailable(prefix, member);
            }
        }
        Map<String,String> signed;
        if (draft!=null) {
            var current=draftRows(draft,access.actor().tenant(),Set.of(draft.path("resourceKey").asText())).get(0);
            if (!current.get("operation_id").equals(row.get("operation_id"))) throw invalid();
            signed=signer.sign(prefix,objectPath);
        } else {
            var current = tickets.authorizeResources(token);
            if (!current.equals(grant)) throw new ServiceException(401, "访问票据已失效");
            signed = signer.signUntil(prefix, objectPath, current.expiresAt());
        }
        if (inline!=null) return Map.of("fileUrl",signed.get("manifestUrl"),"downloadExpiresAt",signed.get("downloadExpiresAt"),
                LightingMetadata.FIELD,inline);
        return Map.of("fileUrl", signed.get("manifestUrl"), "downloadExpiresAt", signed.get("downloadExpiresAt"));
    }

    private JsonNode binding(Map<String, Object> row, long tenant) {
        String scope = Objects.toString(row.get("resource_scope"), ""), owner = Objects.toString(row.get("resource_tenant_id"), "");
        if (row.get("visible_id") == null || row.get("committed_id") == null
                || !("GLOBAL_SYSTEM".equals(scope) && "0".equals(owner) || "TENANT_SHARED".equals(scope) && Long.toString(tenant).equals(owner))) throw invalid();
        try {
            String saved = text(row.get("snapshot_json"));
            if (!saved.equals(text(row.get("committed_snapshot")))) throw invalid();
            JsonNode value = parser.parse(saved.getBytes(StandardCharsets.UTF_8)).path("resource");
            if (!row.get("resource_id").toString().equals(value.path("id").asText())
                    || !row.get("resource_revision").toString().equals(value.path("current_revision").asText())
                    || !row.get("content_hash").equals(value.path("content_hash").asText())
                    || !row.get("manifest_sha256").equals(value.path("manifest_sha256").asText())
                    || !"READY".equals(value.path("content_state").asText()) || !"0".equals(value.path("del_flag").asText())
                    || !value.path("platform").asText().equals(row.get("platform")) || value.path("app_compatibility").asText().isBlank()) throw invalid();
            ArtResourceObjectStore.objectKey(value.path("storage_prefix").asText(), value.path("manifest_path").asText());
            return value;
        } catch (Exception error) { throw invalid(); }
    }

    private static String text(Object value) throws Exception {
        return value instanceof Clob clob ? clob.getSubString(1, Math.toIntExact(clob.length()))
                : value instanceof byte[] bytes ? new String(bytes, StandardCharsets.UTF_8) : Objects.toString(value, "");
    }
    private static ServiceException invalid() { return new ServiceException(409, "发布固定资源引用已失效"); }
}
