package cn.iocoder.wx.module.dimensions.service;

import cn.iocoder.wx.framework.common.exception.ServiceException;
import cn.iocoder.wx.module.system.api.dict.DictDataApi;
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import jakarta.annotation.Resource;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.nio.ByteBuffer;
import java.nio.charset.*;
import java.sql.Clob;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import java.util.concurrent.Semaphore;
import java.util.function.Supplier;
import static cn.iocoder.wx.module.dimensions.exception.ArtResourceErrorCode.*;

/** 多资源准备与发布：来源、目录、内容及组回执短事务提交，大文件冻结在事务外完成。 */
@Service
public class ArtResourceBatchService {
    public static final int MAX_REQUEST_BYTES = 32 * 1024 * 1024;
    @Resource private LightingProfiles lightingProfiles=new LightingProfiles();
    @Resource private JdbcTemplate jdbc;
    @Resource private PlatformTransactionManager transactions;
    @Resource private ArtResourceAccess access;
    @Resource private DictDataApi dictionaries;
    @Resource private ArtResourceObjectStore store;
    @Resource private ArtSharedArtifactStore shared;
    @Resource private ArtResourceUploadSigner uploads;
    @Resource private ArtBakedSceneModelPins bakedModelPins;
    @Value("${dim3d.resource.batch-enabled:false}") private boolean enabled;
    @Value("${dim3d.resource.baked-scene-batch-enabled:false}") private boolean bakedSceneEnabled;
    private final ArtResourcePublishPlanVerifier plans = new ArtResourcePublishPlanVerifier();
    private final ArtResourceArtifactSetVerifier artifacts = new ArtResourceArtifactSetVerifier();
    private final ArtResourceBindingManifest manifests = new ArtResourceBindingManifest();
    private final ArtResourceManifestVerifier smallJson = new ArtResourceManifestVerifier();
    private static final ObjectMapper JSON = new ObjectMapper().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final List<String> DIRECTORIES = List.of("wx_3d_model", "wx_3d_icon", "wx_3d_template");
    private static final Set<String> POINTER = Set.of("id", "current_revision", "storage_prefix", "manifest_path", "manifest_sha256",
            "content_hash", "content_format", "platform", "app_compatibility", "content_state", "del_flag");
    private final Semaphore work = new Semaphore(2);
    private record Envelope(ObjectNode request, ObjectNode plan, byte[] artifactBytes,
                            ArtResourceArtifactSetVerifier.Verified artifact, Map<String, byte[]> metadata,
                            List<ArtResourceManifestVerifier.FileSpec> files, Set<String> nativeFiles) {
        String compatibility() { return request.path("artifactSet").path("appCompatibility").asText(); }
        String format() { return bakedScene() ? ArtResourceArtifactSetVerifier.BAKED_SCENE_FORMAT : ArtResourceBindingManifest.FORMAT; }
        boolean bakedScene() { return ArtResourceArtifactSetVerifier.BAKED_SCENE_FORMAT.equals(request.path("artifactSet").path("contentFormat").asText()); }
    }
    private record Scope(ArtResourceAccess.Actor actor, ArtResourcePublishPlanVerifier.Domain domain, String id) {}
    private record State(Map<String, Map<String, Object>> sources, Map<String, Map<String, Object>> resources,
                         Map<String, Map<String, Object>> models, Map<String, List<Map<String, Object>>> directories,
                         ArtResourcePublishPlanVerifier.Snapshot snapshot) {}
    private record Frozen(ArtResourceBindingManifest.Created binding, String prefix) {}
    private record Reservation(String attempt, ArtResourcePublishPlanVerifier.Group group, Map<String, String> ids) {}

    public ObjectNode prepare(byte[] bytes) {
        requireEnabled();
        if (!work.tryAcquire()) throw ServiceException.of(RETRYABLE_DEPENDENCY);
        try {
            ObjectNode request = parse(bytes, MAX_REQUEST_BYTES); exact(request, Set.of("plan", "artifactSet", "metadata"));
            if (!(request.get("plan") instanceof ObjectNode plan)) throw ServiceException.of(INVALID_CLOSURE);
            String operation = uuid(text(plan, "operationId", 36)), space = text(plan, "sourceNamespace", 128);
            ArtResourceManifestVerifier.requirePath(space);
            Scope scope = scope(text(plan, "resourceScope", 20));
            String hash = text(plan, "planHash", 64);
            if (!ArtResourceManifestVerifier.digest(hash) || !hash.equals(plans.planHash(plan))) throw ServiceException.of(CHECKSUM_MISMATCH);
            var existing = operation(operation, scope, false);
            if (existing != null) {
                if (!hash.equals(existing.get("plan_hash"))) throw ServiceException.of(IDEMPOTENCY_CONFLICT);
                return prepared(existing, scope);
            }
            Envelope envelope = envelope(request);
            if (envelope.bakedScene()) bakedModelPins.verify(envelope.artifact(), scope.domain(), envelope.compatibility());
            var categories = categories(plan);
            ensureNamespace(scope, space);
            tx(() -> {
                lockNamespace(scope, space);
                var replay = operation(operation, scope, true);
                if (replay != null) {
                    if (!hash.equals(replay.get("plan_hash"))) throw ServiceException.of(IDEMPOTENCY_CONFLICT);
                    return null;
                }
                expire(scope, space);
                State state = state(scope, space, categories);
                var checked = plans.verify(writeBytes(plan), envelope.artifact(), state.snapshot());
                long expires = Instant.now().plusSeconds(86400).getEpochSecond();
                jdbc.update("INSERT INTO wx_3d_art_operation(id,domain_id,source_namespace,resource_scope,tenant_id,operator_id,plan_hash,artifact_hash,request_json,file_plan_json,status,expires_at) VALUES(?,?,?,?,?,?,?,?,?,?,'PREPARED',?)",
                        operation, scope.id(), space, scope.domain().scope(), scope.domain().owner(), scope.actor().user(), hash,
                        envelope.artifact().contentHash(), write(request), write(filePlan(envelope.files())), expires);
                for (var group : checked.groups()) {
                    var receipt = JSON.createObjectNode().put("groupId", group.groupId()).put("status", "PREPARED").putNull("errorCode");
                    var rows = receipt.putArray("bindings");
                    for (var binding : group.bindings()) {
                        Map<String, Object> source = state.sources().get(binding.sourceKey());
                        if (envelope.bakedScene() && binding.action().equals("REPLACE") &&
                                !envelope.artifact().platform().equals(state.resources().get(binding.resourceId()).get("platform")))
                            throw ServiceException.of(INCOMPATIBLE_PLAYER);
                        String id;
                        if (binding.action().equals("CREATE")) {
                            if (source != null && !"UNPUBLISHED".equals(source.get("mapping_state"))) throw ServiceException.of(REVISION_CONFLICT);
                            if (source == null) {
                                id = Long.toString(IdWorker.getId()); long directory = IdWorker.getId();
                                jdbc.update("INSERT INTO wx_3d_resource(id,resource_name,resource_type,asset_name,resource_relative_path,resource_scope,tenant_id,content_state,current_revision,content_format,platform,app_compatibility,create_by) VALUES(?,?,?,?,?,?,?,'PENDING',0,?,?,?,?)",
                                        id, binding.metadata().resourceName(), binding.entry().kind(), binding.entry().assetName(), "", scope.domain().scope(), scope.domain().owner(),
                                        envelope.format(), envelope.artifact().platform(), envelope.compatibility(), scope.actor().user());
                                jdbc.update("INSERT INTO wx_3d_art_source(domain_id,source_namespace,source_key,resource_id,directory_id,mapping_state,reserved_operation_id,resource_kind) VALUES(?,?,?,?,?,'RESERVED',?,?)",
                                        scope.id(), space, binding.sourceKey(), id, directory, operation, binding.entry().kind());
                            } else {
                                id = source.get("resource_id").toString(); var resource = state.resources().get(id);
                                if (!"PENDING".equals(resource.get("content_state")) || !"0".equals(resource.get("del_flag"))) throw ServiceException.of(RESOURCE_DELETED);
                                jdbc.update("UPDATE wx_3d_art_source SET mapping_state='RESERVED',reserved_operation_id=?,resource_kind=? WHERE resource_id=?", operation, binding.entry().kind(), id);
                                jdbc.update("UPDATE wx_3d_resource SET resource_name=?,resource_type=?,asset_name=?,platform=?,app_compatibility=?,content_format=? WHERE id=?",
                                        binding.metadata().resourceName(), binding.entry().kind(), binding.entry().assetName(), envelope.artifact().platform(),
                                        envelope.compatibility(), envelope.format(), id);
                            }
                            rows.addObject().put("sourceKey", binding.sourceKey()).put("action", binding.action()).put("resourceId", id).put("revision", "0")
                                    .putNull("metadataHash").putNull("contentArtifactHash");
                        } else {
                            var current = state.snapshot().current().get(binding.sourceKey());
                            rows.addObject().put("sourceKey", binding.sourceKey()).put("action", binding.action()).put("resourceId", current.resourceId())
                                    .put("revision", Long.toString(current.revision())).put("metadataHash", plans.metadataHash(current.resourceName(), current.category()))
                                    .put("contentArtifactHash", current.artifactHash());
                        }
                    }
                    jdbc.update("INSERT INTO wx_3d_art_group(operation_id,group_id,status,receipt_json) VALUES(?,?,'PREPARED',?)", operation, group.groupId(), write(receipt));
                }
                return null;
            });
            return prepared(operation(operation, scope, false), scope);
        } finally { work.release(); }
    }

    public ObjectNode query(String operation) {
        requireEnabled();
        var actor = access.actor(); var row = rawOperation(uuid(operation));
        Scope scope = scopeFor(row, actor); return receipt(row, scope);
    }
    /** 工作台一次读取来源及并发事实，编号只取服务端映射，不按模型名称猜测。 */
    public ObjectNode sources(String resourceScope, String sourceNamespace) {
        return sources(resourceScope, sourceNamespace, "");
    }
    public ObjectNode sources(String resourceScope, String sourceNamespace, String after) {
        requireEnabled();
        Scope scope = scope(resourceScope); ArtResourceManifestVerifier.requirePath(sourceNamespace);
        if (sourceNamespace.length() > 128) throw ServiceException.of(INVALID_CLOSURE);
        if (after == null) after = "";
        if (!after.isEmpty()) ArtResourceManifestVerifier.requirePath(after);
        ObjectNode result = JSON.createObjectNode(); var rows = result.putArray("sources");
        // 预览采用有界游标，不为读取面板锁住整个制作命名空间；准备和提交仍会重验完整可信快照。
        var page = jdbc.queryForList("SELECT s.*,r.current_revision,r.resource_type,r.resource_scope,r.tenant_id AS resource_owner,r.del_flag AS resource_deleted," +
                "r.content_format,r.content_hash,r.manifest_sha256,r.platform,r.app_compatibility," +
                "m.model_name,m.category,m.del_flag AS directory_deleted FROM wx_3d_art_source s JOIN wx_3d_resource r ON r.id=s.resource_id " +
                "LEFT JOIN wx_3d_model m ON m.id=s.directory_id AND m.resource_id=s.resource_id AND m.tenant_id=r.tenant_id " +
                "WHERE s.domain_id=? AND s.source_namespace=? AND s.source_key>? ORDER BY s.source_key LIMIT 501", scope.id(), sourceNamespace, after);
        int count = Math.min(500, page.size());
        for (var source : page.subList(0, count)) {
            if (!scope.domain().scope().equals(source.get("resource_scope")) || !scope.domain().owner().equals(source.get("resource_owner"))) throw ServiceException.of(NOT_VISIBLE);
            var item = rows.addObject().put("sourceKey", source.get("source_key").toString()).put("mappingState", source.get("mapping_state").toString());
            if ("ACTIVE".equals(source.get("mapping_state"))) {
                if (source.get("model_name") == null || source.get("category") == null) throw ServiceException.of(INVALID_OPERATION_STATE);
                item.put("resourceId", source.get("resource_id").toString()).put("revision", source.get("current_revision").toString()).put("resourceType", source.get("resource_type").toString())
                        .put("metadataHash", plans.metadataHash(source.get("model_name").toString(), source.get("category").toString())).put("artifactHash", source.get("artifact_hash").toString())
                        .put("packId", source.get("pack_id").toString()).put("assetName", source.get("asset_name").toString()).put("resourceName", source.get("model_name").toString())
                        .put("category", source.get("category").toString()).put("deleted", !"0".equals(source.get("resource_deleted")) || !"0".equals(source.get("directory_deleted")));
                // 同一行读取资源修订、摘要和平台，制作端无需为每个模型单独调用当前资源接口。
                item.put("platform", Objects.toString(source.get("platform"), ""));
                if ("MODEL".equals(source.get("resource_type"))) {
                    item.put("contentFormat", Objects.toString(source.get("content_format"), ""))
                            .put("contentHash", Objects.toString(source.get("content_hash"), ""))
                            .put("manifestSha256", Objects.toString(source.get("manifest_sha256"), ""))
                            .put("appCompatibility", Objects.toString(source.get("app_compatibility"), ""));
                }
            }
        }
        return result.put("nextCursor", page.size() > count ? page.get(count - 1).get("source_key").toString() : "");
    }
    public ObjectNode uploadTargets(String operation, JsonNode body) {
        requireEnabled();
        exact(body, Set.of("paths")); var requested = body.get("paths");
        if (!requested.isArray() || requested.size() > 128) throw ServiceException.of(INVALID_CLOSURE);
        var row = rawOperation(uuid(operation)); Scope scope = scopeFor(row, access.actor()); live(row);
        Envelope input = envelope(parseText(row.get("request_json"), MAX_REQUEST_BYTES));
        Set<String> allowed = new HashSet<>(); shared.missing(scope.id(), input.files(), input.metadata().keySet()).forEach(file -> allowed.add(file.path()));
        var result = JSON.createObjectNode().put("operationId", operation).put("expiresAt", Instant.now().plusSeconds(300).toString());
        var targets = result.putArray("targets"); Set<String> seen = new HashSet<>();
        for (JsonNode value : requested) {
            if (!value.isTextual() || !seen.add(value.asText()) || !allowed.contains(value.asText())) throw ServiceException.of(UNSAFE_PATH);
            targets.addObject().put("path", value.asText()).put("url", uploads.sign(staging(scope, operation), value.asText())).put("method", "PUT")
                    .putObject("requiredHeaders").put("Content-Type", "application/octet-stream");
        }
        return result;
    }

    public ObjectNode commit(String operation, String groupId, JsonNode body) {
        requireEnabled();
        exact(body, Set.of("planHash")); uuid(operation); uuid(groupId);
        if (!work.tryAcquire()) throw ServiceException.of(RETRYABLE_DEPENDENCY);
        try {
            var row = rawOperation(operation); Scope scope = scopeFor(row, access.actor());
            if (!text(body, "planHash", 64).equals(row.get("plan_hash"))) throw ServiceException.of(IDEMPOTENCY_CONFLICT);
            Envelope input = envelope(parseText(row.get("request_json"), MAX_REQUEST_BYTES));
            var enabled = categories(input.plan()); String space = row.get("source_namespace").toString();
            Reservation reservation;
            try {
                reservation = tx(() -> {
                    lockNamespace(scope, space); var op = operation(operation, scope, true); var group = group(operation, groupId, true);
                    if (Set.of("COMMITTED", "CANCELLED", "EXPIRED", "CONFLICT").contains(group.get("status"))) return null;
                    live(op);
                    if ("VERIFYING".equals(group.get("status")) && number(group.get("lease_until")) > Instant.now().getEpochSecond()) return null;
                    State state = state(scope, space, enabled);
                    var checked = checkGroup(input, groupId, state);
                    Map<String, String> ids = assigned(checked, state, operation);
                    String attempt = UUID.randomUUID().toString();
                    jdbc.update("UPDATE wx_3d_art_group SET status='VERIFYING',attempt_id=?,lease_until=?,error_code=NULL WHERE operation_id=? AND group_id=?",
                            attempt, Instant.now().plusSeconds(900).getEpochSecond(), operation, groupId);
                    updateSummary(operation);
                    return new Reservation(attempt, checked, ids);
                });
            } catch (ServiceException failure) { markFailure(operation, groupId, scope, null, failure); return receipt(rawOperation(operation), scope); }
            if (reservation == null) return receipt(rawOperation(operation), scope);
            try {
                Map<String, String> changes = new TreeMap<>();
                reservation.group().bindings().stream().filter(ArtResourcePublishPlanVerifier.Binding::contentChanged)
                        .forEach(binding -> changes.put(binding.sourceKey(), reservation.ids().get(binding.sourceKey())));
                Map<String, ArtResourceBindingManifest.Created> descriptions;
                ArtResourceArtifactSetVerifier.MetadataReader metadataReader = (path, maximum) -> input.metadata().get(path);
                if (changes.isEmpty()) descriptions = Map.of();
                else if (input.bakedScene()) {
                    bakedModelPins.verify(input.artifact(), scope.domain(), input.compatibility());
                    var target = changes.entrySet().iterator().next();
                    descriptions = Map.of(target.getKey(), manifests.createBakedSceneCandidate(input.artifactBytes(),
                            metadataReader, target.getKey(), target.getValue()));
                } else descriptions = manifests.createAll(input.artifactBytes(), metadataReader, changes);
                Map<String, ArtResourceManifestVerifier.FileSpec> needed = new TreeMap<>();
                descriptions.values().forEach(created -> created.manifest().files().forEach(file -> needed.putIfAbsent(file.path(), file)));
                verifyCoexistence(input, reservation.group(), scope, space);
                shared.ensure(scope.id(), staging(scope, operation), reservation.attempt(), needed.values(), input.metadata(), input.nativeFiles());
                Map<String, Frozen> frozen = new HashMap<>();
                for (var entry : descriptions.entrySet()) {
                    String prefix = "resources/artifacts/" + scope.id() + "/" + reservation.attempt() + "/bindings/" + entry.getValue().manifest().resourceId() + "/";
                    store.writeFrozenManifest(prefix, "manifest.json", entry.getValue().bytes()); frozen.put(entry.getKey(), new Frozen(entry.getValue(), prefix));
                }
                // 字典预验不占数据库锁；锁内再验当前权限、来源、内容和目录事实。
                var currentCategories = categories(input.plan());
                tx(() -> {
                    lockNamespace(scope, space); var op = operation(operation, scope, true); var group = group(operation, groupId, true);
                    if (!"VERIFYING".equals(group.get("status")) || !reservation.attempt().equals(group.get("attempt_id"))) return null;
                    live(op); State state = state(scope, space, currentCategories);
                    var checked = checkGroup(input, groupId, state); assigned(checked, state, operation);
                    if (input.bakedScene() && !frozen.isEmpty()) bakedModelPins.lock(input.artifact().modelPins(), scope.domain());
                    registerPackIdentities(input, checked, scope);
                    finish(op, checked, scope, state, frozen, input);
                    return null;
                });
            } catch (ServiceException failure) { markFailure(operation, groupId, scope, reservation.attempt(), failure); }
            catch (RuntimeException failure) { markFailure(operation, groupId, scope, reservation.attempt(), ServiceException.of(RETRYABLE_DEPENDENCY)); }
            return receipt(rawOperation(operation), scope);
        } finally { work.release(); }
    }

    public ObjectNode cancel(String operation) {
        requireEnabled();
        var row = rawOperation(uuid(operation)); Scope scope = scopeFor(row, access.actor()); String space = row.get("source_namespace").toString();
        tx(() -> {
            lockNamespace(scope, space); operation(operation, scope, true);
            jdbc.queryForList("SELECT group_id FROM wx_3d_art_group WHERE operation_id=? ORDER BY group_id FOR UPDATE", operation);
            jdbc.update("UPDATE wx_3d_art_group SET status='CANCELLED',attempt_id=NULL,lease_until=NULL,error_code=NULL WHERE operation_id=? AND status<>'COMMITTED'", operation);
            jdbc.update("UPDATE wx_3d_art_source SET mapping_state='UNPUBLISHED',reserved_operation_id=NULL WHERE reserved_operation_id=? AND mapping_state='RESERVED'", operation);
            updateSummary(operation);
            return null;
        });
        return receipt(rawOperation(operation), scope);
    }

    private void finish(Map<String, Object> op, ArtResourcePublishPlanVerifier.Group group, Scope scope, State state,
                        Map<String, Frozen> frozen, Envelope input) {
        var receipt = JSON.createObjectNode().put("groupId", group.groupId()).put("status", "COMMITTED").putNull("errorCode");
        var results = receipt.putArray("bindings"); String operation = op.get("id").toString(), space = op.get("source_namespace").toString();
        for (var binding : group.bindings()) {
            var source = state.sources().get(binding.sourceKey()); String id = source.get("resource_id").toString();
            var resource = state.resources().get(id); long revision = number(resource.get("current_revision"));
            if (!"0".equals(resource.get("del_flag"))) throw ServiceException.of(RESOURCE_DELETED);
            ObjectNode before = snapshot(resource, state);
            String artifactHash = Objects.toString(source.get("artifact_hash"), "");
            if (binding.contentChanged()) {
                Frozen content = frozen.get(binding.sourceKey());
                if (content == null || !content.binding().manifest().resourceId().equals(id) || revision == Long.MAX_VALUE) throw ServiceException.of(REVISION_CONFLICT);
                var manifest = content.binding().manifest(); revision++; String history = UUID.randomUUID().toString();
                // 先建立受控操作行，满足已有资源当前指针的复合外键，再在同一事务中提交完整历史。
                jdbc.update("INSERT INTO wx_3d_resource_operation(id,resource_id,operation_type,resource_scope,tenant_id,operator_id,request_hash,expected_revision,status,storage_prefix,candidate_descriptor,expires_at) VALUES(?,?,?,?,?,?,?,?,'UPLOADING',?,?,?)",
                        history, id, binding.action(), scope.domain().scope(), scope.domain().owner(), scope.actor().user(), op.get("plan_hash"), revision - 1,
                        content.prefix(), write(JSON.createObjectNode().put("batchOperationId", operation).put("groupId", group.groupId())), Timestamp.valueOf(LocalDateTime.now(ZoneOffset.UTC).plusDays(1)));
                jdbc.update("UPDATE wx_3d_resource SET current_revision=?,current_operation_id=?,storage_prefix=?,manifest_path='manifest.json',manifest_sha256=?,content_hash=?,content_format=?,platform=?,app_compatibility=?,content_state='READY',asset_name=?,update_by=? WHERE id=?",
                        revision, history, content.prefix(), manifest.manifestSha256(), manifest.contentHash(), input.format(),
                        manifest.platform(), manifest.compatibility(), binding.entry().assetName(), scope.actor().user(), id);
                resource.put("current_revision", revision); resource.put("current_operation_id", history); resource.put("storage_prefix", content.prefix());
                resource.put("manifest_path", "manifest.json"); resource.put("manifest_sha256", manifest.manifestSha256()); resource.put("content_hash", manifest.contentHash());
                resource.put("content_format", input.format()); resource.put("platform", manifest.platform());
                resource.put("app_compatibility", manifest.compatibility()); resource.put("content_state", "READY");
                artifactHash = manifest.artifactHash();
                jdbc.update("INSERT INTO wx_3d_art_binding(resource_id,revision,domain_id,artifact_hash,source_namespace,source_key,pack_id,asset_name,manifest_prefix,manifest_path,manifest_sha256,content_hash) VALUES(?,?,?,?,?,?,?,?,?,'manifest.json',?,?)",
                        id, revision, scope.id(), artifactHash, space, binding.sourceKey(), binding.entry().packId(), binding.entry().assetName(), content.prefix(), manifest.manifestSha256(), manifest.contentHash());
                if (input.bakedScene()) bakedModelPins.save(id, revision, input.artifact().modelPins());
                jdbc.update("UPDATE wx_3d_art_source SET mapping_state='ACTIVE',reserved_operation_id=NULL,resource_kind=?,artifact_hash=?,pack_id=?,asset_name=? WHERE resource_id=?",
                        binding.entry().kind(), artifactHash, binding.entry().packId(), binding.entry().assetName(), id);
                source.put("artifact_hash", artifactHash);
                if (binding.action().equals("CREATE")) {
                    jdbc.update("INSERT INTO wx_3d_model(id,resource_id,model_file_id,model_name,category,resource_belong,is_paid,status,tenant_id,data_user_id,create_by,update_by) VALUES(?,?,NULL,?,?,?,'FREE','ONLINE',?,?,?,?)",
                            source.get("directory_id"), id, binding.metadata().resourceName(), binding.metadata().category(),
                            scope.domain().scope().equals("GLOBAL_SYSTEM") ? "SYSTEM" : "MINE", scope.domain().owner(), scope.actor().user(), scope.actor().user(), scope.actor().user());
                    var directory = new HashMap<String, Object>(); directory.put("id", source.get("directory_id")); directory.put("resource_id", id);
                    directory.put("tenant_id", scope.domain().owner()); directory.put("del_flag", "0"); directory.put("status", "ONLINE");
                    state.directories().computeIfAbsent("wx_3d_model:" + id, ignored -> new ArrayList<>()).add(directory);
                }
                jdbc.update("UPDATE wx_3d_resource_operation SET status='COMMITTED',committed_revision=?,before_snapshot=?,after_snapshot=? WHERE id=?",
                        revision, write(before), write(snapshot(resource, state)), history);
            }
            if (!binding.action().equals("KEEP") && !binding.action().equals("CREATE") && binding.metadataChanged()) {
                int changed = jdbc.update("UPDATE wx_3d_model SET model_name=?,category=?,update_by=? WHERE id=? AND resource_id=? AND tenant_id=? AND del_flag='0'",
                        binding.metadata().resourceName(), binding.metadata().category(), scope.actor().user(), source.get("directory_id"), id, scope.domain().owner());
                if (changed != 1) throw ServiceException.of(REVISION_CONFLICT);
            }
            var current = state.snapshot().current().get(binding.sourceKey());
            String metadataHash = binding.action().equals("KEEP") ? plans.metadataHash(current.resourceName(), current.category()) :
                    plans.metadataHash(binding.metadata().resourceName(), binding.metadata().category());
            results.addObject().put("sourceKey", binding.sourceKey()).put("action", binding.action()).put("resourceId", id).put("revision", Long.toString(revision))
                    .put("metadataHash", metadataHash).put("contentArtifactHash", artifactHash);
        }
        jdbc.update("UPDATE wx_3d_art_group SET status='COMMITTED',attempt_id=NULL,lease_until=NULL,error_code=NULL,receipt_json=? WHERE operation_id=? AND group_id=?",
                write(receipt), operation, group.groupId());
        updateSummary(operation);
    }

    private Envelope envelope(ObjectNode request) {
        exact(request, Set.of("plan", "artifactSet", "metadata"));
        if (!(request.get("plan") instanceof ObjectNode plan) || !(request.get("artifactSet") instanceof ObjectNode artifactSet)) throw ServiceException.of(INVALID_CLOSURE);
        byte[] artifactBytes = writeBytes(artifactSet);
        Map<String, byte[]> metadata = new HashMap<>(); long total = 0;
        JsonNode rows = request.get("metadata");
        if (!rows.isArray() || rows.isEmpty() || rows.size() > 4096) throw ServiceException.of(INVALID_CLOSURE);
        for (JsonNode row : rows) {
            exact(row, Set.of("path", "base64")); String path = text(row, "path", 512); ArtResourceManifestVerifier.requirePath(path);
            try {
                byte[] raw = Base64.getDecoder().decode(text(row, "base64", 6 * 1024 * 1024));
                total += raw.length;
                if (raw.length == 0 || raw.length > 4 * 1024 * 1024 || total > 24 * 1024 * 1024 || metadata.putIfAbsent(path, raw) != null) throw ServiceException.of(INVALID_CLOSURE);
            } catch (IllegalArgumentException error) { throw ServiceException.of(INVALID_CLOSURE); }
        }
        Set<String> consumed = new HashSet<>();
        boolean bakedScene = ArtResourceArtifactSetVerifier.BAKED_SCENE_FORMAT.equals(artifactSet.path("contentFormat").asText());
        if (bakedScene && !bakedSceneEnabled) throw ServiceException.of(SCHEMA_NOT_READY);
        ArtResourceArtifactSetVerifier.MetadataReader metadataReader = (path, maximum) -> { consumed.add(path); return metadata.get(path); };
        var artifact = bakedScene ? artifacts.verifyBakedSceneCandidate(artifactBytes, metadataReader) : artifacts.verify(artifactBytes, metadataReader);
        if (!consumed.equals(metadata.keySet())) throw ServiceException.of(INVALID_CLOSURE);
        JsonNode packs = smallJson.parse(metadata.get(artifactSet.path("packManifestPath").asText()));
        Map<String, JsonNode> byPack = new TreeMap<>(String.CASE_INSENSITIVE_ORDER); Set<String> nativeFiles = new HashSet<>();
        for (JsonNode pack : packs.path("packs")) { byPack.put(pack.path("packId").asText(), pack); nativeFiles.add(pack.path("file").asText()); }
        nativeFiles.add(artifactSet.path("nativeManifestPath").asText());
        Set<String> needed = new TreeSet<>();
        for (JsonNode group : plan.path("groups")) for (JsonNode binding : group.path("bindings")) if (!binding.path("action").asText().equals("KEEP")) {
            var entry = artifact.entries().get(binding.path("sourceKey").asText()); if (entry == null) throw ServiceException.of(INVALID_CLOSURE);
            ArtResourceBindingManifest.requireSupportedEntry(artifact, entry);
            var pack = byPack.get(entry.packId()); needed.add(pack.path("file").asText());
            for (JsonNode dependency : pack.path("dependencies")) needed.add(byPack.get(dependency.asText()).path("file").asText());
            needed.add(artifactSet.path("catalogPath").asText()); needed.add(artifactSet.path("packManifestPath").asText()); needed.add(artifactSet.path("nativeManifestPath").asText());
            if (entry.sceneNodesPath() != null) needed.add(entry.sceneNodesPath());
            if (entry.bakedSceneDependenciesPath() != null) needed.add(entry.bakedSceneDependenciesPath());
        }
        // 产物归档合同可以容纳更大的 Windows 文件；当前发布格式必须先满足真实消费者的预算。
        if (artifact.files().stream().anyMatch(file -> needed.contains(file.path()) && file.size() > ArtResourceBindingManifest.MAX_RUNTIME_FILE_BYTES))
            throw ServiceException.of(INVALID_CLOSURE);
        return new Envelope(request, plan, artifactBytes, artifact, metadata, artifact.files().stream().filter(file -> needed.contains(file.path())).toList(), nativeFiles);
    }
    private Map<String, Set<String>> categories(JsonNode plan) {
        Set<String> categories = new HashSet<>();
        for (JsonNode group : plan.path("groups")) for (JsonNode binding : group.path("bindings")) if (binding.has("metadata")) categories.add(text(binding.path("metadata"), "category", 128));
        if (!categories.isEmpty() && !Boolean.TRUE.equals(dictionaries.validateDictDataList("dim3d_model_category", categories).getCheckedData())) throw ServiceException.of(INVALID_CLOSURE);
        return Map.of("MODEL", categories, "SCENE", categories);
    }
    private ArtResourcePublishPlanVerifier.Group checkGroup(Envelope input, String id, State state) {
        ObjectNode plan = input.plan().deepCopy(); JsonNode selected = null;
        for (JsonNode group : plan.path("groups")) if (group.path("groupId").asText().equals(id)) selected = group;
        if (selected == null) throw ServiceException.of(NOT_VISIBLE);
        plan.putArray("groups").add(selected); plan.put("planHash", plans.planHash(plan));
        return plans.verify(writeBytes(plan), input.artifact(), state.snapshot()).groups().get(0);
    }
    private Map<String, String> assigned(ArtResourcePublishPlanVerifier.Group group, State state, String operation) {
        Map<String, String> result = new HashMap<>();
        for (var binding : group.bindings()) {
            var source = state.sources().get(binding.sourceKey());
            if (source == null || binding.action().equals("CREATE") && (!"RESERVED".equals(source.get("mapping_state")) || !operation.equals(source.get("reserved_operation_id"))))
                throw ServiceException.of(REVISION_CONFLICT);
            result.put(binding.sourceKey(), source.get("resource_id").toString());
        }
        return result;
    }
    private void verifyCoexistence(Envelope input, ArtResourcePublishPlanVerifier.Group group, Scope scope, String space) {
        if (group.bindings().stream().noneMatch(ArtResourcePublishPlanVerifier.Binding::contentChanged)) return;
        JsonNode newPacks = smallJson.parse(input.metadata().get(input.request().path("artifactSet").path("packManifestPath").asText()));
        Map<String, String> hashes = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        for (JsonNode pack : newPacks.path("packs")) hashes.put(pack.path("packId").asText(), pack.path("sha256").asText());
        Set<String> inspected = new HashSet<>();
        for (var binding : group.bindings()) if (!binding.action().equals("CREATE")) {
            var rows = jdbc.queryForList("SELECT manifest_prefix,manifest_path,manifest_sha256 FROM wx_3d_art_binding WHERE resource_id=? AND revision=? AND domain_id=?",
                    binding.resourceId(), binding.expectedRevision(), scope.id());
            if (rows.size() != 1) throw ServiceException.of(SNAPSHOT_UNAVAILABLE);
            var row = rows.get(0); String prefix = row.get("manifest_prefix").toString(), path = row.get("manifest_path").toString();
            byte[] raw = store.readManifest(prefix, path);
            var checked = manifests.verifyStored(raw, binding.resourceId(), row.get("manifest_sha256").toString(), path,
                    smallJson.parse(raw).path("contentFormat").asText());
            if (!inspected.add(checked.contentHash())) continue;
            var file = checked.files().stream().filter(value -> value.path().equals(checked.entry().get("packManifestPath"))).findFirst().orElseThrow();
            var location = shared.location(scope.id(), file);
            JsonNode oldPacks = smallJson.parse(store.readManifest(location.prefix(), location.path()));
            Set<String> selectedFiles = new HashSet<>(); checked.files().forEach(value -> selectedFiles.add(value.path()));
            for (JsonNode pack : oldPacks.path("packs")) if (selectedFiles.contains(pack.path("file").asText())) {
                String next = hashes.get(pack.path("packId").asText());
                if (next != null && !next.equals(pack.path("sha256").asText())) throw ServiceException.of(INCOMPATIBLE_PLAYER);
            }
        }
    }
    private void registerPackIdentities(Envelope input, ArtResourcePublishPlanVerifier.Group group, Scope scope) {
        Set<String> selected = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        for (var binding : group.bindings()) if (binding.contentChanged()) {
            selected.add(binding.entry().packId());
        }
        if (selected.isEmpty()) return;
        var packs = smallJson.parse(input.metadata().get(input.request().path("artifactSet").path("packManifestPath").asText()));
        Map<String, JsonNode> byId = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        packs.path("packs").forEach(pack -> byId.put(pack.path("packId").asText(), pack));
        Set<String> closure = new TreeSet<>(String.CASE_INSENSITIVE_ORDER); closure.addAll(selected);
        for (String id : selected) for (JsonNode dependency : byId.get(id).path("dependencies")) closure.add(dependency.asText());
        for (String id : closure) {
            String normalized = id.toLowerCase(Locale.ROOT), hash = byId.get(id).path("sha256").asText().substring(7);
            var rows = jdbc.queryForList("SELECT sha256 FROM wx_3d_art_pack_identity WHERE domain_id=? AND pack_id=? FOR UPDATE", scope.id(), normalized);
            if (!rows.isEmpty() && !hash.equals(rows.get(0).get("sha256"))) throw ServiceException.of(INCOMPATIBLE_PLAYER);
            if (rows.isEmpty()) jdbc.update("INSERT INTO wx_3d_art_pack_identity(domain_id,pack_id,sha256) VALUES(?,?,?)", scope.id(), normalized, hash);
        }
    }

    private State state(Scope scope, String space, Map<String, Set<String>> categories) {
        var sourceRows = jdbc.queryForList("SELECT * FROM wx_3d_art_source WHERE domain_id=? AND source_namespace=? ORDER BY source_key", scope.id(), space);
        if (sourceRows.size() > 65536) throw ServiceException.of(INVALID_CLOSURE);
        Map<String, Map<String, Object>> sources = new HashMap<>(), resources = new HashMap<>(), models = new HashMap<>();
        Map<String, List<Map<String, Object>>> directories = new HashMap<>();
        List<Long> ids = sourceRows.stream().map(row -> number(row.get("resource_id"))).sorted().toList();
        for (int offset = 0; offset < ids.size(); offset += 500) {
            var part = ids.subList(offset, Math.min(offset + 500, ids.size())); String placeholders = String.join(",", Collections.nCopies(part.size(), "?"));
            for (var row : jdbc.queryForList("SELECT * FROM wx_3d_resource WHERE id IN (" + placeholders + ") ORDER BY id FOR UPDATE", part.toArray())) resources.put(row.get("id").toString(), row);
            for (String table : DIRECTORIES) for (var row : jdbc.queryForList("SELECT * FROM " + table + " WHERE resource_id IN (" + placeholders + ") ORDER BY id FOR UPDATE", part.toArray())) {
                directories.computeIfAbsent(table + ":" + row.get("resource_id"), ignored -> new ArrayList<>()).add(row);
                if (table.equals("wx_3d_model")) models.put(row.get("id").toString(), row);
            }
        }
        Map<String, ArtResourcePublishPlanVerifier.Current> current = new HashMap<>();
        for (var source : sourceRows) {
            String key = source.get("source_key").toString(), id = source.get("resource_id").toString(); sources.put(key, source);
            var resource = resources.get(id);
            if (resource == null || !scope.domain().scope().equals(resource.get("resource_scope")) || !scope.domain().owner().equals(resource.get("tenant_id"))) throw ServiceException.of(NOT_VISIBLE);
            if (!"ACTIVE".equals(source.get("mapping_state"))) continue;
            var directory = models.get(source.get("directory_id").toString());
            if (directory == null || !id.equals(directory.get("resource_id").toString()) || !scope.domain().owner().equals(directory.get("tenant_id")) ||
                    !ArtResourceBindingManifest.isSharedFormat(resource.get("content_format"))) throw ServiceException.of(INVALID_OPERATION_STATE);
            current.put(key, new ArtResourcePublishPlanVerifier.Current(scope.domain(), id, number(resource.get("current_revision")), resource.get("resource_type").toString(),
                    source.get("artifact_hash").toString(), source.get("pack_id").toString(), source.get("asset_name").toString(), directory.get("model_name").toString(),
                    directory.get("category").toString(), !"0".equals(resource.get("del_flag")) || !"0".equals(directory.get("del_flag"))));
        }
        return new State(sources, resources, models, directories, new ArtResourcePublishPlanVerifier.Snapshot(scope.domain(), space, current, categories));
    }
    private ObjectNode snapshot(Map<String, Object> resource, State state) {
        ObjectNode root = JSON.createObjectNode(), entry = root.putObject("resource"), directories = root.putObject("directories");
        for (String key : POINTER) if (resource.get(key) == null) entry.putNull(key); else entry.put(key, resource.get(key).toString());
        for (String table : DIRECTORIES) {
            var rows = directories.putArray(table);
            for (var directory : state.directories().getOrDefault(table + ":" + resource.get("id"), List.of()))
                rows.addObject().put("id", directory.get("id").toString()).put("del_flag", directory.get("del_flag").toString()).put("status", directory.get("status").toString());
        }
        return root;
    }
    private Scope scope(String value) {
        var actor = access.actor(); String owner = value.equals("GLOBAL_SYSTEM") ? "0" : Long.toString(actor.tenant());
        if (!Set.of("GLOBAL_SYSTEM", "TENANT_SHARED").contains(value)) throw ServiceException.of(INVALID_CLOSURE);
        access.maintain(actor, value, owner);
        var domain = new ArtResourcePublishPlanVerifier.Domain(value, owner, "resource-scope-v1");
        String id = ArtResourceManifestVerifier.sha256((value + "\n" + owner + "\n" + domain.policyKey()).getBytes(StandardCharsets.UTF_8));
        return new Scope(actor, domain, id);
    }
    private Scope scopeFor(Map<String, Object> op, ArtResourceAccess.Actor actor) {
        if (number(op.get("operator_id")) != actor.user()) throw ServiceException.of(NOT_VISIBLE);
        Scope scope = scope(op.get("resource_scope").toString());
        if (!scope.domain().owner().equals(op.get("tenant_id")) || !scope.id().equals(op.get("domain_id"))) throw ServiceException.of(NOT_VISIBLE);
        return scope;
    }
    private void ensureNamespace(Scope scope, String space) {
        try { jdbc.update("INSERT INTO wx_3d_art_namespace(domain_id,source_namespace,resource_scope,tenant_id,policy_key) VALUES(?,?,?,?,?)",
                scope.id(), space, scope.domain().scope(), scope.domain().owner(), scope.domain().policyKey()); }
        catch (DuplicateKeyException exists) { /* 独立自动提交中竞争，随后在短事务锁定既有命名空间。 */ }
    }
    private void lockNamespace(Scope scope, String space) {
        access.maintain(scope.actor(), scope.domain().scope(), scope.domain().owner());
        if (jdbc.queryForList("SELECT domain_id FROM wx_3d_art_namespace WHERE domain_id=? AND source_namespace=? FOR UPDATE", scope.id(), space).size() != 1)
            throw ServiceException.of(INVALID_OPERATION_STATE);
    }
    private Map<String, Object> rawOperation(String id) {
        var rows = jdbc.queryForList("SELECT * FROM wx_3d_art_operation WHERE id=?", id);
        if (rows.size() != 1) throw ServiceException.of(NOT_VISIBLE); return rows.get(0);
    }
    private Map<String, Object> operation(String id, Scope scope, boolean lock) {
        var rows = jdbc.queryForList("SELECT * FROM wx_3d_art_operation WHERE id=?" + (lock ? " FOR UPDATE" : ""), id);
        if (rows.isEmpty()) return null; scopeFor(rows.get(0), scope.actor()); return rows.get(0);
    }
    private Map<String, Object> group(String operation, String group, boolean lock) {
        var rows = jdbc.queryForList("SELECT * FROM wx_3d_art_group WHERE operation_id=? AND group_id=?" + (lock ? " FOR UPDATE" : ""), operation, group);
        if (rows.size() != 1) throw ServiceException.of(NOT_VISIBLE); return rows.get(0);
    }
    private void expire(Scope scope, String space) {
        var expired = jdbc.queryForList("SELECT id FROM wx_3d_art_operation WHERE domain_id=? AND source_namespace=? AND expires_at<=? ORDER BY id FOR UPDATE", scope.id(), space, Instant.now().getEpochSecond());
        for (var row : expired) {
            jdbc.update("UPDATE wx_3d_art_group SET status='EXPIRED',attempt_id=NULL,lease_until=NULL,error_code=? WHERE operation_id=? AND status IN ('PREPARED','VERIFYING','FAILED')", Integer.toString(OPERATION_EXPIRED.getCode()), row.get("id"));
            jdbc.update("UPDATE wx_3d_art_source SET mapping_state='UNPUBLISHED',reserved_operation_id=NULL WHERE reserved_operation_id=? AND mapping_state='RESERVED'", row.get("id"));
            updateSummary(row.get("id").toString());
        }
    }
    private void markFailure(String operation, String group, Scope scope, String attempt, ServiceException error) {
        tx(() -> {
            var op = rawOperation(operation); lockNamespace(scope, op.get("source_namespace").toString()); operation(operation, scope, true);
            var value = group(operation, group, true);
            if (Set.of("COMMITTED", "CANCELLED", "EXPIRED", "CONFLICT").contains(value.get("status"))) return null;
            if (attempt != null && !attempt.equals(value.get("attempt_id"))) return null;
            if (attempt == null && "VERIFYING".equals(value.get("status")) && number(value.get("lease_until")) > Instant.now().getEpochSecond()) return null;
            boolean conflict = error.getCode().equals(REVISION_CONFLICT.getCode()) || error.getCode().equals(RESOURCE_DELETED.getCode());
            jdbc.update("UPDATE wx_3d_art_group SET status=?,error_code=?,attempt_id=NULL,lease_until=NULL WHERE operation_id=? AND group_id=?",
                    conflict ? "CONFLICT" : "FAILED", error.getCode().toString(), operation, group);
            updateSummary(operation);
            return null;
        });
    }
    private ObjectNode prepared(Map<String, Object> row, Scope scope) {
        var request = envelope(parseText(row.get("request_json"), MAX_REQUEST_BYTES));
        ObjectNode result = JSON.createObjectNode(); result.set("receipt", receipt(row, scope));
        var paths = result.putArray("missingFiles");
        if (number(row.get("expires_at")) > Instant.now().getEpochSecond()) shared.missing(scope.id(), request.files(), request.metadata().keySet()).forEach(file -> paths.add(file.path()));
        return result;
    }
    private ObjectNode receipt(Map<String, Object> op, Scope scope) {
        scopeFor(op, scope.actor()); String operation = op.get("id").toString();
        ObjectNode result = JSON.createObjectNode().put("schemaVersion", "wx.art-publish-receipt.v1").put("operationId", operation)
                .put("resourceScope", op.get("resource_scope").toString()).put("sourceNamespace", op.get("source_namespace").toString())
                .put("artifactHash", op.get("artifact_hash").toString()).put("planHash", op.get("plan_hash").toString())
                .put("expiresAt", Instant.ofEpochSecond(number(op.get("expires_at"))).toString());
        var groups = result.putArray("groups"); Set<String> statuses = new HashSet<>();
        for (var row : jdbc.queryForList("SELECT * FROM wx_3d_art_group WHERE operation_id=? ORDER BY group_id", operation)) {
            String status = row.get("status").toString();
            if (number(op.get("expires_at")) <= Instant.now().getEpochSecond() && Set.of("PREPARED", "VERIFYING", "FAILED").contains(status)) status = "EXPIRED";
            ObjectNode value = parseText(row.get("receipt_json"), 4 * 1024 * 1024); value.put("status", status);
            if (status.equals("EXPIRED")) value.put("errorCode", Integer.toString(OPERATION_EXPIRED.getCode()));
            else if (row.get("error_code") == null) value.putNull("errorCode"); else value.put("errorCode", row.get("error_code").toString());
            groups.add(value); statuses.add(status);
        }
        return result.put("status", summary(statuses));
    }
    public ObjectNode capabilities() {
        access.actor();
        ObjectNode value = JSON.createObjectNode().put("schemaVersion", "wx.art-publish-api.v1").put("enabled", enabled)
                .put("maximumRequestBytes", MAX_REQUEST_BYTES).put("maximumBindings", 4096).put("maximumGroups", 256)
                .put("maximumRuntimeFileBytes", ArtResourceBindingManifest.MAX_RUNTIME_FILE_BYTES);
        var formats = value.putArray("contentFormats").add(ArtResourceBindingManifest.FORMAT);
        // 模型批次和光照单资源共同组成工作台发布能力，旧整景仍由原开关独立管理。
        if (enabled) {
            formats.add(ArtResourceManifestVerifier.LIGHTING);
            var lighting = value.putObject("lighting").put("singlePlatform", true).put("inlineMetadata", true);
            lighting.set("supportedProfiles", JSON.valueToTree(lightingProfiles.advertised()));
            lighting.putObject("platformProfiles").set("WebGL", JSON.valueToTree(lightingProfiles.advertisedWeb()));
        }
        if (enabled && bakedSceneEnabled) formats.add(ArtResourceArtifactSetVerifier.BAKED_SCENE_FORMAT);
        return value;
    }
    private void requireEnabled() { if (!enabled) throw ServiceException.of(SCHEMA_NOT_READY); }
    private void updateSummary(String operation) {
        var statuses = new HashSet<>(jdbc.queryForList("SELECT status FROM wx_3d_art_group WHERE operation_id=?", String.class, operation));
        jdbc.update("UPDATE wx_3d_art_operation SET status=? WHERE id=?", summary(statuses), operation);
    }
    private static String summary(Set<String> statuses) {
        return statuses.equals(Set.of("COMMITTED")) ? "COMMITTED" : statuses.contains("COMMITTED") ? "PARTIAL" :
                statuses.contains("VERIFYING") ? "RUNNING" : statuses.contains("PREPARED") ? "PREPARED" :
                statuses.contains("FAILED") || statuses.contains("CONFLICT") ? "FAILED" : statuses.contains("CANCELLED") ? "CANCELLED" : "EXPIRED";
    }
    private static String staging(Scope scope, String operation) { return "resources/staging/art-batches/" + scope.id() + "/" + operation + "/"; }
    private <T> T tx(Supplier<T> action) { return new TransactionTemplate(transactions).execute(status -> action.get()); }
    private static long number(Object value) { return value == null ? 0 : value instanceof Number n ? n.longValue() : Long.parseLong(value.toString()); }
    private static void live(Map<String, Object> op) { if (number(op.get("expires_at")) <= Instant.now().getEpochSecond()) throw ServiceException.of(OPERATION_EXPIRED); }
    private static String uuid(String value) {
        if (value == null || !value.matches("[0-9a-f]{8}-[0-9a-f]{4}-[1-5][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")) throw ServiceException.of(INVALID_CLOSURE); return value;
    }
    private static String text(JsonNode node, String key, int maximum) {
        JsonNode value = node == null ? null : node.get(key);
        if (value == null || !value.isTextual() || value.asText().isBlank() || value.asText().length() > maximum || value.asText().chars().anyMatch(Character::isISOControl)) throw ServiceException.of(INVALID_CLOSURE);
        return value.asText();
    }
    private static void exact(JsonNode node, Set<String> fields) {
        if (node == null || !node.isObject() || node.size() != fields.size()) throw ServiceException.of(INVALID_CLOSURE);
        for (String field : fields) if (!node.has(field)) throw ServiceException.of(INVALID_CLOSURE);
    }
    private static ArrayNode filePlan(Collection<ArtResourceManifestVerifier.FileSpec> files) {
        var result = JSON.createArrayNode(); files.forEach(file -> result.addObject().put("path", file.path()).put("size", Long.toString(file.size())).put("sha256", file.sha256())); return result;
    }
    private static byte[] writeBytes(JsonNode node) { try { return JSON.writeValueAsBytes(node); } catch (Exception error) { throw ServiceException.of(INVALID_CLOSURE); } }
    private static String write(JsonNode node) { return new String(writeBytes(node), StandardCharsets.UTF_8); }
    private static ObjectNode parseText(Object raw, int maximum) {
        try {
            String value = raw instanceof Clob clob ? clob.getSubString(1, Math.toIntExact(clob.length())) : raw.toString();
            return parse(value.getBytes(StandardCharsets.UTF_8), maximum);
        } catch (ServiceException error) { throw error; } catch (Exception error) { throw ServiceException.of(INVALID_CLOSURE); }
    }
    static ObjectNode parseStoredRequest(byte[] bytes) {
        return parse(bytes, MAX_REQUEST_BYTES);
    }
    private static ObjectNode parse(byte[] bytes, int maximum) {
        if (bytes == null || bytes.length == 0 || bytes.length > maximum) throw ServiceException.of(INVALID_CLOSURE);
        try {
            String value = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
            if (value.startsWith("\ufeff")) throw ServiceException.of(INVALID_CLOSURE);
            JsonNode root = JSON.readTree(value); depth(root, 1);
            if (!(root instanceof ObjectNode object)) throw ServiceException.of(INVALID_CLOSURE); return object;
        } catch (ServiceException error) { throw error; } catch (Exception error) { throw ServiceException.of(INVALID_CLOSURE); }
    }
    private static void depth(JsonNode node, int level) {
        if (node == null || !node.isContainerNode()) return;
        if (level > 40) throw ServiceException.of(INVALID_CLOSURE); for (JsonNode child : node) depth(child, level + 1);
    }
}
