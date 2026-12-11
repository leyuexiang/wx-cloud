package cn.iocoder.wx.module.dimensions.service;

import cn.iocoder.wx.framework.common.exception.ServiceException;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.annotation.Resource;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.*;

import static cn.iocoder.wx.module.dimensions.exception.ArtResourceErrorCode.*;

/**
 * Unity 物理包的唯一登记边界。包对象按受控归属与内容身份保存一份，模型修订通过包编号共享只读路径。
 * 包记录独立于模型操作，完成后即可供多个单资源事务引用；本服务不执行多模型发布。
 */
@Service
public class ArtResourcePackageService {
    private static final String PACKAGE_PATH = "package.ab";
    private static final String SELECT_IDENTITY = "SELECT * FROM wx_3d_resource_package WHERE resource_scope=? AND tenant_id=? "
            + "AND unity_project_key=? AND platform=? AND app_compatibility=? AND package_sha256=?";

    @Resource private JdbcTemplate jdbc;
    @Resource private ArtResourceAccess access;
    @Resource private ArtResourceService resources;
    @Resource private ArtResourceUploadSigner signer;
    @Resource private ArtResourceObjectStore store;

    public record SharedPackage(String id, String scope, String owner, String projectKey, String platform,
                                String compatibility, String sha256, long size, String prefix, String objectPath, String state) {}

    /**
     * 以声明摘要查询或创建包记录。摘要只用于去重提示；只有完成接口回读并校验真实对象后状态才会变为 READY。
     * 并发创建由数据库唯一键裁决，重复调用返回已有包编号，不为每个模型创建副本。
     */
    public Map<String, Object> ensureUnity(JsonNode body) {
        fields(body, Set.of("operationType", "unityProjectKey", "packageSha256", "packageSize", "platform", "appCompatibility"));
        String operationType = text(body, "operationType", 16);
        if (!Set.of("CREATE", "REPLACE").contains(operationType)) bad();
        resources.requireUnityOperationPermission(operationType);

        String project = text(body, "unityProjectKey", 64);
        if (!project.matches("[A-Za-z0-9._-]{1,64}")) bad();
        String digest = text(body, "packageSha256", 64);
        if (!ArtResourceManifestVerifier.digest(digest)) bad();
        if (!body.path("packageSize").isIntegralNumber() || !body.path("packageSize").canConvertToLong()) bad();
        long size = body.path("packageSize").asLong();
        if (size < 1 || size > ArtResourceManifestVerifier.MAX_FILE_BYTES) bad();
        String platform = text(body, "platform", 20);
        String compatibility = text(body, "appCompatibility", 128);
        if (!"WebGL".equals(platform) || compatibility.codePoints().anyMatch(Character::isWhitespace)) bad();

        var actor = access.actor();
        String scope = access.unityModelScope(actor);
        String owner = "GLOBAL_SYSTEM".equals(scope) ? "0" : Long.toString(actor.tenant());
        access.maintain(actor, scope, owner);
        var existing = jdbc.queryForList(SELECT_IDENTITY, scope, owner, project, platform, compatibility, digest);
        if (!existing.isEmpty()) return ensureExisting(existing.get(0), size);

        String id = UUID.randomUUID().toString();
        String prefix = finalPrefix(scope, owner, id);
        try {
            // 首次登记直接由唯一键仲裁，避免先锁定不存在的记录，使并发登记争抢同一索引间隙。
            jdbc.update("""
                    INSERT INTO wx_3d_resource_package(id,resource_scope,tenant_id,unity_project_key,platform,
                        app_compatibility,package_sha256,package_size,storage_prefix,object_path,upload_state,operator_id)
                    VALUES(?,?,?,?,?,?,?,?,?,?, 'UPLOADING',?)
                    """, id, scope, owner, project, platform, compatibility, digest, size, prefix, PACKAGE_PATH, actor.user());
        } catch (DuplicateKeyException duplicate) {
            // 冲突语句结束后重新读取胜出的登记，始终为同一物理包签发同一暂存路径。
            var rows = jdbc.queryForList(SELECT_IDENTITY, scope, owner, project, platform, compatibility, digest);
            if (rows.size() != 1) throw ServiceException.of(RETRYABLE_DEPENDENCY);
            return ensureExisting(rows.get(0), size);
        }
        var created = new SharedPackage(id, scope, owner, project, platform, compatibility, digest, size, prefix, PACKAGE_PATH, "UPLOADING");
        return ensureResponse(created, stagingPrefix(scope, owner, id));
    }

    /**
     * 服务端回读暂存包并冻结到不可覆盖的共享前缀。数据库不持有长事务等待对象存储；重复完成先校验最终对象，
     * 因而可恢复“冻结已成功、状态回写前进程中断”的窗口。
     */
    public Map<String, Object> completeUnity(String packageId, JsonNode body) {
        fields(body, Set.of("operationType"));
        String operationType = text(body, "operationType", 16);
        if (!Set.of("CREATE", "REPLACE").contains(operationType)) bad();
        var actor = access.actor();
        String id = uuid(packageId);
        var rows = jdbc.queryForList("SELECT * FROM wx_3d_resource_package WHERE id=?", id);
        if (rows.size() != 1) throw ServiceException.of(NOT_VISIBLE);
        var shared = normalize(rows.get(0));
        authorize(shared, actor);
        resources.requireUnityOperationPermission(operationType);
        if ("READY".equals(shared.state())) return packageResponse(shared, false);

        String staging = stagingPrefix(shared.scope(), shared.owner(), shared.id());
        var file = new ArtResourceManifestVerifier.FileSpec(PACKAGE_PATH, shared.size(), shared.sha256());
        String frozenKey = ArtResourceObjectStore.objectKey(shared.prefix(), shared.objectPath());
        if (store.exists(frozenKey)) {
            // 冻结成功后即使暂存已清理，也能靠最终对象的真实摘要恢复登记状态。
            store.verifyObject(frozenKey, file);
        } else {
            try {
                store.freeze(staging, shared.prefix(), List.of(file));
            } catch (ServiceException conflict) {
                if (!Objects.equals(conflict.getCode(), IDEMPOTENCY_CONFLICT.getCode())) throw conflict;
                // 另一个完成请求或迟到恢复已冻结相同内容时，只接受摘要完全一致的对象。
                store.verifyObject(frozenKey, file);
            }
        }
        jdbc.update("UPDATE wx_3d_resource_package SET upload_state='READY',ready_time=CURRENT_TIMESTAMP(3) "
                + "WHERE id=? AND upload_state<>'READY'", id);
        return packageResponse(shared, false);
    }

    /** 创建/提交单资源操作时校验包的归属、项目和兼容身份，禁止把别的租户或项目的对象接入当前模型。 */
    SharedPackage requireReady(String id, String scope, String owner, String project) {
        var rows = jdbc.queryForList("SELECT * FROM wx_3d_resource_package WHERE id=? AND resource_scope=? AND tenant_id=? "
                + "AND unity_project_key=? AND upload_state='READY'", uuid(id), scope, owner, project);
        if (rows.size() != 1) throw ServiceException.of(INVALID_OPERATION_STATE);
        return normalize(rows.get(0));
    }

    /** 快照读路径按当时记录的归属、项目和兼容身份解析共享对象，不跟随资源当前指针漂移。 */
    SharedPackage requireSnapshotPackage(String id, JsonNode resource) {
        var rows = jdbc.queryForList("SELECT * FROM wx_3d_resource_package WHERE id=? AND resource_scope=? AND tenant_id=? "
                        + "AND unity_project_key=? AND platform=? AND app_compatibility=? AND upload_state='READY'",
                uuid(id), resource.path("resource_scope").asText(), resource.path("tenant_id").asText(),
                resource.path("unity_project_key").asText(), resource.path("platform").asText(),
                resource.path("app_compatibility").asText());
        if (rows.size() != 1) throw ServiceException.of(SNAPSHOT_UNAVAILABLE);
        return normalize(rows.get(0));
    }

    private Map<String, Object> ensureResponse(SharedPackage shared, String staging) {
        boolean upload = !"READY".equals(shared.state());
        var result = new LinkedHashMap<String, Object>();
        result.put("packageId", shared.id());
        result.put("status", upload ? "UPLOADING" : "READY");
        result.put("uploadRequired", upload);
        if (upload) {
            result.put("uploadUrl", signer.sign(staging, PACKAGE_PATH));
            result.put("method", "PUT");
            result.put("requiredHeaders", Map.of("Content-Type", "application/octet-stream"));
        }
        return result;
    }

    private static Map<String, Object> packageResponse(SharedPackage shared, boolean uploadRequired) {
        return Map.of("packageId", shared.id(), "status", "READY", "uploadRequired", uploadRequired);
    }

    private void authorize(SharedPackage shared, ArtResourceAccess.Actor actor) {
        String scope = access.unityModelScope(actor);
        String owner = "GLOBAL_SYSTEM".equals(scope) ? "0" : Long.toString(actor.tenant());
        if (!scope.equals(shared.scope()) || !owner.equals(shared.owner())) throw ServiceException.of(NOT_VISIBLE);
        access.maintain(actor, shared.scope(), shared.owner());
    }

    private Map<String, Object> ensureExisting(Map<String, Object> row, long expectedSize) {
        var shared = normalize(row);
        if (shared.size() != expectedSize) throw ServiceException.of(CHECKSUM_MISMATCH);
        return ensureResponse(shared, stagingPrefix(shared.scope(), shared.owner(), shared.id()));
    }

    private static SharedPackage normalize(Map<String, Object> row) {
        return new SharedPackage(row.get("id").toString(), row.get("resource_scope").toString(),
                row.get("tenant_id").toString(), row.get("unity_project_key").toString(), row.get("platform").toString(),
                row.get("app_compatibility").toString(), row.get("package_sha256").toString(),
                ((Number) row.get("package_size")).longValue(), row.get("storage_prefix").toString(), row.get("object_path").toString(),
                row.get("upload_state").toString());
    }

    private static String finalPrefix(String scope, String owner, String id) {
        return "resources/shared-packages/" + scope + "/" + owner + "/" + id + "/";
    }

    private static String stagingPrefix(String scope, String owner, String id) {
        return "resources/staging/shared-packages/" + scope + "/" + owner + "/" + id + "/";
    }

    private static String uuid(String value) {
        try {
            UUID id = UUID.fromString(value);
            String canonical = id.toString();
            if (!canonical.equals(value)) bad();
            return canonical;
        } catch (RuntimeException error) { bad(); return null; }
    }

    private static String text(JsonNode node, String key, int max) {
        JsonNode value = node == null ? null : node.get(key);
        if (value == null || !value.isTextual() || value.asText().isBlank() || value.asText().length() > max) bad();
        return value.asText();
    }

    private static void fields(JsonNode node, Set<String> fields) {
        if (node == null || !node.isObject() || node.size() != fields.size()) bad();
        node.fieldNames().forEachRemaining(key -> { if (!fields.contains(key)) bad(); });
    }

    private static void bad() { throw new ServiceException(400, "共享资源包请求格式无效"); }
}
