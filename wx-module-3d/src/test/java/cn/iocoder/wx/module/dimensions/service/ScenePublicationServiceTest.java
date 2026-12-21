package cn.iocoder.wx.module.dimensions.service;

import cn.iocoder.wx.framework.common.exception.ServiceException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 使用真实 SQL 验证发布幂等、当前指针、撤销、回退和租户边界。 */
class ScenePublicationServiceTest {
    /** 管理页确认书签过期时拒绝首次发布，已提交的请求可以重放原回执。 */
    @Test void publishCurrentChecksBookmarkAndReplaysCommittedRequest() {
        var first = service.publishCurrent("101", 1, "current-1");
        insertRevision(2, 101, 2);
        jdbc.update("UPDATE wx_3d_scene SET current_revision=2 WHERE id=101");
        var replay = service.publishCurrent("101", 1, "current-1");
        assertEquals(first.get("publicationId"), replay.get("publicationId"));
        assertEquals(true, replay.get("alreadyPublished"));
        assertEquals(409, assertThrows(ServiceException.class, () -> service.publishCurrent("101", 1, "stale")).getCode());
        assertEquals(first.get("publicationId"), service.current("101").get("publicationId"));
        assertEquals(2, service.publishCurrent("101", 2, "current-2").get("revisionNo"));
    }

    private ScenePublicationService service;
    private JdbcTemplate jdbc;
    private ArtResourceAccess access;

    @BeforeEach void setup() throws Exception {
        var data = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        jdbc = new JdbcTemplate(data);
        jdbc.execute("CREATE TABLE wx_3d_scene(id BIGINT PRIMARY KEY,tenant_id BIGINT NOT NULL,deleted BOOLEAN DEFAULT FALSE,current_revision INT NOT NULL DEFAULT 1)");
        // 发布服务需要判断场景是否为模板快照，测试结构与正式授权边界保持一致。
        jdbc.execute("CREATE TABLE wx_3d_scene_template(tenant_id BIGINT,template_scene_id BIGINT)");
        jdbc.execute("CREATE TABLE wx_3d_scene_revision(id BIGINT PRIMARY KEY,tenant_id BIGINT NOT NULL,scene_id BIGINT NOT NULL,revision_no INT NOT NULL,schema_version INT NOT NULL,scene_json LONGTEXT NOT NULL,three_d_json LONGTEXT NOT NULL,two_d_json LONGTEXT NOT NULL,dependencies_json LONGTEXT NOT NULL,content_hash CHAR(64))");
        String schema = Files.readString(Path.of("../deploy/test148/migrations/data09/001-scene-publication.up.sql"))
                .replace("ENGINE=InnoDB DEFAULT CHARSET=utf8mb4", "");
        for (String sql : schema.split(";")) if (!sql.isBlank()) jdbc.execute(sql);
        String auditSchema = Files.readString(Path.of("../deploy/test148/migrations/data09/003-publication-audit.up.sql"))
                .replace("ENGINE=InnoDB DEFAULT CHARSET=utf8mb4", "");
        for (String sql : auditSchema.split(";")) if (!sql.isBlank()) jdbc.execute(sql);
        String referenceSchema = Files.readString(Path.of("../deploy/test148/migrations/data09/004-publication-resource.up.sql"))
                .replace("ENGINE=InnoDB DEFAULT CHARSET=utf8mb4", "").replace(" COLLATE utf8mb4_bin", "");
        for (String sql : referenceSchema.split(";")) if (!sql.isBlank()) jdbc.execute(sql);
        // 旧票据与历史资源均按网页平台回填。
        jdbc.execute("ALTER TABLE wx_3d_scene_publication_resource ADD COLUMN platform VARCHAR(32) DEFAULT 'WebGL' NOT NULL");
        jdbc.execute("CREATE TABLE wx_3d_resource(id BIGINT PRIMARY KEY,resource_scope VARCHAR(32),tenant_id VARCHAR(20),resource_type VARCHAR(20),current_revision BIGINT,del_flag CHAR,content_state VARCHAR(16))");
        jdbc.execute("CREATE TABLE wx_3d_resource_operation(id VARCHAR(36) PRIMARY KEY,resource_id BIGINT,committed_revision BIGINT,resource_scope VARCHAR(32),tenant_id VARCHAR(20),status VARCHAR(16),after_snapshot LONGTEXT)");
        jdbc.execute("CREATE TABLE wx_infra_file(id BIGINT PRIMARY KEY,config_id BIGINT,tenant_id BIGINT,visibility_scope VARCHAR(32),path VARCHAR(512),type VARCHAR(128),size INT,deleted INT DEFAULT 0)");
        jdbc.execute("CREATE TABLE wx_infra_file_config(id BIGINT PRIMARY KEY,storage INT,config VARCHAR(4096),deleted INT DEFAULT 0)");
        access = mock(ArtResourceAccess.class);
        when(access.actor()).thenReturn(new ArtResourceAccess.Actor(2, 2));
        var target = new ScenePublicationService();
        ReflectionTestUtils.setField(target, "jdbc", jdbc);
        ReflectionTestUtils.setField(target, "access", access);
        var dependencies = new ScenePublicationDependencyService();
        ReflectionTestUtils.setField(dependencies, "jdbc", jdbc);
        ReflectionTestUtils.setField(dependencies, "parser", new ArtResourceManifestVerifier());
        var images = new ScenePublicationImageService();
        ReflectionTestUtils.setField(images, "jdbc", jdbc);
        ReflectionTestUtils.setField(dependencies, "images", images);
        ReflectionTestUtils.setField(target, "dependencies", dependencies);
        var factory = new ProxyFactory(target);
        factory.addAdvice(new TransactionInterceptor(new DataSourceTransactionManager(data), new AnnotationTransactionAttributeSource()));
        service = (ScenePublicationService) factory.getProxy();
        jdbc.update("INSERT INTO wx_3d_scene(id,tenant_id,deleted) VALUES(?,?,FALSE)", 101L, 2L);
        insertRevision(1, 101, 1);
    }

    private void insertRevision(long id, long sceneId, int revisionNo) {
        jdbc.update("INSERT INTO wx_3d_scene_revision(id,tenant_id,scene_id,revision_no,schema_version,scene_json,three_d_json,two_d_json,dependencies_json,content_hash) VALUES(?,?,?,?,?,?,?,?,?,?)",
                id, 2L, sceneId, revisionNo, 1, "{}", "{}", "{}", "{\"resources\":[]}",
                SceneRevisionContentHasher.sha256(1, "{}", "{}", "{}", "{\"resources\":[]}"));
    }

    @Test void currentPublishChecksConfirmedRevisionAndDoesNotChangeHistoricalPublishing() {
        insertRevision(2, 101, 2);
        jdbc.update("UPDATE wx_3d_scene SET current_revision=2 WHERE id=101");
        assertEquals(409, assertThrows(ServiceException.class, () -> service.publishCurrent("101", 1, "old-confirmation")).getCode());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM wx_3d_scene_publication", Integer.class));
        assertEquals(1, service.publish("101", 1, "explicit-history").get("revisionNo"));
    }

    @Test void currentPublishReusesRevisionAndRetainsReplayAfterPointerChanges() {
        var first = service.publishCurrent("101", 1, "first");
        assertEquals(false, first.get("alreadyPublished"));
        var reused = service.publishCurrent("101", 1, "reuse");
        assertEquals(first.get("publicationId"), reused.get("publicationId"));
        assertEquals(true, reused.get("alreadyPublished"));
        insertRevision(2, 101, 2);
        jdbc.update("UPDATE wx_3d_scene SET current_revision=2 WHERE id=101");
        var next = service.publishCurrent("101", 2, "second");
        assertNotEquals(first.get("publicationId"), next.get("publicationId"));
        assertEquals(first.get("publicationId"), service.publishCurrent("101", 1, "reuse").get("publicationId"));
        assertEquals(409, assertThrows(ServiceException.class, () -> service.publishCurrent("101", 2, "reuse")).getCode());
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM wx_3d_scene_publication", Integer.class));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM wx_3d_scene_publication_audit WHERE action='PUBLISH_REUSE'", Integer.class));
    }

    @Test void currentPublishRejectsCrossTenantAndRevokedReplay() {
        var first = service.publishCurrent("101", 1, "first");
        service.revoke(first.get("publicationId").toString(), "test");
        assertEquals(409, assertThrows(ServiceException.class, () -> service.publishCurrent("101", 1, "first")).getCode());
        var next = service.publishCurrent("101", 1, "after-revocation");
        assertNotEquals(first.get("publicationId"), next.get("publicationId"));
        when(access.actor()).thenReturn(new ArtResourceAccess.Actor(3, 3));
        assertEquals(404, assertThrows(ServiceException.class, () -> service.publishCurrent("101", 1, "foreign")).getCode());
    }

    @Test void publishIsIdempotentAndKeepsOnlyOneCurrentPointer() {
        var first = service.publish("101", 1, "pub-1");
        var replay = service.publish("101", 1, "pub-1");
        assertEquals(first.get("publicationId"), replay.get("publicationId"));

        insertRevision(2, 101, 2);
        var second = service.publish("101", 2, "pub-2");
        assertNotEquals(first.get("publicationId"), second.get("publicationId"));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM wx_3d_scene_publication WHERE current_flag=1", Integer.class));
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM wx_3d_scene_publication", Integer.class));
        assertEquals(2, service.current("101").get("revisionNo"));
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM wx_3d_scene_publication_audit WHERE action='PUBLISH'", Integer.class));
    }

    @Test void rejectCrossTenantAndMismatchedReplay() {
        service.publish("101", 1, "pub-1");
        insertRevision(2, 101, 2);
        assertThrows(ServiceException.class, () -> service.publish("101", 2, "pub-1"));
        when(access.actor()).thenReturn(new ArtResourceAccess.Actor(9, 3));
        assertThrows(ServiceException.class, () -> service.current("101"));
        assertThrows(ServiceException.class, () -> service.publish("101", 1, "tenant-3"));
    }

    @Test void revokeAndRollbackPreserveImmutableHistory() {
        var first = service.publish("101", 1, "pub-1");
        service.revoke(first.get("publicationId").toString(), "撤销测试");
        assertThrows(ServiceException.class, () -> service.current("101"));
        var rollback = service.rollback(first.get("publicationId").toString(), "pub-rollback");
        assertNotEquals(first.get("publicationId"), rollback.get("publicationId"));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM wx_3d_scene_publication WHERE current_flag=1 AND status='PUBLISHED'", Integer.class));
        assertEquals("REVOKED", jdbc.queryForObject("SELECT status FROM wx_3d_scene_publication WHERE publication_id=?", String.class, first.get("publicationId")));
    }

    @Test void invalidDependencySnapshotCannotBePublished() {
        jdbc.update("UPDATE wx_3d_scene_revision SET dependencies_json=? WHERE scene_id=? AND revision_no=?", "[]", 101L, 1);
        assertThrows(ServiceException.class, () -> service.publish("101", 1, "invalid-dependencies"));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM wx_3d_scene_publication", Integer.class));
    }

    @Test void missingResourceDependencyCannotBecomeCurrentPublication() {
        jdbc.update("UPDATE wx_3d_scene_revision SET dependencies_json=?,content_hash=NULL WHERE scene_id=101",
                "{\"resources\":[{\"resourceKey\":\"model-1\",\"assetId\":\"999\",\"kind\":\"unity-model\"}]}");
        assertEquals(409, assertThrows(ServiceException.class, () -> service.publish("101", 1, "missing-resource")).getCode());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM wx_3d_scene_publication", Integer.class));
    }

    @Test void nonEmptyStoredHashMustMatchFourPackagesBeforePublishing() {
        jdbc.update("UPDATE wx_3d_scene_revision SET content_hash=? WHERE scene_id=101", "f".repeat(64));
        assertEquals(409, assertThrows(ServiceException.class, () -> service.publish("101", 1, "wrong-source-hash")).getCode());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM wx_3d_scene_publication", Integer.class));
    }

    @Test void snapshotReadReturnsPublishedDependencyWithoutFollowingDraft() {
        var published = service.publish("101", 1, "snapshot-1");
        jdbc.update("UPDATE wx_3d_scene_revision SET dependencies_json=? WHERE scene_id=? AND revision_no=?", "{\"resources\":[\"changed\"]}", 101L, 1);
        var snapshot = service.readSnapshot(published.get("publicationId").toString());
        assertEquals("{\"resources\":[]}", snapshot.get("dependencySnapshot"));
    }

    /** 实际查询已提交快照，验证单端锁定两项，双端锁定四项，不能用另一端编号冒充。 */
    @Test void lightingRevisionFollowsExactlyDeclaredPlatforms() throws Exception {
        var json=new ObjectMapper();
        var resolver=new ScenePublicationDependencyService();
        ReflectionTestUtils.setField(resolver,"jdbc",jdbc);
        ReflectionTestUtils.setField(resolver,"parser",new ArtResourceManifestVerifier());
        var root=json.createObjectNode();
        var model=root.putArray("resources").addObject().put("resourceKey","model/29").put("kind","unity-model");
        var manifests=root.putObject("lightingTemplate").put("lightingResourceKey","scene-lighting/park").putObject("platformManifests");
        var both=json.createObjectNode();
        for (String platform:java.util.List.of("StandaloneWindows64","WebGL")) {
            long id=platform.equals("WebGL")?101:201;
            model.put("assetId",Long.toString(id));
            manifests.removeAll();
            var manifest=manifests.putObject(platform).put("lightmapsMode","NonDirectional");
            manifest.putArray("requiredCapabilities").add("baked-color");
            var entries=manifest.putArray("resources");
            for (String key:java.util.List.of("model/29","scene-lighting/park")) {
                boolean light=key.startsWith("scene-lighting/");
                resource(id,"0",platform,light);
                entries.addObject().put("resourceKey",key).put("assetId",Long.toString(id++)).put("revision","1")
                        .put("contentHash","a".repeat(64)).put("manifestSha256","b".repeat(64));
            }
            var pins=resolver.lightingPins(root,2,null);
            assertEquals(2,pins.size());
            assertTrue(pins.stream().allMatch(pin->pin.platform().equals(platform)));
            both.set(platform,manifest);
        }
        manifests.setAll(both);
        assertEquals(4,resolver.lightingPins(root,2,null).size());
        model.put("assetId","201");
        assertThrows(ServiceException.class,()->resolver.lightingPins(root,2,null));
        manifests.remove("WebGL");
        ((com.fasterxml.jackson.databind.node.ArrayNode)manifests.path("StandaloneWindows64").path("resources")).remove(0);
        assertThrows(ServiceException.class,()->resolver.lightingPins(root,2,null));
    }

    /** 停发后仍按服务器冻结的网页光照证明锁定旧修订，禁止借用其他组合或冒充基础清单。 */
    @Test void existingProbeSceneUsesFrozenProofAfterWithdrawal() throws Exception {
        var json = new ObjectMapper();
        var resolver = new ScenePublicationDependencyService();
        ReflectionTestUtils.setField(resolver, "jdbc", jdbc);
        ReflectionTestUtils.setField(resolver, "parser", new ArtResourceManifestVerifier());
        var root = json.createObjectNode();
        root.putArray("resources").addObject().put("resourceKey","model/29").put("kind","unity-model").put("assetId","101");
        var lighting = root.putObject("lightingTemplate").put("lightingResourceKey","scene-lighting/park")
                .put("templateSceneId","450").put("templateVersionNo",1);
        var web = lighting.putObject("platformManifests").putObject("WebGL").put("lightmapsMode","NonDirectional");
        var caps = web.putArray("requiredCapabilities").add("baked-color").add("light-probes").add("reflection-probes");
        var entries = web.putArray("resources");
        for (long id : java.util.List.of(101L,102L)) {
            resource(id,"0","WebGL",id==102);
            entries.addObject().put("resourceKey",id==102?"scene-lighting/park":"model/29")
                    .put("assetId",Long.toString(id)).put("revision","1")
                    .put("contentHash","a".repeat(64)).put("manifestSha256","b".repeat(64));
        }
        assertThrows(ServiceException.class, () -> resolver.lightingPins(root,2,null));
        var snapshot = json.readTree(jdbc.queryForObject(
                "SELECT after_snapshot FROM wx_3d_resource_operation WHERE resource_id=102", String.class));
        var proof = ((com.fasterxml.jackson.databind.node.ObjectNode)snapshot.get("resource")).putObject("lightingProfile");
        proof.put("resourceKey","scene-lighting/park").put("lightmapsMode","NonDirectional");
        proof.set("requiredCapabilities",caps.deepCopy());
        jdbc.update("UPDATE wx_3d_resource_operation SET after_snapshot=? WHERE resource_id=102",snapshot.toString());
        assertEquals(2, resolver.lightingPins(root,2,null).size());
        assertEquals(2, resolver.resolve(root.toString(),2,null).size());
        caps.remove(2);
        assertThrows(ServiceException.class, () -> resolver.lightingPins(root,2,null));
        caps.remove(1);
        assertThrows(ServiceException.class, () -> resolver.lightingPins(root,2,null));
        caps.add("light-probes").add("reflection-probes");
        ((com.fasterxml.jackson.databind.node.ObjectNode) entries.get(1)).put("manifestSha256","c".repeat(64));
        assertThrows(ServiceException.class, () -> resolver.lightingPins(root,2,null));
    }

    private void resource(long id, String owner) throws Exception {
        resource(id,owner,"WebGL",false);
    }

    private void resource(long id, String owner,String platform,boolean light) throws Exception {
        String scope = "0".equals(owner) ? "GLOBAL_SYSTEM" : "TENANT_SHARED";
        jdbc.update("INSERT INTO wx_3d_resource VALUES(?,?,?,?,1,'0','READY')", id, scope, owner,light?"LIGHTING":"MODEL");
        var snapshot = new ObjectMapper().createObjectNode();
        snapshot.putObject("resource").put("id", Long.toString(id)).put("current_revision", "1")
                .put("content_hash", "a".repeat(64)).put("manifest_sha256", "b".repeat(64))
                .put("content_state", "READY").put("del_flag", "0").put("content_format", light?ArtResourceManifestVerifier.LIGHTING:"unity.assetbundle.v1")
                .put("platform", platform).put("app_compatibility", "test").put("storage_prefix", "resources/frozen/").put("manifest_path", "manifest.json");
        jdbc.update("INSERT INTO wx_3d_resource_operation VALUES(?,?,1,?,?,'COMMITTED',?)", "op-" + id, id, scope, owner, snapshot.toString());
    }

    private void dependencies(String resources) {
        // 此处模拟保存后的修订原文，清空共享摘要以覆盖兼容期按原文计算的分支。
        jdbc.update("UPDATE wx_3d_scene_revision SET dependencies_json=?,content_hash=NULL WHERE scene_id=101", "{\"resources\":" + resources + "}");
    }

    @Test void freezesSharedResourceOncePerKeyAndReplayIgnoresCurrentChanges() throws Exception {
        resource(21, "2");
        dependencies("[{\"resourceKey\":\"one\",\"assetId\":\"21\",\"kind\":\"unity-model\"},{\"resourceKey\":\"two\",\"assetId\":\"21\",\"kind\":\"unity-model\"}]");
        var first = service.publish("101", 1, "with-resources");
        jdbc.update("UPDATE wx_3d_resource SET current_revision=2 WHERE id=21");
        assertEquals(first.get("publicationId"), service.publish("101", 1, "with-resources").get("publicationId"));
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM wx_3d_scene_publication_resource", Integer.class));
        assertEquals(1L, jdbc.queryForObject("SELECT MIN(resource_revision) FROM wx_3d_scene_publication_resource", Long.class));
        assertEquals(2, service.readSnapshot(first.get("publicationId").toString()).get("indexVersion"));
    }

    @Test void invalidDependenciesLeavePreviousPublicationUntouched() throws Exception {
        resource(21, "2"); resource(31, "3");
        var before = service.publish("101", 1, "before-invalid");
        for (String resource : new String[]{
                "{\"resourceKey\":\"x\",\"assetId\":\"31\",\"kind\":\"unity-model\"}",
                "{\"resourceKey\":\"x\",\"assetId\":\"21\",\"kind\":\"unity-model\",\"revision\":\"2\"}",
                "{\"resourceKey\":\"x\",\"assetId\":\"21\",\"kind\":\"unity-model\",\"contentHash\":\"" + "c".repeat(64) + "\"}",
                "{\"resourceKey\":\"x\",\"assetId\":\"21\",\"kind\":\"image\"}"}) {
            dependencies("[" + resource + "]");
            assertEquals(409, assertThrows(ServiceException.class, () -> service.publish("101", 1, "invalid-new")).getCode());
            assertEquals(before.get("publicationId"), service.current("101").get("publicationId"));
        }
        dependencies("[{\"resourceKey\":\"x\",\"assetId\":\"21\",\"kind\":\"unity-model\"},{\"resourceKey\":\"x\",\"assetId\":\"21\",\"kind\":\"unity-model\"}]");
        assertThrows(ServiceException.class, () -> service.publish("101", 1, "duplicate-key"));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM wx_3d_scene_publication_resource", Integer.class));
    }

    @Test void rollbackReusesPinnedResourceRevisionAndKeepsHistoricalReferences() throws Exception {
        resource(11, "0");
        dependencies("[{\"resourceKey\":\"global\",\"assetId\":\"11\",\"kind\":\"unity-model\"}]");
        var first = service.publish("101", 1, "original-resource");
        jdbc.update("UPDATE wx_3d_resource SET current_revision=2 WHERE id=11");
        service.revoke(first.get("publicationId").toString(), "回退测试");
        var restored = service.rollback(first.get("publicationId").toString(), "restore-resource");
        assertNotEquals(first.get("publicationId"), restored.get("publicationId"));
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM wx_3d_scene_publication_resource WHERE resource_revision=1", Integer.class));
    }

    /** 图片通过可信文件号进入固定快照。跨租户与私有上传继续被拒绝。 */
    @Test void publicationAcceptsBoundImageButRejectsAnotherTenantsImage() {
        jdbc.update("INSERT INTO wx_infra_file_config(id,storage,config) VALUES(?,?,?)", 1L, 20, "{}");
        jdbc.update("INSERT INTO wx_infra_file(id,config_id,tenant_id,visibility_scope,path,type,size) VALUES(?,?,?,?,?,?,?)",
                51L, 1L, 2L, "TENANT", "images/test-a.png", "image/png", 100);
        jdbc.update("INSERT INTO wx_infra_file(id,config_id,tenant_id,visibility_scope,path,type,size) VALUES(?,?,?,?,?,?,?)",
                52L, 1L, 3L, "TENANT", "images/test-b.png", "image/png", 100);
        dependencies("[{\"resourceKey\":\"preview-image\",\"assetId\":\"51\",\"kind\":\"image\"}]");
        var publication = service.publish("101", 1, "publication-image");
        assertEquals(publication.get("publicationId"), service.current("101").get("publicationId"));
        dependencies("[{\"resourceKey\":\"another-image\",\"assetId\":\"52\",\"kind\":\"image\"}]");
        assertEquals(409, assertThrows(ServiceException.class, () -> service.publish("101", 1, "foreign-image")).getCode());
        assertEquals(publication.get("publicationId"), service.current("101").get("publicationId"));
    }

    @Test void referenceWriteFailureRollsBackNewPointerAndAudit() throws Exception {
        resource(21, "2");
        var before = service.publish("101", 1, "before-write-failure");
        dependencies("[{\"resourceKey\":\"deny\",\"assetId\":\"21\",\"kind\":\"unity-model\"}]");
        jdbc.execute("ALTER TABLE wx_3d_scene_publication_resource ADD CONSTRAINT injected_failure CHECK (resource_key<>'deny')");
        assertThrows(RuntimeException.class, () -> service.publish("101", 1, "failed-write"));
        assertEquals(before.get("publicationId"), service.current("101").get("publicationId"));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM wx_3d_scene_publication", Integer.class));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM wx_3d_scene_publication_audit", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM wx_3d_scene_publication_resource", Integer.class));
    }

    @Test void explicitHistoricalRevisionDoesNotFollowCurrentResource() throws Exception {
        resource(21, "2");
        jdbc.update("UPDATE wx_3d_resource SET current_revision=2 WHERE id=21");
        dependencies("[{\"resourceKey\":\"old\",\"assetId\":\"21\",\"kind\":\"unity-model\",\"revision\":\"1\",\"contentHash\":\"" + "a".repeat(64) + "\",\"manifestSha256\":\"" + "b".repeat(64) + "\"}]");
        service.publish("101", 1, "explicit-old");
        assertEquals(1L, jdbc.queryForObject("SELECT resource_revision FROM wx_3d_scene_publication_resource", Long.class));
    }

    @Test void resourceAvailabilityAndCommittedScopeAreRechecked() throws Exception {
        resource(21, "2");
        dependencies("[{\"resourceKey\":\"model\",\"assetId\":\"21\",\"kind\":\"unity-model\"}]");
        for (String mutation : new String[]{"UPDATE wx_3d_resource SET del_flag='1'", "UPDATE wx_3d_resource SET content_state='PENDING'",
                "UPDATE wx_3d_resource_operation SET status='VERIFYING'", "UPDATE wx_3d_resource_operation SET tenant_id='3'"}) {
            jdbc.update(mutation);
            assertThrows(ServiceException.class, () -> service.publish("101", 1, "unavailable"));
            jdbc.update("UPDATE wx_3d_resource SET del_flag='0',content_state='READY'");
            jdbc.update("UPDATE wx_3d_resource_operation SET status='COMMITTED',tenant_id='2'");
        }
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM wx_3d_scene_publication", Integer.class));
    }

    @Test void duplicateJsonAndOversizedDependencySetsFailClosed() {
        jdbc.update("UPDATE wx_3d_scene_revision SET content_hash=NULL,dependencies_json=?", "{\"resources\":[],\"resources\":[]}");
        assertThrows(ServiceException.class, () -> service.publish("101", 1, "duplicate-json"));
        var array = new ObjectMapper().createArrayNode();
        for (int i = 0; i < 257; i++) array.addObject().put("resourceKey", "key-" + i).put("assetId", "21").put("kind", "unity-model");
        dependencies(array.toString());
        assertThrows(ServiceException.class, () -> service.publish("101", 1, "too-many-resources"));
    }
}
