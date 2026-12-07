package cn.iocoder.wx.module.dimensions.service;

import cn.iocoder.wx.framework.common.exception.ServiceException;
import cn.iocoder.wx.framework.common.pojo.CommonResult;
import cn.iocoder.wx.framework.web.core.handler.GlobalExceptionHandler;
import cn.iocoder.wx.module.dimensions.controller.admin.Dim3dSceneTemplateController;
import cn.iocoder.wx.module.system.api.dict.DictDataApi;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.List;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;

/** 真实SQL与事务代理检查并发保存、租约和身份边界，不依赖服务器测试账号。 */
class Dim3dSceneServiceTest {
    private Dim3dSceneService service;
    private ArtResourceAccess access;
    private DictDataApi dictionaries;
    private JdbcTemplate jdbc;
    private final ObjectMapper json = new ObjectMapper();

    @BeforeEach void setup() throws Exception {
        var data = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        jdbc = new JdbcTemplate(data);
        // 历史迁移保留原名，测试数据库直接构建改名后的表结构。
        String schema = Files.readString(Path.of("../deploy/test148/migrations/scene01/001-scene.up.sql"))
                .replace("wx_dim3d_", "wx_3d_")
                .replace("ENGINE=InnoDB DEFAULT CHARSET=utf8mb4", "");
        for (String sql : schema.split(";")) if (!sql.isBlank()) jdbc.execute(sql);
        String publications = Files.readString(Path.of("../deploy/test148/migrations/data09/001-scene-publication.up.sql"))
                .replace("ENGINE=InnoDB DEFAULT CHARSET=utf8mb4", "");
        jdbc.execute(publications);
        String templateSchema = Files.readString(Path.of("../deploy/test148/migrations/tpl01/001-scene-template.up.sql"))
                .replace("ENGINE=InnoDB DEFAULT CHARSET=utf8mb4", "");
        for (String sql : templateSchema.split(";")) if (!sql.isBlank()) jdbc.execute(sql);
        String governanceSchema = Files.readString(Path.of("../deploy/test148/migrations/tpl01/002-template-governance-audit.up.sql"))
                .replace("ENGINE=InnoDB DEFAULT CHARSET=utf8mb4", "");
        for (String sql : governanceSchema.split(";")) if (!sql.isBlank()) jdbc.execute(sql);
        String versionSchema = Files.readString(Path.of("../deploy/test148/migrations/tpl01/003-template-version.up.sql"))
                .replace("ENGINE=InnoDB DEFAULT CHARSET=utf8mb4", "");
        for (String sql : versionSchema.split(";")) if (!sql.isBlank()) jdbc.execute(sql);
        String shareSchema = Files.readString(Path.of("../deploy/test148/migrations/tpl01/004-template-share.up.sql"))
                .replace("ENGINE=InnoDB DEFAULT CHARSET=utf8mb4", "");
        for (String sql : shareSchema.split(";")) if (!sql.isBlank()) jdbc.execute(sql);
        jdbc.execute("CREATE TABLE wx_3d_template(id BIGINT PRIMARY KEY,template_name VARCHAR(50) NOT NULL,template_desc VARCHAR(500),template_type VARCHAR(16) NOT NULL,category VARCHAR(32) NOT NULL,resource_belong VARCHAR(16) NOT NULL,cover_image_id BIGINT,template_file_id BIGINT NOT NULL,status VARCHAR(16) NOT NULL,tenant_id VARCHAR(20) NOT NULL,del_flag CHAR(1) NOT NULL,create_time TIMESTAMP,update_time TIMESTAMP)");
        var target = new Dim3dSceneService(); access = mock(ArtResourceAccess.class);
        when(access.actor()).thenReturn(new ArtResourceAccess.Actor(2, 2));
        when(access.templateCatalogOwner()).thenReturn(2L);
        dictionaries = mock(DictDataApi.class);
        when(dictionaries.validateDictDataList(anyString(), eq(List.of("测试")))).thenReturn(CommonResult.success(true));
        ReflectionTestUtils.setField(target, "dictionaries", dictionaries);
        ReflectionTestUtils.setField(target, "jdbc", jdbc); ReflectionTestUtils.setField(target, "access", access); ReflectionTestUtils.setField(target, "json", json);
        var images = new Dim3dImageResourceService();
        ReflectionTestUtils.setField(images, "jdbc", jdbc);
        ReflectionTestUtils.setField(target, "images", images);
        var factory = new ProxyFactory(target);
        factory.addAdvice(new TransactionInterceptor(new DataSourceTransactionManager(data), new AnnotationTransactionAttributeSource()));
        service = (Dim3dSceneService) factory.getProxy();
    }

    private String create() {
        return (String) service.create(json.createObjectNode().put("name", "测试场景").put("sceneType", "local3d")).get("sceneId");
    }

    @Test void pageFiltersActualPublicationsAndScopesExplicitTenant() {
        String id = create();
        String second = service.create(json.createObjectNode().put("name", "A").put("sceneType", "local3d")).get("sceneId").toString();
        jdbc.update("""
                INSERT INTO wx_3d_scene_publication(id,publication_id,tenant_id,scene_id,revision_no,source_hash,index_version,dependency_snapshot,request_id,created_by)
                VALUES(1,'PUB-1',2,?,1,?,2,'{}','page-check',2)
                """, Long.parseLong(id), "a".repeat(64));
        var online = service.page(null, null, null, null, 1, null, 1, 10, null, null);
        assertEquals(1L, online.getTotal());
        assertEquals("PUB-1", online.getList().get(0).get("publishedPublicationId"));
        assertNotNull(service.info(id).get("publishedRevision"));
        var offline = service.page(null, null, null, null, 0, null, 1, 10, "sceneName", "asc");
        assertEquals(second, offline.getList().get(0).get("sceneId"));
        assertEquals(409, assertThrows(ServiceException.class, () -> service.remove(id)).getCode());
        assertEquals(403, assertThrows(ServiceException.class,
                () -> service.page(null, null, null, null, null, "3", 1, 10, null, null)).getCode());
        when(access.isPlatformAdministrator(new ArtResourceAccess.Actor(2, 2))).thenReturn(true);
        assertEquals(0L, service.page(null, null, null, null, null, "3", 1, 10, null, null).getTotal());
    }

    /** 复制独立的首版，重新生成内部实例编号，保持固定资源标识。 */
    @Test void copiesSavedPackagesAndLeavesSourceLeaseUntouched() throws Exception {
        String id = create();
        String token = service.lock(id, "copy-source").get("lockToken").toString();
        ObjectNode body = saveBody(id, token);
        var threeD = (ObjectNode) json.readTree(body.path("threeDJson").asText());
        threeD.set("objects", json.readTree("[{\"instanceId\":\"root\",\"resourceId\":\"77\"},{\"instanceId\":\"child\",\"parentInstanceId\":\"root\"}]"));
        body.put("threeDJson", threeD.toString());
        service.save(body);
        var copied = service.copy(id);
        assertNotEquals(id, copied.get("sceneId"));
        assertEquals(1, copied.get("revisionNo"));
        assertEquals(0, copied.get("publishStatus"));
        var detail = (Map<?, ?>) service.info(copied.get("sceneId").toString()).get("currentRevision");
        var objects = json.readTree(detail.get("threeDJson").toString()).path("objects");
        assertNotEquals("root", objects.get(0).path("instanceId").asText());
        assertEquals(objects.get(0).path("instanceId"), objects.get(1).path("parentInstanceId"));
        assertEquals("77", objects.get(0).path("resourceId").asText());
        assertEquals(token, service.lock(id, "copy-source").get("lockToken"));
        assertNotEquals(token, service.lock(copied.get("sceneId").toString(), "copy-new").get("lockToken"));
    }
    @SuppressWarnings("unchecked") private ObjectNode saveBody(String id, String token) {
        var revision = (Map<String, Object>) service.info(id).get("currentRevision");
        var body = json.createObjectNode().put("sceneId", id).put("lockToken", token).put("requestId", UUID.randomUUID().toString())
                .put("baseRevisionNo", ((Number) revision.get("revisionNo")).intValue()).put("schemaVersion", 1);
        for (String key : java.util.List.of("sceneJson", "threeDJson", "twoDJson", "dependenciesJson")) body.put(key, (String) revision.get(key));
        return body;
    }

    @Test void retentionRequestRowsAreWrittenOnlyWhenTheFeatureIsEnabled() {
        jdbc.execute("CREATE TABLE wx_3d_scene_request(id BIGINT PRIMARY KEY,tenant_id BIGINT NOT NULL,scene_id BIGINT NOT NULL,request_id VARCHAR(128) NOT NULL,request_hash CHAR(64) NOT NULL,revision_no INT NOT NULL,expires_time TIMESTAMP NOT NULL,created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,UNIQUE(tenant_id,scene_id,request_id))");
        ReflectionTestUtils.setField(service, "sceneRetentionEnabled", true);
        ReflectionTestUtils.setField(service, "sceneRequestRetentionDays", 30);
        String id = create();
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM wx_3d_scene_request WHERE tenant_id=2 AND scene_id=?", Integer.class, Long.parseLong(id)));
        String token = service.lock(id, "retention").get("lockToken").toString();
        service.save(saveBody(id, token));
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM wx_3d_scene_request WHERE tenant_id=2 AND scene_id=?", Integer.class, Long.parseLong(id)));
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM wx_3d_scene_request WHERE tenant_id=2 AND scene_id=? AND expires_time>CURRENT_TIMESTAMP", Integer.class, Long.parseLong(id)));
    }

    /** 重放必须固定到期时间；过期后换请求号，不能覆盖旧回执或追加修订。 */
    @Test void retentionRejectsExpiredReplayWithoutRenewingTheOriginalReceipt() {
        enableRetention();
        String id = create();
        String token = service.lock(id, "retention-replay").get("lockToken").toString();
        ObjectNode body = saveBody(id, token);
        var saved = service.save(body);
        var expiry = jdbc.queryForObject("SELECT expires_time FROM wx_3d_scene_request WHERE request_id=?", java.sql.Timestamp.class, body.path("requestId").asText());
        assertEquals(saved.get("revisionNo"), service.save(body).get("revisionNo"));
        assertEquals(expiry, jdbc.queryForObject("SELECT expires_time FROM wx_3d_scene_request WHERE request_id=?", java.sql.Timestamp.class, body.path("requestId").asText()));
        jdbc.update("UPDATE wx_3d_scene_request SET expires_time='2000-01-01 00:00:00' WHERE request_id=?", body.path("requestId").asText());
        assertEquals(409, assertThrows(ServiceException.class, () -> service.save(body)).getCode());
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM wx_3d_scene_revision", Integer.class));
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM wx_3d_scene_request", Integer.class));
    }

    /** 请求记录写入失败必须撤销同事务新增修订和场景主表。 */
    @Test void retentionRecordFailureRollsBackTheWholeCreateTransaction() {
        enableRetention();
        jdbc.execute("DROP TABLE wx_3d_scene_request");
        assertThrows(org.springframework.dao.DataAccessException.class, this::create);
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM wx_3d_scene", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM wx_3d_scene_revision", Integer.class));
    }

    /** 被污染的请求摘要不能重放；历史未回填请求仍沿用原幂等且不冒充已过期。 */
    @Test void retentionRejectsMismatchedHashAndPreservesLegacyReplay() {
        String id = create();
        String token = service.lock(id, "legacy").get("lockToken").toString();
        ObjectNode legacy = saveBody(id, token);
        service.save(legacy);
        enableRetention();
        assertEquals(2, service.save(legacy).get("revisionNo"));
        ObjectNode fresh = saveBody(id, token);
        service.save(fresh);
        jdbc.update("UPDATE wx_3d_scene_request SET request_hash=? WHERE request_id=?", "f".repeat(64), fresh.path("requestId").asText());
        assertEquals(500, assertThrows(ServiceException.class, () -> service.save(fresh)).getCode());
        assertEquals(3, jdbc.queryForObject("SELECT COUNT(*) FROM wx_3d_scene_revision", Integer.class));
    }

    /** 固定旧修订的书签不能因新保存或同键重试而改变身份、修订及到期时间。 */
    @Test void persistentBookmarkIsFixedIdempotentAndRevocableAfterSceneDeletion() {
        enableRetention();
        String id = create();
        ObjectNode body = bookmarkBody("same-key");
        var mark = service.createBookmark(id, body);
        assertEquals(mark, service.createBookmark(id, body));
        String token = service.lock(id, "bookmark-save").get("lockToken").toString();
        service.save(saveBody(id, token));
        assertEquals(1, mark.get("revisionNo"));
        assertEquals(409, assertThrows(ServiceException.class, () -> service.createBookmark(id, body.deepCopy().put("revisionNo", 2))).getCode());
        service.unlock(id, "bookmark-save");
        service.remove(id);
        service.revokeBookmark(id, mark.get("bookmarkId").toString());
        var audit = jdbc.queryForMap("SELECT status,revoked_by,revoked_time FROM wx_3d_scene_bookmark");
        service.revokeBookmark(id, mark.get("bookmarkId").toString());
        assertEquals(audit, jdbc.queryForMap("SELECT status,revoked_by,revoked_time FROM wx_3d_scene_bookmark"));
        assertEquals("REVOKED", audit.get("status"));
        assertEquals(2L, audit.get("revoked_by"));
    }

    /** 书签隔离覆盖错租户、同租户其他用户和同键换场景，不依赖控制器角色注解。 */
    @Test void bookmarkOwnershipAndTenantGuardsCannotBeOverriddenByTheBody() {
        enableRetention();
        String id = create(), other = create();
        var body = bookmarkBody("owned").put("tenantId", "3").put("createdBy", "99");
        String bookmarkId = service.createBookmark(id, body).get("bookmarkId").toString();
        assertEquals(2L, jdbc.queryForObject("SELECT tenant_id FROM wx_3d_scene_bookmark", Long.class));
        assertEquals(409, assertThrows(ServiceException.class, () -> service.createBookmark(other, body)).getCode());
        when(access.actor()).thenReturn(new ArtResourceAccess.Actor(9, 2));
        assertEquals(409, assertThrows(ServiceException.class, () -> service.createBookmark(id, body)).getCode());
        assertEquals(403, assertThrows(ServiceException.class, () -> service.revokeBookmark(id, bookmarkId)).getCode());
        when(access.actor()).thenReturn(new ArtResourceAccess.Actor(3, 3));
        assertEquals(404, assertThrows(ServiceException.class, () -> service.createBookmark(id, body)).getCode());
        assertEquals(404, assertThrows(ServiceException.class, () -> service.revokeBookmark(id, bookmarkId)).getCode());
    }

    @Test void bookmarkExpiryRevocationAndFeatureGateRejectLateRetries() {
        assertEquals(503, assertThrows(ServiceException.class, () -> service.createBookmark("1", bookmarkBody("off"))).getCode());
        enableRetention();
        String id = create();
        assertEquals(400, assertThrows(ServiceException.class, () -> service.createBookmark(id, bookmarkBody("bad").put("expiresInSeconds", 59))).getCode());
        assertEquals(404, assertThrows(ServiceException.class, () -> service.createBookmark(id, bookmarkBody("bad-rev").put("revisionNo", 99))).getCode());
        var mark = service.createBookmark(id, bookmarkBody("expired"));
        jdbc.update("UPDATE wx_3d_scene_bookmark SET expires_time='2000-01-01 00:00:00'");
        assertEquals(409, assertThrows(ServiceException.class, () -> service.createBookmark(id, bookmarkBody("expired"))).getCode());
        service.revokeBookmark(id, mark.get("bookmarkId").toString());
        assertEquals(409, assertThrows(ServiceException.class, () -> service.createBookmark(id, bookmarkBody("expired"))).getCode());
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM wx_3d_scene_bookmark", Integer.class));
    }

    private ObjectNode bookmarkBody(String key) {
        return json.createObjectNode().put("revisionNo", 1).put("bookmarkType", "EDITOR")
                .put("bookmarkKey", key).put("expiresInSeconds", 300);
    }

    private void enableRetention() {
        try {
            String schema = Files.readString(Path.of("../deploy/test148/migrations/data08/003-retention-references.up.sql"))
                    .replace("ENGINE=InnoDB DEFAULT CHARSET=utf8mb4", "");
            for (String sql : schema.split(";")) if (!sql.isBlank()) jdbc.execute(sql);
        } catch (java.io.IOException error) { throw new IllegalStateException(error); }
        ReflectionTestUtils.setField(service, "sceneRetentionEnabled", true);
        ReflectionTestUtils.setField(service, "sceneRequestRetentionDays", 30);
    }

    @Test void invalidNodeTreesCannotCreateRevision() throws Exception {
        String id = create(); String token = (String) service.lock(id, "nodes").get("lockToken");
        // 直接调用真实保存事务，证明非法树在写修订前被拒绝。
        for (String nodes : java.util.List.of(
                "[{\"instanceId\":\"a\"},{\"instanceId\":\"a\"}]",
                "[{\"instanceId\":\"a\",\"parentInstanceId\":\"missing\"}]",
                "[{\"instanceId\":\"a\",\"parentInstanceId\":\"b\"},{\"instanceId\":\"b\",\"parentInstanceId\":\"a\"}]")) {
            ObjectNode body = saveBody(id, token);
            ObjectNode threeD = (ObjectNode) json.readTree(body.path("threeDJson").asText());
            threeD.set("objects", json.readTree(nodes)); body.put("threeDJson", threeD.toString());
            assertThrows(ServiceException.class, () -> service.save(body));
        }
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM wx_3d_scene_revision", Integer.class));
    }

    @Test void invalidChunkMembersCannotCreateRevision() throws Exception {
        String id = create(); String token = (String) service.lock(id, "chunks").get("lockToken");
        ObjectNode body = saveBody(id, token);
        ObjectNode threeD = (ObjectNode) json.readTree(body.path("threeDJson").asText());
        threeD.set("objects", json.readTree("[{\"instanceId\":\"root\"}]"));
        threeD.with("streaming").set("chunks", json.readTree("[{\"id\":\"chunk-a\",\"objectIds\":[\"missing\"]}]"));
        body.put("threeDJson", threeD.toString());

        assertThrows(ServiceException.class, () -> service.save(body));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM wx_3d_scene_revision", Integer.class));
    }

    @Test void readChunksUsesFixedRevisionAndParentRelations() throws Exception {
        String id = create(); String token = (String) service.lock(id, "read-chunks").get("lockToken");
        ObjectNode body = saveBody(id, token);
        ObjectNode threeD = (ObjectNode) json.readTree(body.path("threeDJson").asText());
        threeD.set("objects", json.readTree("[{\"instanceId\":\"root\",\"sortNo\":0},{\"instanceId\":\"child\",\"parentInstanceId\":\"root\",\"sortNo\":1}]"));
        threeD.with("streaming").set("chunks", json.readTree("[{\"id\":\"chunk-a\",\"objectIds\":[\"child\"]}]"));
        body.put("threeDJson", threeD.toString());
        assertEquals(2, service.save(body).get("revisionNo"));

        @SuppressWarnings("unchecked") Map<String, Object> result = service.readChunks(id, 2, null, 1, 1, true);
        assertEquals(Map.of("sceneId", id, "revisionNo", 2), result.get("completeBaseline"));
        assertEquals(1, result.get("total")); assertEquals(false, result.get("hasMore"));
        @SuppressWarnings("unchecked") Map<String, Object> row = ((List<Map<String, Object>>) result.get("rows")).get(0);
        assertEquals("chunk-a", row.get("chunkId")); assertEquals(List.of("child"), row.get("instanceIds"));
        @SuppressWarnings("unchecked") List<Map<String, Object>> relations = (List<Map<String, Object>>) row.get("relations");
        assertEquals("root", relations.get(0).get("instanceId"));
        assertThrows(ServiceException.class, () -> service.readChunks(id, 2, "missing", 1, 1, true));
        @SuppressWarnings("unchecked") Map<String, Object> oldRevision = service.readChunks(id, 1, null, 1, 1, true);
        assertEquals(0, oldRevision.get("total"));
    }

    @Test void creationIncludesCompleteFirstRevisionAndTenant() {
        String id = create(); var detail = service.info(id);
        assertEquals("2", detail.get("tenantId")); assertTrue(Long.parseLong(id) > Integer.MAX_VALUE);
        assertEquals(1, saveBody(id, "unused").get("baseRevisionNo").asInt());
        assertEquals(1L, service.page(null, null, null, null, null, null, 1, 10, null, null).getTotal());
    }

    @Test void dualWriteSwitchStoresAndReusesSharedContentWithoutChangingRevisionBookmark() {
        jdbc.execute("CREATE TABLE wx_3d_scene_content(id BIGINT PRIMARY KEY,tenant_id BIGINT NOT NULL,content_hash CHAR(64) NOT NULL,schema_version INT NOT NULL,scene_json LONGTEXT NOT NULL,three_d_json LONGTEXT NOT NULL,two_d_json LONGTEXT NOT NULL,dependencies_json LONGTEXT NOT NULL,content_bytes BIGINT NOT NULL,create_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,last_referenced_time TIMESTAMP,deleted TINYINT DEFAULT 0,UNIQUE(tenant_id,content_hash,schema_version))");
        jdbc.execute("ALTER TABLE wx_3d_scene_revision ADD content_id BIGINT NULL");
        jdbc.execute("ALTER TABLE wx_3d_scene_revision ADD content_hash CHAR(64) NULL");
        jdbc.execute("ALTER TABLE wx_3d_scene_revision ADD content_bytes BIGINT NULL");
        ReflectionTestUtils.setField(service, "sceneContentDualWriteEnabled", true);

        String id = create();
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM wx_3d_scene_content", Integer.class));
        Map<String, Object> firstRevision = jdbc.queryForMap("SELECT * FROM wx_3d_scene_revision WHERE scene_id=? AND revision_no=1", Long.parseLong(id));
        assertNotNull(firstRevision.get("content_id"));
        assertEquals(SceneRevisionContentHasher.contentBytes(firstRevision.get("scene_json").toString(), firstRevision.get("three_d_json").toString(),
                firstRevision.get("two_d_json").toString(), firstRevision.get("dependencies_json").toString()), ((Number) firstRevision.get("content_bytes")).longValue());
        @SuppressWarnings("unchecked") Map<String, Object> sharedRead = (Map<String, Object>) service.info(id).get("currentRevision");
        assertEquals(firstRevision.get("scene_json"), sharedRead.get("sceneJson"));
        jdbc.update("DELETE FROM wx_3d_scene_content");
        @SuppressWarnings("unchecked") Map<String, Object> fallbackRead = (Map<String, Object>) service.info(id).get("currentRevision");
        assertEquals(firstRevision.get("three_d_json"), fallbackRead.get("threeDJson"), "共享正文缺失时应回退修订行四包");

        String token = (String) service.lock(id, "dual-write").get("lockToken");
        var saved = service.save(saveBody(id, token));
        assertEquals(2, saved.get("revisionNo"));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM wx_3d_scene_content", Integer.class), "相同四包正文应复用内容行");
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM wx_3d_scene_revision WHERE scene_id=? AND content_id IS NOT NULL", Integer.class, Long.parseLong(id)));
    }

    @Test void dualWriteTenantAllowlistKeepsOtherTenantOnLegacyPackages() {
        jdbc.execute("CREATE TABLE wx_3d_scene_content(id BIGINT PRIMARY KEY,tenant_id BIGINT NOT NULL,content_hash CHAR(64) NOT NULL,schema_version INT NOT NULL,scene_json LONGTEXT NOT NULL,three_d_json LONGTEXT NOT NULL,two_d_json LONGTEXT NOT NULL,dependencies_json LONGTEXT NOT NULL,content_bytes BIGINT NOT NULL,create_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,last_referenced_time TIMESTAMP,deleted TINYINT DEFAULT 0,UNIQUE(tenant_id,content_hash,schema_version))");
        jdbc.execute("ALTER TABLE wx_3d_scene_revision ADD content_id BIGINT NULL");
        jdbc.execute("ALTER TABLE wx_3d_scene_revision ADD content_hash CHAR(64) NULL");
        jdbc.execute("ALTER TABLE wx_3d_scene_revision ADD content_bytes BIGINT NULL");
        ReflectionTestUtils.setField(service, "sceneContentDualWriteEnabled", true);
        ReflectionTestUtils.setField(service, "sceneContentDualWriteTenants", "3, 5");

        String tenantTwoScene = create();
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM wx_3d_scene_content", Integer.class));
        when(access.actor()).thenReturn(new ArtResourceAccess.Actor(3, 3));
        String tenantThreeScene = create();
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM wx_3d_scene_content", Integer.class));
        assertNull(jdbc.queryForObject("SELECT content_id FROM wx_3d_scene_revision WHERE scene_id=?", Object.class, Long.parseLong(tenantTwoScene)));
        assertNotNull(jdbc.queryForObject("SELECT content_id FROM wx_3d_scene_revision WHERE scene_id=?", Object.class, Long.parseLong(tenantThreeScene)));
    }
    @Test void otherTenantCannotReadOrLockEvenWithKnownId() {
        String id = create(); when(access.actor()).thenReturn(new ArtResourceAccess.Actor(5, 3));
        assertThrows(ServiceException.class, () -> service.info(id));
        assertThrows(ServiceException.class, () -> service.lock(id, "foreign"));
        assertEquals(0L, service.page(null, null, null, null, null, null, 1, 10, null, null).getTotal());
    }
    @Test void sameClientReplaysLeaseAndOtherClientCannotUnlockIt() {
        String id = create(); var lease = service.lock(id, "one");
        assertEquals(lease.get("lockToken"), service.lock(id, "one").get("lockToken"));
        assertThrows(ServiceException.class, () -> service.lock(id, "two"));
        service.unlock(id, "two"); assertThrows(ServiceException.class, () -> service.lock(id, "two"));
        service.unlock(id, "one"); assertNotEquals(lease.get("lockToken"), service.lock(id, "two").get("lockToken"));
    }
    @Test void saveIsAtomicAndSameRequestDoesNotIncrementTwice() {
        String id = create(); String token = (String) service.lock(id, "one").get("lockToken");
        ObjectNode body = saveBody(id, token); var first = service.save(body);
        assertEquals(2, first.get("revisionNo")); assertEquals(first.get("revisionId"), service.save(body).get("revisionId"));
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM wx_3d_scene_revision", Integer.class));
        body.put("twoDJson", "{\"changed\":true}"); assertThrows(ServiceException.class, () -> service.save(body));
    }
    @Test void staleRevisionIsConflictAndBrokenPackageDoesNotWrite() {
        String id = create(); String token = (String) service.lock(id, "one").get("lockToken");
        ObjectNode first = saveBody(id, token), stale = saveBody(id, token);
        service.save(first); assertEquals(true, service.save(stale).get("conflict"));
        var broken = saveBody(id, token).put("threeDJson", "[]");
        assertThrows(ServiceException.class, () -> service.save(broken));
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM wx_3d_scene_revision", Integer.class));
    }
    @Test void expiredLockCannotSaveAndDeletedSceneCannotReopen() {
        String id = create(); String token = (String) service.lock(id, "one").get("lockToken");
        var body = saveBody(id, token);
        jdbc.update("UPDATE wx_3d_scene SET lock_expire='2000-01-01 00:00:00' WHERE id=?", Long.parseLong(id));
        assertThrows(ServiceException.class, () -> service.save(body)); service.remove(id);
        assertThrows(ServiceException.class, () -> service.info(id));
    }
    @Test void concurrentSavesWithOneBaseCommitOnlyOneRevision() throws Exception {
        String id = create(); String token = (String) service.lock(id, "one").get("lockToken");
        var one = saveBody(id, token); var two = saveBody(id, token);
        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var a = pool.submit(() -> service.save(one)); var b = pool.submit(() -> service.save(two));
            assertNotEquals(a.get().get("conflict"), b.get().get("conflict"));
            assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM wx_3d_scene_revision", Integer.class));
        } finally { pool.shutdownNow(); }
    }

    @Test void snapshotTemplateCreatesIndependentSceneAndIsIdempotent() {
        String sourceId = create();
        @SuppressWarnings("unchecked") var revision = (Map<String, Object>) service.info(sourceId).get("currentRevision");
        ObjectNode body = json.createObjectNode().put("sourceSceneId", sourceId).put("sourceRevisionNo", 1)
                .put("requestId", "tpl-request-1").put("templateName", "测试模板").put("templateType", "INDUSTRY")
                .put("category", "测试").put("saveScope", "all").put("templateDesc", "快照模板");
        for (String key : java.util.List.of("sceneJson", "threeDJson", "twoDJson", "dependenciesJson")) body.put(key, (String) revision.get(key));
        var first = service.saveAsTemplateFromSnapshot(body);
        assertEquals("all", first.get("saveScope"));
        assertEquals(first.get("templateId"), service.saveAsTemplateFromSnapshot(body).get("templateId"));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM wx_3d_scene_template", Integer.class));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM wx_3d_scene_revision WHERE scene_id=?", Integer.class, Long.parseLong(first.get("templateSceneId").toString())));
        assertEquals("测试模板", service.info(first.get("templateSceneId").toString()).get("name"));
        assertEquals("TEMPLATE", first.get("sceneKind"));
        assertEquals(first, service.saveAsTemplateFromSnapshot(body));
        String templateScene = first.get("sceneId").toString();
        assertEquals("TEMPLATE", service.info(templateScene).get("sceneKind"));
        assertEquals(1L, service.page(null, null, null, null, null, null, 1, 10, null, null).getTotal());
        assertThrows(ServiceException.class, () -> service.lock(templateScene, "template-edit"));
        assertThrows(ServiceException.class, () -> service.remove(templateScene));
        assertThrows(ServiceException.class, () -> service.saveAsTemplateFromSnapshot(body.deepCopy().put("templateDesc", "不同描述")));
        assertEquals(1, ((Map<?, ?>) service.info(sourceId).get("currentRevision")).get("revisionNo"));
    }

    @Test void twoDSnapshotClearsThreeDAndRejectsStaleSource() throws Exception {
        String sourceId = create();
        @SuppressWarnings("unchecked") var revision = (Map<String, Object>) service.info(sourceId).get("currentRevision");
        ObjectNode body = json.createObjectNode().put("sourceSceneId", sourceId).put("sourceRevisionNo", 1)
                .put("requestId", "tpl-request-2").put("templateName", "二维模板").put("templateType", "EXHIBITION")
                .put("category", "测试").put("saveScope", "twoD");
        for (String key : java.util.List.of("sceneJson", "threeDJson", "twoDJson", "dependenciesJson")) body.put(key, (String) revision.get(key));
        // 使用网页实际发出的空三维包，测试被排除的节点无法随二维快照落库。
        body.put("threeDJson", """
                {"baseConfig":{},"objects":[],"components":[],"layers":[],"cameraPaths":[],
                 "streaming":{"groups":[],"chunks":[],"chunkTargets":[]}}
                """);
        var invalid = (ObjectNode) json.readTree(body.path("threeDJson").asText());
        invalid.putArray("objects").addObject().put("instanceId", "unexpected-node");
        assertThrows(ServiceException.class, () -> service.saveAsTemplateFromSnapshot(body.deepCopy().put("threeDJson", invalid.toString())));
        var result = service.saveAsTemplateFromSnapshot(body);
        @SuppressWarnings("unchecked") var saved = (Map<String, Object>) service.info(result.get("templateSceneId").toString()).get("currentRevision");
        assertEquals(0, json.readTree((String) saved.get("threeDJson")).path("objects").size());
        body.put("sourceRevisionNo", "2").put("requestId", "tpl-request-3");
        assertThrows(ServiceException.class, () -> service.saveAsTemplateFromSnapshot(body));
    }

    @Test void threeDSnapshotRejectsWrongCategoryCoverAndExcludedDependency() {
        String sourceId = create();
        ObjectNode body = saveBody(sourceId, "unused");
        body.put("sourceSceneId", sourceId).put("sourceRevisionNo", 1)
                .put("name", "三维模板").put("templateType", "dim3d_template_industry")
                .put("category", "测试").put("saveScope", "threeD");
        when(dictionaries.validateDictDataList("dim3d_template_industry", List.of("其他类别")))
                .thenReturn(CommonResult.success(false));
        assertThrows(ServiceException.class, () -> service.saveAsTemplateFromSnapshot(body.deepCopy().put("category", "其他类别")));
        assertThrows(ServiceException.class, () -> service.saveAsTemplateFromSnapshot(body.deepCopy().put("coverAssetId", "123")));
        var invalid = body.deepCopy().put("dependenciesJson", """
                {"resources":[],"behaviors":[],"deviceBindings":[],
                 "dataBindings":[{"owner":{"domain":"twoD","ownerType":"instance","instanceId":"excluded"}}]}
                """);
        assertThrows(ServiceException.class, () -> service.saveAsTemplateFromSnapshot(invalid));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM wx_3d_scene_template", Integer.class));
        assertEquals("threeD", service.saveAsTemplateFromSnapshot(body).get("saveScope"));
        verify(access, atLeastOnce()).maintain(new ArtResourceAccess.Actor(2, 2), "GLOBAL_SYSTEM", "0");
    }

    @ParameterizedTest
    @ValueSource(strings = {"gis", "local3d"})
    void twoDTemplateInstantiatesWithSelectedTypeAndDefaultCoordinates(String sourceType) throws Exception {
        String sourceId = (String) service.create(json.createObjectNode().put("name", "模板来源").put("sceneType", sourceType)).get("sceneId");
        var revision = (Map<?, ?>) service.info(sourceId).get("currentRevision");
        ObjectNode snapshot = json.createObjectNode().put("sourceSceneId", sourceId).put("sourceRevisionNo", 1)
                .put("requestId", "tpl-scene-type-source").put("templateName", "二维快照").put("templateType", "INDUSTRY")
                .put("category", "测试").put("saveScope", "twoD");
        for (String key : List.of("sceneJson", "twoDJson", "dependenciesJson")) snapshot.put(key, (String) revision.get(key));
        snapshot.put("threeDJson", """
                {"baseConfig":{},"objects":[],"components":[],"layers":[],"cameraPaths":[],
                 "streaming":{"groups":[],"chunks":[],"chunkTargets":[]}}
                """);
        var template = service.saveAsTemplateFromSnapshot(snapshot);
        String templateId = template.get("templateSceneId").toString();
        ObjectNode request = json.createObjectNode().put("templateSceneId", templateId).put("name", "新场景");
        // 同一个二维模板分别生成两类场景，检查回执、主表、修订和普通新增场景的坐标默认值一致。
        for (String type : List.of("local3d", "gis")) {
            request.put("requestId", "tpl-scene-type-" + type).put("targetSceneType", type);
            var result = service.createFromTemplate(request);
            assertEquals(type, result.get("sceneType"));
            String sceneId = result.get("sceneId").toString();
            var scene = service.info(sceneId);
            assertEquals(type, scene.get("sceneType"));
            var saved = (Map<?, ?>) scene.get("currentRevision");
            assertEquals(type, json.readTree(saved.get("sceneJson").toString()).path("sceneType").asText());
            JsonNode coordinates = json.readTree(saved.get("threeDJson").toString()).at("/baseConfig/coordinateSystem");
            assertEquals("gis".equals(type) ? "wgs84" : "local", coordinates.path("kind").asText());
            if ("gis".equals(type)) assertEquals(104.0668, coordinates.path("defaultLongitude").asDouble());
            else assertEquals("meter", coordinates.path("unit").asText());
            var replay = service.createFromTemplate(request);
            assertEquals(result.get("sceneId"), replay.get("sceneId"));
            assertEquals(type, replay.get("sceneType"));

            // 实例首版还要通过编辑保存的类型校验，避免只修复创建回执而留下错误的场景包。
            String token = service.lock(sceneId, "模板实例编辑").get("lockToken").toString();
            ObjectNode save = saveBody(sceneId, token);
            ObjectNode scenePackage = (ObjectNode) json.readTree(save.path("sceneJson").asText());
            scenePackage.put("name", "编辑后的模板实例");
            save.put("sceneJson", scenePackage.toString());
            assertEquals(2, service.save(save).get("revisionNo"));
            var reopened = service.info(sceneId);
            assertEquals(type, reopened.get("sceneType"));
            assertEquals("编辑后的模板实例", reopened.get("name"));
        }
        // 相同请求编号修改目标类型必须冲突，缺少或传入无效类型一律拒绝。
        assertEquals(409, assertThrows(ServiceException.class,
                () -> service.createFromTemplate(request.deepCopy().put("targetSceneType", "local3d"))).getCode());
        assertEquals(400, assertThrows(ServiceException.class,
                () -> service.createFromTemplate(request.deepCopy().put("targetSceneType", "invalid"))).getCode());
        ObjectNode missingType = request.deepCopy();
        missingType.remove("targetSceneType");
        assertEquals(400, assertThrows(ServiceException.class,
                () -> service.createFromTemplate(missingType)).getCode());
        assertEquals(sourceType, service.info(templateId).get("sceneType"));
    }

    @Test void deniedOperatorAndDirectoryFailureLeaveSourceUnchanged() {
        String sourceId = create();
        ObjectNode body = saveBody(sourceId, "unused")
                .put("sourceSceneId", sourceId).put("sourceRevisionNo", 1)
                .put("name", "故障模板").put("templateType", "INDUSTRY")
                .put("category", "测试").put("saveScope", "all");
        var actor = new ArtResourceAccess.Actor(2, 2);
        doThrow(new ServiceException(403, "无运营权限")).doNothing().when(access).maintain(actor, "GLOBAL_SYSTEM", "0");
        assertThrows(ServiceException.class, () -> service.saveAsTemplateFromSnapshot(body));
        verifyNoInteractions(dictionaries);
        // 让最后一次写入失败，确认事务会撤销此前插入的模板场景和首版修订。
        jdbc.execute("ALTER TABLE wx_3d_scene_template ADD CONSTRAINT reject_template_fixture CHECK (template_name <> '故障模板')");
        assertThrows(org.springframework.dao.DataIntegrityViolationException.class, () -> service.saveAsTemplateFromSnapshot(body));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM wx_3d_scene_template", Integer.class));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM wx_3d_scene", Integer.class));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM wx_3d_scene_revision", Integer.class));
        var sourceRevision = (Map<?, ?>) service.info(sourceId).get("currentRevision");
        assertEquals(1, sourceRevision.get("revisionNo"));
        assertEquals(body.get("sceneJson").asText(), sourceRevision.get("sceneJson"));
    }

    @Test void snapshotTemplateDirectoryReadsDetailsAndSoftDeletes() {
        String sourceId = create();
        @SuppressWarnings("unchecked") var revision = (Map<String, Object>) service.info(sourceId).get("currentRevision");
        ObjectNode body = json.createObjectNode().put("sourceSceneId", sourceId).put("sourceRevisionNo", 1)
                .put("requestId", "tpl-request-3").put("templateName", "目录模板").put("templateType", "INDUSTRY")
                .put("category", "测试").put("saveScope", "all");
        for (String key : java.util.List.of("sceneJson", "threeDJson", "twoDJson", "dependenciesJson")) body.put(key, (String) revision.get(key));
        var created = service.saveAsTemplateFromSnapshot(body);
        assertEquals(1, service.templatePage(null, null, null, null, 1, 10).getTotal());
        assertEquals("目录模板", service.templateInfo(created.get("templateId").toString()).get("templateName"));
        service.changeTemplateStatus(created.get("templateId").toString(), "OFFLINE");
        assertEquals("OFFLINE", service.templateInfo(created.get("templateId").toString()).get("status"));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM wx_3d_scene_template_audit WHERE action='STATUS_CHANGE'", Integer.class));
        service.publishTemplate(created.get("templateId").toString(), 1, "publish-test");
        service.rollbackTemplate(created.get("templateId").toString(), 1, "rollback-test");
        assertEquals(3, jdbc.queryForObject("SELECT COUNT(*) FROM wx_3d_scene_template_audit", Integer.class));
        assertThrows(ServiceException.class, () -> service.publishTemplate(created.get("templateId").toString(), 2, "missing-version"));
        service.removeTemplate(created.get("templateId").toString());
        assertEquals(0, service.templatePage(null, null, null, null, 1, 10).getTotal());
        assertEquals(4, jdbc.queryForObject("SELECT COUNT(*) FROM wx_3d_scene_template_audit", Integer.class));
        assertEquals(sourceId, service.info(sourceId).get("sceneId"));
    }

    /** 租户从专用路由读取运营发布四包，普通详情与下线模板仍按原边界拒绝。 */
    @Test void tenantReadsOnlyOnlinePublishedTemplateThroughApplicationRoute() throws Exception {
        String sourceId = create();
        var body = saveBody(sourceId, "unused").put("sourceSceneId", sourceId).put("sourceRevisionNo", 1)
                .put("requestId", "template-application").put("templateName", "可应用模板")
                .put("templateType", "INDUSTRY").put("category", "测试").put("saveScope", "all");
        var created = service.saveAsTemplateFromSnapshot(body);
        String templateId = created.get("templateId").toString();
        String templateSceneId = created.get("templateSceneId").toString();
        // 模拟模板场景的编辑指针领先于发布版本，确认只沿发布指针取正文。
        jdbc.update("UPDATE wx_3d_scene SET current_revision=2 WHERE id=?", Long.parseLong(templateSceneId));
        var controller = new Dim3dSceneTemplateController();
        ReflectionTestUtils.setField(controller, "service", service);
        var mvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler("test", null))
                .build();
        String route = "/dim3d/tenant/scene/template/application/{id}";
        var consumer = new ArtResourceAccess.Actor(5, 3);
        when(access.actor()).thenReturn(consumer);

        mvc.perform(get(route, templateId))
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.sceneId").value(templateSceneId))
                .andExpect(jsonPath("$.data.publishedRevision.revisionNo").value(1))
                .andExpect(jsonPath("$.data.publishedRevision.sceneJson").isString())
                .andExpect(jsonPath("$.data.publishedRevision.threeDJson").isString())
                .andExpect(jsonPath("$.data.publishedRevision.twoDJson").isString())
                .andExpect(jsonPath("$.data.publishedRevision.dependenciesJson").isString())
                .andExpect(jsonPath("$.data.currentRevision").doesNotExist());
        assertEquals(404, assertThrows(ServiceException.class, () -> service.info(templateSceneId)).getCode());
        assertEquals(404, assertThrows(ServiceException.class, () -> service.info(sourceId)).getCode());
        mvc.perform(get(route, sourceId)).andExpect(jsonPath("$.code").value(404));

        // 已上线的目录也必须有可用发布指针，并且必须属于设置中的运营租户。
        long directoryId = Long.parseLong(templateId);
        jdbc.update("UPDATE wx_3d_scene_template SET published_version_no=NULL WHERE id=?", directoryId);
        mvc.perform(get(route, templateId)).andExpect(jsonPath("$.code").value(404));
        jdbc.update("UPDATE wx_3d_scene_template SET published_version_no=1 WHERE id=?", directoryId);
        jdbc.update("UPDATE wx_3d_scene_template_version SET status='DRAFT' WHERE template_id=?", directoryId);
        mvc.perform(get(route, templateId)).andExpect(jsonPath("$.code").value(404));
        jdbc.update("UPDATE wx_3d_scene_template_version SET status='READY' WHERE template_id=?", directoryId);
        when(access.templateCatalogOwner()).thenReturn(1L);
        mvc.perform(get(route, templateId)).andExpect(jsonPath("$.code").value(404));
        when(access.templateCatalogOwner()).thenReturn(2L);

        // 目录已经显示在浏览器时，拖拽也要按后端的最新上线和删除状态判断。
        when(access.actor()).thenReturn(new ArtResourceAccess.Actor(2, 2));
        service.changeTemplateStatus(templateId, "OFFLINE");
        when(access.actor()).thenReturn(consumer);
        mvc.perform(get(route, templateId)).andExpect(jsonPath("$.code").value(404));
        when(access.actor()).thenReturn(new ArtResourceAccess.Actor(2, 2));
        service.removeTemplate(templateId);
        when(access.actor()).thenReturn(consumer);
        mvc.perform(get(route, templateId)).andExpect(jsonPath("$.code").value(404));
    }

    @Test void snapshotMetadataEditUpdatesDirectoryAndSceneWithoutRewritingPublishedRevision() {
        String sourceId = create();
        var snapshotBody = saveBody(sourceId, "unused").put("sourceSceneId", sourceId).put("sourceRevisionNo", 1)
                .put("templateName", "原模板").put("templateType", "INDUSTRY").put("category", "测试").put("saveScope", "all");
        var template = service.saveAsTemplateFromSnapshot(snapshotBody);
        String templateId = template.get("templateId").toString(), templateSceneId = template.get("templateSceneId").toString();
        var originalRevision = service.templateInfo(templateId).get("currentRevision");
        when(dictionaries.validateDictDataList("dim3d_template_exhibition", List.of("新分类"))).thenReturn(CommonResult.success(true));
        jdbc.execute("CREATE TABLE wx_infra_file(id BIGINT PRIMARY KEY,tenant_id BIGINT,uploader_id BIGINT,"
                + "visibility_scope VARCHAR(20),type VARCHAR(40),size INT,deleted INT DEFAULT 0,update_time TIMESTAMP)");
        jdbc.update("INSERT INTO wx_infra_file(id,tenant_id,uploader_id,visibility_scope,type,size) VALUES"
                + "(601,2,2,'PRIVATE_UPLOAD','image/png',100),(602,3,2,'PRIVATE_UPLOAD','image/png',100),"
                + "(603,2,2,'PRIVATE_UPLOAD','image/webp',101)");
        ObjectNode edit = json.createObjectNode().put("templateName", "更新模板").put("templateDesc", "更新描述")
                .put("templateType", "dim3d_template_exhibition").put("category", "新分类").put("coverAssetId", "601");

        service.editTemplate(templateId, edit);
        service.editTemplate(templateId, edit);
        var metadata = service.templateInfo(templateId, false);
        assertEquals("更新模板", metadata.get("templateName"));
        assertEquals("更新描述", metadata.get("templateDesc"));
        assertEquals("EXHIBITION", metadata.get("templateType"));
        assertEquals("新分类", metadata.get("category"));
        assertEquals("601", metadata.get("coverAssetId"));
        assertEquals("all", metadata.get("saveScope"));
        assertEquals("local3d", metadata.get("sceneType"));
        assertEquals("ONLINE", metadata.get("status"));
        assertEquals(1, metadata.get("publishedVersionNo"));
        assertFalse(metadata.containsKey("currentRevision"));
        assertEquals(originalRevision, service.templateInfo(templateId).get("currentRevision"));
        var summary = service.info(templateSceneId);
        assertEquals("更新模板", summary.get("name"));
        assertEquals("更新描述", summary.get("sceneDesc"));
        assertEquals("新分类", summary.get("sceneCategory"));
        assertEquals("601", summary.get("coverAssetId"));
        var directory = service.templatePageCombined("更新模板", "EXHIBITION", "新分类", null, null, 1, 10, null, null);
        assertEquals("601", directory.getList().get(0).get("coverImageId"));
        assertEquals("TENANT", jdbc.queryForObject("SELECT visibility_scope FROM wx_infra_file WHERE id=601", String.class));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM wx_3d_scene_template_audit WHERE action='METADATA_EDIT'", Integer.class));

        // 拒绝外租户封面。即使数据库在第二张业务表更新失败，目录和新文件归属也必须恢复。
        assertEquals(403, assertThrows(ServiceException.class, () -> service.editTemplate(templateId,
                edit.deepCopy().put("coverAssetId", "602"))).getCode());
        jdbc.execute("ALTER TABLE wx_3d_scene ADD CONSTRAINT reject_template_edit CHECK (name <> '回滚样例')");
        assertThrows(org.springframework.dao.DataIntegrityViolationException.class, () -> service.editTemplate(templateId,
                edit.deepCopy().put("templateName", "回滚样例").put("coverAssetId", "603")));
        assertEquals("PRIVATE_UPLOAD", jdbc.queryForObject("SELECT visibility_scope FROM wx_infra_file WHERE id=603", String.class));
        assertEquals("601", service.templateInfo(templateId, false).get("coverAssetId"));
        assertEquals("更新模板", service.info(templateSceneId).get("name"));

        ObjectNode clearDescription = edit.deepCopy().put("templateDesc", "");
        clearDescription.remove("coverAssetId");
        service.editTemplate(templateId, clearDescription);
        assertEquals("", service.info(templateSceneId).get("sceneDesc"));
        assertEquals("601", service.info(templateSceneId).get("coverAssetId"));
        when(access.actor()).thenReturn(new ArtResourceAccess.Actor(2, 3));
        assertEquals(404, assertThrows(ServiceException.class, () -> service.editTemplate(templateId, edit)).getCode());
    }

    @Test void templateInstantiationCreatesIndependentSceneAndRemapsNodeReferences() throws Exception {
        String sourceId = create();
        @SuppressWarnings("unchecked") var revision = (Map<String, Object>) service.info(sourceId).get("currentRevision");
        ObjectNode threeD = (ObjectNode) json.readTree((String) revision.get("threeDJson"));
        ArrayNode objects = threeD.putArray("objects");
        objects.addObject().put("instanceId", "source-parent").put("sortNo", 0);
        objects.addObject().put("instanceId", "source-child").put("parentInstanceId", "source-parent").put("layerKey", "source-layer").put("sortNo", 1);
        threeD.putArray("layers").addObject().put("layerKey", "source-layer");
        threeD.with("streaming").putArray("chunks").addObject().put("sceneId", sourceId).putArray("objectIds").add("source-child");
        ObjectNode templateBody = json.createObjectNode().put("sourceSceneId", sourceId).put("sourceRevisionNo", 1)
                .put("requestId", "tpl-instance-source").put("templateName", "实例化模板").put("templateType", "INDUSTRY")
                .put("category", "测试").put("saveScope", "all");
        templateBody.put("threeDJson", threeD.toString());
        for (String key : java.util.List.of("sceneJson", "twoDJson", "dependenciesJson")) templateBody.put(key, (String) revision.get(key));
        // 使用正式四包字段，避免只检查父链而遗漏分块、二维和行为的悬空引用。
        ObjectNode twoD = (ObjectNode) json.readTree(templateBody.path("twoDJson").asText());
        ObjectNode widget = twoD.putArray("components").addObject().put("instanceId", "source-widget");
        widget.putObject("contentJson").putObject("widget").put("id", "source-widget");
        twoD.putArray("layerTree").addObject().put("id", "source-widget").put("type", "widget");
        templateBody.put("twoDJson", twoD.toString());
        templateBody.put("dependenciesJson", """
                {"resources":[{"id":"source-child","assetId":"source-child","owners":[{"domain":"threeD","ownerType":"layer","ownerKey":"source-layer"}]}],
                 "dataBindings":[{"bindingKey":"source-request","owner":{"domain":"twoD","ownerType":"instance","instanceId":"source-widget"},
                   "source":{"publicRequestKey":"public-original"},
                   "contentJson":{"requestSnapshot":{"id":"source-request","request":{"config":{"publicRequestId":"public-original"}}}}}],
                 "behaviors":[{"owner":{"domain":"threeD","ownerType":"instance","instanceId":"source-child"},
                   "config":{"actionTargetUuid":"source-child","actionTargetWidgetIds":["source-widget"],
                    "parameterSource":{"kind":"widget","id":"source-widget"},
                    "widgetParameterMappings":[{"sourceRequestId":"source-request","targetProperty":"[\\"source-request\\",\\"Params\\",[\\"name\\"],\\"public-original\\"]"}]}}],
                 "deviceBindings":[]}
                """);
        ObjectNode scenePackage = (ObjectNode) json.readTree(templateBody.path("sceneJson").asText());
        scenePackage.putArray("publicRequests").addObject().put("publicRequestKey", "public-original");
        scenePackage.putArray("sceneActions").addObject().putObject("config").put("actionTargetUuid", "source-child");
        templateBody.put("sceneJson", scenePackage.toString());
        var template = service.saveAsTemplateFromSnapshot(templateBody);
        ObjectNode instanceBody = json.createObjectNode().put("templateSceneId", template.get("templateSceneId").toString())
                .put("requestId", "tpl-instance-request").put("name", "实例场景").put("targetSceneType", "local3d");
        // 混合模板携带来源坐标下的三维内容，不允许跨场景类型实例化。
        assertEquals(400, assertThrows(ServiceException.class,
                () -> service.createFromTemplate(instanceBody.deepCopy().put("targetSceneType", "gis"))).getCode());
        var instance = service.createFromTemplate(instanceBody);
        assertEquals("INSTANCE", instance.get("sceneKind"));
        assertEquals("实例场景", service.info(instance.get("sceneId").toString()).get("name"));
        @SuppressWarnings("unchecked") var instanceRevision = (Map<String, Object>) service.info(instance.get("sceneId").toString()).get("currentRevision");
        JsonNode savedThreeD = json.readTree((String) instanceRevision.get("threeDJson"));
        String parent = savedThreeD.path("objects").get(0).path("instanceId").asText();
        String child = savedThreeD.path("objects").get(1).path("instanceId").asText();
        assertNotEquals("source-parent", parent);
        assertNotEquals("source-child", child);
        assertEquals(parent, savedThreeD.path("objects").get(1).path("parentInstanceId").asText());
        assertEquals(child, savedThreeD.path("streaming").path("chunks").get(0).path("objectIds").get(0).asText());
        String layer = savedThreeD.path("layers").get(0).path("layerKey").asText();
        assertNotEquals("source-layer", layer);
        assertEquals(layer, savedThreeD.path("objects").get(1).path("layerKey").asText());
        JsonNode savedTwoD = json.readTree(instanceRevision.get("twoDJson").toString());
        String widgetId = savedTwoD.path("components").get(0).path("instanceId").asText();
        assertNotEquals("source-widget", widgetId);
        assertEquals(widgetId, savedTwoD.path("components").get(0).path("contentJson").path("widget").path("id").asText());
        assertEquals(widgetId, savedTwoD.path("layerTree").get(0).path("id").asText());
        JsonNode savedDependencies = json.readTree(instanceRevision.get("dependenciesJson").toString());
        assertEquals("source-child", savedDependencies.path("resources").get(0).path("id").asText());
        assertEquals("source-child", savedDependencies.path("resources").get(0).path("assetId").asText());
        assertEquals(layer, savedDependencies.path("resources").get(0).path("owners").get(0).path("ownerKey").asText());
        JsonNode binding = savedDependencies.path("dataBindings").get(0);
        assertEquals(widgetId, binding.path("owner").path("instanceId").asText());
        JsonNode savedScene = json.readTree(instanceRevision.get("sceneJson").toString());
        String newPublicId = savedScene.path("publicRequests").get(0).path("publicRequestKey").asText();
        assertNotEquals("public-original", newPublicId);
        assertEquals(newPublicId, binding.path("source").path("publicRequestKey").asText());
        String newBindingId = binding.path("bindingKey").asText();
        assertNotEquals("source-request", newBindingId);
        assertEquals(newBindingId, binding.path("contentJson").path("requestSnapshot").path("id").asText());
        JsonNode action = savedDependencies.path("behaviors").get(0).path("config");
        assertEquals(child, action.path("actionTargetUuid").asText());
        assertEquals(widgetId, action.path("actionTargetWidgetIds").get(0).asText());
        assertEquals(widgetId, action.path("parameterSource").path("id").asText());
        JsonNode mapping = action.path("widgetParameterMappings").get(0);
        assertEquals(newBindingId, mapping.path("sourceRequestId").asText());
        JsonNode parameter = json.readTree(mapping.path("targetProperty").asText());
        assertEquals(newBindingId, parameter.get(0).asText());
        assertEquals(newPublicId, parameter.get(3).asText());
        assertEquals(child, savedScene.path("sceneActions").get(0).path("config").path("actionTargetUuid").asText());
        assertEquals(instance.get("sceneId").toString(), savedThreeD.path("streaming").path("chunks").get(0).path("sceneId").asText());
        assertEquals(instance.get("sceneId"), service.createFromTemplate(instanceBody).get("sceneId"));
        assertEquals(2L, service.page(null, null, null, null, null, null, 1, 10, null, null).getTotal());
        assertEquals("TEMPLATE", service.info(template.get("templateSceneId").toString()).get("sceneKind"));
    }

    @Test void templateInstantiationRequiresOnlineTemplateAndSameTenant() {
        String sourceId = create();
        @SuppressWarnings("unchecked") var revision = (Map<String, Object>) service.info(sourceId).get("currentRevision");
        ObjectNode templateBody = json.createObjectNode().put("sourceSceneId", sourceId).put("sourceRevisionNo", 1)
                .put("requestId", "tpl-instance-guard-source").put("templateName", "状态模板").put("templateType", "INDUSTRY")
                .put("category", "测试").put("saveScope", "all");
        for (String key : java.util.List.of("sceneJson", "threeDJson", "twoDJson", "dependenciesJson")) templateBody.put(key, (String) revision.get(key));
        var template = service.saveAsTemplateFromSnapshot(templateBody);
        ObjectNode instanceBody = json.createObjectNode().put("templateSceneId", template.get("templateSceneId").toString())
                .put("requestId", "tpl-instance-guard").put("name", "受保护实例").put("targetSceneType", "local3d");
        service.changeTemplateStatus(template.get("templateId").toString(), "OFFLINE");
        assertThrows(ServiceException.class, () -> service.createFromTemplate(instanceBody));
        service.changeTemplateStatus(template.get("templateId").toString(), "ONLINE");
        when(access.actor()).thenReturn(new ArtResourceAccess.Actor(9, 9));
        assertThrows(ServiceException.class, () -> service.createFromTemplate(instanceBody));
    }

    @Test void combinedTemplatePageKeepsLegacyAndSnapshotRecords() {
        jdbc.update("INSERT INTO wx_3d_template(id,template_name,template_type,category,resource_belong,template_file_id,status,tenant_id,del_flag,update_time) VALUES(?,?,?,?,?,?,?,?,?,CURRENT_TIMESTAMP)",
                9001L, "旧文件模板", "INDUSTRY", "测试", "MINE", 7001L, "ONLINE", "2", "0");
        jdbc.update("INSERT INTO wx_3d_template(id,template_name,template_type,category,resource_belong,template_file_id,status,tenant_id,del_flag,update_time) VALUES(?,?,?,?,?,?,?,?,?,CURRENT_TIMESTAMP)",
                9002L, "其他租户模板", "INDUSTRY", "测试", "SYSTEM", 7002L, "ONLINE", "3", "0");
        String sourceId = create();
        @SuppressWarnings("unchecked") var revision = (Map<String, Object>) service.info(sourceId).get("currentRevision");
        ObjectNode body = json.createObjectNode().put("sourceSceneId", sourceId).put("sourceRevisionNo", 1)
                .put("requestId", "tpl-request-combined").put("name", "快照模板").put("templateType", "dim3d_template_industry")
                .put("category", "测试").put("saveScope", "all");
        for (String key : java.util.List.of("sceneJson", "threeDJson", "twoDJson", "dependenciesJson")) body.put(key, (String) revision.get(key));
        var snapshot = service.saveAsTemplateFromSnapshot(body);
        var page = service.templatePageCombined(null, "dim3d_template_industry", null, null, null, 1, 10, "templateName", "asc");
        assertEquals(2, page.getTotal());
        assertEquals(java.util.List.of("SNAPSHOT", "LEGACY"), page.getList().stream().map(row -> row.get("recordKind")).toList());
        // 管理分页直接返回快照的创建参数；文件模板没有用于实例化的场景类型。
        assertEquals("all", page.getList().get(0).get("saveScope"));
        assertEquals("local3d", page.getList().get(0).get("sceneType"));
        assertFalse(page.getList().get(1).containsKey("sceneType"));

        // 租户查询得到运营端两种上线模板，独立快照列表不返回来源草稿或四包正文。
        when(access.actor()).thenReturn(new ArtResourceAccess.Actor(9, 3));
        var tenantPage = service.templatePageCombined(null, null, null, null, "ONLINE", 1, 1, "id", "asc");
        assertEquals(2L, tenantPage.getTotal());
        assertEquals("旧文件模板", tenantPage.getList().get(0).get("templateName"));
        var summary = service.templatePage(null, null, null, null, 1, 10).getList().get(0);
        assertEquals(snapshot.get("templateSceneId"), summary.get("templateSceneId"));
        assertFalse(summary.containsKey("sourceSceneId"));
        assertFalse(summary.containsKey("currentRevision"));
        assertEquals(404, assertThrows(ServiceException.class,
                () -> service.templateInfo(snapshot.get("templateId").toString())).getCode());

        when(access.actor()).thenReturn(new ArtResourceAccess.Actor(2, 2));
        service.changeTemplateStatus(snapshot.get("templateId").toString(), "OFFLINE");
        assertEquals(1L, service.templatePage(null, null, null, "OFFLINE", 1, 10).getTotal());
        when(access.actor()).thenReturn(new ArtResourceAccess.Actor(10, 4));
        assertEquals(0L, service.templatePage(null, null, null, null, 1, 10).getTotal());
        assertEquals(0L, service.templatePageCombined(null, null, null, null, "OFFLINE", 1, 10, null, null).getTotal());

        when(access.actor()).thenReturn(new ArtResourceAccess.Actor(2, 2));
        service.removeTemplate(snapshot.get("templateId").toString());
        var afterRemoval = service.templatePageCombined(null, "dim3d_template_industry", null, null, null, 1, 10, null, null);
        assertEquals(1, afterRemoval.getTotal());
        assertEquals("LEGACY", afterRemoval.getList().get(0).get("recordKind"));
        when(access.actor()).thenReturn(new ArtResourceAccess.Actor(9, 3));
        var otherTenant = service.templatePageCombined(null, "dim3d_template_industry", null, null, null, 1, 10, null, null);
        assertEquals(1, otherTenant.getTotal());
        assertEquals("旧文件模板", otherTenant.getList().get(0).get("templateName"));
    }

    @Test void sharedTemplateCanInstantiateAndRevocationBlocksNewRequest() {
        String sourceId = create();
        @SuppressWarnings("unchecked") var revision = (Map<String, Object>) service.info(sourceId).get("currentRevision");
        ObjectNode body = json.createObjectNode().put("sourceSceneId", sourceId).put("sourceRevisionNo", 1)
                .put("requestId", "tpl-share-source").put("templateName", "共享模板").put("templateType", "INDUSTRY")
                .put("category", "测试").put("saveScope", "all");
        for (String key : java.util.List.of("sceneJson", "threeDJson", "twoDJson", "dependenciesJson")) body.put(key, (String) revision.get(key));
        var template = service.saveAsTemplateFromSnapshot(body);
        service.shareTemplate(template.get("templateId").toString(), 1, 3, "share-test");

        when(access.actor()).thenReturn(new ArtResourceAccess.Actor(9, 3));
        ObjectNode instance = json.createObjectNode().put("templateSceneId", template.get("templateSceneId").toString())
                .put("requestId", "shared-instance-1").put("name", "共享实例").put("targetSceneType", "local3d");
        assertEquals("local3d", service.createFromTemplate(instance).get("sceneType"));

        when(access.actor()).thenReturn(new ArtResourceAccess.Actor(2, 2));
        service.revokeTemplateShare(template.get("templateId").toString(), 1, 3, "revoke-test");
        when(access.actor()).thenReturn(new ArtResourceAccess.Actor(9, 3));
        assertThrows(ServiceException.class, () -> service.createFromTemplate(instance.deepCopy().put("requestId", "shared-instance-2")));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM wx_3d_scene_template_share WHERE status='REVOKED'", Integer.class));
    }
}
