package cn.iocoder.wx.module.dimensions.service;

import cn.iocoder.wx.framework.common.pojo.PageResult;
import cn.iocoder.wx.module.system.api.dict.DictDataApi;
import cn.iocoder.wx.framework.common.exception.ServiceException;
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import jakarta.annotation.Resource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;

/** 场景四包整体版本化。所有SQL显式限定认证租户，行锁协调编辑租约、保存和删除。 */
@Service
public class Dim3dSceneService {
    private static final Logger log = LoggerFactory.getLogger(Dim3dSceneService.class);
    @Resource private JdbcTemplate jdbc;
    @Resource private ArtResourceAccess access;
    @Resource private ObjectMapper json;
    @Resource private DictDataApi dictionaries;
    @Resource private Dim3dImageResourceService images;
    @Resource private ScenePublicationDependencyService lightingDependencies;
    @Resource private org.springframework.transaction.PlatformTransactionManager lightingTransactions;
    @Resource private ArtResourceObjectStore lightingStore;
    @Resource private ArtResourceManifestVerifier lightingParser;
    /** 必须由两端对照实测后在目标环境显式开放，缺省不接受地理实例。 */
    @Resource private LightingProfiles lightingProfiles=new LightingProfiles();
    /** 兼容期共享正文双写开关，默认关闭；未完成结构迁移时不得访问新表。 */
    @Value("${dim3d.scene-content.dual-write-enabled:false}")
    private boolean sceneContentDualWriteEnabled;
    /** 灰度租户白名单，逗号分隔；为空时沿用全局开关覆盖所有租户。 */
    @Value("${dim3d.scene-content.dual-write-tenants:}")
    private String sceneContentDualWriteTenants;
    /** 保留引用结构开关，迁移和保存链路验收完成前保持关闭，避免旧库访问不存在的新表。 */
    @Value("${dim3d.scene-retention.enabled:false}")
    private boolean sceneRetentionEnabled;
    /** 请求幂等记录的保留窗口；只影响请求记录，不代表修订正文可直接删除。 */
    @Value("${dim3d.scene-retention.request-retention-days:30}")
    private int sceneRequestRetentionDays;
    /** 列表与管理详情只从真实当前发布及快照目录取状态，不读取四包正文。 */
    private static final String SCENE_DIRECTORY = """
             FROM wx_3d_scene s
             LEFT JOIN wx_3d_scene_template t ON t.tenant_id=s.tenant_id AND t.template_scene_id=s.id AND t.deleted=0
             LEFT JOIN wx_3d_scene_publication p ON p.tenant_id=s.tenant_id AND p.scene_id=s.id
                 AND p.current_flag=1 AND p.status='PUBLISHED'
             WHERE s.tenant_id=? AND s.deleted=0
            """;
    private static final String SUMMARY = """
            SELECT s.id,s.tenant_id,s.name,s.scene_desc,s.scene_category,s.scene_type,s.cover_asset_id,
                s.current_revision,s.create_by,s.create_time,s.update_time,t.save_scope,
                CASE WHEN t.id IS NULL THEN 'INSTANCE' ELSE 'TEMPLATE' END scene_kind,
                p.publication_id,p.revision_no published_revision_no
            """;
    private static final Map<String, String> SORT_COLUMNS = Map.of(
            "id", "s.id", "sceneId", "s.id", "name", "s.name", "sceneName", "s.name",
            "sceneCategory", "s.scene_category", "sceneType", "s.scene_type", "sceneKind", "scene_kind",
            "publishStatus", "p.publication_id IS NOT NULL", "createTime", "s.create_time", "updateTime", "s.update_time");
    private static final List<String> PACKAGE_KEYS = List.of("sceneJson", "threeDJson", "twoDJson", "dependenciesJson");
    // 只映射已定义的场景引用字段，资源编号和未知扩展中的普通 id 保持原值。
    private static final Set<String> TEMPLATE_REFERENCE_FIELDS = Set.of("instanceId", "parentInstanceId", "parentId",
            "objectId", "sourceObjectId", "targetObjectId", "layerId", "sourceLayerId", "targetLayerId",
            "layerKey", "ownerKey", "actionTargetUuid", "observationTargetUuid", "sourceModelValue", "targetModelValue",
            "sourceWidgetId", "targetWidgetId", "chunkId", "streamingGroupId");
    private static final Set<String> TEMPLATE_REFERENCE_ARRAYS = Set.of("objectIds", "actionTargetWidgetIds",
            "actionTargetWidgetGroupIds", "childGroupIds");
    // 模板首版复用场景修订表，目录关联用于阻止普通编辑入口改写模板。
    private static final String TEMPLATE_SCENE = """
            EXISTS (SELECT 1 FROM wx_3d_scene_template t
                    WHERE t.tenant_id=wx_3d_scene.tenant_id AND t.template_scene_id=wx_3d_scene.id)
            """;

    public PageResult<Map<String, Object>> page(String name, String type, String category, String kind, Integer published,
                                               String tenant, int number, int size, String sort, String direction) {
        var actor = access.actor();
        if (number < 1 || number > 10000 || size < 1 || size > 100) throw bad("分页范围无效");
        long owner = tenant == null || tenant.isBlank() ? actor.tenant() : requireId(tenant);
        if (owner != actor.tenant() && !access.isPlatformAdministrator(actor)) throw new ServiceException(403, "无权查询该租户场景");
        String sceneKind = kind == null || kind.isBlank() ? "INSTANCE" : kind;
        if (!Set.of("INSTANCE", "TEMPLATE").contains(sceneKind)) throw bad("场景种类无效");
        if (published != null && published != 0 && published != 1) throw bad("发布状态无效");
        String order = Dim3dCatalogOrder.sql(SORT_COLUMNS, sort == null || sort.isBlank() ? "updateTime" : sort,
                direction, "场景排序字段或方向无效", "s.id");
        var where = new StringBuilder(SCENE_DIRECTORY);
        where.append("TEMPLATE".equals(sceneKind) ? " AND t.id IS NOT NULL" : " AND t.id IS NULL");
        if (published != null) where.append(published == 1 ? " AND p.publication_id IS NOT NULL" : " AND p.publication_id IS NULL");
        List<Object> parameters = new ArrayList<>(); parameters.add(owner);
        if (name != null && !name.isBlank()) { where.append(" AND s.name LIKE ?"); parameters.add("%" + name + "%"); }
        if (type != null && !type.isBlank()) { where.append(" AND s.scene_type=?"); parameters.add(type); }
        if (category != null && !category.isBlank()) { where.append(" AND s.scene_category=?"); parameters.add(category); }
        long total = jdbc.queryForObject("SELECT COUNT(*)" + where, Long.class, parameters.toArray());
        long offset = (number - 1L) * size;
        if (offset >= total) return new PageResult<>(List.of(), total);
        parameters.add(size); parameters.add(offset);
        var rows = jdbc.queryForList(SUMMARY + where + order + " LIMIT ? OFFSET ?", parameters.toArray());
        return new PageResult<>(rows.stream().map(this::summary).toList(), total);
    }

    @Transactional
    public Map<String, Object> create(JsonNode body) {
        var actor = access.actor();
        String name = text(body, "name", 100), type = text(body, "sceneType", 16);
        if (!Set.of("local3d", "gis").contains(type)) throw bad("场景类型无效");
        long id = IdWorker.getId();
        jdbc.update("INSERT INTO wx_3d_scene(id,tenant_id,name,scene_desc,scene_category,scene_type,cover_asset_id,create_by) VALUES(?,?,?,?,?,?,?,?)",
                id, actor.tenant(), name, optional(body, "sceneDesc", 500), optional(body, "sceneCategory", 100), type, optional(body, "coverAssetId", 32), actor.user());
        // 首版空快照由服务端产生，四个域始终成套存在，后续保存只追加不可变修订。
        ObjectNode scene = json.createObjectNode().put("schemaVersion", 1).put("name", name).put("sceneType", type);
        scene.putObject("domainSlots").put("twoD", "present").put("threeD", "present"); scene.putObject("metadata");
        scene.putObject("requestGlobalConfig"); scene.putArray("publicRequests"); scene.putArray("sceneActions");
        ObjectNode threeD = json.createObjectNode();
        ObjectNode base = threeD.putObject("baseConfig");
        base.set("coordinateSystem", defaultSceneCoordinates(type));
        base.putArray("gisLayers"); base.putObject("scene"); base.putObject("camera"); base.putObject("weather"); base.putObject("settings");
        for (String key : List.of("objects", "components", "layers", "cameraPaths")) threeD.putArray(key);
        ObjectNode streaming = threeD.putObject("streaming");
        for (String key : List.of("groups", "chunks", "chunkTargets")) streaming.putArray(key);
        ObjectNode twoD = json.createObjectNode(); twoD.putObject("canvas"); twoD.putArray("components"); twoD.putArray("layerTree");
        ObjectNode dependencies = json.createObjectNode();
        for (String key : List.of("resources", "dataBindings", "behaviors", "deviceBindings")) dependencies.putArray(key);
        insertRevision(actor, id, 1, 1, List.of(scene.toString(), threeD.toString(), twoD.toString(), dependencies.toString()), "initial", "0".repeat(64));
        return summary(directoryScene(id, actor));
    }

    public Map<String, Object> info(String id) {
        var actor = access.actor();
        long sceneId = requireId(id);
        var row = directoryScene(sceneId, actor);
        var result = summary(row);
        Object current = row.get("current_revision");
        Object published = row.get("published_revision_no");
        var revisions = jdbc.queryForList("SELECT * FROM wx_3d_scene_revision WHERE tenant_id=? AND scene_id=? AND revision_no IN (?,?)",
                actor.tenant(), sceneId, current, published == null ? current : published);
        Map<String, Object> currentView = null, publishedView = null;
        for (var entry : revisions) {
            var view = revision(actor, entry);
            if (Objects.equals(entry.get("revision_no"), current)) currentView = view;
            if (Objects.equals(entry.get("revision_no"), published)) publishedView = view;
        }
        if (currentView == null || (published != null && publishedView == null)) throw new ServiceException(500, "场景修订不完整");
        result.put("currentRevision", currentView);
        result.put("publishedRevision", publishedView);
        result.put("accessMode", published == null ? null : "TICKET");
        result.put("needPassword", false);
        return result;
    }

    private Map<String, Object> directoryScene(long id, ArtResourceAccess.Actor actor) {
        var rows = jdbc.queryForList(SUMMARY + SCENE_DIRECTORY + " AND s.id=?", actor.tenant(), id);
        if (rows.size() != 1) throw new ServiceException(404, "场景不存在或当前身份不可见");
        return rows.get(0);
    }

    /** 独立复制最新已保存四包和元数据，沿用模板实例化的内部引用映射。 */
    @Transactional
    public Map<String, Object> copy(String id) {
        var actor = access.actor();
        long source = requireId(id);
        var original = scene(id, actor, true);
        var revisions = jdbc.queryForList("SELECT * FROM wx_3d_scene_revision WHERE tenant_id=? AND scene_id=? AND revision_no=?",
                actor.tenant(), source, original.get("current_revision"));
        if (revisions.size() != 1) throw new ServiceException(500, "场景修订不完整");
        var revision = revisionRowWithContent(actor, revisions.get(0));
        String suffix = "（副本）";
        String originalName = original.get("name").toString();
        int length = Math.min(100 - suffix.length(), originalName.codePointCount(0, originalName.length()));
        String name = originalName.substring(0, originalName.offsetByCodePoints(0, length)) + suffix;
        long copied = IdWorker.getId();
        List<String> packages = instantiatePackages(revision, id, id, Long.toString(copied), name, null);
        jdbc.update("INSERT INTO wx_3d_scene(id,tenant_id,name,scene_desc,scene_category,scene_type,cover_asset_id,create_by) VALUES(?,?,?,?,?,?,?,?)",
                copied, actor.tenant(), name, original.get("scene_desc"), original.get("scene_category"),
                original.get("scene_type"), original.get("cover_asset_id"), actor.user());
        insertRevision(actor, copied, 1, ((Number) revision.get("schema_version")).intValue(), packages, "initial", "0".repeat(64));
        registerLighting(actor.tenant(),copied,1,parsePackage(packages.get(3)));
        return summary(directoryScene(copied, actor));
    }

    /**
     * 从指定修订的完整三维包重建只读区块结果。
     *
     * <p>区块索引是派生数据，读取时仍以修订四包为权威来源。这样索引缺失时可以重建，
     * 也不会因为客户端只拿到部分区块而改变保存语义。</p>
     */
    public Map<String, Object> readChunks(String id, int revisionNo, String chunkId,
                                           int pageNum, int pageSize, boolean includeRelations) {
        var actor = access.actor();
        if (revisionNo < 1) throw bad("修订号无效");
        if (pageNum < 1 || pageNum > 10000 || pageSize < 1 || pageSize > 500) throw bad("分页范围无效");
        var scene = scene(id, actor, false);
        var revisions = jdbc.queryForList("SELECT * FROM wx_3d_scene_revision WHERE tenant_id=? AND scene_id=? AND revision_no=?",
                actor.tenant(), requireId(id), revisionNo);
        if (revisions.size() != 1) throw new ServiceException(404, "场景修订不存在或当前身份不可见");
        var revision = revisions.get(0);
        try {
            List<String> packages = revisionPackages(actor, revision);
            JsonNode threeD = json.readTree(packages.get(1));
            String sourceHash = digest(String.join("\n", packages));
            var index = SceneRevisionDerivedIndex.build(actor.tenant(), id, revisionNo, sourceHash, threeD);
            Map<String, JsonNode> nodes = new LinkedHashMap<>();
            for (String collection : List.of("objects", "components")) {
                JsonNode values = threeD.path(collection);
                if (values.isArray()) for (JsonNode value : values) nodes.put(value.path("instanceId").asText(), value);
            }
            Map<String, SceneRevisionDerivedIndex.Instance> instancesById = new HashMap<>();
            index.instances().forEach(value -> instancesById.put(value.instanceId(), value));
            List<SceneRevisionDerivedIndex.Chunk> selected = index.chunks().stream()
                    .filter(chunk -> chunkId == null || chunkId.isBlank() || chunk.chunkId().equals(chunkId))
                    .toList();
            if (chunkId != null && !chunkId.isBlank() && selected.isEmpty()) throw new ServiceException(404, "区块不存在或当前修订不可见");
            int total = selected.size();
            int from = Math.min((pageNum - 1) * pageSize, total);
            int to = Math.min(from + pageSize, total);
            List<Map<String, Object>> rows = new ArrayList<>();
            for (SceneRevisionDerivedIndex.Chunk chunk : selected.subList(from, to)) {
                List<JsonNode> chunkInstances = chunk.instanceIds().stream().map(nodes::get).filter(Objects::nonNull).toList();
                List<Map<String, Object>> relations = includeRelations
                        ? relations(chunk.instanceIds(), instancesById)
                        : List.of();
                rows.add(Map.of("chunkId", chunk.chunkId(), "instanceIds", chunk.instanceIds(),
                        "instances", chunkInstances, "relations", relations));
            }
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("sceneId", id); result.put("sceneType", scene.get("scene_type")); result.put("revisionNo", revisionNo);
            result.put("indexVersion", index.indexVersion()); result.put("sourceHash", sourceHash);
            result.put("completeBaseline", Map.of("sceneId", id, "revisionNo", revisionNo));
            result.put("pageNum", pageNum); result.put("pageSize", pageSize); result.put("total", total);
            result.put("hasMore", to < total); result.put("rows", rows);
            if (json.writeValueAsBytes(result).length > 2 * 1024 * 1024) throw new ServiceException(413, "分片响应超过大小限制");
            return result;
        } catch (ServiceException error) {
            throw error;
        } catch (java.io.IOException error) {
            throw new ServiceException(500, "场景修订三维包无法解析");
        }
    }

    /** 返回补齐父级链所需的只读关系，避免把未请求区块伪装成实例正文。 */
    private List<Map<String, Object>> relations(List<String> instanceIds,
                                                Map<String, SceneRevisionDerivedIndex.Instance> instancesById) {
        LinkedHashMap<String, Map<String, Object>> result = new LinkedHashMap<>();
        for (String instanceId : instanceIds) {
            String parent = instancesById.get(instanceId).parentInstanceId();
            while (parent != null && !parent.isBlank()) {
                var relation = instancesById.get(parent);
                if (relation == null) break;
                result.putIfAbsent(parent, Map.of("instanceId", parent,
                        "parentInstanceId", relation.parentInstanceId(), "relationType", "parent"));
                parent = relation.parentInstanceId();
            }
        }
        return List.copyOf(result.values());
    }

    @Transactional
    public void edit(String id, JsonNode body) {
        var actor = access.actor(); var row = scene(id, actor, true);
        if (!Objects.equals(row.get("scene_type"), text(body, "sceneType", 16))) throw bad("场景类型不能修改");
        // 元数据修改也须尊重有效编辑租约，避免另一个页面重命名覆盖正在保存的场景。
        if (liveLock(row)) throw new ServiceException(409, "场景正在编辑，请退出编辑器后修改");
        jdbc.update("UPDATE wx_3d_scene SET name=?,scene_desc=?,scene_category=?,cover_asset_id=?,update_time=CURRENT_TIMESTAMP WHERE id=? AND tenant_id=?",
                text(body, "name", 100), optional(body, "sceneDesc", 500), optional(body, "sceneCategory", 100), optional(body, "coverAssetId", 32), requireId(id), actor.tenant());
    }

    @Transactional
    public void remove(String id) {
        var actor = access.actor(); var row = scene(id, actor, true);
        if (liveLock(row)) throw new ServiceException(409, "场景正在编辑，请退出编辑器后删除");
        // 发布与删除按同一场景行锁串行，明确撤销后才隐藏场景目录。
        if (!jdbc.queryForList("SELECT id FROM wx_3d_scene_publication WHERE tenant_id=? AND scene_id=? AND current_flag=1 AND status='PUBLISHED' FOR UPDATE",
                actor.tenant(), requireId(id)).isEmpty()) throw new ServiceException(409, "请先撤销当前发布");
        jdbc.update("UPDATE wx_3d_scene SET deleted=1,update_time=CURRENT_TIMESTAMP WHERE id=? AND tenant_id=?", requireId(id), actor.tenant());
    }

    @Transactional
    public Map<String, Object> lock(String id, String client) {
        var actor = access.actor(); var row = scene(id, actor, true); requireClient(client);
        if (liveLock(row) && (!Objects.equals(row.get("lock_user"), actor.user()) || !client.equals(row.get("lock_client"))))
            throw new ServiceException(409, "场景已由其他编辑页签锁定");
        String token = liveLock(row) ? (String) row.get("lock_token") : UUID.randomUUID().toString();
        Timestamp expiry = Timestamp.from(Instant.now().plusSeconds(1200));
        jdbc.update("UPDATE wx_3d_scene SET lock_user=?,lock_client=?,lock_token=?,lock_expire=? WHERE id=? AND tenant_id=?",
                actor.user(), client, token, expiry, requireId(id), actor.tenant());
        return Map.of("sceneId", id, "lockToken", token, "locked", true, "lockedMap", Map.of(id, true),
                "baseRevisionNo", row.get("current_revision"), "expireTime", expiry.toInstant().toString());
    }

    @Transactional
    public Map<String, Object> heartbeat(String id, JsonNode body) {
        var actor = access.actor(); var row = scene(id, actor, true); requireLock(row, actor, text(body, "lockToken", 64));
        Timestamp expiry = Timestamp.from(Instant.now().plusSeconds(1200));
        jdbc.update("UPDATE wx_3d_scene SET lock_expire=? WHERE id=? AND tenant_id=?", expiry, requireId(id), actor.tenant());
        return Map.of("sceneId", id, "locked", true, "expireTime", expiry.toInstant().toString());
    }

    @Transactional
    public void unlock(String id, String client) {
        var actor = access.actor(); scene(id, actor, true); requireClient(client);
        // 卸载重试只能释放本用户、本页签的租约，迟到的旧请求不能解除新页签的锁。
        jdbc.update("UPDATE wx_3d_scene SET lock_user=NULL,lock_client=NULL,lock_token=NULL,lock_expire=NULL WHERE id=? AND tenant_id=? AND lock_user=? AND lock_client=?",
                requireId(id), actor.tenant(), actor.user(), client);
    }

    @Transactional
    public Map<String, Object> save(JsonNode body) {
        var actor = access.actor(); String id = text(body, "sceneId", 19);
        String request = text(body, "requestId", 128), token = text(body, "lockToken", 64);
        if (!body.path("baseRevisionNo").isInt() || body.path("baseRevisionNo").asInt() < 1 || body.path("schemaVersion").asInt() != 1)
            throw bad("修订号或结构版本无效");
        List<String> packages = new ArrayList<>(); List<JsonNode> parsed = new ArrayList<>();
        for (String key : PACKAGE_KEYS) {
            String raw = text(body, key, 4 * 1024 * 1024);
            try { JsonNode value = json.readTree(raw); if (value == null || !value.isObject()) throw bad("四包必须为JSON对象"); parsed.add(value); }
            catch (java.io.IOException error) { throw bad("四包JSON格式无效"); }
            packages.add(raw);
        }
        var row = scene(id, actor, true);
        if (!Objects.equals(row.get("scene_type"), parsed.get(0).path("sceneType").asText()) ||
                !"present".equals(parsed.get(0).path("domainSlots").path("twoD").asText()) ||
                !"present".equals(parsed.get(0).path("domainSlots").path("threeD").asText())) throw bad("场景类型或四包域声明无效");
        normalizePackages(packages, parsed);
        String name = text(parsed.get(0), "name", 100);
        String hash = digest(body.path("baseRevisionNo").asText() + "\n" + String.join("\n", packages));
        var replay = jdbc.queryForList("SELECT * FROM wx_3d_scene_revision WHERE tenant_id=? AND scene_id=? AND request_id=?", actor.tenant(), requireId(id), request);
        if (!replay.isEmpty()) {
            var previous = replay.get(0);
            if (!hash.equals(previous.get("request_hash")) || !Objects.equals(previous.get("create_by"), actor.user())) throw new ServiceException(409, "保存请求号已绑定其他内容");
            requireReplayRetention(actor.tenant(), requireId(id), request, previous);
            return bookmark(id, previous);
        }
        requireLock(row, actor, token);
        int current = ((Number) row.get("current_revision")).intValue();
        if (current != body.path("baseRevisionNo").asInt()) return Map.of("sceneId", id, "conflict", true, "conflictRevisionNo", current);
        // 对照首版而非上一个修订，允许撤销删除和原件移动。普通场景没有制作身份，不能注入该字段。
        var lighting=parsed.get(3).get("lightingTemplate");
        if (lighting==null) rejectUnboundPlacements(parsed.get(1));
        if (lighting!=null || !jdbc.queryForList("SELECT 1 FROM wx_3d_scene_revision_resource WHERE tenant_id=? AND scene_id=? AND revision_no=1 LIMIT 1",
                actor.tenant(),requireId(id)).isEmpty()) {
            var first=revisionRowWithContent(actor,jdbc.queryForMap("SELECT * FROM wx_3d_scene_revision WHERE tenant_id=? AND scene_id=? AND revision_no=1",
                    actor.tenant(),requireId(id)));
            if (lighting==null || !sameLighting(lighting,parsePackage(first.get("dependencies_json").toString()).get("lightingTemplate")))
                throw bad("光照依赖不能增删或替换");
            verifyPlacementEdit(parsePackage(first.get("three_d_json").toString()),parsed.get(1));
        }
        validateNodeTree(parsed.get(1), "gis".equals(row.get("scene_type")));
        SceneFourPackageRules.validate(parsed.get(0), parsed.get(1), parsed.get(2), parsed.get(3));
        // DATA-06 先在保存门禁构建同书签派生索引，来源摘要只覆盖四包正文，确保后续索引存储不会接受无法重建的区块成员。
        try {
            SceneRevisionDerivedIndex.build(actor.tenant(), id, current + 1,
                    digest(String.join("\n", packages)), parsed.get(1));
        } catch (IllegalArgumentException error) {
            throw bad(error.getMessage());
        }
        long revision = insertRevision(actor, requireId(id), current + 1, 1, packages, request, hash);
        registerLighting(actor.tenant(),requireId(id),current+1,parsed.get(3));
        jdbc.update("UPDATE wx_3d_scene SET current_revision=?,name=?,update_time=CURRENT_TIMESTAMP WHERE id=? AND tenant_id=?", current + 1, name, requireId(id), actor.tenant());
        return Map.of("sceneId", id, "revisionId", Long.toString(revision), "revisionNo", current + 1, "lockVersion", current + 1, "conflict", false, "savedTime", Instant.now().toString());
    }

    /** 网页重新序列化可能把 500.0 写成 500。仅锚点允许数值类型等价，版本和资源摘要仍须逐字段一致。 */
    static boolean sameLighting(JsonNode current,JsonNode original) {
        if (original==null || !current.isObject() || !original.isObject()) return false;
        if (!original.has("geoAnchor")) return current.equals(original);
        var left=current.path("geoAnchor");
        var right=original.path("geoAnchor");
        if (!left.isObject() || left.size()!=3) return false;
        for (String key:List.of("longitude","latitude","height")) {
            if (!left.path(key).isNumber() || !right.path(key).isNumber()
                    || left.path(key).decimalValue().compareTo(right.path(key).decimalValue())!=0) return false;
        }
        for (var fields=original.fields();fields.hasNext();) {
            var field=fields.next();
            if (!"geoAnchor".equals(field.getKey()) && !field.getValue().equals(current.get(field.getKey()))) return false;
        }
        return current.size()==original.size();
    }

    /** 所选平台的光照上传与模型批次必须先提交。这里仅在同一事务内切换完整目录和版本指针。 */
    @Transactional(propagation=org.springframework.transaction.annotation.Propagation.NOT_SUPPORTED)
    public Map<String,Object> commitLighting(JsonNode body) {
        var actor=access.actor();
        access.maintain(actor,"GLOBAL_SYSTEM","0");
        String op=lightingOperation(body,"operationId");
        String source=text(body,"sourceKey",160);
        ArtResourceManifestVerifier.requirePath(source);
        String name=text(body,"templateName",100), description=optional(body,"templateDesc",500), category=optional(body,"category",100);
        var operations=body.path("platformOperationIds");
        var platforms=LightingProfiles.platforms(operations);
        // 旧表的两个操作列均为非空。未选端用空串表示缺席，不生成操作号，双端指纹顺序保持不变。
        String win=operations.has("StandaloneWindows64")?lightingOperation(operations,"StandaloneWindows64"):"";
        String web=operations.has("WebGL")?lightingOperation(operations,"WebGL"):"";
        if (win.equals(web) || win.equals(op) || web.equals(op)) throw bad("平台操作号不正确");
        var fingerprint=json.createArrayNode().add(source).add(win).add(web).add(name).add(description).add(category);
        for (String key:PACKAGE_KEYS) fingerprint.add(text(body,key,4*1024*1024));
        String hash=digest(fingerprint.toString());
        var previous=lightingReplay(actor,op,hash);
        if (previous!=null) return previous;
        validateTemplateClassification("LIGHTING",category);
        List<String> packages=snapshotPackages(body,"threeD","local3d",name);
        ObjectNode deps=parsePackage(packages.get(3));
        if (!(deps.get("lightingTemplate") instanceof ObjectNode lighting) || lighting.has("templateSceneId")
                || lighting.has("templateVersionNo")) throw bad("光照模板身份只能由服务端写入");
        requireLightingMaster(parsePackage(packages.get(0)),deps);
        var three=parsePackage(packages.get(1));
        Map<String,String> placements=lightingPlacements(three,true);
        Set<String> ownerIds=new HashSet<>();
        Map<String,String> modelKeys=new HashMap<>();
        for (var node:three.path("objects"))
            modelKeys.put(text(node,"instanceId",160),node.path("resourceRefKeys").get(0).asText());
        Set<String> logical=new HashSet<>();
        for (var item:deps.path("resources")) {
            String key=text(item,"resourceKey",160);
            if (!logical.add(key) || !"unity-model".equals(item.path("kind").asText()) || item.path("owners").isEmpty())
                throw bad("模型依赖重复或缺少所有者");
            for (var owner:item.path("owners")) {
                String id=text(owner,"instanceId",160);
                if (!ownerIds.add(id) || !key.equals(modelKeys.get(id))) throw bad("模型所有者不匹配");
            }
        }
        if (!ownerIds.equals(modelKeys.keySet())) throw bad("模型所有者不完整");
        logical.add(text(lighting,"lightingResourceKey",160));
        // 读取外部文件必须在资源行加锁之前。随后以同一操作号和摘要重新锁定版本。
        if (!platforms.equals(LightingProfiles.platforms(lighting.path("platformManifests"))))
            throw bad("光照上传操作与清单平台不一致");
        lightingProfiles.require(lighting.path("platformManifests"),null);
        var expectedModels=new LightingSourceVerifier(jdbc,lightingStore,lightingParser).verify(actor.user(),operations,lighting,placements,three);
        var tx=new org.springframework.transaction.support.TransactionTemplate(lightingTransactions);
        tx.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        // 并发首发可能形成唯一键竞争或数据库死锁。失败事务完整回滚后才查询胜方回执，至多再试一次。
        for (int attempt=0;attempt<2;attempt++) {
            try {
                return tx.execute(status -> {
                    var replay=lightingReplay(actor,op,hash);
                    if (replay!=null) return replay;
                    return persistLighting(actor,op,hash,operations,source,name,description,category,
                            new ArrayList<>(packages),deps.deepCopy(),logical,expectedModels);
                });
            } catch (org.springframework.dao.PessimisticLockingFailureException | DuplicateKeyException race) {
                var winner=tx.execute(status -> lightingReplay(actor,op,hash));
                if (winner!=null) return winner;
            }
        }
        throw new ServiceException(409,"发布来源或子操作已被其他提交占用，请复核后重试");
    }

    private Map<String,Object> lightingReplay(ArtResourceAccess.Actor actor,String op,String hash) {
        var replay=jdbc.queryForList("SELECT * FROM wx_3d_lighting_operation WHERE operation_id=?",op);
        if (!replay.isEmpty()) {
            var row=replay.get(0);
            if (!hash.equals(row.get("request_hash")) || !Objects.equals(actor.user(),row.get("operator_id"))
                    || !Objects.equals(actor.tenant(),row.get("tenant_id"))) throw new ServiceException(409,"光照操作号已绑定其他请求");
            return json.convertValue(parsePackage(row.get("receipt_json").toString()),new com.fasterxml.jackson.core.type.TypeReference<Map<String,Object>>(){});
        }
        return null;
    }

    /** 事务内只校验数据库中已提交的固定版本，执行模板、修订、依赖和操作回执的原子写入。 */
    private Map<String,Object> persistLighting(ArtResourceAccess.Actor actor,String op,String hash,JsonNode operations,
            String source,String name,String description,String category,List<String> packages,ObjectNode deps,
            Set<String> logical,LightingSourceVerifier.ModelProof expectedModels) {
        String win=operations.path("StandaloneWindows64").asText(),web=operations.path("WebGL").asText();
        ObjectNode lighting=(ObjectNode)deps.get("lightingTemplate");
        var pins=lightingDependencies.lightingPins(deps,actor.tenant(),null);
        if (pins.size()!=logical.size()*operations.size()) throw bad("所选平台依赖不完整");
        for (var pin:pins) {
            if (!logical.contains(pin.key()) || !"GLOBAL_SYSTEM".equals(pin.scope())) throw bad("资源范围错误");
            if (pin.key().equals(lighting.path("lightingResourceKey").asText())
                    && !pin.operation().equals(operations.path(pin.platform()).asText())) throw bad("光照上传操作与平台不一致");
        }
        LightingSourceVerifier.verifyModels(jdbc,lightingParser,pins,expectedModels);
        var existing=jdbc.queryForList("SELECT * FROM wx_3d_scene_template WHERE tenant_id=? AND source_key=? FOR UPDATE",actor.tenant(),source);
        var row=existing.isEmpty()?null:existing.get(0);
        long id=row==null?IdWorker.getId():((Number)row.get("id")).longValue();
        long scene=row==null?IdWorker.getId():((Number)row.get("template_scene_id")).longValue();
        int version=row==null?1:((Number)row.get("current_version_no")).intValue()+1;
        lighting.put("templateSceneId",Long.toString(scene)).put("templateVersionNo",version);
        packages.set(3,deps.toString());
        if (row==null) {
            jdbc.update("INSERT INTO wx_3d_scene(id,tenant_id,name,scene_desc,scene_category,scene_type,create_by) VALUES(?,?,?,?,?,'local3d',?)",
                    scene,actor.tenant(),name,description,category,actor.user());
            jdbc.update("""
                    INSERT INTO wx_3d_scene_template(id,tenant_id,template_scene_id,source_type,source_key,template_name,template_desc,template_type,
                    scene_type,category,save_scope,request_id,request_hash,create_by,published_version_no)
                    VALUES(?,?,?,'ART_BAKED',?,?,?,'LIGHTING','local3d',?,'threeD',?,?,?,1)
                    """,id,actor.tenant(),scene,source,name,description,category,"LIGHT:"+op,hash,actor.user());
        } else {
            if (!"0".equals(row.get("deleted").toString())) throw bad("制作来源已删除");
            jdbc.update("UPDATE wx_3d_scene SET current_revision=?,name=?,scene_desc=?,scene_category=? WHERE id=? AND tenant_id=?",
                    version,name,description,category,scene,actor.tenant());
            jdbc.update("""
                    UPDATE wx_3d_scene_template SET previous_published_version_no=published_version_no,published_version_no=?,current_version_no=?,
                    template_name=?,template_desc=?,category=?,status='ONLINE',update_time=CURRENT_TIMESTAMP WHERE id=? AND tenant_id=?
                    """,version,version,name,description,category,id,actor.tenant());
        }
        insertRevision(actor,scene,version,1,packages,"LIGHT:"+op,hash);
        jdbc.update("""
                INSERT INTO wx_3d_scene_template_version(id,tenant_id,template_id,template_scene_id,version_no,revision_no,content_hash,create_by,operation_id)
                VALUES(?,?,?,?,?,?,?,?,?)
                """,IdWorker.getId(),actor.tenant(),id,scene,version,version,hash,actor.user(),op);
        lightingDependencies.saveRevision(actor.tenant(),scene,version,pins);
        ObjectNode receipt=json.createObjectNode().put("id",Long.toString(id)).put("templateSceneId",Long.toString(scene))
                .put("templateVersionNo",version).put("operationId",op).put("sourceKey",source);
        receipt.set("platformOperationIds",operations);receipt.set("platformManifests",lighting.get("platformManifests"));
        jdbc.update("INSERT INTO wx_3d_lighting_operation(operation_id,tenant_id,operator_id,request_hash,desktop_operation,web_operation,receipt_json) VALUES(?,?,?,?,?,?,?)",
                op,actor.tenant(),actor.user(),hash,win,web,receipt.toString());
        return json.convertValue(receipt,new com.fasterxml.jackson.core.type.TypeReference<Map<String,Object>>(){});
    }

    /** 锁定并批量登记派生场景的固定版本，复制或保存时不跟随资源当前指针。 */
    private void registerLighting(long tenant,long scene,int version,JsonNode deps) {
        if (deps.has("lightingTemplate")) lightingDependencies.saveRevision(tenant,scene,version,lightingDependencies.lightingPins(deps,tenant,null));
    }

    private static String lightingOperation(JsonNode body,String field) {
        String op=text(body,field,36);
        if (!op.matches("[0-9a-f]{8}-[0-9a-f]{4}-[1-5][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")) throw bad("光照操作号无效");
        return op;
    }

    /** 美术母版只有本地摆放和烘焙资源。交互、业务数据及地理坐标归实例所有。 */
    static void requireLightingMaster(JsonNode scene,JsonNode deps) {
        var lighting=deps.path("lightingTemplate");
        if (lighting.has("geoAnchor") || lighting.has("headingDegrees")) throw bad("地理锚点和朝向只能在创建地理实例时指定");
        for (String key:List.of("dataBindings","behaviors","deviceBindings")) {
            var records=deps.path(key);
            if (!records.isArray() || !records.isEmpty()) throw bad("美术模板不能包含交互、数据或设备绑定");
        }
        for (String key:List.of("sceneActions","publicRequests","requestGlobalConfig")) {
            if (!scene.path(key).isEmpty()) throw bad("美术模板不能包含场景动作或请求配置");
        }
    }

    static void verifyPlacementEdit(JsonNode initial,JsonNode edited) {
        var original=lightingPlacements(initial,false);
        var current=lightingPlacements(edited,false);
        if (!original.entrySet().containsAll(current.entrySet())) throw bad("光照摆放不能新增或改绑");
        Set<String> retained=new HashSet<>();
        for (var node:edited.path("objects")) retained.add(node.path("instanceId").asText());
        for (var node:initial.path("objects")) {
            if (node.has("placementKey") && retained.contains(node.path("instanceId").asText())
                    && !current.containsKey(node.path("placementKey").asText())) throw bad("原光照实例不能丢失摆放键");
        }
    }

    static void rejectUnboundPlacements(JsonNode three) {
        for (var node:three.path("objects")) if (node.has("placementKey")) throw bad("摆放键必须绑定场景光照模板");
    }

    /** 制作态所有模型须具备唯一摆放键。编辑时普通新增对象不产生新摆放。 */
    static Map<String,String> lightingPlacements(JsonNode three,boolean publishing) {
        var objects=three.path("objects");
        if (publishing && (!objects.isArray() || objects.isEmpty() || objects.size()>LightingSourceVerifier.MAX_PLACEMENTS))
            throw bad("光照模板须有 1 至 "+LightingSourceVerifier.MAX_PLACEMENTS+" 个摆放");
        Map<String,String> result=new HashMap<>();
        Set<String> models=new HashSet<>();
        for (var node:objects) {
            if (!publishing && !node.has("placementKey")) continue;
            var keys=node.path("resourceRefKeys");
            String placement=text(node,"placementKey",160);
            if (!"model".equals(node.path("targetType").asText()) || !keys.isArray() || keys.size()!=1
                    || publishing && node.hasNonNull("parentInstanceId") || result.put(placement,text(node,"instanceId",160)+":"+keys.get(0).asText())!=null)
                throw bad("光照摆放无效或重复");
            if (publishing && models.add(keys.get(0).asText()) && models.size()>LightingSourceVerifier.MAX_MODELS)
                throw bad("光照模板最多支持 "+LightingSourceVerifier.MAX_MODELS+" 种模型");
        }
        return result;
    }

    /**
     * 将一次编辑器采集的四包快照写入独立模板场景和目录。
     * 模板目录使用独立表，避免旧文件型模板的 templateFileId 与场景修订身份混用。
     */
    @Transactional
    public Map<String, Object> saveAsTemplateFromSnapshot(JsonNode body) {
        var actor = access.actor();
        // 使用现有平台管理员和平台租户校验，角色相同的其他租户也不能另存运营模板。
        access.maintain(actor, "GLOBAL_SYSTEM", "0");
        String sourceId = text(body, "sourceSceneId", 19);
        String request = text(body, "requestId", 128);
        String name = text(body, body.has("name") ? "name" : "templateName", 100);
        String description = optional(body, body.has("sceneDesc") ? "sceneDesc" : "templateDesc", 500);
        String cover = optional(body, "coverAssetId", 32);
        String templateType = normalizeTemplateType(text(body, "templateType", 32));
        String category = text(body, "category", 100);
        String resourceBelong = optional(body, "resourceBelong", 16);
        if (!resourceBelong.isEmpty() && !"MINE".equals(resourceBelong)) throw bad("首期快照模板只允许归属当前租户");
        if (body.has("schemaVersion") && requiredInt(body, "schemaVersion") != 1) throw bad("四包结构版本无效");
        String scope = text(body, "saveScope", 16);
        int requestedRevision = requiredInt(body, "sourceRevisionNo");
        if (!Set.of("twoD", "threeD", "all").contains(scope)) throw bad("保存范围无效");
        if (requestedRevision < 1) throw bad("来源修订号无效");
        if ("LIGHTING".equals(templateType)) throw bad("光照模板须由美术发布");
        validateTemplateClassification(templateType, category);
        if (!cover.isEmpty()) throw bad("当前服务无法验证模板封面归属，请先移除封面");

        var source = scene(sourceId, actor, true);
        List<String> packages = snapshotPackages(body, scope, source.get("scene_type").toString(), name);
        if (parsePackage(packages.get(3)).has("lightingTemplate")) throw bad("光照依赖须由美术发布");
        rejectUnboundPlacements(parsePackage(packages.get(1)));
        if (!"twoD".equals(scope) && !jdbc.queryForList("""
                SELECT 1 FROM wx_3d_scene_revision_resource WHERE tenant_id=? AND scene_id=? AND revision_no=1 LIMIT 1
                """,actor.tenant(),requireId(sourceId)).isEmpty()) throw bad("光照派生场景只允许另存二维快照");
        // 请求摘要绑定所有落库字段，避免同号修改封面或描述时返回旧结果。
        var fingerprint = json.createArrayNode().add(sourceId).add(requestedRevision).add(templateType)
                .add(category).add(scope).add(name).add(description).add(cover);
        packages.forEach(fingerprint::add);
        String hash = digest(fingerprint.toString());
        var replay = jdbc.queryForList("SELECT * FROM wx_3d_scene_template WHERE tenant_id=? AND request_id=? AND deleted=0", actor.tenant(), request);
        if (!replay.isEmpty()) {
            var previous = replay.get(0);
            if (!hash.equals(previous.get("request_hash")) || !Objects.equals(previous.get("create_by"), actor.user()))
                throw new ServiceException(409, "模板请求号已绑定其他内容");
            return templateResult(previous);
        }
        int currentRevision = ((Number) source.get("current_revision")).intValue();
        if (requestedRevision != currentRevision) throw new ServiceException(409, "来源场景已产生新修订，请重新采集");

        long templateSceneId = IdWorker.getId();
        long templateId = IdWorker.getId();
        jdbc.update("INSERT INTO wx_3d_scene(id,tenant_id,name,scene_desc,scene_category,scene_type,cover_asset_id,create_by) VALUES(?,?,?,?,?,?,?,?)",
                templateSceneId, actor.tenant(), name, description, category, source.get("scene_type"), cover, actor.user());
        insertRevision(actor, templateSceneId, 1, 1, packages, request, hash);
        jdbc.update("INSERT INTO wx_3d_scene_template(id,tenant_id,template_scene_id,source_scene_id,template_name,template_desc,template_type,scene_type,category,resource_belong,save_scope,cover_asset_id,status,request_id,request_hash,create_by) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                templateId, actor.tenant(), templateSceneId, requireId(sourceId), name, description, templateType, source.get("scene_type"), category, "MINE", scope,
                cover, "ONLINE", request, hash, actor.user());
        jdbc.update("UPDATE wx_3d_scene_template SET current_version_no=1,published_version_no=1,previous_published_version_no=NULL WHERE id=? AND tenant_id=?",
                templateId, actor.tenant());
        jdbc.update("INSERT INTO wx_3d_scene_template_version(id,tenant_id,template_id,template_scene_id,version_no,revision_no,content_hash,create_by) VALUES(?,?,?,?,?,?,?,?)",
                IdWorker.getId(), actor.tenant(), templateId, templateSceneId, 1, 1, hash, actor.user());
        return templateReceipt(Long.toString(templateId), Long.toString(templateSceneId), source.get("scene_type"), scope);
    }

    /**
     * 从快照模板创建独立场景。模板四包先在内存中完成编号映射，再与新场景主记录、首版修订一起落库。
     * 版本正文保持不可变，实例保存也不会继续引用模板场景编号。
     */
    @Transactional
    public Map<String, Object> createFromTemplate(JsonNode body) {
        var actor = access.actor();
        String templateSceneId = text(body, "templateSceneId", 19);
        String request = text(body, "requestId", 110);
        String name = text(body, "name", 100);
        String targetType = text(body, "targetSceneType", 16);
        if (!Set.of("local3d", "gis").contains(targetType)) throw bad("目标场景类型无效");
        String description = optional(body, "sceneDesc", 500);
        String category = optional(body, "sceneCategory", 100);
        Integer requested = body.has("templateVersionNo") ? requiredInt(body, "templateVersionNo") : null;
        if (requested != null && requested < 1) throw bad("模板版本无效");
        if ("local3d".equals(targetType) && (body.has("geoAnchor") || body.has("headingDegrees")))
            throw bad("本地场景不能携带地理锚点或朝向");
        // 仅请求输入参与摘要。显式版本和默认版本分别绑定，目录升级不会改变原请求的身份。
        var fingerprint = json.createArrayNode().add(templateSceneId).add(name).add(targetType).add(description).add(category);
        var requestValues=fingerprint.deepCopy().add(requested);
        boolean located=body.has("geoAnchor") || body.has("headingDegrees");
        if (located) requestValues.add(LightingGeoProjection.anchor(body)).add(LightingGeoProjection.heading(body));
        else requestValues.addNull().addNull();
        String requestHash=digest(requestValues.toString());
        var receipts = jdbc.queryForList("""
                SELECT i.*,s.deleted FROM wx_3d_template_instance i
                LEFT JOIN wx_3d_scene s ON s.id=i.scene_id AND s.tenant_id=i.tenant_id
                WHERE i.tenant_id=? AND i.operator_id=? AND i.request_id=?
                """, actor.tenant(), actor.user(), request);
        if (!receipts.isEmpty()) {
            var prior = receipts.get(0);
            // 早期隔离版本直接序列化锚点。仅允许同一请求的原始摘要作为兼容匹配。
            if (!requestHash.equals(prior.get("request_hash")) && !(located && digest(fingerprint.deepCopy().add(requested)
                    .add(body.path("geoAnchor")).add(body.path("headingDegrees")).toString()).equals(prior.get("request_hash"))))
                throw new ServiceException(409, "实例化请求号已绑定其他内容");
            if (!"0".equals(Objects.toString(prior.get("deleted")))) throw new ServiceException(404, "实例已不可见");
            return instanceReceipt(prior.get("scene_id"), templateSceneId, targetType, prior.get("revision_id"), prior.get("version_no"));
        }
        // 历史版本没有单独回执。直接沿请求创建人和不可变修订摘要还原旧版，不依赖目录当前状态。
        var legacy = jdbc.queryForList("""
                SELECT r.id,r.scene_id,r.request_hash,s.deleted FROM wx_3d_scene_revision r
                JOIN wx_3d_scene s ON s.id=r.scene_id AND s.tenant_id=r.tenant_id
                WHERE r.tenant_id=? AND r.create_by=? AND r.request_id=? AND r.revision_no=1
                """, actor.tenant(), actor.user(), "TPL6:" + request);
        if (!legacy.isEmpty()) {
            var prior = legacy.get(0);
            if (legacy.size()!=1 || requested!=null || body.has("geoAnchor") || body.has("headingDegrees"))
                throw new ServiceException(409, "旧请求号已绑定其他内容");
            if (!"0".equals(Objects.toString(prior.get("deleted")))) throw new ServiceException(404, "实例已不可见");
            var versions = jdbc.queryForList("""
                    SELECT v.version_no,r.request_hash FROM wx_3d_scene_template_version v
                    JOIN wx_3d_scene_revision r ON r.tenant_id=v.tenant_id AND r.scene_id=v.template_scene_id AND r.revision_no=v.revision_no
                    WHERE v.template_scene_id=?
                    """, requireId(templateSceneId));
            var matched = versions.stream().filter(v -> digest(fingerprint.deepCopy().add(Objects.toString(v.get("request_hash")))
                    .toString()).equals(prior.get("request_hash"))).limit(2).toList();
            if (matched.size()!=1) throw new ServiceException(409, "旧请求号无法唯一定位版本");
            return instanceReceipt(prior.get("scene_id"), templateSceneId, targetType, prior.get("id"), matched.get(0).get("version_no"));
        }
        var template = templateForInstantiation(templateSceneId, actor);
        boolean lighting = "ART_BAKED".equals(template.get("source_type"));
        if (lighting && requested == null) throw bad("光照模板必须指定版本");
        if (!lighting && template.get("source_scene_id")==null) throw bad("业务模板缺少来源场景");
        if (!"ONLINE".equals(template.get("status"))) throw new ServiceException(409, "模板当前未上线");
        boolean twoDOnly = "twoD".equals(template.get("save_scope"));
        boolean geoLighting=lighting && "gis".equals(targetType);
        if (!geoLighting && (body.has("geoAnchor") || body.has("headingDegrees"))) throw bad("仅地理光照模板接受锚点和朝向");
        if (!geoLighting && !twoDOnly && !targetType.equals(template.get("scene_type"))) throw bad("含三维内容的模板必须使用来源场景类型");
        if (!(template.get("published_version_no") instanceof Number published)
                || requested != null && requested != published.intValue()) throw new ServiceException(409, "模板版本未发布或无权使用");
        int publishedVersion = published.intValue();
        long ownerTenant = ((Number) template.get("tenant_id")).longValue();
        var revisions = jdbc.queryForList("""
                SELECT r.* FROM wx_3d_scene_template_version v JOIN wx_3d_scene_revision r
                ON r.tenant_id=v.tenant_id AND r.scene_id=v.template_scene_id AND r.revision_no=v.revision_no
                WHERE v.tenant_id=? AND v.template_id=? AND v.template_scene_id=? AND v.version_no=? AND v.status='READY'
                """, ownerTenant, template.get("id"), requireId(templateSceneId), publishedVersion);
        if (revisions.size() != 1) throw new ServiceException(409, "模板发布版本不可用");
        var sourceRevision = revisionRowWithContent(ownerTenant == actor.tenant() ? actor : new ArtResourceAccess.Actor(actor.user(), ownerTenant), revisions.get(0));
        if (lighting) {
            var manifests=parsePackage(sourceRevision.get("dependencies_json").toString()).path("lightingTemplate").path("platformManifests");
            lightingProfiles.require(manifests,geoLighting ? body.path("headingDegrees") : null);
        }
        if (geoLighting) {
            // 仅转换派生副本。模板原始米制坐标和两平台资源清单不随目标场景改变。
            var projected=new LinkedHashMap<>(sourceRevision);
            var scenePackage=parsePackage(sourceRevision.get("scene_json").toString()).put("sceneType","gis");
            var three=parsePackage(sourceRevision.get("three_d_json").toString());
            var deps=parsePackage(sourceRevision.get("dependencies_json").toString());
            LightingGeoProjection.convert(body,three,deps,defaultSceneCoordinates("gis"));
            projected.put("scene_json",scenePackage.toString());
            projected.put("three_d_json",three.toString());
            projected.put("dependencies_json",deps.toString());
            sourceRevision=projected;
        }
        String storedRequest = "TPL7:" + request;
        long sceneId = IdWorker.getId();
        // 先占用请求唯一键，再生成任何业务数据。并发同号等待胜出事务后以当前读取得完整回执。
        long revision=IdWorker.getId();
        try {
            jdbc.update("""
                    INSERT INTO wx_3d_template_instance(tenant_id,operator_id,request_id,request_hash,template_scene_id,version_no,scene_id,revision_id)
                    VALUES(?,?,?,?,?,?,?,?)
                    """, actor.tenant(), actor.user(), request, requestHash, requireId(templateSceneId), publishedVersion, sceneId, revision);
        } catch (DuplicateKeyException concurrent) {
            var winner=jdbc.queryForList("""
                    SELECT i.* FROM wx_3d_template_instance i JOIN wx_3d_scene s
                    ON s.tenant_id=i.tenant_id AND s.id=i.scene_id AND s.deleted=0
                    WHERE i.tenant_id=? AND i.operator_id=? AND i.request_id=? FOR UPDATE
                    """,actor.tenant(),actor.user(),request);
            if (winner.size()!=1 || !requestHash.equals(winner.get(0).get("request_hash")))
                throw new ServiceException(409,"实例化请求号已绑定其他内容");
            var previous=winner.get(0);
            return instanceReceipt(previous.get("scene_id"),templateSceneId,targetType,previous.get("revision_id"),previous.get("version_no"));
        }
        List<String> packages = instantiatePackages(sourceRevision, Objects.toString(template.get("source_scene_id"), templateSceneId),
                templateSceneId, Long.toString(sceneId), name, twoDOnly ? targetType : null);
        jdbc.update("INSERT INTO wx_3d_scene(id,tenant_id,name,scene_desc,scene_category,scene_type,cover_asset_id,create_by) VALUES(?,?,?,?,?,?,?,?)",
                sceneId, actor.tenant(), name, description.isEmpty() ? template.get("template_desc") : description,
                category.isEmpty() ? template.get("category") : category, targetType, template.get("cover_asset_id"), actor.user());
        insertRevision(actor,sceneId,1,1,packages,storedRequest,requestHash,revision);
        if (lighting) registerLighting(actor.tenant(),sceneId,1,parsePackage(packages.get(3)));
        return instanceReceipt(sceneId, templateSceneId, targetType, revision, publishedVersion);
    }

    /** 授予目标租户使用指定已发布模板版本的权限。共享只开放实例化入口，不改变模板目录租户边界。 */
    @Transactional
    public void shareTemplate(String id, int versionNo, long targetTenantId, String reason) {
        var actor = access.actor();
        var template = template(id, actor, true);
        if (targetTenantId < 1 || targetTenantId == actor.tenant()) throw bad("目标租户无效");
        templateVersion(template, actor, versionNo);
        int publishedVersion = template.get("published_version_no") == null ? 0 : ((Number) template.get("published_version_no")).intValue();
        if (!"ONLINE".equals(template.get("status")) || publishedVersion != versionNo)
            throw new ServiceException(409, "只能共享当前已发布版本");
        if (jdbc.queryForObject("SELECT COUNT(*) FROM wx_3d_scene_template_share WHERE owner_tenant_id=? AND target_tenant_id=? AND template_id=? AND status='ACTIVE'",
                Integer.class, actor.tenant(), targetTenantId, id) > 0) throw new ServiceException(409, "模板已共享给目标租户");
        jdbc.update("INSERT INTO wx_3d_scene_template_share(id,owner_tenant_id,target_tenant_id,template_id,template_scene_id,version_no,status,reason,operator_id) VALUES(?,?,?,?,?,?,?,?,?)",
                IdWorker.getId(), actor.tenant(), targetTenantId, template.get("id"), template.get("template_scene_id"), versionNo, "ACTIVE", reason == null ? "" : reason.trim(), actor.user());
        insertTemplateAudit(actor, template, "SHARE_GRANT", template.get("status").toString(), template.get("status").toString(), reason);
    }

    /** 撤销目标租户的模板实例化权限，历史共享记录保留用于审计。 */
    @Transactional
    public void revokeTemplateShare(String id, int versionNo, long targetTenantId, String reason) {
        var actor = access.actor();
        var template = template(id, actor, true);
        int changed = jdbc.update("UPDATE wx_3d_scene_template_share SET status='REVOKED',revoked_time=CURRENT_TIMESTAMP,revoked_by=?,reason=? WHERE owner_tenant_id=? AND target_tenant_id=? AND template_id=? AND version_no=? AND status='ACTIVE'",
                actor.user(), reason == null ? "" : reason.trim(), actor.tenant(), targetTenantId, template.get("id"), versionNo);
        if (changed != 1) throw new ServiceException(404, "活动共享授权不存在");
        insertTemplateAudit(actor, template, "SHARE_REVOKE", template.get("status").toString(), template.get("status").toString(), reason);
    }

    private Map<String, Object> templateForInstantiation(String sceneId, ArtResourceAccess.Actor actor) {
        var own = jdbc.queryForList("SELECT * FROM wx_3d_scene_template WHERE tenant_id=? AND template_scene_id=? AND deleted=0", actor.tenant(), requireId(sceneId));
        if (!own.isEmpty()) return own.get(0);
        var shared = jdbc.queryForList("SELECT t.* FROM wx_3d_scene_template t JOIN wx_3d_scene_template_share s ON s.template_id=t.id AND s.template_scene_id=t.template_scene_id AND s.owner_tenant_id=t.tenant_id WHERE s.target_tenant_id=? AND s.template_scene_id=? AND s.status='ACTIVE' AND t.deleted=0 AND t.status='ONLINE' AND t.published_version_no=s.version_no",
                actor.tenant(), requireId(sceneId));
        if (shared.isEmpty()) throw new ServiceException(404, "模板不存在或当前租户无权使用");
        return shared.get(0);
    }

    /** 分页读取运营快照摘要。成功应用前由专用接口另行检查发布版本，分页不会加载正文。 */
    public PageResult<Map<String, Object>> templatePage(String name, String type, String category, String status, Integer number, Integer size) {
        var actor = access.actor();
        long owner = access.templateCatalogOwner();
        boolean onlineOnly = actor.tenant() != owner;
        number = number == null ? 1 : number; size = size == null ? 10 : size;
        if (number < 1 || size < 1 || size > 100) throw bad("分页范围无效");
        StringBuilder where = new StringBuilder(" FROM wx_3d_scene_template WHERE tenant_id=? AND deleted=0");
        List<Object> parameters = new ArrayList<>(); parameters.add(owner);
        if (name != null && !name.isBlank()) { where.append(" AND template_name LIKE ?"); parameters.add("%" + name + "%"); }
        if (type != null && !type.isBlank()) { where.append(" AND template_type=?"); parameters.add(normalizeTemplateType(type)); }
        if (category != null && !category.isBlank()) { where.append(" AND category=?"); parameters.add(category); }
        Dim3dFileTemplateService.appendCatalogStatus(where, parameters, onlineOnly, status);
        long total = jdbc.queryForObject("SELECT COUNT(*)" + where, Long.class, parameters.toArray());
        long offset = (number - 1L) * size;
        if (offset >= total) return new PageResult<>(List.of(), total);
        parameters.add(size); parameters.add(offset);
        String sourceColumn = onlineOnly ? "NULL AS source_scene_id" : "source_scene_id";
        var rows = jdbc.queryForList("SELECT id,template_scene_id," + sourceColumn
                + ",template_name,template_desc,template_type,scene_type,category,resource_belong,save_scope,cover_asset_id,status,update_time,source_type,current_version_no,published_version_no,previous_published_version_no"
                + where + " ORDER BY update_time DESC,id DESC LIMIT ? OFFSET ?", parameters.toArray());
        var summaries=rows.stream().map(this::templateSummary).toList();
        addPublishedProfiles(summaries,owner);
        return new PageResult<>(summaries,total);
    }

    /** 合并文件型与快照模板时，两张表使用同一个运营租户和上下线可见范围。 */
    public PageResult<Map<String, Object>> templatePageCombined(String name, String type, String category, String resourceBelong,
                                                                String status, Integer number, Integer size,
                                                                String orderByColumn, String isAsc) {
        var actor = access.actor();
        long owner = access.templateCatalogOwner();
        boolean onlineOnly = actor.tenant() != owner;
        number = number == null ? 1 : number; size = size == null ? 10 : size;
        if (number < 1 || size < 1 || size > 100) throw bad("分页范围无效");
        String normalizedType = normalizeTemplateType(type);
        String order = Dim3dFileTemplateService.orderBy(
                orderByColumn == null || orderByColumn.isBlank() ? "updateTime" : orderByColumn, isAsc);
        // 数据库按数值编号排序。快照行带上实例化所需的范围和来源类型，网页无需另查四包详情。
        String old = """
                SELECT id,template_name,template_desc,template_type,category,resource_belong,
                       CONCAT('',cover_image_id) cover_image_id,template_file_id,status,NULL template_scene_id,
                       create_time,update_time,'LEGACY' record_kind,NULL scene_type,NULL save_scope,NULL source_type,NULL current_version_no,NULL published_version_no
                FROM wx_3d_template WHERE del_flag='0' AND tenant_id=?
                """;
        String snapshot = """
                SELECT id,template_name,template_desc,template_type,category,resource_belong,
                       cover_asset_id,NULL,status,template_scene_id,create_time,update_time,'SNAPSHOT',scene_type,save_scope,source_type,current_version_no,published_version_no
                FROM wx_3d_scene_template WHERE deleted=0 AND tenant_id=?
                """;
        StringBuilder where = new StringBuilder(" FROM (" + old + " UNION ALL " + snapshot + ") t WHERE 1=1");
        List<Object> parameters = new ArrayList<>(); parameters.add(Long.toString(owner)); parameters.add(owner);
        if (name != null && !name.isBlank()) { where.append(" AND template_name LIKE ?"); parameters.add("%" + name + "%"); }
        if (normalizedType != null && !normalizedType.isBlank()) { where.append(" AND template_type=?"); parameters.add(normalizedType); }
        if (category != null && !category.isBlank()) { where.append(" AND category=?"); parameters.add(category); }
        if (resourceBelong != null && !resourceBelong.isBlank()) { where.append(" AND resource_belong=?"); parameters.add(resourceBelong); }
        Dim3dFileTemplateService.appendCatalogStatus(where, parameters, onlineOnly, status);
        long total = jdbc.queryForObject("SELECT COUNT(*)" + where, Long.class, parameters.toArray());
        long offset = (number - 1L) * size;
        if (offset >= total) return new PageResult<>(List.of(), total);
        parameters.add(size); parameters.add(offset);
        // 两张表的目录编号可能相同，用来源标记稳定分页边界。
        var rows = jdbc.queryForList("SELECT id,template_name,template_desc,template_type,category,resource_belong,cover_image_id,template_file_id,status,template_scene_id,update_time,record_kind,scene_type,save_scope,source_type,current_version_no,published_version_no"
                + where + order + ", record_kind LIMIT ? OFFSET ?", parameters.toArray());
        var summaries=rows.stream().map(this::combinedTemplateSummary).toList();
        addPublishedProfiles(summaries,owner);
        return new PageResult<>(summaries,total);
    }

    /**
     * 按运营目录的当前发布指针读取快照。一次联接固定目录、版本和修订，
     * 避免上下线或发布切换发生在多次查询之间时混用不同版本和状态。
     */
    public Map<String, Object> templateApplication(String id) { return templateApplication(id,null); }

    /** 应用只消费线上版本，显式版本不得用来绕过已发布指针。 */
    public Map<String, Object> templateApplication(String id, Integer version) {
        var consumer = access.actor();
        long owner = access.templateCatalogOwner();
        var rows = jdbc.queryForList("""
                SELECT r.*, t.template_name, t.scene_type, t.published_version_no,t.current_version_no,t.source_type
                FROM wx_3d_scene_template t
                JOIN wx_3d_scene_template_version v ON v.tenant_id=t.tenant_id AND v.template_id=t.id
                    AND v.template_scene_id=t.template_scene_id AND v.version_no=t.published_version_no AND v.status='READY'
                JOIN wx_3d_scene_revision r ON r.tenant_id=t.tenant_id AND r.scene_id=t.template_scene_id
                    AND r.revision_no=v.revision_no
                WHERE t.id=? AND t.tenant_id=? AND t.deleted=0 AND t.status='ONLINE'
                """, requireId(id), owner);
        if (rows.size() != 1) throw new ServiceException(404, "模板已下线或发布快照不可用");
        var row = rows.get(0);
        if (version!=null && !version.equals(row.get("published_version_no"))) throw new ServiceException(409,"模板版本已变更");
        // 共享正文仍按模板所有者读取。无需变更请求的登录租户或访问来源场景详情。
        return Map.of("sceneId", row.get("scene_id").toString(), "name", row.get("template_name"),
                "templateSceneId",row.get("scene_id").toString(),"templateVersionNo",row.get("published_version_no"),
                "publishedVersionNo",row.get("published_version_no"),"currentVersionNo",row.get("current_version_no"),
                "sourceType",row.get("source_type"),"sceneType", row.get("scene_type"), "publishedRevision", revision(new ArtResourceAccess.Actor(consumer.user(), owner), row));
    }

    /** 查询同租户快照模板的当前编辑版本。模板正文来自独立的场景修订。 */
    public Map<String, Object> templateInfo(String id) {
        return templateInfo(id, true);
    }

    /** 基础信息弹窗可省略四包查询，完整详情沿目录返回的编辑版本读取。 */
    public Map<String, Object> templateInfo(String id, boolean includeRevision) { return templateInfo(id,includeRevision,null); }

    /** 管理端允许按历史版本复核清单，目录指针仍展示真实值。 */
    public Map<String, Object> templateInfo(String id, boolean includeRevision, Integer version) {
        var actor = access.actor();
        var row = template(id, actor, false);
        var result = templateSummary(row);
        int currentVersion = version==null ? ((Number) row.get("current_version_no")).intValue() : version;
        if (currentVersion<1) throw bad("模板版本无效");
        result.put("templateVersionNo",currentVersion);
        if (!includeRevision && version==null) return result;
        // 固定刚才读到的编辑版本，确保摘要和正文对应。仅未建立版本记录的历史首版允许直接读修订 1。
        var revisions = jdbc.queryForList("""
                SELECT r.*,v.operation_id FROM wx_3d_scene_template t
                LEFT JOIN wx_3d_scene_template_version v ON v.tenant_id=t.tenant_id AND v.template_id=t.id
                    AND v.template_scene_id=t.template_scene_id AND v.version_no=?
                JOIN wx_3d_scene_revision r ON r.tenant_id=t.tenant_id AND r.scene_id=t.template_scene_id
                    AND r.revision_no=COALESCE(v.revision_no, CASE WHEN ?=1 AND NOT EXISTS (
                        SELECT 1 FROM wx_3d_scene_template_version existing
                        WHERE existing.tenant_id=t.tenant_id AND existing.template_id=t.id
                    ) THEN 1 END)
                WHERE t.id=? AND t.tenant_id=? AND t.deleted=0
                """, currentVersion, currentVersion, row.get("id"), actor.tenant());
        if (revisions.size() != 1) throw new ServiceException(500, "模板场景修订不完整");
        if (includeRevision) result.put("currentRevision", revision(actor, revisions.get(0)));
        if ("ART_BAKED".equals(row.get("source_type"))) {
            String receipt=jdbc.queryForObject("SELECT receipt_json FROM wx_3d_lighting_operation WHERE operation_id=? AND tenant_id=?",
                    String.class,revisions.get(0).get("operation_id"),actor.tenant());
            addProfile(result,parsePackage(receipt).path("platformManifests"));
            result.putAll(json.convertValue(parsePackage(receipt), new com.fasterxml.jackson.core.type.TypeReference<Map<String,Object>>(){}));
        }
        return result;
    }

    /** 同一事务维护快照目录、模板场景摘要及封面归属，已发布的四包和版本指针保持不可变。 */
    @Transactional
    public void editTemplate(String id, JsonNode body) {
        var actor = access.actor();
        String name = text(body, "templateName", 100).trim();
        String description = optional(body, "templateDesc", 500).trim();
        String type = normalizeTemplateType(text(body, "templateType", 32));
        String category = "LIGHTING".equals(type) ? optional(body,"category",100) : text(body, "category", 100).trim();
        // 字典远程校验在获取目录行锁前完成。
        validateTemplateClassification(type, category);
        var current = template(id, actor, true);
        if ("LIGHTING".equals(type) != "ART_BAKED".equals(current.get("source_type"))) throw bad("不能切换模板来源");
        String previousCover = Objects.toString(current.get("cover_asset_id"), "");
        String cover = body.has("coverAssetId") ? optional(body, "coverAssetId", 32).trim() : previousCover;
        if (name.equals(current.get("template_name")) && description.equals(current.get("template_desc"))
                && type.equals(current.get("template_type")) && category.equals(current.get("category"))
                && cover.equals(previousCover)) return;

        if (!cover.isEmpty() && !cover.equals(previousCover)) {
            images.bindTemplateCover(requireId(cover), actor);
        }
        jdbc.update("""
                UPDATE wx_3d_scene_template SET template_name=?,template_desc=?,template_type=?,category=?,
                cover_asset_id=?,update_time=CURRENT_TIMESTAMP WHERE id=? AND tenant_id=? AND deleted=0
                """, name, description, type, category, cover, current.get("id"), actor.tenant());
        int updated = jdbc.update("""
                UPDATE wx_3d_scene SET name=?,scene_desc=?,scene_category=?,cover_asset_id=?,update_time=CURRENT_TIMESTAMP
                WHERE id=? AND tenant_id=? AND deleted=0
                """, name, description, category, cover, current.get("template_scene_id"), actor.tenant());
        if (updated != 1) throw new ServiceException(409, "模板场景不可用，基础信息未保存");
        String status = current.get("status").toString();
        insertTemplateAudit(actor, current, "METADATA_EDIT", status, status, "编辑模板基础信息");
    }

    /** 另存和编辑都按所选模板类型对应的系统字典验证分类。 */
    private void validateTemplateClassification(String type, String category) {
        if ("LIGHTING".equals(type) && category.isBlank()) return;
        if (!Set.of("INDUSTRY", "EXHIBITION","LIGHTING").contains(type)) throw bad("模板类型无效");
        String dictionary = "dim3d_template_" + type.toLowerCase(Locale.ROOT);
        if (!Boolean.TRUE.equals(dictionaries.validateDictDataList(dictionary, List.of(category)).getCheckedData()))
            throw bad("模板分类无效");
    }

    @Transactional
    public void changeTemplateStatus(String id, String status) {
        changeTemplateStatus(id, status, "operator_status_change");
    }

    @Transactional
    public void changeTemplateStatus(String id, String status, String reason) {
        if (!Set.of("ONLINE", "OFFLINE").contains(status)) throw bad("状态只能是ONLINE或OFFLINE");
        var actor = access.actor();
        var current = template(id, actor, true);
        String fromStatus = Objects.toString(current.get("status"), "");
        jdbc.update("UPDATE wx_3d_scene_template SET status=?,update_time=CURRENT_TIMESTAMP WHERE id=? AND tenant_id=? AND deleted=0", status, requireId(id), actor.tenant());
        insertTemplateAudit(actor, current, "STATUS_CHANGE", fromStatus, status, reason);
    }

    @Transactional
    public void publishTemplate(String id, int versionNo, String reason) {
        var actor = access.actor();
        var current = template(id, actor, true);
        templateVersion(current, actor, versionNo);
        int previous = current.get("published_version_no") == null ? 0 : ((Number) current.get("published_version_no")).intValue();
        jdbc.update("UPDATE wx_3d_scene_template SET status='ONLINE',previous_published_version_no=?,published_version_no=?,update_time=CURRENT_TIMESTAMP WHERE id=? AND tenant_id=? AND deleted=0",
                previous == 0 ? null : previous, versionNo, requireId(id), actor.tenant());
        insertTemplateAudit(actor, current, "PUBLISH", Integer.toString(previous), Integer.toString(versionNo), reason);
    }

    @Transactional
    public void rollbackTemplate(String id, int versionNo, String reason) {
        var actor = access.actor();
        var current = template(id, actor, true);
        templateVersion(current, actor, versionNo);
        int previous = current.get("published_version_no") == null ? 0 : ((Number) current.get("published_version_no")).intValue();
        jdbc.update("UPDATE wx_3d_scene_template SET status='ONLINE',previous_published_version_no=?,published_version_no=?,update_time=CURRENT_TIMESTAMP WHERE id=? AND tenant_id=? AND deleted=0",
                previous == 0 ? null : previous, versionNo, requireId(id), actor.tenant());
        insertTemplateAudit(actor, current, "ROLLBACK", Integer.toString(previous), Integer.toString(versionNo), reason);
    }

    private Map<String, Object> templateVersion(Map<String, Object> template, ArtResourceAccess.Actor actor, int versionNo) {
        if (versionNo < 1) throw bad("模板版本无效");
        var rows = jdbc.queryForList("SELECT * FROM wx_3d_scene_template_version WHERE tenant_id=? AND template_id=? AND version_no=? AND status='READY'",
                actor.tenant(), template.get("id"), versionNo);
        if (rows.size() != 1) throw new ServiceException(404, "模板版本不存在或不可发布");
        return rows.get(0);
    }

    @Transactional
    public void removeTemplate(String id) {
        removeTemplate(id, "operator_delete");
    }

    @Transactional
    public void removeTemplate(String id, String reason) {
        var actor = access.actor(); var row = template(id, actor, true);
        jdbc.update("UPDATE wx_3d_scene_template SET deleted=1,status='OFFLINE',update_time=CURRENT_TIMESTAMP WHERE id=? AND tenant_id=?", requireId(id), actor.tenant());
        jdbc.update("UPDATE wx_3d_scene SET deleted=1,update_time=CURRENT_TIMESTAMP WHERE id=? AND tenant_id=? AND deleted=0", row.get("template_scene_id"), actor.tenant());
        insertTemplateAudit(actor, row, "DELETE", Objects.toString(row.get("status"), ""), "OFFLINE", reason);
    }

    private void insertTemplateAudit(ArtResourceAccess.Actor actor, Map<String, Object> template, String action,
                                     String fromStatus, String toStatus, String reason) {
        jdbc.update("INSERT INTO wx_3d_scene_template_audit(id,tenant_id,template_id,template_scene_id,action,from_status,to_status,reason,operator_id) VALUES(?,?,?,?,?,?,?,?,?)",
                IdWorker.getId(), actor.tenant(), template.get("id"), template.get("template_scene_id"), action,
                fromStatus, toStatus, reason == null ? "" : reason.trim(), actor.user());
    }

    /** 校验完整三维节点集合，保留原始四包文本，不重写业务扩展字段。 */
    private static void validateNodeTree(JsonNode threeD, boolean geospatial) {
        Map<String, String> parents = new HashMap<>();
        for (String key : List.of("objects", "components")) {
            JsonNode nodes = threeD.path(key);
            if (nodes.isMissingNode()) continue;
            if (!nodes.isArray()) throw bad("三维节点集合必须为数组");
            for (JsonNode node : nodes) {
                String id = text(node, "instanceId", 4 * 1024 * 1024);
                JsonNode parent = node.get("parentInstanceId");
                JsonNode order = node.get("sortNo");
                if (order != null && (!order.isIntegralNumber() || !order.canConvertToInt() || order.intValue() < 0))
                    throw bad("节点顺序必须为非负整数");
                if (parent != null && (!parent.isTextual() || parent.textValue().isBlank() || geospatial))
                    throw bad("父实例编号无效或当前场景不支持父子关系");
                if (parents.putIfAbsent(id, parent == null ? "" : parent.textValue()) != null)
                    throw bad("重复实例编号：" + id);
            }
        }
        // 复用路径集合并缓存已校验的节点，长链仍只线性访问，不递归。
        Set<String> done = new HashSet<>();
        Set<String> path = new HashSet<>();
        for (String id : parents.keySet()) {
            path.clear();
            String cursor = id;
            while (!cursor.isEmpty() && !done.contains(cursor)) {
                if (!path.add(cursor)) throw bad("父子关系包含循环");
                String parent = parents.get(cursor);
                if (parent == null) throw bad("父实例不存在：" + cursor);
                cursor = parent;
            }
            done.addAll(path);
        }
    }

    private long insertRevision(ArtResourceAccess.Actor actor, long id, int number, int schema, List<String> packages, String request, String hash) {
        return insertRevision(actor,id,number,schema,packages,request,hash,IdWorker.getId());
    }

    /** 实例化回执已预留编号时，修订与回执必须使用同一标识。 */
    private long insertRevision(ArtResourceAccess.Actor actor,long id,int number,int schema,List<String> packages,String request,String hash,long revision) {
        SceneRevisionContent content = sceneContentDualWriteEnabled(actor.tenant())
                ? ensureSceneRevisionContent(actor.tenant(), schema, packages) : null;
        if (content == null) {
            jdbc.update("INSERT INTO wx_3d_scene_revision(id,tenant_id,scene_id,revision_no,schema_version,scene_json,three_d_json,two_d_json,dependencies_json,request_id,request_hash,create_by) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)",
                    revision, actor.tenant(), id, number, schema, packages.get(0), packages.get(1), packages.get(2), packages.get(3), request, hash, actor.user());
        } else {
            jdbc.update("INSERT INTO wx_3d_scene_revision(id,tenant_id,scene_id,revision_no,schema_version,scene_json,three_d_json,two_d_json,dependencies_json,request_id,request_hash,create_by,content_id,content_hash,content_bytes) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    revision, actor.tenant(), id, number, schema, packages.get(0), packages.get(1), packages.get(2), packages.get(3), request, hash, actor.user(),
                    content.id(), content.contentHash(), content.contentBytes());
        }
        recordSceneRequest(actor.tenant(), id, request, number, hash);
        return revision;
    }

    /**
     * 记录请求幂等的保留窗口。该表只在结构层和服务开关同时启用时访问，
     * 这样旧版本回退或尚未迁移的数据库仍沿用修订表内的原有幂等字段。
     */
    private void recordSceneRequest(long tenantId, long sceneId, String requestId, int revisionNo, String requestHash) {
        if (!sceneRetentionEnabled || requestId == null || requestId.isBlank()) return;
        if (sceneRequestRetentionDays < 1 || sceneRequestRetentionDays > 365)
            throw new ServiceException(500, "请求保留天数必须在1到365之间");
        // 场景行锁已串行化同场景写入；重复键意味着数据异常，必须连同修订回滚，不能覆盖原记录。
        jdbc.update("INSERT INTO wx_3d_scene_request(id,tenant_id,scene_id,request_id,request_hash,revision_no,expires_time) "
                        + "VALUES(?,?,?,?,?,?,TIMESTAMPADD(DAY,?,CURRENT_TIMESTAMP))",
                IdWorker.getId(), tenantId, sceneId, requestId, requestHash, revisionNo, sceneRequestRetentionDays);
    }

    /** 已记录的期限由数据库时钟判定；旧修订无记录时保留原重放行为，并由审计继续阻止清理。 */
    private void requireReplayRetention(long tenantId, long sceneId, String request, Map<String, Object> revision) {
        if (!sceneRetentionEnabled) return;
        var rows = jdbc.queryForList("SELECT request_hash,revision_no,CASE WHEN expires_time>CURRENT_TIMESTAMP THEN 1 ELSE 0 END live "
                + "FROM wx_3d_scene_request WHERE tenant_id=? AND scene_id=? AND request_id=?", tenantId, sceneId, request);
        if (rows.isEmpty()) return;
        var retained = rows.get(0);
        if (!Objects.equals(retained.get("request_hash"), revision.get("request_hash"))
                || !Objects.equals(retained.get("revision_no"), revision.get("revision_no")))
            throw new ServiceException(500, "请求保留记录与修订不一致");
        if (((Number) retained.get("live")).intValue() == 0)
            throw new ServiceException(409, "保存请求号已过期，请使用新请求号");
    }

    /** 显式保留固定修订。同键重试不续期、不换版，避免迟到请求复活已撤销书签。 */
    @Transactional
    public Map<String, Object> createBookmark(String id, JsonNode body) {
        requireSceneRetention();
        var actor = access.actor();
        int number = requiredInt(body, "revisionNo"), seconds = requiredInt(body, "expiresInSeconds");
        String type = text(body, "bookmarkType", 32), key = text(body, "bookmarkKey", 128);
        if (number < 1 || seconds < 60 || seconds > 86400 || !Set.of("EDITOR", "PREVIEW").contains(type))
            throw bad("书签修订、类型或有效期无效");
        scene(id, actor, true);
        var revisions = jdbc.queryForList("SELECT id FROM wx_3d_scene_revision WHERE tenant_id=? AND scene_id=? AND revision_no=?",
                actor.tenant(), requireId(id), number);
        if (revisions.size() != 1) throw new ServiceException(404, "场景修订不存在或当前身份不可见");
        var previous = jdbc.queryForList("SELECT *,CASE WHEN expires_time IS NULL OR expires_time>CURRENT_TIMESTAMP THEN 1 ELSE 0 END live "
                + "FROM wx_3d_scene_bookmark WHERE tenant_id=? AND bookmark_type=? AND bookmark_key=?", actor.tenant(), type, key);
        if (!previous.isEmpty()) {
            var row = previous.get(0);
            if (!Objects.equals(row.get("scene_id"), requireId(id)) || !Objects.equals(row.get("revision_no"), number)
                    || !Objects.equals(row.get("created_by"), actor.user()) || !Objects.equals(row.get("bookmark_key"), key)
                    || !"ACTIVE".equals(row.get("status")) || ((Number) row.get("live")).intValue() == 0)
                throw new ServiceException(409, "书签键已使用，请使用新书签键");
            return bookmarkResult(row);
        }
        long bookmarkId = IdWorker.getId();
        // 到期时间和创建时间均使用数据库时钟，不接受客户端提供的可信身份或绝对时刻。
        jdbc.update("INSERT INTO wx_3d_scene_bookmark(id,tenant_id,scene_id,revision_no,bookmark_type,bookmark_key,created_by,expires_time) "
                        + "VALUES(?,?,?,?,?,?,?,TIMESTAMPADD(SECOND,?,CURRENT_TIMESTAMP))",
                bookmarkId, actor.tenant(), requireId(id), number, type, key, actor.user(), seconds);
        return bookmarkResult(jdbc.queryForMap("SELECT * FROM wx_3d_scene_bookmark WHERE id=? AND tenant_id=?", bookmarkId, actor.tenant()));
    }

    /** 撤销只改状态并保留原审计。允许在场景软删除后释放自己的书签。 */
    @Transactional
    public void revokeBookmark(String id, String bookmarkId) {
        requireSceneRetention();
        var actor = access.actor();
        var scenes = jdbc.queryForList("SELECT id FROM wx_3d_scene WHERE tenant_id=? AND id=? FOR UPDATE", actor.tenant(), requireId(id));
        if (scenes.isEmpty()) throw new ServiceException(404, "场景不存在或当前身份不可见");
        var rows = jdbc.queryForList("SELECT * FROM wx_3d_scene_bookmark WHERE tenant_id=? AND scene_id=? AND id=?",
                actor.tenant(), requireId(id), requireId(bookmarkId));
        if (rows.size() != 1) throw new ServiceException(404, "书签不存在或当前身份不可见");
        if (!Objects.equals(rows.get(0).get("created_by"), actor.user())) throw new ServiceException(403, "仅创建者可撤销书签");
        jdbc.update("UPDATE wx_3d_scene_bookmark SET status='REVOKED',revoked_by=?,revoked_time=CURRENT_TIMESTAMP "
                        + "WHERE tenant_id=? AND scene_id=? AND id=? AND status='ACTIVE'",
                actor.user(), actor.tenant(), requireId(id), requireId(bookmarkId));
    }

    private void requireSceneRetention() {
        if (!sceneRetentionEnabled) throw new ServiceException(503, "场景保留引用尚未启用");
    }

    private Map<String, Object> bookmarkResult(Map<String, Object> row) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("bookmarkId", row.get("id").toString()); result.put("sceneId", row.get("scene_id").toString());
        result.put("revisionNo", row.get("revision_no")); result.put("bookmarkType", row.get("bookmark_type"));
        result.put("status", row.get("status"));
        result.put("expiresTime", row.get("expires_time") instanceof Timestamp timestamp ? timestamp.toInstant().toString() : null);
        return result;
    }

    /** 在保存事务内确保共享正文存在，并在重复正文时复用同一内容行。 */
    private SceneRevisionContent ensureSceneRevisionContent(long tenantId, int schema, List<String> packages) {
        if (packages.size() != SceneRevisionContentHasher.PACKAGE_COUNT)
            throw new IllegalArgumentException("场景修订必须包含四个正文包");
        String contentHash = SceneRevisionContentHasher.sha256(schema, packages.get(0), packages.get(1), packages.get(2), packages.get(3));
        long contentBytes = SceneRevisionContentHasher.contentBytes(packages.get(0), packages.get(1), packages.get(2), packages.get(3));
        var rows = jdbc.queryForList("SELECT id FROM wx_3d_scene_content WHERE tenant_id=? AND content_hash=? AND schema_version=?",
                tenantId, contentHash, schema);
        if (rows.isEmpty()) {
            try {
                jdbc.update("INSERT INTO wx_3d_scene_content(id,tenant_id,content_hash,schema_version,scene_json,three_d_json,two_d_json,dependencies_json,content_bytes,last_referenced_time,deleted) VALUES(?,?,?,?,?,?,?,?,?,CURRENT_TIMESTAMP,0)",
                        IdWorker.getId(), tenantId, contentHash, schema, packages.get(0), packages.get(1), packages.get(2), packages.get(3), contentBytes);
            } catch (DuplicateKeyException ignored) {
                // 并发事务可能已经插入相同租户和摘要，下面统一重新读取已提交内容行。
            }
            rows = jdbc.queryForList("SELECT id FROM wx_3d_scene_content WHERE tenant_id=? AND content_hash=? AND schema_version=?",
                    tenantId, contentHash, schema);
        }
        if (rows.size() != 1) throw new ServiceException(500, "共享正文行不完整");
        long id = ((Number) rows.get(0).get("id")).longValue();
        jdbc.update("UPDATE wx_3d_scene_content SET last_referenced_time=CURRENT_TIMESTAMP,deleted=0 WHERE id=? AND tenant_id=?", id, tenantId);
        return new SceneRevisionContent(id, contentHash, contentBytes);
    }

    private record SceneRevisionContent(long id, String contentHash, long contentBytes) {
    }

    /** 校验并按保存范围生成四包；未选中的域写入标准空结构，避免模板误带入另一域内容。 */
    private List<String> snapshotPackages(JsonNode body, String scope, String sceneType, String templateName) {
        List<String> packages = new ArrayList<>();
        List<JsonNode> parsed = new ArrayList<>();
        for (String key : PACKAGE_KEYS) {
            String raw = text(body, key, 4 * 1024 * 1024);
            try {
                JsonNode value = json.readTree(raw);
                if (value == null || !value.isObject()) throw bad("四包必须为JSON对象");
                parsed.add(value); packages.add(raw);
            } catch (java.io.IOException error) { throw bad("四包JSON格式无效"); }
        }
        if (!sceneType.equals(parsed.get(0).path("sceneType").asText()) ||
                !"present".equals(parsed.get(0).path("domainSlots").path("twoD").asText()) ||
                !"present".equals(parsed.get(0).path("domainSlots").path("threeD").asText())) throw bad("场景类型或四包域声明无效");
        ((ObjectNode) parsed.get(0)).put("name", templateName);
        packages.set(0, parsed.get(0).toString());
        normalizePackages(packages, parsed);
        validateNodeTree(parsed.get(1), "gis".equals(sceneType));
        validateTemplateScope(parsed.get(1), parsed.get(2), parsed.get(3), scope);
        SceneFourPackageRules.validate(parsed.get(0), parsed.get(1), parsed.get(2), parsed.get(3), true);
        if ("twoD".equals(scope)) packages.set(1, emptyThreeD(sceneType));
        if ("threeD".equals(scope)) packages.set(2, emptyTwoD());
        return packages;
    }

    /** 规范化旧文件的溢出绑定及失效资源归属，普通四包仍保留调用端原文。 */
    private static void normalizePackages(List<String> packages, List<JsonNode> parsed) {
        var dependencies = (ObjectNode) parsed.get(3);
        var scene = (ObjectNode) parsed.get(0);
        boolean normalizedGlobals = SceneFourPackageRules.normalizeSceneGlobals(scene, dependencies);
        boolean merged = SceneFourPackageRules.mergeBindingOverflow(scene, dependencies);
        boolean pruned = SceneFourPackageRules.removeDanglingResourceOwners(parsed.get(1), parsed.get(2), dependencies);
        if (normalizedGlobals || merged) packages.set(0, scene.toString());
        if (normalizedGlobals || merged || pruned) packages.set(3, dependencies.toString());
    }

    /** 单域模板只接收已裁剪的四包，防止被排除的域或依赖随快照进入目录。 */
    private void validateTemplateScope(JsonNode threeD, JsonNode twoD, JsonNode dependencies, String scope) {
        if ("all".equals(scope)) return;
        if ("twoD".equals(scope)) {
            ObjectNode empty = json.createObjectNode();
            empty.putObject("baseConfig");
            for (String key : List.of("objects", "components", "layers", "cameraPaths")) empty.putArray(key);
            ObjectNode streaming = empty.putObject("streaming");
            for (String key : List.of("groups", "chunks", "chunkTargets")) streaming.putArray(key);
            if (!empty.equals(threeD)) throw bad("仅二维模板的三维包必须为空");
        } else {
            ObjectNode empty = json.createObjectNode();
            empty.putObject("canvas"); empty.putArray("components"); empty.putArray("layerTree");
            if (!empty.equals(twoD)) throw bad("仅三维模板的二维包必须为空");
        }
        for (String key : List.of("resources", "dataBindings", "behaviors", "deviceBindings")) {
            JsonNode entries = dependencies.path(key);
            if (!entries.isArray()) throw bad("模板依赖集合必须为数组");
            for (JsonNode entry : entries) {
                if (!entry.isObject()) throw bad("模板依赖必须为对象");
                if ("resources".equals(key)) {
                    JsonNode owners = entry.path("owners");
                    if (!owners.isMissingNode() && !owners.isArray()) throw bad("资源依赖归属必须为数组");
                    for (JsonNode owner : owners) requireTemplateOwner(owner, scope);
                } else {
                    requireTemplateOwner(entry.path("owner"), scope);
                }
            }
        }
    }

    private static void requireTemplateOwner(JsonNode owner, String scope) {
        if (!scope.equals(owner.path("domain").asText())) throw bad("模板依赖归属超出保存范围");
    }

    /** 普通新增和纯二维模板实例化使用同一组场景坐标默认值。 */
    private ObjectNode defaultSceneCoordinates(String sceneType) {
        ObjectNode coordinates = json.createObjectNode();
        if ("gis".equals(sceneType)) {
            return coordinates.put("kind", "wgs84").put("terrainEnabled", false)
                    .put("defaultLongitude", 104.0668).put("defaultLatitude", 30.5728).put("defaultHeight", 0);
        }
        return coordinates.put("kind", "local").put("unit", "meter").put("upAxis", "Y").put("gridEnabled", true);
    }

    private String emptyThreeD(String sceneType) {
        ObjectNode threeD = json.createObjectNode();
        ObjectNode base = threeD.putObject("baseConfig");
        base.putObject("coordinateSystem").put("kind", "gis".equals(sceneType) ? "wgs84" : "local");
        base.putArray("gisLayers"); base.putObject("scene"); base.putObject("camera"); base.putObject("weather"); base.putObject("settings");
        for (String key : List.of("objects", "components", "layers", "cameraPaths")) threeD.putArray(key);
        ObjectNode streaming = threeD.putObject("streaming");
        for (String key : List.of("groups", "chunks", "chunkTargets")) streaming.putArray(key);
        return threeD.toString();
    }

    private String emptyTwoD() {
        ObjectNode twoD = json.createObjectNode(); twoD.putObject("canvas"); twoD.putArray("components"); twoD.putArray("layerTree");
        return twoD.toString();
    }

    /** 复制四包并重建内部引用。只有纯二维模板实例化会传入目标类型，以初始化空三维包的坐标系。 */
    private List<String> instantiatePackages(Map<String, Object> sourceRevision, String sourceSceneId,
            String templateSceneId, String sceneId, String name, String twoDTargetType) {
        try {
            ObjectNode scene = (ObjectNode) json.readTree(sourceRevision.get("scene_json").toString());
            ObjectNode threeD = (ObjectNode) json.readTree(sourceRevision.get("three_d_json").toString());
            ObjectNode twoD = (ObjectNode) json.readTree(sourceRevision.get("two_d_json").toString());
            ObjectNode dependencies = (ObjectNode) json.readTree(sourceRevision.get("dependencies_json").toString());
            // 同版旧模板在实例化副本内恢复历史绑定，模板修订内容继续保持不可变。
            SceneFourPackageRules.normalizeSceneGlobals(scene, dependencies);
            SceneFourPackageRules.mergeBindingOverflow(scene, dependencies);
            SceneFourPackageRules.removeDanglingResourceOwners(threeD, twoD, dependencies);
            scene.put("name", name);
            if (twoDTargetType != null) {
                scene.put("sceneType", twoDTargetType);
                threeD.withObjectProperty("baseConfig").set("coordinateSystem", defaultSceneCoordinates(twoDTargetType));
            }
            Map<String, String> references = new LinkedHashMap<>();
            collectReferenceIds(threeD.path("objects"), "instanceId", references);
            collectReferenceIds(threeD.path("components"), "instanceId", references);
            collectReferenceIds(threeD.path("layers"), "id", references);
            collectReferenceIds(threeD.path("layers"), "layerKey", references);
            collectReferenceIds(twoD.path("components"), "instanceId", references);
            JsonNode streaming = threeD.path("streaming");
            collectReferenceIds(streaming.path("chunks"), "id", references);
            collectReferenceIds(streaming.path("groups"), "id", references);
            // 自动组标识属于播放器识别的协议常量，其他分组编号都随实例化替换。
            references.remove("editor-auto-near-camera-group");
            // 二维结构树保存分组编号和成员字符串，不能只处理 components 中的实例编号。
            var layerNodes = new ArrayDeque<JsonNode>();
            twoD.path("layerTree").forEach(layerNodes::add);
            while (!layerNodes.isEmpty()) {
                JsonNode layer = layerNodes.removeFirst();
                String id = layer.path("id").asText();
                if (!id.isBlank()) references.computeIfAbsent(id, ignored -> Long.toString(IdWorker.getId()));
                for (JsonNode child : layer.path("children")) if (child.isObject()) layerNodes.addLast(child);
            }
            remapReferences(scene, references, sourceSceneId, templateSceneId, sceneId);
            remapReferences(threeD, references, sourceSceneId, templateSceneId, sceneId);
            remapReferences(twoD, references, sourceSceneId, templateSceneId, sceneId);
            remapReferences(dependencies, references, sourceSceneId, templateSceneId, sceneId);
            // 普通 id 只在明确的场景身份位置更新，避免误改同值的资源编号、接口编号或自定义字段。
            for (JsonNode layer : threeD.path("layers")) remapIdentity(layer, references);
            for (JsonNode component : twoD.path("components"))
                remapIdentity(component.path("contentJson").path("widget"), references);
            remapWidgetLayerTree(twoD.path("layerTree"), references);
            for (JsonNode group : streaming.path("groups")) remapIdentity(group, references);
            for (JsonNode chunk : streaming.path("chunks")) {
                // 旧模板可能缺少仅由运行索引使用的区块编号。只在实例化副本补齐。
                if (chunk instanceof ObjectNode entry) {
                    if (entry.path("id").asText().isBlank()) entry.put("id", Long.toString(IdWorker.getId()));
                    else remapIdentity(entry, references);
                    entry.put("sceneId", sceneId);
                }
            }
            remapConfigurationIds(scene, dependencies, twoD);
            validateNodeTree(threeD, "gis".equals(scene.path("sceneType").asText()));
            SceneFourPackageRules.validate(scene, threeD, twoD, dependencies, true);
            try {
                SceneRevisionDerivedIndex.build(1, sceneId, 1, "0".repeat(64), threeD);
            } catch (IllegalArgumentException error) {
                throw bad(error.getMessage());
            }
            return List.of(scene.toString(), threeD.toString(), twoD.toString(), dependencies.toString());
        } catch (java.io.IOException error) {
            throw new ServiceException(500, "来源场景四包无法解析");
        }
    }

    /** 使用独立编号空间处理配置，避免把同文值的资源编号或自定义字段误当成配置身份。 */
    private void remapConfigurationIds(ObjectNode scene, ObjectNode dependencies, ObjectNode twoD) {
        Map<String, String> requests = new HashMap<>();
        for (JsonNode value : scene.path("publicRequests")) {
            if (!(value instanceof ObjectNode definition)) continue;
            String old = definition.path("publicRequestKey").asText(
                    definition.path("requestKey").asText(definition.path("id").asText()));
            if (old.isBlank()) continue;
            String next = requests.computeIfAbsent(old, ignored -> Long.toString(IdWorker.getId()));
            definition.put("publicRequestKey", next);
            if (definition.has("id")) definition.put("id", next);
            if (definition.has("requestKey")) definition.put("requestKey", next);
            if (definition.path("requestConfig") instanceof ObjectNode config && config.has("id")) config.put("id", next);
        }
        remapPublicRequestReferences(dependencies, requests);
        remapPublicRequestReferences(scene.path("sceneActions"), requests);
        remapPublicRequestReferences(twoD, requests);
        Map<String, Map<String, String>> bindingIds = new HashMap<>();
        for (JsonNode value : dependencies.path("dataBindings")) {
            if (value instanceof ObjectNode binding) {
                String old = binding.path("bindingKey").asText();
                String instance = binding.path("owner").path("instanceId").asText();
                if (old.isBlank() || instance.isBlank()) continue;
                JsonNode request = binding.path("contentJson").path("requestSnapshot");
                remapConfigIdentity(binding, "bindingKey", request);
                Map<String, String> owner = bindingIds.computeIfAbsent(instance, ignored -> new HashMap<>());
                owner.put(old, binding.path("bindingKey").asText());
            }
        }
        for (JsonNode value : dependencies.path("deviceBindings")) {
            if (value instanceof ObjectNode binding) remapConfigIdentity(binding, "bindingKey", binding.path("contentJson").path("legacyConfig"));
        }
        for (JsonNode value : dependencies.path("behaviors")) {
            if (!(value instanceof ObjectNode behavior)) continue;
            JsonNode legacy = behavior.path("contentJson").path("legacyConfig");
            remapConfigIdentity(behavior, "behaviorKey", legacy);
            remapConditionGroups(behavior.path("conditionGroups"), legacy);
            String instance = behavior.path("owner").path("instanceId").asText();
            remapActionParameters(behavior, instance, bindingIds, requests);
        }
        for (JsonNode value : scene.path("sceneActions")) {
            if (!(value instanceof ObjectNode action)) continue;
            remapConfigIdentity(action, "actionKey", action.path("config"));
            remapActionParameters(action, "", bindingIds, requests);
        }
        // 页框子菜单的动作存放在组件配置，正式和旧镜像都要与相同请求编号和归属同步。
        for (JsonNode value : twoD.path("components")) {
            String instance = value.path("instanceId").asText();
            remapActionParameters(value, instance, bindingIds, requests);
        }
    }

    private void remapActionParameters(JsonNode node, String owner, Map<String, Map<String, String>> bindings,
                                       Map<String, String> publicRequests) {
        if (node instanceof ObjectNode object) {
            JsonNode widgetMappings = object.path("widgetParameterMappings");
            JsonNode modelMappings = object.path("modelParameterMappings");
            if (widgetMappings.isArray() || modelMappings.isArray()) {
                String source = object.path("parameterSource").path("id").asText(owner);
                String widget = object.path("actionTargetWidgetIds").path(0).asText(owner);
                String model = object.path("actionTargetUuid").asText(owner);
                remapParameterList(widgetMappings, bindings.getOrDefault(source, Map.of()),
                        bindings.getOrDefault(widget, Map.of()), publicRequests);
                remapParameterList(modelMappings, bindings.getOrDefault(source, Map.of()),
                        bindings.getOrDefault(model, Map.of()), publicRequests);
                return;
            }
        }
        for (JsonNode child : node) remapActionParameters(child, owner, bindings, publicRequests);
    }

    private void remapParameterList(JsonNode mappings, Map<String, String> source, Map<String, String> target,
                                    Map<String, String> publicRequests) {
        for (JsonNode node : mappings) {
            if (!(node instanceof ObjectNode mapping)) continue;
            String nextSource = source.get(mapping.path("sourceRequestId").asText());
            if (nextSource != null) mapping.put("sourceRequestId", nextSource);
            String raw = mapping.path("targetProperty").asText();
            if (!raw.startsWith("[")) continue;
            // 可配置组件属性也是字符串，仅转换请求参数使用的三段/四段编码。
            try {
                var parsed = json.readTree(raw);
                if (!(parsed instanceof ArrayNode reference) || reference.size() < 3 || reference.size() > 4
                        || !reference.path(0).isTextual() || !reference.path(1).isTextual() || !reference.path(2).isArray())
                    continue;
                String nextTarget = target.get(reference.path(0).asText());
                if (nextTarget != null) reference.set(0, json.getNodeFactory().textNode(nextTarget));
                String publicRequest = publicRequests.get(reference.path(3).asText());
                if (publicRequest != null) reference.set(3, json.getNodeFactory().textNode(publicRequest));
                mapping.put("targetProperty", reference.toString());
            } catch (java.io.IOException ignored) {
                // 保留旧版手填文本，其合法性继续由原参数执行入口判断。
            }
        }
    }

    private static void remapConfigIdentity(ObjectNode value, String field, JsonNode legacy) {
        if (!value.path(field).isTextual()) return;
        String next = Long.toString(IdWorker.getId());
        value.put(field, next);
        if (legacy instanceof ObjectNode config && config.has("id")) config.put("id", next);
    }

    private static void remapConditionGroups(JsonNode groups, JsonNode legacy) {
        Map<String, String> remapped = new HashMap<>();
        for (JsonNode value : groups) {
            if (!(value instanceof ObjectNode group)) continue;
            rememberConfigIdentity(group, "conditionGroupKey", remapped);
            for (JsonNode item : group.path("conditions")) {
                if (item instanceof ObjectNode condition) {
                    rememberConfigIdentity(condition, "conditionKey", remapped);
                    applyConfigIdentity(condition.path("contentJson"), remapped);
                }
            }
            for (JsonNode item : group.path("actions")) {
                if (item instanceof ObjectNode action) {
                    rememberConfigIdentity(action, "actionKey", remapped);
                    applyConfigIdentity(action.path("config"), remapped);
                }
            }
        }
        // 旧规则树用于重新编辑，和结构化视图必须保有同一组标识。
        for (JsonNode group : legacy.path("conditionGroupList")) {
            applyConfigIdentity(group, remapped);
            for (JsonNode block : group.path("conditionBlokList")) {
                applyConfigIdentity(block, remapped);
                for (JsonNode condition : block.path("conditionList")) applyConfigIdentity(condition, remapped);
                for (JsonNode action : block.path("actionList")) applyConfigIdentity(action, remapped);
            }
        }
    }

    private static void rememberConfigIdentity(ObjectNode object, String field, Map<String, String> mapping) {
        String old = object.path(field).asText();
        if (!old.isBlank()) object.put(field, mapping.computeIfAbsent(old, ignored -> Long.toString(IdWorker.getId())));
    }

    private static void applyConfigIdentity(JsonNode node, Map<String, String> mapping) {
        if (!(node instanceof ObjectNode object)) return;
        String previous = object.path("id").asText();
        if (!previous.isBlank()) object.put("id", mapping.computeIfAbsent(previous, ignored -> Long.toString(IdWorker.getId())));
    }

    private static void remapPublicRequestReferences(JsonNode node, Map<String, String> requests) {
        if (node instanceof ObjectNode object) {
            for (String field : List.of("publicRequestId", "publicRequestKey")) {
                String next = requests.get(object.path(field).asText());
                if (next != null) object.put(field, next);
            }
        }
        for (JsonNode child : node) remapPublicRequestReferences(child, requests);
    }

    private void collectReferenceIds(JsonNode values, String key, Map<String, String> references) {
        if (!values.isArray()) return;
        for (JsonNode value : values) {
            String source = value.path(key).asText();
            if (!source.isBlank()) references.computeIfAbsent(source, ignored -> Long.toString(IdWorker.getId()));
        }
    }

    private void remapIdentity(JsonNode node, Map<String, String> references) {
        String mapped = references.get(node.path("id").asText());
        if (mapped != null && node.isObject()) ((ObjectNode) node).put("id", mapped);
    }

    /** 分组 children 可同时包含成员字符串和嵌套分组，用队列处理以避免深树递归。 */
    private void remapWidgetLayerTree(JsonNode tree, Map<String, String> references) {
        var pending = new ArrayDeque<JsonNode>();
        tree.forEach(pending::add);
        while (!pending.isEmpty()) {
            JsonNode layer = pending.removeFirst();
            remapIdentity(layer, references);
            JsonNode children = layer.path("children");
            remapReferenceArray(children, references);
            for (JsonNode child : children) if (child.isObject()) pending.addLast(child);
        }
    }

    private void remapReferenceArray(JsonNode node, Map<String, String> references) {
        if (!(node instanceof ArrayNode values)) return;
        for (int index = 0; index < values.size(); index++) {
            JsonNode value = values.get(index);
            String mapped = value.isTextual() ? references.get(value.asText()) : null;
            if (mapped != null) values.set(index, json.getNodeFactory().textNode(mapped));
        }
    }

    private void remapReferences(JsonNode node, Map<String, String> references, String sourceSceneId, String templateSceneId, String sceneId) {
        if (node.isArray()) {
            for (JsonNode child : node) remapReferences(child, references, sourceSceneId, templateSceneId, sceneId);
            return;
        }
        if (!node.isObject()) return;
        JsonNode source = node.path("parameterSource");
        if (source instanceof ObjectNode reference && ("widget".equals(source.path("kind").asText())
                || "object".equals(source.path("kind").asText()))) remapIdentity(reference, references);
        node.fields().forEachRemaining(entry -> {
            JsonNode value = entry.getValue();
            if (value.isTextual()) {
                String text = value.asText();
                String mapped = references.get(text);
                if (mapped != null && TEMPLATE_REFERENCE_FIELDS.contains(entry.getKey()))
                    ((ObjectNode) node).put(entry.getKey(), mapped);
                else if ((sourceSceneId.equals(text) || templateSceneId.equals(text)) && "sceneId".equals(entry.getKey())) ((ObjectNode) node).put(entry.getKey(), sceneId);
            } else {
                if (TEMPLATE_REFERENCE_ARRAYS.contains(entry.getKey())) remapReferenceArray(value, references);
                remapReferences(value, references, sourceSceneId, templateSceneId, sceneId);
            }
        });
    }

    private Map<String, Object> templateResult(Map<String, Object> row) {
        return templateReceipt(row.get("id").toString(), row.get("template_scene_id").toString(), row.get("scene_type"), row.get("save_scope"));
    }

    private Map<String, Object> instanceReceipt(Object sceneId, String templateSceneId, String sceneType, Object revision, Object version) {
        return Map.of("sceneId", sceneId.toString(), "templateSceneId", templateSceneId, "sceneKind", "INSTANCE",
                "sceneType", sceneType, "revisionId", revision.toString(), "revisionNo", 1, "templateVersionNo", version);
    }

    /** 将数据库四包或回执解析成对象，拒绝缺失或损坏的记录。 */
    private ObjectNode parsePackage(String value) {
        try { return (ObjectNode)json.readTree(value); }
        catch (Exception e) { throw bad("场景包或回执格式错误"); }
    }

    private Map<String, Object> templateReceipt(String id, String sceneId, Object sceneType, Object scope) {
        return Map.of("templateId", id, "templateSceneId", sceneId, "sceneId", sceneId,
                "sceneKind", "TEMPLATE", "sceneType", sceneType, "saveScope", scope);
    }

    /** 一次批量读取当前发布的回执，避免逐行读取场景正文或错用未上线的编辑版本。 */
    private void addPublishedProfiles(List<Map<String,Object>> summaries,long owner) {
        var targets=new HashMap<String,Map<String,Object>>();
        for (var row:summaries) {
            if (!"ART_BAKED".equals(row.get("sourceType"))) continue;
            row.put("lightingGisVerified",false);
            row.put("lightingGeoHeadingDegrees",List.of());
            if (row.get("publishedVersionNo")!=null)
                targets.put(row.get("templateId")+":"+row.get("publishedVersionNo"),row);
        }
        if (targets.isEmpty()) return;
        var ids=targets.values().stream().map(row->Long.valueOf(row.get("templateId").toString())).toList();
        var receipts=new org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate(jdbc).queryForList("""
                SELECT v.template_id,v.version_no,o.receipt_json FROM wx_3d_scene_template_version v
                JOIN wx_3d_lighting_operation o ON o.tenant_id=v.tenant_id AND o.operation_id=v.operation_id
                JOIN wx_3d_scene_template t ON t.tenant_id=v.tenant_id AND t.id=v.template_id AND t.published_version_no=v.version_no
                WHERE v.tenant_id=:owner AND v.template_id IN (:ids) AND v.status='READY'
                """,Map.of("owner",owner,"ids",ids));
        for (var receipt:receipts) {
            var row=targets.get(receipt.get("template_id")+":"+receipt.get("version_no"));
            if (row!=null) addProfile(row,parsePackage(receipt.get("receipt_json").toString()).path("platformManifests"));
        }
    }

    private void addProfile(Map<String,Object> row,JsonNode manifests) {
        var profile=lightingProfiles.declared(manifests);
        row.put("lightingPlatforms",LightingProfiles.platforms(manifests));
        row.put("lightingProfile",profile);
        row.put("lightingGisVerified",profile.geoHeadingDegrees().contains(0));
        row.put("lightingGeoHeadingDegrees",profile.geoHeadingDegrees());
    }

    private Map<String, Object> templateSummary(Map<String, Object> row) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", row.get("id").toString()); out.put("templateId", row.get("id").toString()); out.put("templateSceneId", row.get("template_scene_id").toString());
        // 运营目录及有权读取详情的租户保留来源身份，公共模板摘要不投影来源草稿编号。
        if (row.get("source_scene_id") != null) out.put("sourceSceneId", row.get("source_scene_id").toString());
        out.put("templateName", row.get("template_name"));
        out.put("templateDesc", row.get("template_desc"));
        out.put("sourceType",row.get("source_type"));
        out.put("templateType","LIGHTING".equals(row.get("template_type")) ? "dim3d_template_lighting" : row.get("template_type"));
        out.put("sceneType", row.get("scene_type")); out.put("category", row.get("category"));
        out.put("resourceBelong", row.get("resource_belong")); out.put("saveScope", row.get("save_scope"));
        out.put("coverAssetId", row.get("cover_asset_id")); out.put("status", row.get("status"));
        out.put("currentVersionNo", row.get("current_version_no")); out.put("publishedVersionNo", row.get("published_version_no"));
        out.put("previousPublishedVersionNo", row.get("previous_published_version_no"));
        out.put("updateTime", row.get("update_time") == null ? null : row.get("update_time").toString());
        return out;
    }

    private Map<String, Object> combinedTemplateSummary(Map<String, Object> row) {
        Map<String, Object> out = new LinkedHashMap<>();
        String id = row.get("id").toString(); out.put("id", id); out.put("templateId", id);
        out.put("templateName", row.get("template_name")); out.put("templateDesc", row.get("template_desc"));
        out.put("sourceType", row.get("source_type"));
        out.put("templateType", "LIGHTING".equals(row.get("template_type")) ? "dim3d_template_lighting" : row.get("template_type")); out.put("category", row.get("category"));
        out.put("resourceBelong", row.get("resource_belong")); out.put("coverImageId", row.get("cover_image_id"));
        out.put("templateFileId", Objects.toString(row.get("template_file_id"), null)); out.put("status", row.get("status"));
        out.put("templateSceneId", Objects.toString(row.get("template_scene_id"), null)); out.put("recordKind", row.get("record_kind"));
        if ("SNAPSHOT".equals(row.get("record_kind"))) {
            out.put("currentVersionNo", row.get("current_version_no"));
            out.put("publishedVersionNo", row.get("published_version_no"));
            out.put("sceneType", row.get("scene_type"));
            out.put("saveScope", row.get("save_scope"));
        }
        out.put("updateTime", row.get("update_time") == null ? null : row.get("update_time").toString());
        return out;
    }

    private Map<String, Object> template(String id, ArtResourceAccess.Actor actor, boolean lock) {
        var rows = jdbc.queryForList("SELECT * FROM wx_3d_scene_template WHERE id=? AND tenant_id=? AND deleted=0" + (lock ? " FOR UPDATE" : ""), requireId(id), actor.tenant());
        if (rows.isEmpty()) throw new ServiceException(404, "模板不存在或当前身份不可见");
        return rows.get(0);
    }

    private Map<String, Object> templateBySceneId(String sceneId, ArtResourceAccess.Actor actor, boolean lock) {
        var rows = jdbc.queryForList("SELECT * FROM wx_3d_scene_template WHERE template_scene_id=? AND tenant_id=? AND deleted=0" + (lock ? " FOR UPDATE" : ""), requireId(sceneId), actor.tenant());
        if (rows.isEmpty()) throw new ServiceException(404, "模板不存在或当前身份不可见");
        return rows.get(0);
    }

    /** 两类目录统一将现有网页字典编码转换为数据库及接口使用的模板类型。 */
    static String normalizeTemplateType(String type) {
        if (type == null || type.isBlank()) return type;
        String value = type.trim();
        return value.startsWith("dim3d_template_") ? value.substring("dim3d_template_".length()).toUpperCase(Locale.ROOT) : value;
    }

    private Map<String, Object> scene(String id, ArtResourceAccess.Actor actor, boolean lock) {
        String projection = lock ? "*" : "*, CASE WHEN " + TEMPLATE_SCENE + " THEN 'TEMPLATE' ELSE 'INSTANCE' END scene_kind";
        String guard = lock ? " AND NOT " + TEMPLATE_SCENE + " FOR UPDATE" : "";
        var rows = jdbc.queryForList("SELECT " + projection + " FROM wx_3d_scene WHERE id=? AND tenant_id=? AND deleted=0" + guard, requireId(id), actor.tenant());
        if (rows.isEmpty()) throw new ServiceException(404, "场景不存在或当前身份不可见");
        return rows.get(0);
    }

    private Map<String, Object> summary(Map<String, Object> row) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("sceneId", row.get("id").toString()); out.put("tenantId", row.get("tenant_id").toString()); out.put("name", row.get("name"));
        out.put("sceneDesc", row.get("scene_desc")); out.put("sceneCategory", row.get("scene_category")); out.put("sceneType", row.get("scene_type"));
        out.put("ownerType", access.isPlatformTenant(((Number) row.get("tenant_id")).longValue()) ? "PLATFORM" : "TENANT");
        out.put("coverAssetId", row.get("cover_asset_id")); out.put("sceneKind", row.get("scene_kind")); out.put("saveScope", row.get("save_scope"));
        out.put("revisionNo", row.get("current_revision")); out.put("createBy", Objects.toString(row.get("create_by"), null));
        out.put("createTime", Objects.toString(row.get("create_time"), null)); out.put("updateTime", Objects.toString(row.get("update_time"), null));
        out.put("publishStatus", row.get("publication_id") == null ? 0 : 1);
        out.put("publishedPublicationId", row.get("publication_id"));
        return out;
    }

    private Map<String, Object> revision(ArtResourceAccess.Actor actor, Map<String, Object> row) {
        Map<String, Object> source = revisionRowWithContent(actor, row);
        Object sceneId = source.get("scene_id");
        if (sceneId == null) {
            log.warn("场景修订行缺少scene_id：keys={}", source.keySet());
            throw new ServiceException(500, "场景修订身份不完整");
        }
        Map<String, Object> out = new LinkedHashMap<>(bookmark(sceneId.toString(), source));
        out.put("schemaVersion", source.get("schema_version"));
        out.put("sceneJson", source.get("scene_json")); out.put("threeDJson", source.get("three_d_json")); out.put("twoDJson", source.get("two_d_json")); out.put("dependenciesJson", source.get("dependencies_json"));
        return out;
    }

    /** 兼容期优先读取共享正文，校验失败时回退修订行内四包并记录诊断。 */
    private Map<String, Object> revisionRowWithContent(ArtResourceAccess.Actor actor, Map<String, Object> row) {
        Map<String, Object> normalizedRow = normalizeRevisionRow(row);
        if (!sceneContentDualWriteEnabled(actor.tenant()) || normalizedRow.get("content_id") == null) return normalizedRow;
        try {
            long contentId = ((Number) normalizedRow.get("content_id")).longValue();
            var contents = jdbc.queryForList("SELECT tenant_id,schema_version,scene_json,three_d_json,two_d_json,dependencies_json,content_hash,content_bytes FROM wx_3d_scene_content WHERE id=? AND tenant_id=? AND deleted=0",
                    contentId, actor.tenant());
            if (contents.size() != 1) return revisionFallback(row, "共享正文不存在");
            var content = contents.get(0);
            int schema = ((Number) content.get("schema_version")).intValue();
            String sceneJson = Objects.toString(content.get("scene_json"), "");
            String threeDJson = Objects.toString(content.get("three_d_json"), "");
            String twoDJson = Objects.toString(content.get("two_d_json"), "");
            String dependenciesJson = Objects.toString(content.get("dependencies_json"), "");
            String calculatedHash = SceneRevisionContentHasher.sha256(schema, sceneJson, threeDJson, twoDJson, dependenciesJson);
            long calculatedBytes = SceneRevisionContentHasher.contentBytes(sceneJson, threeDJson, twoDJson, dependenciesJson);
            if (!Objects.equals(normalizedRow.get("schema_version"), content.get("schema_version"))
                    || !Objects.equals(normalizedRow.get("content_hash"), content.get("content_hash"))
                    || !Objects.equals(normalizedRow.get("content_hash"), calculatedHash)
                    || !Objects.equals(normalizedRow.get("content_bytes"), content.get("content_bytes"))
                    || !Objects.equals(content.get("content_bytes"), calculatedBytes))
                return revisionFallback(normalizedRow, "共享正文摘要或结构版本不匹配");
            Map<String, Object> source = new LinkedHashMap<>(normalizedRow);
            source.put("schema_version", schema);
            source.put("scene_json", sceneJson); source.put("three_d_json", threeDJson);
            source.put("two_d_json", twoDJson); source.put("dependencies_json", dependenciesJson);
            return source;
        } catch (RuntimeException error) {
            log.warn("场景修订共享正文读取异常，回退旧四包：tenantId={},sceneId={},revisionNo={}", actor.tenant(), row.get("scene_id"), row.get("revision_no"), error);
            return normalizedRow;
        }
    }

    /** 全局开关开启后可用租户白名单逐步放量，空白名单表示兼容原有全量开启语义。 */
    private boolean sceneContentDualWriteEnabled(long tenantId) {
        if (!sceneContentDualWriteEnabled) return false;
        if (sceneContentDualWriteTenants == null || sceneContentDualWriteTenants.isBlank()) return true;
        return Arrays.stream(sceneContentDualWriteTenants.split(","))
                .map(String::trim)
                .filter(value -> !value.isEmpty())
                .anyMatch(value -> value.equals(Long.toString(tenantId)));
    }

    /** 不同数据库驱动对新增列返回大小写不同，兼容读路径统一使用小写列名。 */
    private static Map<String, Object> normalizeRevisionRow(Map<String, Object> row) {
        if (row.keySet().stream().noneMatch(key -> key.equals(key.toUpperCase(Locale.ROOT)))) return row;
        Map<String, Object> normalized = new LinkedHashMap<>();
        row.forEach((key, value) -> normalized.put(key.toLowerCase(Locale.ROOT), value));
        return normalized;
    }

    private Map<String, Object> revisionFallback(Map<String, Object> row, String reason) {
        log.warn("场景修订共享正文回退旧四包：reason={},sceneId={},revisionNo={}", reason, row.get("scene_id"), row.get("revision_no"));
        return row;
    }

    private List<String> revisionPackages(ArtResourceAccess.Actor actor, Map<String, Object> row) {
        Map<String, Object> source = revisionRowWithContent(actor, row);
        return List.of(Objects.toString(source.get("scene_json"), ""), Objects.toString(source.get("three_d_json"), ""),
                Objects.toString(source.get("two_d_json"), ""), Objects.toString(source.get("dependencies_json"), ""));
    }

    private Map<String, Object> bookmark(String id, Map<String, Object> row) {
        return Map.of("sceneId", id, "revisionId", row.get("id").toString(), "revisionNo", row.get("revision_no"), "lockVersion", row.get("revision_no"), "conflict", false, "savedTime", row.get("create_time").toString());
    }

    private static boolean liveLock(Map<String, Object> row) { return row.get("lock_expire") instanceof Timestamp time && time.toInstant().isAfter(Instant.now()); }
    private static void requireLock(Map<String, Object> row, ArtResourceAccess.Actor actor, String token) {
        if (!liveLock(row) || !Objects.equals(row.get("lock_user"), actor.user()) || !token.equals(row.get("lock_token"))) throw new ServiceException(409, "编辑锁已失效，请重新打开场景");
    }
    private static void requireClient(String value) { if (value == null || value.isBlank() || value.length() > 128) throw bad("编辑页签标识无效"); }
    private static long requireId(String value) {
        try { long id = Long.parseLong(value); if (id < 1 || !Long.toString(id).equals(value)) throw bad("场景编号无效"); return id; }
        catch (NumberFormatException error) { throw bad("场景编号无效"); }
    }
    private static String text(JsonNode body, String key, int maximum) {
        JsonNode value = body == null ? null : body.get(key);
        if (value == null || !value.isTextual() || value.asText().isBlank() || value.asText().length() > maximum) throw bad(key + "格式无效");
        return value.asText();
    }
    private static String optional(JsonNode body, String key, int maximum) { return body.hasNonNull(key) && !body.path(key).asText().isBlank() ? text(body, key, maximum) : ""; }
    private static int requiredInt(JsonNode body, String key) {
        JsonNode value = body == null ? null : body.get(key);
        if (value == null || (!value.isIntegralNumber() && !value.isTextual())) throw bad(key + "格式无效");
        try { return Integer.parseInt(value.asText()); }
        catch (NumberFormatException error) { throw bad(key + "格式无效"); }
    }
    private static ServiceException bad(String message) { return new ServiceException(400, message); }
    private static String digest(String value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))); }
        catch (java.security.NoSuchAlgorithmException error) { throw new IllegalStateException(error); }
    }
}
