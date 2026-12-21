package cn.iocoder.wx.module.dimensions.service;

import cn.iocoder.wx.framework.common.exception.ServiceException;
import cn.iocoder.wx.framework.security.core.service.SecurityFrameworkService;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import jakarta.annotation.Resource;
import java.time.*;
import java.sql.Timestamp;
import java.util.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import static cn.iocoder.wx.module.dimensions.exception.ArtResourceErrorCode.*;

/** JDBC专用范围查询：每次访问显式限定所有者，不修改全局租户拦截配置。 */
@Service
public class ArtResourceService {
    @Resource private JdbcTemplate jdbc;
    @Resource private ArtResourceAccess access;
    @Resource private ArtResourceDownloadSigner signer;
    @Resource private ArtResourceObjectStore store;
    @Resource private ArtResourceManifestVerifier verifier;
    @Resource private ModelResourceManifestVerifier modelVerifier;
    @Resource private ArtResourcePackageService packages;
    @Resource private Dim3dModelWriteService modelWriter;
    @Resource private ObjectMapper json;
    @Resource private PlatformTransactionManager transactions;
    @Resource private ArtSharedArtifactStore shared;
    private final ArtResourceBindingManifest bindings = new ArtResourceBindingManifest();
    @Resource private SecurityFrameworkService security;
    private static final String VISIBLE = " ((resource_scope='GLOBAL_SYSTEM' AND tenant_id='0') OR (resource_scope='TENANT_SHARED' AND tenant_id=?)) ";
    private static final String SUMMARY = "id,resource_name,resource_type,resource_scope,current_revision,content_hash,content_format";

    public Map<String,Object> page(int number, int size) {
        var actor=access.actor();
        if(number<1 || number>1000 || size<1 || size>100) throw new ServiceException(400,"分页范围无效");
        String predicate=" FROM wx_3d_resource WHERE del_flag='0' AND content_state='READY' AND "+VISIBLE;
        String owner=Long.toString(actor.tenant());
        Long total=jdbc.queryForObject("SELECT COUNT(*)"+predicate,Long.class,owner);
        var rows=jdbc.queryForList("SELECT "+SUMMARY+predicate+" ORDER BY id DESC LIMIT ? OFFSET ?",owner,size,(number-1)*size);
        applyDirectoryNames(rows);
        return Map.of("list",rows.stream().map(this::summary).toList(),"total",total==null?0:total);
    }
    public Map<String,Object> current(String id) {
        return current(id, null);
    }
    /** 新格式须由客户端显式协商；不能给仍在运行的旧 Player 静默投递多入口描述。 */
    public Map<String,Object> current(String id, String acceptedFormats) {
        var actor=access.actor();
        var row=visible(id,actor,false);
        if(!"READY".equals(row.get("content_state"))) throw ServiceException.of(NOT_VISIBLE);
        String format = Objects.toString(row.get("content_format"), "");
        // 光照只能按场景授权的固定修订打开，没有可签发的独立主清单对象。
        if (ArtResourceManifestVerifier.LIGHTING.equals(format)) throw ServiceException.of(INCOMPATIBLE_PLAYER);
        if (ArtResourceBindingManifest.isSharedFormat(format) &&
                (acceptedFormats == null || acceptedFormats.length() > 256 ||
                 !Arrays.asList(acceptedFormats.split(",", -1)).contains(format)))
            throw ServiceException.of(INCOMPATIBLE_PLAYER);
        applyDirectoryNames(List.of(row));
        var out=summary(row); out.remove("resourceType");
        for(String key:List.of("manifest_sha256","content_format","platform","app_compatibility"))
            out.put(camel(key),row.get(key));
        out.putAll(signer.sign((String)row.get("storage_prefix"),(String)row.get("manifest_path")));
        return out;
    }
    /** 新资源的展示名称由规范目录维护，内容修订与主表历史制作名保持独立；分页一次批量查询。 */
    private void applyDirectoryNames(List<Map<String,Object>> rows) {
        var ids = rows.stream().filter(row -> ArtResourceBindingManifest.isSharedFormat(row.get("content_format")))
                .map(row -> row.get("id")).toList();
        if (ids.isEmpty()) return;
        Map<String,String> names = new HashMap<>();
        for (var row : jdbc.queryForList("SELECT s.resource_id,m.model_name FROM wx_3d_art_source s JOIN wx_3d_resource r ON r.id=s.resource_id " +
                "JOIN wx_3d_model m ON m.id=s.directory_id AND m.resource_id=s.resource_id AND m.tenant_id=r.tenant_id AND m.del_flag='0' WHERE s.resource_id IN (" +
                String.join(",", Collections.nCopies(ids.size(), "?")) + ")", ids.toArray())) names.put(row.get("resource_id").toString(), row.get("model_name").toString());
        for (var row : rows) if (ArtResourceBindingManifest.isSharedFormat(row.get("content_format"))) {
            String name = names.get(row.get("id").toString());
            if (name == null) throw ServiceException.of(NOT_VISIBLE);
            row.put("resource_name", name);
        }
    }

    /**
     * 为已固定内容的闭包文件签发地址。替换后的旧场景仍按原修订读取，续签也不跟随当前指针。
     * 每次先校验资源现时可见性，再核对同范围的已提交快照及清单成员，不能签发任意兄弟文件。
     */
    public Map<String,String> file(String id, String revision, String contentHash, String path) {
        var actor=access.actor();
        var row=visible(id,actor,false);
        if(!"READY".equals(row.get("content_state"))) throw ServiceException.of(NOT_VISIBLE);
        long pinnedRevision=revision(revision);
        if(pinnedRevision==0 || !ArtResourceManifestVerifier.digest(contentHash)) bad();
        ArtResourceManifestVerifier.requirePath(path);
        JsonNode snapshot = committedSnapshot(id, revision, contentHash, row);
        String prefix=snapshot.path("storage_prefix").asText(), manifest=snapshot.path("manifest_path").asText();
        if (ArtResourceManifestVerifier.LIGHTING.equals(snapshot.path("content_format").asText()))
            throw ServiceException.of(INCOMPATIBLE_PLAYER);
        var files=verifiedSnapshotFiles(snapshot,id,contentHash,prefix,manifest);
        if(!path.equals(manifest) && files.stream().noneMatch(file->file.path().equals(path)))
            throw ServiceException.of(NOT_VISIBLE);
        if (ArtResourceBindingManifest.isSharedFormat(snapshot.path("content_format").asText()) && !path.equals(manifest)) {
            var member = files.stream().filter(file -> file.path().equals(path)).findFirst().orElseThrow();
            String domain = shared.revisionDomain(id, revision, row.get("resource_scope").toString(), row.get("tenant_id").toString(), snapshot);
            return shared.sign(domain, member);
        }
        // 包入口仍以清单中的逻辑路径授权，但签名落到包表保存的唯一对象路径；多条模型资源因此读取同一包文件。
        var shared=sharedPackageForPath(snapshot,path,files);
        var signed=shared==null?signer.sign(prefix,path):signer.sign(shared.prefix(),shared.objectPath());
        return Map.of("fileUrl",signed.get("manifestUrl"),"downloadExpiresAt",signed.get("downloadExpiresAt"));
    }

    /** 原模型预览调用仍按已校验的入口签发下载地址，单次仅校验一份清单。 */
    public Map<String, String> modelPreview(String id) {
        var entry = modelEntry(id);
        var signed = signer.sign(entry.prefix(), entry.path());
        return Map.of("modelFileUrl", signed.get("manifestUrl"), "downloadExpiresAt", signed.get("downloadExpiresAt"),
                "resourceRelativePath", entry.relativePath());
    }

    /** 文件详情只读取可信入口的相对路径，查询元信息时无需生成临时下载签名。 */
    public String modelRelativePath(String id) {
        return modelEntry(id).relativePath();
    }

    /** 路径元信息与原预览共用可见性、已提交修订及完整清单校验，避免两套授权规则漂移。 */
    private ModelEntry modelEntry(String id) {
        var row = visible(id, access.actor(), false);
        if (!"READY".equals(row.get("content_state")) || !"MODEL".equals(row.get("resource_type"))) {
            throw ServiceException.of(NOT_VISIBLE);
        }
        String revision = Objects.toString(row.get("current_revision"), "");
        String hash = Objects.toString(row.get("content_hash"), "");
        if (revision(revision) == 0 || !ArtResourceManifestVerifier.digest(hash)) {
            throw ServiceException.of(SNAPSHOT_UNAVAILABLE);
        }
        JsonNode snapshot = committedSnapshot(id, revision, hash, row);
        String prefix = snapshot.path("storage_prefix").asText();
        String manifest = snapshot.path("manifest_path").asText();
        String manifestSha = snapshot.path("manifest_sha256").asText();
        byte[] bytes = store.readManifest(prefix, manifest);
        if ("unity.assetbundle.v1".equals(snapshot.path("content_format").asText())) {
            // 原生受管模型的文件详情只提供已校验的包入口元信息，真正下载仍使用播放器签发链路。
            var checked = verifier.verify(bytes, id, manifestSha, manifest);
            if (!"MODEL".equals(checked.kind()) || !hash.equals(checked.contentHash())
                    || !"WebGL".equals(snapshot.path("platform").asText())
                    || !checked.compatibility().equals(snapshot.path("app_compatibility").asText())) {
                throw ServiceException.of(CHECKSUM_MISMATCH);
            }
            String packagePath=checked.entry().get("packagePath");
            var shared=sharedPackageForPath(snapshot,packagePath,checked.files());
            return shared==null?new ModelEntry(prefix,packagePath):new ModelEntry(shared.prefix(),shared.objectPath());
        }
        var checked = modelVerifier.verify(bytes, id, manifestSha, manifest);
        // 入口、格式、运行平台和兼容标识均以已提交快照为准，失配时拒绝提供路径或下载授权。
        if (!hash.equals(checked.contentHash()) || !checked.contentFormat().equals(snapshot.path("content_format").asText())
                || !"WebGL".equals(snapshot.path("platform").asText())
                || !checked.compatibility().equals(snapshot.path("app_compatibility").asText())) {
            throw ServiceException.of(CHECKSUM_MISMATCH);
        }
        return new ModelEntry(prefix, checked.modelPath());
    }

    /** 冻结存储前缀与清单入口分别保留，签名使用两段原值，相对路径仅补齐一处分隔符。 */
    private record ModelEntry(String prefix, String path) {
        private String relativePath() {
            return prefix + (prefix.endsWith("/") ? "" : "/") + path;
        }
    }

    /** 只有已提交清单声明的同一逻辑入口可解析到共享对象，并再次比对包表中的不可变摘要。 */
    ArtResourcePackageService.SharedPackage sharedPackageForPath(JsonNode snapshot, String path,
            List<ArtResourceManifestVerifier.FileSpec> files) {
        if(!snapshot.hasNonNull("shared_package_id"))return null;
        String sharedPath=snapshot.path("shared_package_path").asText();
        if(sharedPath.isBlank())throw ServiceException.of(SNAPSHOT_UNAVAILABLE);
        if(!sharedPath.equals(path))return null;
        var declared=files.stream().filter(file->file.path().equals(path)).findFirst().orElse(null);
        if(declared==null)throw ServiceException.of(INVALID_CLOSURE);
        var shared=packages.requireSnapshotPackage(snapshot.path("shared_package_id").asText(),snapshot);
        if(declared.size()!=shared.size()||!declared.sha256().equals(shared.sha256()))
            throw ServiceException.of(CHECKSUM_MISMATCH);
        return shared;
    }

    /** 文件读取与目录预览共用同一提交快照检查，不能对未提交版本或失配摘要签发地址。 */
    private JsonNode committedSnapshot(String id, String revision, String contentHash, Map<String, Object> row) {
        var snapshots=jdbc.queryForList("SELECT after_snapshot FROM wx_3d_resource_operation WHERE resource_id=? AND committed_revision=? AND status='COMMITTED' AND resource_scope=? AND tenant_id=?",
                id(id),revision(revision),row.get("resource_scope"),row.get("tenant_id"));
        if(snapshots.size()!=1 || snapshots.get(0).get("after_snapshot")==null) throw ServiceException.of(SNAPSHOT_UNAVAILABLE);
        Object saved=snapshots.get(0).get("after_snapshot");
        JsonNode snapshot;
        try {
            String text=saved instanceof java.sql.Clob clob?clob.getSubString(1,Math.toIntExact(clob.length())):
                saved instanceof byte[] bytes?new String(bytes,StandardCharsets.UTF_8):saved.toString();
            snapshot=verifier.parse(text.getBytes(StandardCharsets.UTF_8)).path("resource");
        } catch(ServiceException ex) { throw ex; }
        catch(Exception ex) { throw ServiceException.of(INVALID_CLOSURE); }
        if(!id.equals(snapshot.path("id").asText()) || !revision.equals(snapshot.path("current_revision").asText()) ||
            !contentHash.equals(snapshot.path("content_hash").asText()) || !"READY".equals(snapshot.path("content_state").asText()) ||
            !"0".equals(snapshot.path("del_flag").asText())) throw ServiceException.of(SNAPSHOT_UNAVAILABLE);
        return snapshot;
    }
    /** 包内复用同一清单校验；匿名发布入口须先证明冻结引用及票据范围。 */
    List<ArtResourceManifestVerifier.FileSpec> verifiedSnapshotFiles(
            JsonNode snapshot,String id,String contentHash,String prefix,String manifest) {
        // 必须从请求的修订判断格式，资源当前指针可能已被替换。旧快照沿用热更验证。
        String format=snapshot.path("content_format").asText("unity.assetbundle.v1");
        String digest=snapshot.path("manifest_sha256").asText();
        switch(format) {
            case ArtResourceBindingManifest.FORMAT, ArtResourceArtifactSetVerifier.BAKED_SCENE_FORMAT -> {
                var checked=bindings.verifyStored(store.readManifest(prefix,manifest),id,digest,manifest,format);
                if(!contentHash.equals(checked.contentHash()) || !checked.platform().equals(snapshot.path("platform").asText()) ||
                        !checked.compatibility().equals(snapshot.path("app_compatibility").asText())) throw ServiceException.of(CHECKSUM_MISMATCH);
                return checked.files();
            }
            case ArtResourceManifestVerifier.LIGHTING -> {
                var metadata=store.lighting(prefix);
                return metadata.packages(verifiedLighting(snapshot,metadata));
            }
            case "unity.assetbundle.v1" -> {
                var checked=verifier.verify(store.readManifest(prefix,manifest),id,digest,manifest);
                // 历史快照缺省字段保持兼容；有明确平台/兼容标识时必须与真实清单一致。
                if(!contentHash.equals(checked.contentHash())
                        || !format.equals(checked.format()) || snapshot.has("platform") && !checked.platform().equals(snapshot.path("platform").asText())
                        || snapshot.has("app_compatibility") && !checked.compatibility().equals(snapshot.path("app_compatibility").asText()))
                    throw ServiceException.of(CHECKSUM_MISMATCH);
                return checked.files();
            }
            case "model.gltf.v1", "model.glb.v1" -> {
                var checked=modelVerifier.verify(store.readManifest(prefix,manifest),id,digest,manifest);
                if(!contentHash.equals(checked.contentHash()) || !format.equals(checked.contentFormat()) ||
                        !"WebGL".equals(snapshot.path("platform").asText()) ||
                        !checked.compatibility().equals(snapshot.path("app_compatibility").asText()))
                    throw ServiceException.of(CHECKSUM_MISMATCH);
                return checked.files();
            }
            default -> throw ServiceException.of(INVALID_CLOSURE);
        }
    }
    ArtResourceManifestVerifier.Verified verifiedLighting(JsonNode snapshot, LightingMetadata metadata) {
        String path=snapshot.path("manifest_path").asText();
        if (!LightingMetadata.MAIN.equals(path)) throw ServiceException.of(INVALID_CLOSURE);
        var main=verifier.verify(metadata.read(path),snapshot.path("id").asText(),snapshot.path("manifest_sha256").asText(),path);
        if (!main.contentHash().equals(snapshot.path("content_hash").asText()) ||
                !main.format().equals(snapshot.path("content_format").asText()) ||
                !main.platform().equals(snapshot.path("platform").asText()) ||
                !main.compatibility().equals(snapshot.path("app_compatibility").asText()))
            throw ServiceException.of(CHECKSUM_MISMATCH);
        var light = ArtResourceClosureVerifier.inspectLighting(main, metadata, verifier).light();
        LightingProfiles.verifyProof(snapshot, "scene-lighting/" + light.path("sceneId").asText(), LightingProfiles.sidecar(light));
        return main;
    }

    public Map<String,Object> create(JsonNode body) {
        return create(body,false);
    }
    /** 模型导入复用既有权限、身份及事务；标记由服务端决定，客户端不得声明。 */
    public Map<String,Object> createModelImport(JsonNode body) {
        return create(body,true);
    }
    private Map<String,Object> create(JsonNode body, boolean modelImport) {
        return create(body, modelImport, null);
    }

    /**
     * 来自 Unity 专用入口的绑定信息和服务器资源身份分开校验，调用方不能指定来源或归属。
     * 匹配与写入共享身份范围及编号语义。旧原生发布入口保留其原有不带绑定的创建行为。
     */
    public Map<String,Object> createUnity(JsonNode body) {
        String type = text(body, "operationType", 16);
        boolean creating = "CREATE".equals(type);
        if (!creating && !"REPLACE".equals(type)) bad();
        // 新版 Unity 工作台的所有创建与替换都必须先登记共享包；旧单模型上传正文不再接受。
        if(!body.hasNonNull("sharedPackageId")||!body.hasNonNull("sharedPackagePath")||!body.hasNonNull("modelData"))bad();
        var accepted = new HashSet<>(creating
                ? Set.of("operationId", "operationType", "metadata", "unityProjectKey", "unityResourceId", "unityPrefabGuid")
                : Set.of("operationId", "operationType", "resourceId", "expectedRevision", "unityProjectKey", "unityResourceId", "unityPrefabGuid"));
        accepted.addAll(Set.of("sharedPackageId", "sharedPackagePath", "modelData"));
        fields(body, accepted);
        var binding = new UnityBinding(projectKey(body), unityNumber(body), prefabGuid(body));
        requireUnityOperationPermission(type);
        String packageId = text(body, "sharedPackageId", 36);
        String packagePath = text(body, "sharedPackagePath", 512);
        ArtResourceManifestVerifier.requirePath(packagePath);
        JsonNode modelData = body.get("modelData");
        fields(modelData, Set.of("modelName", "category", "assetName"));
        String modelName = text(modelData, "modelName", 50);
        String category = text(modelData, "category", 32);
        String assetName = text(modelData, "assetName", 150);
        if (modelName.length() < 2) bad();
        modelWriter.validateUnityCategory(category);
        if (creating) {
            JsonNode metadata = body.get("metadata");
            if (!modelName.equals(text(metadata, "resourceName", 150)) ||
                    !assetName.equals(text(metadata, "assetName", 150))) bad();
        }
        var actor = access.actor();
        String scope = access.unityModelScope(actor);
        packages.requireReady(packageId, scope, owner(actor, scope), binding.project());
        return create(body, false, binding);
    }

    /** 默认只批量查询一次，按需核实历史单资源冻结清单和模型版本。 */
    public Map<String,Object> matchUnity(JsonNode body) {
        return matchUnity(body,false);
    }

    public Map<String,Object> matchUnity(JsonNode body,boolean includeLightingSource) {
        requireModelPermission("dim3d:model:edit");
        fields(body, Set.of("unityProjectKey", "items"));
        String project = projectKey(body);
        JsonNode items = body.get("items");
        if (!items.isArray() || items.isEmpty() || items.size() > 500) bad();
        var requests = new ArrayList<UnityBinding>(items.size());
        var numbers = new LinkedHashSet<Long>();
        for (JsonNode item : items) {
            fields(item, Set.of("unityResourceId", "unityPrefabGuid"));
            var binding = new UnityBinding(project, unityNumber(item), prefabGuid(item));
            requests.add(binding);
            numbers.add(binding.number());
        }
        var actor = access.actor();
        String scope = access.unityModelScope(actor);
        String owner = owner(actor, scope);
        access.maintain(actor, scope, owner);
        var rows = new HashMap<Long,Map<String,Object>>();
        for (var row : unityRows(scope, owner, project, numbers)) {
            rows.put(((Number) row.get("unity_resource_id")).longValue(), row);
        }
        return Map.of("items", requests.stream().map(binding -> {
            var row = rows.get(binding.number());
            var result = new LinkedHashMap<String,Object>();
            result.put("unityResourceId", Long.toString(binding.number()));
            result.put("unityPrefabGuid", binding.guid());
            String status;
            if (row == null) status = "MISSING";
            else if (!binding.guid().equals(row.get("unity_prefab_guid"))) status = "BINDING_CONFLICT";
            else if (!unityReady(row)) status = "UNAVAILABLE";
            else {
                status = "MATCHED";
                result.put("resourceId", row.get("id").toString());
                result.put("currentRevision", row.get("current_revision").toString());
                if (includeLightingSource) {
                    if (!"WebGL".equals(row.get("platform")) || row.get("content_hash")==null || row.get("manifest_sha256")==null)
                        throw ServiceException.of(SNAPSHOT_UNAVAILABLE);
                    String key="model/"+binding.number();
                    var snapshot=committedSnapshot(row.get("id").toString(),row.get("current_revision").toString(),
                            row.get("content_hash").toString(),row);
                    if (!project.equals(snapshot.path("unity_project_key").asText()) || !binding.guid().equals(snapshot.path("unity_prefab_guid").asText())
                            || !row.get("manifest_sha256").equals(snapshot.path("manifest_sha256").asText())) throw ServiceException.of(CHECKSUM_MISMATCH);
                    result.put("resourceVersion",LightingSourceVerifier.singleVersion(snapshot,store,verifier,key));
                    result.put("resourceKey",key);
                    for (String field:List.of("platform","content_format","content_hash","manifest_sha256","app_compatibility"))
                        result.put(camel(field),row.get(field));
                }
            }
            result.put("status", status);
            return result;
        }).toList());
    }

    /** 相同绑定可由其他获授权账号创建替换操作，具体操作仍只允许原操作者提交或恢复。 */
    void requireUnityOperationPermission(String type) {
        requireModelPermission("CREATE".equals(type) ? "dim3d:model:add" : "dim3d:model:edit");
    }

    private void requireModelPermission(String permission) {
        if (!security.hasPermission(permission)) throw ServiceException.of(ADMIN_REQUIRED);
    }

    private record UnityBinding(String project, long number, String guid) {
        private ObjectNode descriptor(ObjectMapper mapper) {
            return mapper.createObjectNode().put("unityProjectKey", project)
                    .put("unityResourceId", Long.toString(number)).put("unityPrefabGuid", guid);
        }
    }

    private static String projectKey(JsonNode body) {
        String value = text(body, "unityProjectKey", 64);
        if (!value.matches("[A-Za-z0-9._-]{1,64}")) bad();
        return value;
    }

    private static long unityNumber(JsonNode body) {
        return revision(text(body, "unityResourceId", 19));
    }

    private static String prefabGuid(JsonNode body) {
        String value = text(body, "unityPrefabGuid", 32);
        if (!value.matches("[0-9a-fA-F]{32}")) bad();
        return value.toLowerCase(Locale.ROOT);
    }

    private static String owner(ArtResourceAccess.Actor actor, String scope) {
        return "GLOBAL_SYSTEM".equals(scope) ? "0" : Long.toString(actor.tenant());
    }

    /** 使用有效绑定的唯一索引匹配，已删除资源保留历史身份但不参与匹配及新建冲突判断。 */
    private List<Map<String,Object>> unityRows(String scope, String owner, String project, Collection<Long> numbers) {
        var args = new ArrayList<Object>(numbers.size() + 3);
        args.add(scope);
        args.add(owner);
        args.add(project);
        args.addAll(numbers);
        return jdbc.queryForList("""
                SELECT r.id,r.unity_resource_id,r.unity_prefab_guid,r.content_state,r.content_format,r.current_revision,
                       r.resource_scope,r.tenant_id,r.platform,r.content_hash,r.manifest_sha256,r.app_compatibility,
                       EXISTS(SELECT 1 FROM wx_3d_model m
                           WHERE m.resource_id=r.id AND m.tenant_id=r.tenant_id AND m.del_flag='0'
                             AND m.resource_belong=CASE r.resource_scope
                                   WHEN 'GLOBAL_SYSTEM' THEN 'SYSTEM' ELSE 'MINE' END) AS directory_ready
                FROM wx_3d_resource r WHERE r.upload_source='UNITY_EDITOR' AND r.resource_type='MODEL'
                  AND r.resource_scope=? AND r.tenant_id=? AND r.unity_project_key=? AND r.unity_active_resource_id IN (
                """ + String.join(",", Collections.nCopies(numbers.size(), "?")) + ")", args.toArray());
    }

    private static boolean unityReady(Map<String,Object> row) {
        Object directory = row.get("directory_ready");
        return "READY".equals(row.get("content_state"))
                && "unity.assetbundle.v1".equals(row.get("content_format"))
                && (Boolean.TRUE.equals(directory) || directory instanceof Number flag && flag.intValue() != 0);
    }

    private Map<String,Object> create(JsonNode body, boolean modelImport, UnityBinding binding) {
        var actor=access.actor();
        String operation=text(body,"operationId",36);
        if(!operation.matches("[0-9a-f]{8}-[0-9a-f]{4}-[1-5][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")) bad();
        String type=text(body,"operationType",16);
        if(!Set.of("CREATE","REPLACE","DELETE","RESTORE").contains(type)) bad();
        boolean creating=type.equals("CREATE");
        if(modelImport && !Set.of("CREATE","REPLACE").contains(type)) bad();
        if (binding == null) fields(body,creating?Set.of("operationId","operationType","resourceScope","metadata"):
            type.equals("RESTORE")?Set.of("operationId","operationType","resourceId","expectedRevision","snapshotOperationId"):
            Set.of("operationId","operationType","resourceId","expectedRevision"));
        if(creating) {
            String scope = binding == null ? text(body, "resourceScope", 20) : access.unityModelScope(actor);
            access.maintain(actor, scope, owner(actor, scope));
            var meta=body.get("metadata");fields(meta,Set.of("resourceName","resourceType","assetName"));
            text(meta,"resourceName",150);text(meta,"assetName",150);
            String resourceType = text(meta,"resourceType",20);
            // Web 导入仍只接受普通模型。烘焙场景由原生资源上传事务创建。
            if(!Set.of("MODEL","SPRITE","LIGHTING","COMPOSITION","SCENE").contains(resourceType) ||
                "SCENE".equals(resourceType) && (modelImport || !ArtResourceManifestVerifier.scenePath(text(meta,"assetName",150))) ||
                binding != null && !"MODEL".equals(resourceType)) bad();
        } else { id(text(body,"resourceId",19)); revision(text(body,"expectedRevision",19)); }
        if(type.equals("RESTORE")) {
            String snapshot=text(body,"snapshotOperationId",36);
            try { UUID.fromString(snapshot); } catch(Exception e) { bad(); }
        }
        String hash=hash(body);
        // 并发同号插入失败后先回滚，再查询原操作，避免在已标记回滚的事务中继续写入。
        try { return new TransactionTemplate(transactions).execute(status -> {
            var existing=operationRows(operation,actor);
            if(!existing.isEmpty()) return replayMode(existing.get(0), actor, hash, modelImport, binding);
            long resource; String scope,owner; long expected=0;
            if(creating) {
                resource = IdWorker.getId();
                scope = binding == null ? body.get("resourceScope").asText() : access.unityModelScope(actor);
                owner = owner(actor, scope);
                var m=body.get("metadata");
                if (binding == null) {
                    jdbc.update("INSERT INTO wx_3d_resource(id,resource_name,resource_type,asset_name,resource_relative_path,resource_scope,tenant_id,content_state,create_by) VALUES(?,?,?,?,?,?,?,'PENDING',?)",
                            resource, m.get("resourceName").asText(), m.get("resourceType").asText(), m.get("assetName").asText(), "", scope, owner, actor.user());
                } else {
                    // 待发布行也占用有效绑定，竞争创建和历史恢复仍由同一个唯一键裁决。
                    jdbc.update("""
                            INSERT INTO wx_3d_resource(id,resource_name,resource_type,asset_name,resource_relative_path,
                                resource_scope,tenant_id,content_state,create_by,upload_source,unity_project_key,unity_resource_id,unity_prefab_guid)
                            VALUES(?,?,?,?,?,?,?,'PENDING',?,'UNITY_EDITOR',?,?,?)
                            """, resource, m.get("resourceName").asText(), m.get("resourceType").asText(), m.get("assetName").asText(),
                            "", scope, owner, actor.user(), binding.project(), binding.number(), binding.guid());
                }
            } else {
                var row = visible(body.get("resourceId").asText(), actor, type.equals("RESTORE"));
                // 批量发布资源保留原入口约束，再校验单模型上传来源与持久绑定。
                if (type.equals("REPLACE") && ArtResourceBindingManifest.isSharedFormat(row.get("content_format")))
                    throw ServiceException.of(MANAGED_STORAGE_WRITE_FORBIDDEN);
                if (type.equals("REPLACE")) {
                    if (binding != null) {
                        var verified = requireUnityReplacement(actor, binding, row.get("id").toString());
                        if (!Objects.equals(verified.get("current_revision"), row.get("current_revision")))
                            throw ServiceException.of(REVISION_CONFLICT);
                    } else if ("UNITY_EDITOR".equals(row.get("upload_source"))
                            && (modelImport || row.get("unity_project_key") != null)
                            || !modelImport && "WEB_UPLOAD".equals(row.get("upload_source"))) {
                        throw ServiceException.of(INVALID_OPERATION_STATE);
                    }
                }
                scope=(String)row.get("resource_scope"); owner=(String)row.get("tenant_id");
                access.maintain(actor,scope,owner);
                if(!"READY".equals(row.get("content_state"))) throw ServiceException.of(LEGACY_UNCLASSIFIED);
                resource=id(body.get("resourceId").asText());expected=revision(body.get("expectedRevision").asText());
                if(expected!=((Number)row.get("current_revision")).longValue()) throw ServiceException.of(REVISION_CONFLICT);
                if(type.equals("RESTORE") && jdbc.queryForObject("SELECT COUNT(*) FROM wx_3d_resource_operation WHERE id=? AND resource_id=? AND status='COMMITTED'",Long.class,body.get("snapshotOperationId").asText(),resource)==0)
                    throw ServiceException.of(SNAPSHOT_UNAVAILABLE);
            }
            String prefix="resources/"+scope+"/"+owner+"/"+resource+"/operations/"+operation+"/";
            if(modelImport) {
                // 来源一经确定不能跨来源替换；旧未分类资源不能由导入入口自动认领。
                if(creating) jdbc.update("UPDATE wx_3d_resource SET upload_source='WEB_UPLOAD' WHERE id=?",resource);
                else if(jdbc.queryForObject("SELECT COUNT(*) FROM wx_3d_resource WHERE id=? AND upload_source='WEB_UPLOAD'",Long.class,resource)!=1)
                    throw ServiceException.of(LEGACY_UNCLASSIFIED);
            }
            ObjectNode candidate = binding == null ? null : binding.descriptor(json);
            if (candidate != null && body.has("sharedPackageId")) {
                candidate.put("sharedPackageId", body.get("sharedPackageId").asText());
                candidate.put("sharedPackagePath", body.get("sharedPackagePath").asText());
                candidate.set("modelData", body.get("modelData").deepCopy());
            }
            jdbc.update("INSERT INTO wx_3d_resource_operation(id,resource_id,operation_type,resource_scope,tenant_id,operator_id,request_hash,expected_revision,storage_prefix,candidate_descriptor,expires_at) VALUES(?,?,?,?,?,?,?,?,?,?,?)",
                operation,resource,type,scope,owner,actor.user(),hash,expected,prefix,
                candidate != null ? candidate.toString()
                        : modelImport ? "{\"modelImport\":true}"
                        : type.equals("RESTORE") ? "{\"snapshotOperationId\":\"" + body.get("snapshotOperationId").asText() + "\"}" : null,
                Timestamp.valueOf(LocalDateTime.now(ZoneOffset.UTC).plusHours(1)));
            return view(operationRows(operation,actor).get(0));
        }); } catch(DuplicateKeyException ex) {
            var rows = operationRows(operation, actor);
            if (!rows.isEmpty()) return replayMode(rows.get(0), actor, hash, modelImport, binding);
            if (binding != null && creating) {
                String scope = access.unityModelScope(actor);
                var bound = unityRows(scope, owner(actor, scope), binding.project(), List.of(binding.number()));
                if (!bound.isEmpty()) {
                    var row = bound.get(0);
                    throw ServiceException.of(binding.guid().equals(row.get("unity_prefab_guid")) ? UNITY_BINDING_EXISTS : UNITY_BINDING_CONFLICT);
                }
            }
            throw ServiceException.of(NOT_VISIBLE);
        }
    }
    private Map<String,Object> requireUnityReplacement(ArtResourceAccess.Actor actor, UnityBinding binding, String resourceId) {
        String scope = access.unityModelScope(actor);
        var rows = unityRows(scope, owner(actor, scope), binding.project(), List.of(binding.number()));
        if (rows.isEmpty()) throw ServiceException.of(UNITY_BINDING_UNAVAILABLE);
        var row = rows.get(0);
        if (!binding.guid().equals(row.get("unity_prefab_guid"))) throw ServiceException.of(UNITY_BINDING_CONFLICT);
        if (!resourceId.equals(row.get("id").toString()) || !unityReady(row)) throw ServiceException.of(UNITY_BINDING_UNAVAILABLE);
        return row;
    }

    /** 最终指针提交持有资源行锁时再次核对绑定及目录；版本竞争仍以期望修订裁决。 */
    void verifyUnityCommit(ArtResourceAccess.Actor actor, Map<String,Object> resource, JsonNode state, String type) {
        requireUnityOperationPermission(type);
        String scope = access.unityModelScope(actor);
        if (!scope.equals(resource.get("resource_scope")) || !owner(actor, scope).equals(resource.get("tenant_id"))) {
            throw ServiceException.of(SCOPE_CHANGE_FORBIDDEN);
        }
        var binding = new UnityBinding(projectKey(state), unityNumber(state), prefabGuid(state));
        if (!"UNITY_EDITOR".equals(resource.get("upload_source"))
                || !binding.project().equals(resource.get("unity_project_key"))
                || !(resource.get("unity_resource_id") instanceof Number local) || binding.number() != local.longValue()
                || !binding.guid().equals(resource.get("unity_prefab_guid"))) {
            throw ServiceException.of(UNITY_BINDING_CONFLICT);
        }
        if(!state.hasNonNull("sharedPackageId")||!state.hasNonNull("sharedPackagePath")||!state.hasNonNull("modelData"))
            throw ServiceException.of(INVALID_OPERATION_STATE);
        String path = text(state, "sharedPackagePath", 512);
        ArtResourceManifestVerifier.requirePath(path);
        packages.requireReady(text(state, "sharedPackageId", 36), scope, owner(actor, scope), binding.project());
        JsonNode modelData = state.get("modelData");
        fields(modelData, Set.of("modelName", "category", "assetName"));
        modelWriter.validateUnityCategory(text(modelData, "category", 32));
        if ("REPLACE".equals(type)) requireUnityReplacement(actor, binding, resource.get("id").toString());
    }

    public Map<String,Object> operation(String operation) {
        var actor=access.actor(); var rows=operationRows(operation,actor);
        if(rows.isEmpty()) throw ServiceException.of(NOT_VISIBLE);
        authorize(rows.get(0),actor);
        return view(rows.get(0));
    }
    public Map<String,Object> cancel(String operation) {
        operation(operation);
        // 与操作创建和到期判定共用UTC时钟，参数绑定兼容现有数据库和隔离事务检查。
        int changed=jdbc.update("UPDATE wx_3d_resource_operation SET status='CANCELLED' WHERE id=? AND status='UPLOADING' AND expires_at>?",
                operation,Timestamp.valueOf(LocalDateTime.now(ZoneOffset.UTC)));
        if(changed==0 && !"CANCELLED".equals(operation(operation).get("status"))) throw ServiceException.of(INVALID_OPERATION_STATE);
        return operation(operation);
    }
    private Map<String,Object> visible(String value,ArtResourceAccess.Actor actor,boolean deleted) {
        var rows=jdbc.queryForList("SELECT * FROM wx_3d_resource WHERE id=? AND "+VISIBLE+(deleted?"":" AND del_flag='0'"),id(value),Long.toString(actor.tenant()));
        if(rows.isEmpty()) throw ServiceException.of(NOT_VISIBLE);
        return rows.get(0);
    }
    private List<Map<String,Object>> operationRows(String operation,ArtResourceAccess.Actor actor) {
        // 参数绑定防止操作编号成为SQL；返回内容只经操作者和范围复核后投影。
        return jdbc.queryForList("SELECT id,resource_id,operation_type,resource_scope,tenant_id,operator_id,request_hash,expected_revision,committed_revision,status,expires_at,error_code,candidate_descriptor FROM wx_3d_resource_operation WHERE id=? AND operator_id=? AND "+VISIBLE,operation,actor.user(),Long.toString(actor.tenant()));
    }
    private Map<String,Object> replayMode(Map<String,Object> row, ArtResourceAccess.Actor actor, String hash,
                                          boolean modelImport, UnityBinding binding) {
        var result = replay(row, actor, hash);
        Object stored = row.get("candidate_descriptor");
        var descriptor = operationDescriptor(stored);
        boolean unity = descriptor.has("unityProjectKey");
        if (descriptor.path("modelImport").asBoolean(false) != modelImport || unity != (binding != null))
            throw ServiceException.of(IDEMPOTENCY_CONFLICT);
        if (unity && "EXPIRED".equals(result.get("status"))) {
            // 相同账号和载荷可原位续期。保留候选文件计划、校验租约及资源编号，避免重复分配。
            String operation = (String) result.get("operationId");
            LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
            jdbc.update("""
                    UPDATE wx_3d_resource_operation SET expires_at=?
                    WHERE id=? AND operator_id=? AND status IN ('UPLOADING','FAILED','VERIFYING') AND expires_at<=?
                    """, Timestamp.valueOf(now.plusHours(1)), operation, actor.user(), Timestamp.valueOf(now));
            return view(operationRows(operation, actor).get(0));
        }
        return result;
    }
    private JsonNode operationDescriptor(Object stored) {
        if (stored == null) return json.missingNode();
        try {
            String value = stored instanceof java.sql.Clob c ? c.getSubString(1, Math.toIntExact(c.length()))
                    : stored instanceof byte[] bytes ? new String(bytes, StandardCharsets.UTF_8) : stored.toString();
            return json.readTree(value);
        } catch (Exception ex) {
            throw ServiceException.of(INVALID_CLOSURE);
        }
    }

    private void authorize(Map<String,Object> row,ArtResourceAccess.Actor actor) {
        if(((Number)row.get("operator_id")).longValue()!=actor.user()) throw ServiceException.of(NOT_VISIBLE);
        access.maintain(actor,(String)row.get("resource_scope"),(String)row.get("tenant_id"));
    }
    private Map<String,Object> replay(Map<String,Object> row,ArtResourceAccess.Actor actor,String hash) {
        authorize(row,actor);
        if(!hash.equals(row.get("request_hash"))) throw ServiceException.of(IDEMPOTENCY_CONFLICT);
        return view(row);
    }
    private Map<String,Object> view(Map<String,Object> row) {
        var out=new LinkedHashMap<String,Object>();
        for(String key:List.of("id","resource_id","operation_type","status","expected_revision"))
            out.put(key.equals("id")?"operationId":camel(key),String.valueOf(row.get(key)));
        // 旧操作响应保持原有字段合同。只在新工作台操作返回登记所需的认证范围。
        var descriptor = operationDescriptor(row.get("candidate_descriptor"));
        boolean unity = descriptor.has("unityProjectKey");
        boolean lighting = ArtResourceManifestVerifier.LIGHTING.equals(descriptor.path("commit").path("contentFormat").asText());
        if (unity) out.put("resourceScope", row.get("resource_scope"));
        if(row.get("committed_revision")!=null)out.put("committedRevision",row.get("committed_revision").toString());
        Object stored=row.get("expires_at");
        LocalDateTime expiry=stored instanceof Timestamp stamp?stamp.toLocalDateTime():(LocalDateTime)stored;
        out.put("expiresAt",expiry.toInstant(ZoneOffset.UTC).toString());
        Object status = row.get("status");
        if (("UPLOADING".equals(status) || (unity || lighting) && Set.of("FAILED", "VERIFYING").contains(status))
                && !expiry.isAfter(LocalDateTime.now(ZoneOffset.UTC))) out.put("status", "EXPIRED");
        if (lighting && "VERIFYING".equals(out.get("status")) && descriptor.path("leaseUntil").isIntegralNumber()) {
            out.put("leaseUntil", Instant.ofEpochSecond(descriptor.get("leaseUntil").asLong()).toString());
        }
        if(row.get("error_code")!=null)out.put("errorCode",row.get("error_code"));
        return out;
    }
    private Map<String,Object> summary(Map<String,Object> row) {
        var out=new LinkedHashMap<String,Object>();
        for(String key:List.of("id","resource_name","resource_type","resource_scope","current_revision","content_hash"))
            out.put(key.equals("id")?"resourceId":camel(key),String.valueOf(row.get(key)));
        return out;
    }
    /** 旧写入只允许未纳入新流程的资源，查询不返回跨租户数据。 */
    public void guardLegacyResource(Long id) {
        guardLegacyResource(jdbc, id);
    }

    /** 普通图标写入持有目录锁后复核同一规则，避免再次读取目录。 */
    static void guardLegacyResource(JdbcTemplate jdbc, Long id) {
        if(id != null && jdbc.queryForObject("SELECT COUNT(*) FROM wx_3d_resource WHERE id=? AND (resource_scope IS NOT NULL OR content_state<>'LEGACY')",Long.class,id)>0)
            throw ServiceException.of(NOT_VISIBLE);
    }
    private static String camel(String value) {
        var out=new StringBuilder();boolean upper=false;
        for(char c:value.toCharArray()){if(c=='_')upper=true;else{out.append(upper?Character.toUpperCase(c):c);upper=false;}}
        return out.toString();
    }
    String hash(JsonNode body) {
        try {
            var map=new TreeMap<String,Object>();body.fields().forEachRemaining(e->{
                if(e.getValue().isObject()) { var child=new TreeMap<String,String>();e.getValue().fields().forEachRemaining(v->child.put(v.getKey(),v.getValue().asText()));map.put(e.getKey(),child); }
                else map.put(e.getKey(),e.getValue().asText());
            });
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(json.writeValueAsString(map).getBytes(StandardCharsets.UTF_8)));
        } catch(Exception ex) { throw new ServiceException(400,"请求无法规范化"); }
    }
    private static void fields(JsonNode node,Set<String> keys) {
        if(node==null || !node.isObject() || node.size()!=keys.size())bad();
        node.fieldNames().forEachRemaining(k->{if(!keys.contains(k))bad();});
    }
    private static String text(JsonNode node,String key,int length) {
        JsonNode n=node==null?null:node.get(key);
        if(n==null || !n.isTextual() || n.asText().isBlank() || n.asText().length()>length || n.asText().chars().anyMatch(c->c<32 || c==127))bad();
        return n.asText();
    }
    private static long id(String text) { long value=revision(text);if(value==0)bad();return value; }
    private static long revision(String text) {
        if(!text.matches("0|[1-9][0-9]{0,18}"))bad();
        try { return Long.parseLong(text); }catch(NumberFormatException ex){bad();return 0;}
    }
    private static void bad(){throw new ServiceException(400,"资源请求字段或格式无效");}
}
