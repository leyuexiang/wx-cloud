package cn.iocoder.wx.module.dimensions.service;

import cn.iocoder.wx.framework.common.exception.ServiceException;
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
    @Resource private ObjectMapper json;
    @Resource private PlatformTransactionManager transactions;
    @Resource private ArtSharedArtifactStore shared;
    private final ArtResourceBindingManifest bindings = new ArtResourceBindingManifest();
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
        var files=verifiedSnapshotFiles(snapshot,id,contentHash,prefix,manifest);
        if(!path.equals(manifest) && files.stream().noneMatch(file->file.path().equals(path)))
            throw ServiceException.of(NOT_VISIBLE);
        if (ArtResourceBindingManifest.isSharedFormat(snapshot.path("content_format").asText()) && !path.equals(manifest)) {
            var member = files.stream().filter(file -> file.path().equals(path)).findFirst().orElseThrow();
            String domain = shared.revisionDomain(id, revision, row.get("resource_scope").toString(), row.get("tenant_id").toString(), snapshot);
            return shared.sign(domain, member);
        }
        var signed=signer.sign(prefix,path);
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
        var checked = modelVerifier.verify(store.readManifest(prefix, manifest), id,
                snapshot.path("manifest_sha256").asText(), manifest);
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
            case "unity.assetbundle.v1" -> {
                var checked=verifier.verify(store.readManifest(prefix,manifest),id,digest,manifest);
                // 历史快照缺省字段保持兼容；有明确平台/兼容标识时必须与真实清单一致。
                if(!contentHash.equals(checked.contentHash())
                        || snapshot.has("platform") && !"WebGL".equals(snapshot.path("platform").asText())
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
    public Map<String,Object> create(JsonNode body) {
        return create(body,false);
    }
    /** 模型导入复用既有权限、身份及事务；标记由服务端决定，客户端不得声明。 */
    public Map<String,Object> createModelImport(JsonNode body) {
        return create(body,true);
    }
    private Map<String,Object> create(JsonNode body,boolean modelImport) {
        var actor=access.actor();
        String operation=text(body,"operationId",36);
        if(!operation.matches("[0-9a-f]{8}-[0-9a-f]{4}-[1-5][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")) bad();
        String type=text(body,"operationType",16);
        if(!Set.of("CREATE","REPLACE","DELETE","RESTORE").contains(type)) bad();
        boolean creating=type.equals("CREATE");
        if(modelImport && !Set.of("CREATE","REPLACE").contains(type)) bad();
        fields(body,creating?Set.of("operationId","operationType","resourceScope","metadata"):
            type.equals("RESTORE")?Set.of("operationId","operationType","resourceId","expectedRevision","snapshotOperationId"):
            Set.of("operationId","operationType","resourceId","expectedRevision"));
        if(creating) {
            String scope=text(body,"resourceScope",20);
            access.maintain(actor,scope,scope.equals("GLOBAL_SYSTEM")?"0":Long.toString(actor.tenant()));
            var meta=body.get("metadata");fields(meta,Set.of("resourceName","resourceType","assetName"));
            text(meta,"resourceName",150);text(meta,"assetName",150);
            String resourceType = text(meta,"resourceType",20);
            // Web 导入仍只接受普通模型。烘焙场景由原生资源上传事务创建。
            if(!Set.of("MODEL","SPRITE","LIGHTING","COMPOSITION","SCENE").contains(resourceType) ||
                "SCENE".equals(resourceType) && (modelImport || !ArtResourceManifestVerifier.scenePath(text(meta,"assetName",150)))) bad();
        } else { id(text(body,"resourceId",19)); revision(text(body,"expectedRevision",19)); }
        if(type.equals("RESTORE")) {
            String snapshot=text(body,"snapshotOperationId",36);
            try { UUID.fromString(snapshot); } catch(Exception e) { bad(); }
        }
        String hash=hash(body);
        // 并发同号插入失败后先回滚，再查询原操作，避免在已标记回滚的事务中继续写入。
        try { return new TransactionTemplate(transactions).execute(status -> {
            var existing=operationRows(operation,actor);
            if(!existing.isEmpty()) return replayMode(existing.get(0),actor,hash,modelImport);
            long resource; String scope,owner; long expected=0;
            if(creating) {
                resource=IdWorker.getId(); scope=body.get("resourceScope").asText();
                owner=scope.equals("GLOBAL_SYSTEM")?"0":Long.toString(actor.tenant());
                var m=body.get("metadata");
                jdbc.update("INSERT INTO wx_3d_resource(id,resource_name,resource_type,asset_name,resource_relative_path,resource_scope,tenant_id,content_state,create_by) VALUES(?,?,?,?,?,?,?,'PENDING',?)",
                    resource,m.get("resourceName").asText(),m.get("resourceType").asText(),m.get("assetName").asText(),"",scope,owner,actor.user());
            } else {
                var row=visible(body.get("resourceId").asText(),actor,type.equals("RESTORE"));
                if (type.equals("REPLACE") && ArtResourceBindingManifest.isSharedFormat(row.get("content_format")))
                    throw ServiceException.of(MANAGED_STORAGE_WRITE_FORBIDDEN);
                if(!modelImport && type.equals("REPLACE") && "WEB_UPLOAD".equals(row.get("upload_source")))
                    throw ServiceException.of(INVALID_OPERATION_STATE);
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
            jdbc.update("INSERT INTO wx_3d_resource_operation(id,resource_id,operation_type,resource_scope,tenant_id,operator_id,request_hash,expected_revision,storage_prefix,candidate_descriptor,expires_at) VALUES(?,?,?,?,?,?,?,?,?,?,?)",
                operation,resource,type,scope,owner,actor.user(),hash,expected,prefix,
                modelImport?"{\"modelImport\":true}":type.equals("RESTORE")?"{\"snapshotOperationId\":\""+body.get("snapshotOperationId").asText()+"\"}":null,
                Timestamp.valueOf(LocalDateTime.now(ZoneOffset.UTC).plusHours(1)));
            return view(operationRows(operation,actor).get(0));
        }); } catch(DuplicateKeyException ex) {
            var rows=operationRows(operation,actor);
            if(rows.isEmpty()) throw ServiceException.of(NOT_VISIBLE);
            return replayMode(rows.get(0),actor,hash,modelImport);
        }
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
    private Map<String,Object> replayMode(Map<String,Object> row,ArtResourceAccess.Actor actor,String hash,boolean modelImport) {
        var result=replay(row,actor,hash);
        Object stored=row.get("candidate_descriptor");boolean marked=false;
        if(stored!=null) try {
            String text=stored instanceof java.sql.Clob c?c.getSubString(1,Math.toIntExact(c.length())):
                stored instanceof byte[] bytes?new String(bytes,StandardCharsets.UTF_8):stored.toString();
            marked=json.readTree(text).path("modelImport").asBoolean(false);
        }catch(Exception ex){throw ServiceException.of(INVALID_CLOSURE);}
        if(marked!=modelImport) throw ServiceException.of(IDEMPOTENCY_CONFLICT);
        return result;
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
        if(row.get("committed_revision")!=null)out.put("committedRevision",row.get("committed_revision").toString());
        Object stored=row.get("expires_at");
        LocalDateTime expiry=stored instanceof Timestamp stamp?stamp.toLocalDateTime():(LocalDateTime)stored;
        out.put("expiresAt",expiry.toInstant(ZoneOffset.UTC).toString());
        if("UPLOADING".equals(row.get("status")) && expiry.isBefore(LocalDateTime.now(ZoneOffset.UTC))) out.put("status","EXPIRED");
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
