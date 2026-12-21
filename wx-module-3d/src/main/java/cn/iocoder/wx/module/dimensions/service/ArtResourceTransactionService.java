package cn.iocoder.wx.module.dimensions.service;

import cn.iocoder.wx.framework.common.exception.ServiceException;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import jakarta.annotation.Resource;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import java.nio.charset.StandardCharsets;
import static cn.iocoder.wx.module.dimensions.exception.ArtResourceErrorCode.*;

/** 文件IO在事务外，最终指针与回执在短事务内提交；每次验证使用独立冻结前缀。 */
@Service
public class ArtResourceTransactionService {
    @Resource private JdbcTemplate jdbc;
    @Resource private ArtResourceAccess access;
    @Resource private ArtResourceService resources;
    @Resource private ArtResourceUploadSigner signer;
    @Resource private ArtResourceObjectStore store;
    @Resource private ArtSharedArtifactStore shared;
    @Resource private ArtResourceManifestVerifier verifier;
    @Resource private ArtResourceClosureVerifier closure;
    @Resource private LightingProfiles lightingProfiles = new LightingProfiles();
    @Resource private ArtResourcePackageService packages;
    @Resource private ObjectMapper json;
    @Resource private PlatformTransactionManager transactions;
    @Resource private Dim3dImageResourceService images;
    private static final String VISIBLE=" ((resource_scope='GLOBAL_SYSTEM' AND tenant_id='0') OR (resource_scope='TENANT_SHARED' AND tenant_id=?)) ";
    private static final List<String> POINTER=List.of("storage_prefix","manifest_path","manifest_sha256","content_hash","content_format","platform","app_compatibility","shared_package_id","shared_package_path","content_state","del_flag");
    private static final List<String> DIRECTORIES=List.of("wx_3d_model","wx_3d_icon","wx_3d_template");
    private static final Set<String> FILE_COMMIT_FIELDS = Set.of("manifestPath", "manifestSha256", "contentHash",
            "contentFormat", "platform", "appCompatibility");
    private static final Set<String> REPLACEMENT_COVER_FIELDS = Set.of("manifestPath", "manifestSha256", "contentHash",
            "contentFormat", "platform", "appCompatibility", "coverImageId");
    private <T>T tx(java.util.function.Supplier<T> work){return new TransactionTemplate(transactions).execute(status->work.get());}

    public Map<String,Object> uploadTargets(String operation,JsonNode body){
        var actor=access.actor();
        boolean declaresSharedPackage = body != null && body.has("sharedPackagePath");
        boolean inline=body!=null && body.has(LightingMetadata.FIELD);
        exact(body, inline ? Set.of("files",LightingMetadata.FIELD) :
                declaresSharedPackage ? Set.of("files","sharedPackagePath") : Set.of("files"));
        if (inline) LightingMetadata.requirePlanSize(body);
        JsonNode rows=body.get("files");
        if(!rows.isArray()||rows.isEmpty()||rows.size()>4096)bad();
        TreeMap<String,JsonNode> sorted=new TreeMap<>();long total=0;
        for(JsonNode row:rows){
            exact(row,Set.of("path","size","sha256"));String path=text(row,"path");ArtResourceManifestVerifier.requirePath(path);
            if (inline && LightingMetadata.NAMES.contains(path)) bad();
            if(!row.path("size").isIntegralNumber() || !row.path("size").canConvertToLong())bad();
            long size=row.get("size").asLong();
            if(size<1||size>ArtResourceManifestVerifier.MAX_FILE_BYTES||!ArtResourceManifestVerifier.digest(text(row,"sha256"))||sorted.putIfAbsent(path,row)!=null)bad();
            total+=size;if(total>ArtResourceManifestVerifier.MAX_CLOSURE_BYTES+ArtResourceManifestVerifier.MAX_MANIFEST_BYTES)bad();
        }
        ArrayNode plan=json.createArrayNode();sorted.values().forEach(plan::add);
        // 在进入短事务前验证元数据与物理包一一对应，避免借用其他资源的操作签发地址。
        var delivery = inline ? inspectUploadPlan(body.get(LightingMetadata.FIELD), sorted) : null;
        String sharedPath = declaresSharedPackage ? text(body,"sharedPackagePath",512) : null;
        String prefix=tx(()->{
            var op=operation(operation,actor,true);live(op);
            // 旧式光照请求在签发前即拒绝，不为散文件分配上传目标。
            boolean lighting="LIGHTING".equals(jdbc.queryForObject("SELECT resource_type FROM wx_3d_resource WHERE id=?",String.class,op.get("resource_id")));
            if (lighting!=inline || lighting && sorted.values().stream()
                    .anyMatch(file -> file.path("size").asLong()>ArtResourceManifestVerifier.MAX_SCENE_PACK_BYTES))
                throw ServiceException.of(INVALID_CLOSURE);
            if(!Set.of("CREATE","REPLACE").contains(op.get("operation_type"))||!Set.of("UPLOADING","FAILED").contains(op.get("status")))throw ServiceException.of(INVALID_OPERATION_STATE);
            ObjectNode state=state(op);
            if (inline && (!"GLOBAL_SYSTEM".equals(op.get("resource_scope")) || state.has("unityProjectKey")
                    || !delivery.main().resourceId().equals(op.get("resource_id").toString())))
                throw ServiceException.of(INVALID_OPERATION_STATE);
            if (state.has("filePlan") && !Objects.equals(state.get(LightingMetadata.FIELD),body.get(LightingMetadata.FIELD)))
                throw ServiceException.of(IDEMPOTENCY_CONFLICT);
            if (inline) state.set(LightingMetadata.FIELD,body.get(LightingMetadata.FIELD).deepCopy());
            if (state.has("sharedPackageId")) {
                if (!declaresSharedPackage || !sharedPath.equals(state.path("sharedPackagePath").asText())) bad();
                var shared = packages.requireReady(text(state,"sharedPackageId",36), (String)op.get("resource_scope"),
                        (String)op.get("tenant_id"), text(state,"unityProjectKey",64));
                var packageFile = sorted.get(sharedPath);
                if (packageFile == null || packageFile.path("size").asLong(-1) != shared.size()
                        || !shared.sha256().equals(packageFile.path("sha256").asText())) throw ServiceException.of(CHECKSUM_MISMATCH);
            } else if (declaresSharedPackage) {
                throw ServiceException.of(INVALID_OPERATION_STATE);
            }
            // Unity 模型的新操作必须提供共享包路径；旧版逐模型包上传正文不再进入新合同。
            if(state.has("unityProjectKey")&&!state.hasNonNull("sharedPackageId"))
                throw ServiceException.of(INVALID_OPERATION_STATE);
            if(state.has("filePlan")&&!state.get("filePlan").equals(plan))throw ServiceException.of(IDEMPOTENCY_CONFLICT);
            if (state.has("sharedPackagePath") && !Objects.equals(state.path("sharedPackagePath").asText(), sharedPath))
                throw ServiceException.of(IDEMPOTENCY_CONFLICT);
            state.set("filePlan",plan);
            if (declaresSharedPackage) state.put("sharedPackagePath",sharedPath);
            save(operation,state);
            return staging(op);
        });
        List<Map<String,Object>> targets=new ArrayList<>();
        for(JsonNode row:plan) {
            String path=row.get("path").asText();
            if (declaresSharedPackage && sharedPath.equals(path)) targets.add(Map.of("path",path,"reused",true));
            else targets.add(Map.of("path",path,"url",signer.sign(prefix,path),"method","PUT","requiredHeaders",Map.of("Content-Type","application/octet-stream")));
        }
        return Map.of("operationId",operation,"expiresAt",Instant.now().plusSeconds(300).toString(),"targets",targets);
    }
    private ArtResourceClosureVerifier.LightingFiles inspectUploadPlan(JsonNode data, Map<String, JsonNode> declared) {
        var metadata = new LightingMetadata(data);
        byte[] bytes = metadata.read(LightingMetadata.MAIN);
        var main = verifier.verify(bytes, verifier.parse(bytes).path("resourceId").textValue(),
                ArtResourceManifestVerifier.sha256(bytes));
        var delivery = ArtResourceClosureVerifier.inspectLighting(main, metadata, verifier);
        lightingProfiles.requireUpload(main.platform(), delivery.light());
        if (declared.size() != delivery.files().size()) throw ServiceException.of(INVALID_CLOSURE);
        for (var file : delivery.files()) {
            var row = declared.get(file.path());
            if (row == null || file.size() != row.path("size").longValue() || !file.sha256().equals(row.path("sha256").textValue()))
                throw ServiceException.of(INVALID_CLOSURE);
        }
        return delivery;
    }

    public Map<String,Object> commit(String operation,JsonNode body){
        var actor=access.actor();
        // 绑定候选载荷后才释放锁做IO；重复VERIFYING请求只返回进度。
        Map<String,Object> reserved=tx(()->{
            var op=operation(operation,actor,true);ObjectNode state=state(op);
            String type=(String)op.get("operation_type");
             Long coverImageId = null;
            if (state.has("unityProjectKey")) resources.requireUnityOperationPermission(type);
            if(Set.of("CREATE","REPLACE").contains(type)){
                 // 只有已绑定的工作台替换可随文件提交封面；旧正文仍可原样恢复与重放。
                 boolean replacesCover = "REPLACE".equals(type) && state.has("unityProjectKey")
                         && body != null && body.has("coverImageId");
                 exact(body, replacesCover ? REPLACEMENT_COVER_FIELDS : FILE_COMMIT_FIELDS);
                 if (replacesCover) {
                     String cover = text(body, "coverImageId");
                     if (!cover.matches("[1-9][0-9]{0,18}")) bad();
                     try { coverImageId = Long.valueOf(cover); }
                     catch (NumberFormatException invalid) { bad(); }
                 }
                ArtResourceManifestVerifier.requirePath(text(body,"manifestPath"));
                if(!ArtResourceManifestVerifier.digest(text(body,"manifestSha256"))||!ArtResourceManifestVerifier.digest(text(body,"contentHash")))bad();
                // 双端仅向独立光照格式开放，必须是运营资源维护者本人创建的全局操作。
                if (ArtResourceManifestVerifier.LIGHTING.equals(text(body,"contentFormat"))) {
                    access.maintain(actor,"GLOBAL_SYSTEM","0");
                    if (!"GLOBAL_SYSTEM".equals(op.get("resource_scope")) || !ArtResourceManifestVerifier.PLATFORMS.contains(text(body,"platform"))) bad();
                } else if (!"unity.assetbundle.v1".equals(text(body,"contentFormat")) || !"WebGL".equals(text(body,"platform"))) bad();
                if (text(body,"appCompatibility").length()>128) bad();
                if(!state.has("filePlan"))throw ServiceException.of(INVALID_OPERATION_STATE);
            }else exact(body,Set.of());
            if(state.has("commit")&&!state.get("commit").equals(body))throw ServiceException.of(IDEMPOTENCY_CONFLICT);
            if("COMMITTED".equals(op.get("status")))return Map.of("replay",true);
            live(op);
            if("VERIFYING".equals(op.get("status")) && state.path("leaseUntil").asLong(Long.MAX_VALUE)>Instant.now().getEpochSecond())return Map.of("replay",true);
            if(!Set.of("UPLOADING","FAILED","VERIFYING").contains(op.get("status")))throw ServiceException.of(INVALID_OPERATION_STATE);
            String attempt=UUID.randomUUID().toString();state.set("commit",body.deepCopy());state.put("attempt",attempt);state.put("leaseUntil",Instant.now().plusSeconds(900).getEpochSecond());
            save(operation,state);jdbc.update("UPDATE wx_3d_resource_operation SET status='VERIFYING',error_code=NULL WHERE id=?",operation);
             var result=new HashMap<>(op);result.put("state",state);result.put("attempt",attempt);
             if (coverImageId != null) result.put("coverImageId", coverImageId);
             return result;
        });
        if(reserved.containsKey("replay"))return resources.operation(operation);
        try{
            String type=(String)reserved.get("operation_type");Map<String,Object> pointer;
            ObjectNode state=(ObjectNode)reserved.get("state");
            if(type.equals("DELETE"))pointer=Map.of();
            else if(type.equals("RESTORE"))pointer=restore(reserved,state,actor);
            else pointer=validateAndFreeze(reserved,state,body);
            boolean committed=tx(()->finish(operation,actor,reserved,pointer));
            if(!committed)throw ServiceException.of(REVISION_CONFLICT);
            return resources.operation(operation);
        }catch(ServiceException ex){
            tx(()->{var op=operation(operation,actor,true);if("VERIFYING".equals(op.get("status"))&&state(op).path("attempt").asText().equals(reserved.get("attempt")))jdbc.update("UPDATE wx_3d_resource_operation SET status='FAILED',error_code=? WHERE id=?",String.valueOf(ex.getCode()),operation);return null;});
            throw ex;
        }catch(RuntimeException ex){
            // 数据库不可用时保持旧指针；无法写失败回执则由验证租约允许稍后恢复。
            try{tx(()->{var op=operation(operation,actor,true);if("VERIFYING".equals(op.get("status"))&&state(op).path("attempt").asText().equals(reserved.get("attempt")))jdbc.update("UPDATE wx_3d_resource_operation SET status='FAILED',error_code=? WHERE id=?",String.valueOf(RETRYABLE_DEPENDENCY.getCode()),operation);return null;});}catch(RuntimeException unavailable){ /* 数据库恢复后依赖租约重试，不伪造成功回执。 */ }
            var failure=ServiceException.of(RETRYABLE_DEPENDENCY);failure.initCause(ex);throw failure;
        }
    }
    private Map<String,Object> validateAndFreeze(Map<String,Object> op,ObjectNode state,JsonNode request){
        String stage=staging(op),path=request.get("manifestPath").asText();
        boolean lighting=ArtResourceManifestVerifier.LIGHTING.equals(text(request,"contentFormat"));
        if (lighting!=state.has(LightingMetadata.FIELD) || lighting && !LightingMetadata.MAIN.equals(path))
            throw ServiceException.of(INVALID_CLOSURE);
        var metadata=lighting?new LightingMetadata(state.get(LightingMetadata.FIELD)):null;
        byte[] bytes=lighting?metadata.read(path):store.readManifest(stage,path);
        var checked=verifier.verify(bytes,op.get("resource_id").toString(),request.get("manifestSha256").asText(),path);
        if (!checked.format().equals(text(request,"contentFormat")) || !checked.platform().equals(text(request,"platform")))
            throw ServiceException.of(CHECKSUM_MISMATCH);
        if(!checked.contentHash().equals(request.get("contentHash").asText())||!checked.compatibility().equals(request.get("appCompatibility").asText()))throw ServiceException.of(CHECKSUM_MISMATCH);
        Map<String,ArtResourceManifestVerifier.FileSpec> expected=new TreeMap<>();
        JsonNode light = lighting ? verifier.parse(metadata.read("lighting.json")) : null;
        if (lighting) lightingProfiles.requireUpload(checked.platform(), light);
        (lighting?metadata.packages(checked):checked.files()).forEach(file->expected.put(file.path(),file));
        if (!lighting) expected.put(path,new ArtResourceManifestVerifier.FileSpec(path,bytes.length,checked.manifestSha256()));
        if(state.get("filePlan").size()!=expected.size())throw ServiceException.of(INVALID_CLOSURE);
        for(JsonNode row:state.get("filePlan")){
            var file=expected.get(row.get("path").asText());
            if(file==null||file.size()!=row.get("size").asLong()||!file.sha256().equals(row.get("sha256").asText()))throw ServiceException.of(INVALID_CLOSURE);
        }
        ArtResourcePackageService.SharedPackage shared=null;
        String sharedPath=null;
        if(state.hasNonNull("sharedPackageId")){
            sharedPath=text(state,"sharedPackagePath",512);
            ArtResourceManifestVerifier.requirePath(sharedPath);
            shared=packages.requireReady(text(state,"sharedPackageId",36),(String)op.get("resource_scope"),
                    (String)op.get("tenant_id"),text(state,"unityProjectKey",64));
            var packageFile=expected.get(sharedPath);
            if(!sharedPath.equals(checked.entry().get("packagePath"))||packageFile==null||
                    packageFile.size()!=shared.size()||!packageFile.sha256().equals(shared.sha256())||
                    !"WebGL".equals(shared.platform())||!checked.compatibility().equals(shared.compatibility()))
                throw ServiceException.of(CHECKSUM_MISMATCH);
            // 包登记时已核对完整摘要。每个模型提交只复核冻结对象可读和长度，包格式由闭包校验确认。
            store.verifyAvailable(shared.prefix(),
                    new ArtResourceManifestVerifier.FileSpec(shared.objectPath(), shared.size(), shared.sha256()));
        }else if(state.has("sharedPackagePath")||state.has("unityProjectKey")){
            throw ServiceException.of(INVALID_OPERATION_STATE);
        }
        String frozen=op.get("storage_prefix")+"frozen/"+op.get("attempt")+"/";
        List<ArtResourceManifestVerifier.FileSpec> ownedFiles=new ArrayList<>(expected.size());
        for(var file:expected.values())if(shared==null||!file.path().equals(sharedPath))ownedFiles.add(file);
        store.freeze(stage,frozen,ownedFiles);
        // 检查冻结后的JSON关联，不能依赖可能仍可写入的暂存清单。
        if (lighting) closure.verify(frozen,checked,null,null,metadata);
        else if (state.has("unityProjectKey")) closure.verify(frozen, checked, state, shared);
        else closure.verify(frozen, checked);
        Map<String,Object> pointer=new HashMap<>();pointer.put("storage_prefix",frozen);pointer.put("manifest_path",path);pointer.put("manifest_sha256",checked.manifestSha256());pointer.put("content_hash",checked.contentHash());pointer.put("content_format",checked.format());pointer.put("platform",checked.platform());pointer.put("app_compatibility",checked.compatibility());pointer.put("shared_package_id",shared==null?null:shared.id());pointer.put("shared_package_path",sharedPath);pointer.put("content_state","READY");pointer.put("del_flag","0");pointer.put("kind",checked.kind());
        if (lighting) pointer.put("lightingProfile", LightingProfiles.proof(light));
        return pointer;
    }
    private Map<String,Object> restore(Map<String,Object> op,ObjectNode state,ArtResourceAccess.Actor actor){
        var rows=jdbc.queryForList("SELECT before_snapshot,after_snapshot,operation_type FROM wx_3d_resource_operation WHERE id=? AND resource_id=? AND status='COMMITTED' AND "+VISIBLE,text(state,"snapshotOperationId"),op.get("resource_id"),Long.toString(actor.tenant()));
        if(rows.isEmpty())throw ServiceException.of(SNAPSHOT_UNAVAILABLE);
        var row=rows.get(0);JsonNode snapshot=parse(row.get("operation_type").equals("DELETE")?row.get("before_snapshot"):row.get("after_snapshot"));
        JsonNode resource=snapshot.get("resource");if(resource==null||!"READY".equals(resource.path("content_state").asText()))throw ServiceException.of(SNAPSHOT_UNAVAILABLE);
        String prefix=text(resource,"storage_prefix"),path=text(resource,"manifest_path");
        String format = resource.path("content_format").asText();
        if (ArtResourceBindingManifest.isSharedFormat(format)) {
            String id = op.get("resource_id").toString();
            var checked = new ArtResourceBindingManifest().verifyStored(store.readManifest(prefix, path), id, text(resource, "manifest_sha256"), path, format);
            String domain = shared.revisionDomain(id, resource.path("current_revision").asText(), op.get("resource_scope").toString(), op.get("tenant_id").toString(), resource);
            for (var file : checked.files()) shared.verify(domain, file);
            var bindings = jdbc.queryForList("SELECT * FROM wx_3d_art_binding WHERE resource_id=? AND revision=? AND domain_id=?", id, resource.path("current_revision").asText(), domain);
            if (bindings.size() != 1) throw ServiceException.of(SNAPSHOT_UNAVAILABLE);
            Map<String,Object> result = new HashMap<>();
            // 批量资源没有单模型共享包引用；恢复时保留空值，不能写入空字符串破坏包引用约束。
            for (String key : POINTER) result.put(key, resource.hasNonNull(key) ? resource.path(key).asText() : null);
            result.put("del_flag", "0"); result.put("directories", snapshot.path("directories"));
            result.put("binding", bindings.get(0)); result.put("kind", checked.kind()); return result;
        }
        var metadata=ArtResourceManifestVerifier.LIGHTING.equals(format)?store.lighting(prefix):null;
        byte[] bytes=metadata==null?store.readManifest(prefix,path):metadata.read(path);
        var checked=verifier.verify(bytes,op.get("resource_id").toString(),text(resource,"manifest_sha256"),path);
        ArtResourcePackageService.SharedPackage shared = null;
        String sharedId = resource.hasNonNull("shared_package_id") ? resource.path("shared_package_id").asText() : null;
        String sharedPath = resource.hasNonNull("shared_package_path") ? resource.path("shared_package_path").asText() : null;
        for(var file:metadata==null?checked.files():metadata.packages(checked)) {
            if (sharedId != null && file.path().equals(sharedPath)) {
                shared = packages.requireReady(sharedId, resource.path("resource_scope").asText(),
                        resource.path("tenant_id").asText(), resource.path("unity_project_key").asText());
                if (file.size() != shared.size() || !file.sha256().equals(shared.sha256())) throw ServiceException.of(CHECKSUM_MISMATCH);
                store.verifyObject(ArtResourceObjectStore.objectKey(shared.prefix(), shared.objectPath()),
                        new ArtResourceManifestVerifier.FileSpec(shared.objectPath(), shared.size(), shared.sha256()));
            } else {
                store.verifyObject(ArtResourceObjectStore.objectKey(prefix,file.path()),file);
            }
        }
        JsonNode binding = null;
        if (resource.hasNonNull("unity_project_key")) binding = json.createObjectNode()
                .put("unityProjectKey",resource.path("unity_project_key").asText())
                .put("unityResourceId",resource.path("unity_resource_id").asText())
                .put("unityPrefabGuid",resource.path("unity_prefab_guid").asText());
        if (metadata==null) closure.verify(prefix,checked,binding,shared);
        else closure.verify(prefix,checked,binding,shared,metadata);
        Map<String,Object> result=new HashMap<>();for(String key:POINTER)result.put(key,resource.hasNonNull(key)?resource.path(key).asText():null);result.put("del_flag","0");result.put("directories",snapshot.path("directories"));
        if (metadata != null) result.put("lightingProfile", LightingProfiles.proof(verifier.parse(metadata.read("lighting.json"))));
        return result;
    }
    private boolean finish(String operation,ArtResourceAccess.Actor actor,Map<String,Object> reserved,Map<String,Object> pointer){
        var resourceRows=jdbc.queryForList("SELECT * FROM wx_3d_resource WHERE id=? AND "+VISIBLE+" FOR UPDATE",reserved.get("resource_id"),Long.toString(actor.tenant()));
        if(resourceRows.isEmpty())throw ServiceException.of(NOT_VISIBLE);
        var resource=resourceRows.get(0);var op=operation(operation,actor,true);live(op);
        if(!"VERIFYING".equals(op.get("status"))||!state(op).path("attempt").asText().equals(reserved.get("attempt")))throw ServiceException.of(INVALID_OPERATION_STATE);
        access.maintain(actor,(String)resource.get("resource_scope"),(String)resource.get("tenant_id"));
        if(!Objects.equals(resource.get("resource_scope"),op.get("resource_scope"))||!Objects.equals(resource.get("tenant_id"),op.get("tenant_id")))throw ServiceException.of(SCOPE_CHANGE_FORBIDDEN);
        long revision=((Number)resource.get("current_revision")).longValue();String type=(String)op.get("operation_type");
        if(revision!=((Number)op.get("expected_revision")).longValue()){
            jdbc.update("UPDATE wx_3d_resource_operation SET status='CONFLICT',error_code=? WHERE id=?",String.valueOf(REVISION_CONFLICT.getCode()),operation);return false;
        }
        // 原入口早期预留的操作也不能绕过已补录的 Unity 绑定。
        ObjectNode candidate = state(op);
        if (type.equals("REPLACE") && resource.get("unity_project_key") != null && !candidate.has("unityProjectKey"))
            throw ServiceException.of(INVALID_OPERATION_STATE);
        if (candidate.has("unityProjectKey")) resources.verifyUnityCommit(actor, resource, candidate, type);
        if(revision==Long.MAX_VALUE)throw ServiceException.of(REVISION_CONFLICT);
        if(!type.equals("RESTORE")&&!"0".equals(resource.get("del_flag")))throw ServiceException.of(RESOURCE_DELETED);
        if(pointer.containsKey("kind")&&!pointer.get("kind").toString().equalsIgnoreCase(resource.get("resource_type").toString()))throw ServiceException.of(INVALID_CLOSURE);
        ObjectNode before=snapshot(resource);
        if(type.equals("DELETE")){
            // 与发布共用资源行锁，并使用当前锁定读，避免旧事务快照漏看刚提交的引用。
            if(!jdbc.queryForList("SELECT id FROM wx_3d_scene_publication_resource WHERE resource_id=? LIMIT 1 FOR UPDATE",resource.get("id")).isEmpty())
                throw ServiceException.of(RESOURCE_REFERENCED);
            // 版本和派生场景均需长期保留历史资源，删除与引用写入持有相同资源行锁。
            if (!jdbc.queryForList("SELECT 1 FROM wx_3d_scene_revision_resource WHERE resource_id=? LIMIT 1 FOR UPDATE",resource.get("id")).isEmpty())
                throw ServiceException.of(RESOURCE_REFERENCED);
            if ("MODEL".equals(resource.get("resource_type")) && ArtResourceBindingManifest.isSharedFormat(resource.get("content_format")) &&
                    isPinnedBakedModel(resource.get("id"))) throw ServiceException.of(RESOURCE_REFERENCED);
            jdbc.update("UPDATE wx_3d_resource SET del_flag='1',current_revision=?,current_operation_id=?,update_by=? WHERE id=?",revision+1,operation,actor.user(),resource.get("id"));
            for(String table:DIRECTORIES)jdbc.update("UPDATE "+table+" SET del_flag='1',status='OFFLINE' WHERE resource_id=? AND tenant_id=?",resource.get("id"),resource.get("tenant_id"));
        }else{
            ObjectNode committedState=state(op);
            if("REPLACE".equals(type)&&(committedState.has("modelData")||reserved.get("coverImageId") instanceof Long))
                updateUnityReplacementDirectory(resource,actor,committedState.get("modelData"),reserved.get("coverImageId"));
            try {
                writePointer(resource.get("id"),operation,actor.user(),revision+1,pointer);
            } catch (DuplicateKeyException occupied) {
                // 从删除态恢复时，数据库重新占用原绑定。并发新建获胜则保留旧资源及目录的删除状态。
                if (type.equals("RESTORE") && "1".equals(resource.get("del_flag"))
                        && resource.get("unity_project_key") != null) {
                    throw ServiceException.of(UNITY_RESTORE_BINDING_OCCUPIED);
                }
                throw occupied;
            }
            if(type.equals("RESTORE")&&pointer.get("directories") instanceof JsonNode directories)for(String table:DIRECTORIES)for(JsonNode row:directories.path(table))
                jdbc.update("UPDATE "+table+" SET del_flag=?,status=? WHERE id=? AND resource_id=? AND tenant_id=?",row.path("del_flag").asText(),row.path("status").asText(),row.path("id").asText(),resource.get("id"),resource.get("tenant_id"));
        }
        writeReceipt(resource.get("id"),operation,revision+1,before,(JsonNode)pointer.get("lightingProfile"));
        if (pointer.get("binding") instanceof Map<?,?> binding) {
            @SuppressWarnings("unchecked") Map<String,Object> previousBinding = (Map<String,Object>) binding;
            shared.restoreBinding(resource.get("id").toString(), revision + 1, previousBinding);
            if (ArtResourceArtifactSetVerifier.BAKED_SCENE_FORMAT.equals(pointer.get("content_format")))
                jdbc.update("INSERT INTO wx_3d_art_scene_model_pin(scene_resource_id,scene_revision,model_guid,model_resource_id,model_revision) " +
                        "SELECT scene_resource_id,?,model_guid,model_resource_id,model_revision FROM wx_3d_art_scene_model_pin " +
                        "WHERE scene_resource_id=? AND scene_revision=?", revision + 1, resource.get("id"), previousBinding.get("revision"));
        }
        return true;
    }
    private boolean isPinnedBakedModel(Object resourceId) {
        // 尚未部署场景扩展的数据库仍能维护原资源。扩展部署后即使暂停新发布，也保留已提交的固定引用保护。
        try {
            return !jdbc.queryForList("SELECT scene_resource_id FROM wx_3d_art_scene_model_pin " +
                    "WHERE model_resource_id=? LIMIT 1 FOR UPDATE", resourceId).isEmpty();
        } catch (org.springframework.jdbc.BadSqlGrammarException error) {
            // 只兼容尚无扩展表的旧结构。其它查询错误不能放过删除保护。
            if ("42S02".equals(error.getSQLException().getSQLState())) return false;
            throw error;
        }
    }

    /** 资源锁和期望修订已通过。名称、分类和封面沿用同一资源事务提交，失败时旧目录与旧修订一并保留。 */
    private void updateUnityReplacementDirectory(Map<String, Object> resource, ArtResourceAccess.Actor actor,
                                                 JsonNode modelData, Object coverValue) {
        String belong = "GLOBAL_SYSTEM".equals(resource.get("resource_scope")) ? "SYSTEM" : "MINE";
        var directories = jdbc.queryForList("""
                SELECT id,cover_image_id FROM wx_3d_model
                WHERE resource_id=? AND tenant_id=? AND resource_belong=? AND del_flag='0'
                LIMIT 2 FOR UPDATE
                """, resource.get("id"), resource.get("tenant_id"), belong);
        if (directories.size() != 1) throw ServiceException.of(UNITY_BINDING_UNAVAILABLE);
        var directory = directories.get(0);
        Long coverImageId=coverValue instanceof Long value?value:null;
        if(coverImageId!=null){
            // 沿用模型编辑的上传者、图片格式及权限检查；原编号可作为保留封面幂等重放。
            boolean retained=directory.get("cover_image_id") instanceof Number previous&&previous.longValue()==coverImageId;
            images.bindModelCover(coverImageId,actor,belong,retained);
        }
        if(modelData!=null&&coverImageId!=null){
            jdbc.update("UPDATE wx_3d_model SET model_name=?,category=?,cover_image_id=?,update_by=?,update_time=CURRENT_TIMESTAMP WHERE id=?",
                    modelData.path("modelName").asText(),modelData.path("category").asText(),coverImageId,actor.user(),directory.get("id"));
        }else if(modelData!=null){
            jdbc.update("UPDATE wx_3d_model SET model_name=?,category=?,update_by=?,update_time=CURRENT_TIMESTAMP WHERE id=?",
                    modelData.path("modelName").asText(),modelData.path("category").asText(),actor.user(),directory.get("id"));
        }else if(coverImageId!=null){
            jdbc.update("UPDATE wx_3d_model SET cover_image_id=?,update_by=?,update_time=CURRENT_TIMESTAMP WHERE id=?",
                    coverImageId,actor.user(),directory.get("id"));
        }
    }

    /** 由模型执行器在持有资源、操作及导入任务锁的事务中调用。 */
    boolean commitModel(Map<String,Object> resource,Map<String,Object> op,ModelImportPublication.Ready ready,
                        JsonNode directory,ArtResourceAccess.Actor actor) {
        if(!org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("模型发布必须在受控事务中执行");
        String type=(String)op.get("operation_type");
        if(!Set.of("CREATE","REPLACE").contains(type) || !"UPLOADING".equals(op.get("status")) ||
                !Objects.equals(resource.get("id"),op.get("resource_id")) ||
                !Objects.equals(resource.get("tenant_id"),op.get("tenant_id")) ||
                !Objects.equals(resource.get("resource_scope"),op.get("resource_scope")) ||
                !"WEB_UPLOAD".equals(resource.get("upload_source")) || !"MODEL".equals(resource.get("resource_type")) ||
                !"0".equals(resource.get("del_flag")))throw ServiceException.of(INVALID_OPERATION_STATE);
        String operation=(String)op.get("id");
        Object resourceId=resource.get("id");
        long revision=((Number)resource.get("current_revision")).longValue();
        if(revision!=((Number)op.get("expected_revision")).longValue() || revision==Long.MAX_VALUE) {
            jdbc.update("UPDATE wx_3d_resource_operation SET status='CONFLICT',error_code=? WHERE id=?",
                    String.valueOf(REVISION_CONFLICT.getCode()),operation);
            return false;
        }
        boolean creating="CREATE".equals(type);
        if(!(creating?"PENDING":"READY").equals(resource.get("content_state")))throw ServiceException.of(INVALID_OPERATION_STATE);
        var linked=jdbc.queryForList("SELECT * FROM wx_3d_model WHERE resource_id=? AND del_flag='0' FOR UPDATE",resourceId);
        if(creating?!linked.isEmpty():linked.size()!=1 || !Objects.equals(resource.get("tenant_id"),linked.get(0).get("tenant_id")))
            throw ServiceException.of(INVALID_OPERATION_STATE);
        var before=snapshot(resource);
        long operator=((Number)op.get("operator_id")).longValue();
        if (actor.user() != operator) throw ServiceException.of(INVALID_OPERATION_STATE);
        Map<String, Object> previous = creating ? Map.of() : linked.get(0);
        boolean redirect = directory.has("catalogTarget");
        if (redirect) {
            if (!creating) throw ServiceException.of(INVALID_OPERATION_STATE);
            var target = directory.path("catalogTarget");
            var targets = jdbc.queryForList("SELECT * FROM wx_3d_model WHERE id=? AND del_flag='0' FOR UPDATE",
                    target.path("id").asText());
            if (targets.size() != 1 || !Dim3dModelWriteService.visible(targets.get(0), actor)) {
                throw ServiceException.of(NOT_VISIBLE);
            }
            previous = targets.get(0);
            Object previousResource = previous.get("resource_id");
            if (previousResource != null) {
                // 异步网页转换最终提交也拦截替换原生目录，避免较早的请求在绑定后迟到回写。
                jdbc.queryForList("SELECT upload_source,content_format FROM wx_3d_resource WHERE id=?", previousResource)
                        .forEach(Dim3dModelWriteService::requireFileExchangeAllowed);
            }
            String oldScope = "SYSTEM".equals(previous.get("resource_belong")) ? "GLOBAL_SYSTEM" : "TENANT_SHARED";
            access.maintain(actor, oldScope, previous.get("tenant_id").toString());
            // 确认后的另一次目录换文件或归属变更使本次提交冲突，旧目录和候选资源一并回滚。
            if (!Objects.toString(previous.get("resource_id"), "").equals(target.path("resourceId").asText())
                    || !Objects.toString(previous.get("model_file_id"), "").equals(target.path("modelFileId").asText())
                    || !Objects.toString(previous.get("tenant_id"), "").equals(target.path("tenantId").asText())
                    || !Objects.toString(previous.get("resource_belong"), "").equals(target.path("resourceBelong").asText())) {
                throw ServiceException.of(REVISION_CONFLICT);
            }
        }
        String name=directory.path("modelName").asText(),category=directory.path("category").asText();
        // 旧确认请求没有新增字段。替换从锁定目录保全省略项，显式空值才清空封面或描述。
        Object description = directory.has("modelDesc") ? directory.path("modelDesc").asText() : previous.get("model_desc");
        String paid = directory.has("isPaid") ? directory.path("isPaid").asText() : Objects.toString(previous.get("is_paid"), "FREE");
        Object price = previous.get("price");
        if (creating) price = 0;
        if (directory.has("isPaid")) price = directory.path("price").asInt();
        Object cover = previous.get("cover_image_id");
        if (directory.has("coverImageId")) {
            cover = null;
            if (directory.hasNonNull("coverImageId")) cover = Long.valueOf(directory.path("coverImageId").asText());
        }
        String belong = ModelImportService.targetBelong(op, directory);
        String scope = Dim3dModelWriteService.scope(belong);
        String owner = Dim3dModelWriteService.owner(actor, belong);
        boolean scopeChanged = !scope.equals(resource.get("resource_scope")) || !owner.equals(resource.get("tenant_id"));
        if (cover != null && (directory.hasNonNull("coverImageId") || redirect || scopeChanged)) {
            // 只迁移仍由当前目录独占的原封面，新封面沿用已有上传者与范围校验。
            long coverId = ((Number) cover).longValue();
            boolean retained = previous.get("cover_image_id") instanceof Number id && id.longValue() == coverId;
            images.bindModelCover(coverId, actor, belong,
                    retained ? previous.get("resource_belong").toString() : null,
                    previous.get("id") instanceof Number id ? id.longValue() : null);
        }
        if(creating && !redirect) {
            // 目录的主键单独生成，受管模型通过资源主键关联，旧文件编号为空。
            jdbc.update("""
                    INSERT INTO wx_3d_model(resource_id,model_file_id,tenant_id,model_name,category,model_desc,
                        resource_belong,is_paid,price,cover_image_id,status,data_user_id,create_by,update_by)
                    VALUES(?,NULL,?,?,?,?,?,?,?,?,'ONLINE',?,?,?)
                    """, resourceId,owner,name,category,description,belong,paid,price,cover,operator,operator,operator);
        } else if (redirect) {
            jdbc.update("""
                    UPDATE wx_3d_model SET resource_id=?,model_file_id=NULL,tenant_id=?,resource_belong=?,data_user_id=?,
                        model_name=?,category=?,model_desc=?,is_paid=?,price=?,cover_image_id=?,update_by=?,
                        update_time=CURRENT_TIMESTAMP WHERE id=?
                    """, resourceId, owner, belong, operator, name, category, description, paid, price, cover, operator,
                    previous.get("id"));
        } else if (scopeChanged) {
            jdbc.update("""
                    UPDATE wx_3d_model SET tenant_id=?,resource_belong=?,data_user_id=?,model_name=?,category=?,
                        model_desc=?,is_paid=?,price=?,cover_image_id=?,update_by=?,update_time=CURRENT_TIMESTAMP WHERE id=?
                    """, owner, belong, operator, name, category, description, paid, price, cover, operator, previous.get("id"));
        } else {
            jdbc.update("UPDATE wx_3d_model SET model_name=?,category=?,model_desc=?,is_paid=?,price=?,cover_image_id=?,update_by=? WHERE id=?",
                    name,category,description,paid,price,cover,operator,linked.get(0).get("id"));
        }
        var checked=ready.manifest();
        if (scopeChanged) {
            // 旧范围只用于上传、转换及身份复核，正式归属与文件指针、快照和回执原子提交。
            jdbc.update("UPDATE wx_3d_resource SET resource_scope=?,tenant_id=?,data_user_id=? WHERE id=?",
                    scope, owner, operator, resourceId);
            jdbc.update("UPDATE wx_3d_resource_operation SET resource_scope=?,tenant_id=?,storage_prefix=? WHERE id=?",
                    scope, owner, ready.prefix(), operation);
        }
        writePointer(resourceId,operation,operator,revision+1,Map.of("storage_prefix",ready.prefix(),
                "manifest_path",ready.manifestPath(),"manifest_sha256",checked.manifestSha256(),
                "content_hash",checked.contentHash(),"content_format",checked.contentFormat(),
                "platform","WebGL","app_compatibility",checked.compatibility()));
        writeReceipt(resourceId,operation,revision+1,before);
        return true;
    }

    /** 同内容修订保留原对象键与快照。修订递增使尚未提交的旧归属操作失效。 */
    void moveModelScope(Map<String, Object> resource, String scope, String owner, ArtResourceAccess.Actor actor,
                        Runnable writeDirectory) {
        if (ArtResourceBindingManifest.isSharedFormat(resource.get("content_format"))) throw ServiceException.of(SCOPE_CHANGE_FORBIDDEN);
        long revision = ((Number) resource.get("current_revision")).longValue();
        if (revision < 1 || revision == Long.MAX_VALUE) throw ServiceException.of(REVISION_CONFLICT);
        Object id = resource.get("id");
        String operation = UUID.randomUUID().toString();
        var before = snapshot(resource);
        String hash = resources.hash(json.createObjectNode().put("resourceId", id.toString())
                .put("resourceScope", scope).put("tenantId", owner).put("expectedRevision", Long.toString(revision)));
        // 沿用受管操作表和替换型同内容回执，先建立操作行以满足当前指针的复合外键。
        jdbc.update("""
                INSERT INTO wx_3d_resource_operation(id,resource_id,operation_type,resource_scope,tenant_id,operator_id,
                    request_hash,expected_revision,storage_prefix,expires_at)
                VALUES(?,?,'REPLACE',?,?,?,?,?,?,CURRENT_TIMESTAMP)
                """, operation, id, scope, owner, actor.user(), hash, revision, resource.get("storage_prefix"));
        jdbc.update("""
                UPDATE wx_3d_resource SET resource_scope=?,tenant_id=?,data_user_id=?,current_revision=?,
                    current_operation_id=?,update_by=? WHERE id=?
                """, scope, owner, actor.user(), revision + 1, operation, actor.user(), id);
        writeDirectory.run();
        writeReceipt(id, operation, revision + 1, before);
    }

    private void writePointer(Object resourceId,String operation,long operator,long revision,Map<String,Object> pointer) {
        jdbc.update("UPDATE wx_3d_resource SET storage_prefix=?,manifest_path=?,manifest_sha256=?,content_hash=?,content_format=?,platform=?,app_compatibility=?,shared_package_id=?,shared_package_path=?,content_state='READY',del_flag='0',current_revision=?,current_operation_id=?,update_by=? WHERE id=?",
                pointer.get("storage_prefix"),pointer.get("manifest_path"),pointer.get("manifest_sha256"),
                pointer.get("content_hash"),pointer.get("content_format"),pointer.get("platform"),pointer.get("app_compatibility"),
                pointer.get("shared_package_id"),pointer.get("shared_package_path"),
                revision,operation,operator,resourceId);
    }

    private void writeReceipt(Object resourceId,String operation,long revision,ObjectNode before) {
        writeReceipt(resourceId,operation,revision,before,null);
    }

    private void writeReceipt(Object resourceId,String operation,long revision,ObjectNode before,JsonNode profile) {
        var after = snapshot(jdbc.queryForMap("SELECT * FROM wx_3d_resource WHERE id=?",resourceId));
        // 证明只与提交操作绑定，不增加可变资源表字段，后续保存场景不需在事务中读对象存储。
        if (profile != null) ((ObjectNode)after.get("resource")).set("lightingProfile", profile);
        // 快照和成功回执与当前指针同事务，响应丢失后重读操作即可。
        jdbc.update("UPDATE wx_3d_resource_operation SET status='COMMITTED',committed_revision=?,before_snapshot=?,after_snapshot=?,error_code=NULL WHERE id=?",
                revision,write(before),write(after),operation);
    }
    private ObjectNode snapshot(Map<String,Object> resource){
        ObjectNode root=json.createObjectNode(),entry=json.createObjectNode(),dirs=json.createObjectNode();
        for(String key:POINTER)if(resource.get(key)==null)entry.putNull(key);else entry.put(key,resource.get(key).toString());
        entry.put("id",resource.get("id").toString());entry.put("current_revision",resource.get("current_revision").toString());
        // 固定快照同时保存授权范围和Unity绑定，恢复历史共享包时不依赖当前指针猜测其来源。
        for(String key:List.of("resource_scope","tenant_id","unity_project_key","unity_resource_id","unity_prefab_guid"))
            if(resource.get(key)==null)entry.putNull(key);else entry.put(key,resource.get(key).toString());
        root.set("resource",entry);
        for(String table:DIRECTORIES){ArrayNode list=json.createArrayNode();for(var row:jdbc.queryForList("SELECT id,del_flag,status FROM "+table+" WHERE resource_id=? AND tenant_id=? ORDER BY id",resource.get("id"),resource.get("tenant_id"))){ObjectNode item=json.createObjectNode();row.forEach((key,value)->item.put(key.toLowerCase(Locale.ROOT),String.valueOf(value)));list.add(item);}dirs.set(table,list);}root.set("directories",dirs);return root;
    }
    private Map<String,Object> operation(String id,ArtResourceAccess.Actor actor,boolean lock){
        var rows=jdbc.queryForList("SELECT * FROM wx_3d_resource_operation WHERE id=? AND operator_id=? AND "+VISIBLE+(lock?" FOR UPDATE":""),id,actor.user(),Long.toString(actor.tenant()));
        if(rows.isEmpty())throw ServiceException.of(NOT_VISIBLE);var row=rows.get(0);access.maintain(actor,(String)row.get("resource_scope"),(String)row.get("tenant_id"));Map<String,Object> normalized=new HashMap<>();row.forEach((key,value)->normalized.put(key.toLowerCase(Locale.ROOT),value));
        // 原始模型必须经导入编排发布，旧热更接口不能为其固定文件计划或提交热更包。
        if(state(normalized).path("modelImport").asBoolean(false))throw ServiceException.of(INVALID_OPERATION_STATE);
        return normalized;
    }
    private static String staging(Map<String,Object> op){return "resources/staging/"+op.get("resource_scope")+"/"+op.get("tenant_id")+"/"+op.get("resource_id")+"/"+op.get("id")+"/";}
    private ObjectNode state(Map<String,Object> op){return op.get("candidate_descriptor")==null?json.createObjectNode():(ObjectNode)parse(op.get("candidate_descriptor"));}
    private JsonNode parse(Object value){try{String text=value instanceof java.sql.Clob clob?clob.getSubString(1,Math.toIntExact(clob.length())):value instanceof byte[] bytes?new String(bytes,StandardCharsets.UTF_8):value.toString();return json.readTree(text);}catch(Exception ex){throw ServiceException.of(INVALID_CLOSURE);}}
    private void save(String operation,ObjectNode state){jdbc.update("UPDATE wx_3d_resource_operation SET candidate_descriptor=? WHERE id=?",write(state),operation);}
    private String write(JsonNode node){try{return json.writeValueAsString(node);}catch(Exception ex){throw ServiceException.of(INVALID_CLOSURE);}}
    private static void live(Map<String,Object> op){Object value=op.get("expires_at");LocalDateTime expiry=value instanceof Timestamp t?t.toLocalDateTime():(LocalDateTime)value;if(!expiry.isAfter(LocalDateTime.now(ZoneOffset.UTC)))throw ServiceException.of(OPERATION_EXPIRED);}
    private static String text(JsonNode node,String key){JsonNode n=node.get(key);if(n==null||!n.isTextual()||n.asText().isBlank())bad();return n.asText();}
    /** 共享包编号和逻辑路径同时受请求合同长度限制，避免把无效值写入操作记录。 */
    private static String text(JsonNode node, String key, int maxLength) {
        String value = text(node, key);
        if (value.length() > maxLength) bad();
        return value;
    }
    private static void exact(JsonNode node,Set<String> fields){if(node==null||!node.isObject()||node.size()!=fields.size())bad();node.fieldNames().forEachRemaining(key->{if(!fields.contains(key))bad();});}
    private static void bad(){throw new ServiceException(400,"资源提交或上传计划格式无效");}
}
