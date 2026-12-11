package cn.iocoder.wx.module.dimensions.service;

import cn.iocoder.wx.framework.common.exception.ServiceException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.util.ReflectionTestUtils;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 使用真实SQL执行验证范围过滤和幂等回滚；生产DDL另有MySQL演练证据。 */
class ArtResourceServiceTest {
    private static final String SHARED_ID = "bb368685-504e-48e8-834e-58f9f79f31ed";
    private ArtResourceService service;private ArtResourceAccess access;private JdbcTemplate db;private ObjectMapper json=new ObjectMapper();
    private ArtResourceObjectStore store;private ArtResourceDownloadSigner signer;
    private cn.iocoder.wx.framework.security.core.service.SecurityFrameworkService security;
    private final ArtResourceManifestVerifier verifier=new ArtResourceManifestVerifier();
    @BeforeEach void setup(){
        var data=new DriverManagerDataSource("jdbc:h2:mem:"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1","sa","");
        db=new JdbcTemplate(data);service=new ArtResourceService();access=mock(ArtResourceAccess.class);when(access.actor()).thenReturn(new ArtResourceAccess.Actor(10,2));
        signer=mock(ArtResourceDownloadSigner.class);when(signer.sign(anyString(),anyString())).thenReturn(Map.of("manifestUrl","https://example.invalid/manifest.json","downloadExpiresAt","2030-01-01T00:00:00Z"));
        store=mock(ArtResourceObjectStore.class);
        ReflectionTestUtils.setField(service,"store",store);ReflectionTestUtils.setField(service,"verifier",verifier);
        ReflectionTestUtils.setField(service,"modelVerifier",new ModelResourceManifestVerifier());
        ReflectionTestUtils.setField(service,"jdbc",db);ReflectionTestUtils.setField(service,"access",access);ReflectionTestUtils.setField(service,"signer",signer);ReflectionTestUtils.setField(service,"json",json);ReflectionTestUtils.setField(service,"transactions",new DataSourceTransactionManager(data));
        db.execute("CREATE TABLE wx_3d_resource(id BIGINT PRIMARY KEY,resource_name VARCHAR(150),resource_type VARCHAR(20),asset_name VARCHAR(150),resource_relative_path VARCHAR(255),resource_scope VARCHAR(20),tenant_id VARCHAR(20),content_state VARCHAR(16),current_revision BIGINT DEFAULT 0,content_hash VARCHAR(64),manifest_sha256 VARCHAR(64),storage_prefix VARCHAR(512),manifest_path VARCHAR(512),platform VARCHAR(20),content_format VARCHAR(32),app_compatibility VARCHAR(128),create_by BIGINT,del_flag CHAR DEFAULT '0')");
        db.execute("ALTER TABLE wx_3d_resource ADD upload_source VARCHAR(20)");
        db.execute("ALTER TABLE wx_3d_resource ADD unity_project_key VARCHAR(64)");
        db.execute("ALTER TABLE wx_3d_resource ADD unity_resource_id BIGINT");
        db.execute("ALTER TABLE wx_3d_resource ADD unity_prefab_guid VARCHAR(32)");
        security = mock(cn.iocoder.wx.framework.security.core.service.SecurityFrameworkService.class);
        when(security.hasPermission(anyString())).thenReturn(true);
        when(access.unityModelScope(any())).thenReturn("TENANT_SHARED");
        ReflectionTestUtils.setField(service, "security", security);
        // 绑定回归聚焦模型操作；共享包本身的登记和归属由包服务测试独立验证。
        ReflectionTestUtils.setField(service, "packages", mock(ArtResourcePackageService.class));
        ReflectionTestUtils.setField(service, "modelWriter", mock(Dim3dModelWriteService.class));
        // 内存库按同一生成表达式和有效编号唯一约束验证查询、跨租户隔离及并发新建。
        db.execute("ALTER TABLE wx_3d_resource ADD unity_active_resource_id BIGINT GENERATED ALWAYS AS (CASE WHEN del_flag='0' THEN unity_resource_id ELSE NULL END)");
        db.execute("CREATE UNIQUE INDEX test_unity_binding ON wx_3d_resource(resource_scope,tenant_id,unity_project_key,unity_active_resource_id)");
        db.execute("CREATE TABLE wx_3d_model(id BIGINT PRIMARY KEY,resource_id BIGINT,tenant_id VARCHAR(20),resource_belong VARCHAR(16),data_user_id BIGINT,create_by BIGINT,del_flag CHAR DEFAULT '0')");
        db.execute("CREATE TABLE wx_3d_resource_operation(id VARCHAR(36) PRIMARY KEY,resource_id BIGINT,operation_type VARCHAR(16),resource_scope VARCHAR(20),tenant_id VARCHAR(20),operator_id BIGINT,request_hash VARCHAR(64),expected_revision BIGINT,committed_revision BIGINT,status VARCHAR(16) DEFAULT 'UPLOADING',storage_prefix VARCHAR(512),candidate_descriptor VARCHAR(4096),after_snapshot CLOB,expires_at TIMESTAMP,error_code VARCHAR(64))");
        for(long id:List.of(11L,21L,31L,41L,51L))db.update("INSERT INTO wx_3d_resource(id,resource_name,resource_type,resource_scope,tenant_id,content_state,current_revision,content_hash,manifest_sha256,storage_prefix,manifest_path,content_format,platform,app_compatibility,del_flag) VALUES(?,'汽车','MODEL',?,?,?,1,?,?,'resources/a/','manifest.json','unity.assetbundle.v1','WebGL','test',?)",id,id==11?"GLOBAL_SYSTEM":id==41?null:"TENANT_SHARED",id==11?"0":id==31?"3":"2",id==41?"LEGACY":"READY","a".repeat(64),"b".repeat(64),id==51?"1":"0");
    }
    @Test void visibleListIncludesGlobalAndOwnOnly(){var page=service.page(1,20);assertEquals(2L,page.get("total"));assertEquals(2,((List<?>)page.get("list")).size());}
    @Test void ownAndGlobalCurrentReadable(){assertEquals("11",service.current("11").get("resourceId"));assertEquals("21",service.current("21").get("resourceId"));}
    @Test void artifactEntriesRequireExplicitClientFormat() {
        db.update("UPDATE wx_3d_resource SET content_format=? WHERE id=21", ArtResourceBindingManifest.FORMAT);
        db.execute("CREATE TABLE wx_3d_art_source(resource_id BIGINT,directory_id BIGINT)");
        // 复用绑定测试已建的目录表，仅补充批量资源展示需要的名称列。
        db.execute("ALTER TABLE wx_3d_model ADD model_name VARCHAR(150)");
        db.update("INSERT INTO wx_3d_art_source VALUES(21,121)");
        db.update("INSERT INTO wx_3d_model(id,resource_id,model_name,tenant_id,del_flag) VALUES(121,21,'目录显示名','2','0')");
        assertThrows(ServiceException.class, () -> service.current("21"));
        assertThrows(ServiceException.class, () -> service.current("21", "unity.assetbundle.v1"));
        assertEquals(ArtResourceBindingManifest.FORMAT, service.current("21", "unity.assetbundle.v1,unity.assetbundle-set.v1").get("contentFormat"));
        assertEquals("目录显示名", service.current("21", "unity.assetbundle-set.v1").get("resourceName"));
        verify(signer, times(2)).sign(anyString(), anyString());
    }
    @Test void otherTenantAndLegacyAndDeletedHidden(){for(String id:List.of("31","41","51"))assertThrows(ServiceException.class,()->service.current(id));}
    @Test void numericOverflowAndPagingRejected(){assertThrows(ServiceException.class,()->service.current("9223372036854775808"));assertThrows(ServiceException.class,()->service.page(0,20));assertThrows(ServiceException.class,()->service.page(1,101));}
    @Test void createReplayDoesNotAllocateSecondResource()throws Exception{var body=json.readTree(create());var first=service.create(body);assertEquals(first.get("resourceId"),service.create(body).get("resourceId"));assertEquals(6,db.queryForObject("SELECT COUNT(*) FROM wx_3d_resource",Integer.class));}
    /** 同项目同本地编号只创建一次，重试使用同一操作，其他资产的同号明确报冲突。 */
    @Test void unityCreateKeepsOneResourceAndRejectsDifferentPrefab() throws Exception {
        var body = unityCreate();
        var first = service.createUnity(body);
        assertEquals("TENANT_SHARED", first.get("resourceScope"));
        assertEquals(first.get("resourceId"), service.createUnity(body).get("resourceId"));

        var duplicate = body.deepCopy().put("operationId", UUID.randomUUID().toString());
        assertEquals(2030001022, assertThrows(ServiceException.class, () -> service.createUnity(duplicate)).getCode());
        duplicate.put("unityPrefabGuid", "b".repeat(32));
        assertEquals(2030001023, assertThrows(ServiceException.class, () -> service.createUnity(duplicate)).getCode());
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM wx_3d_resource WHERE unity_resource_id=23", Integer.class));
    }
    /** 重放过期的工作台操作只续期原文件计划和编号，已提交操作不再次进入上传。 */
    @Test void unityCreateResumesAfterExpiryWithoutNewResource() throws Exception {
        var body = unityCreate();
        var first = service.createUnity(body);
        db.update("UPDATE wx_3d_resource_operation SET expires_at=?,status='FAILED'",
                java.sql.Timestamp.valueOf(java.time.LocalDateTime.now(java.time.ZoneOffset.UTC).minusHours(2)));
        assertEquals("EXPIRED", service.operation(body.path("operationId").asText()).get("status"));
        var resumed = service.createUnity(body);
        assertEquals("FAILED", resumed.get("status"));
        assertEquals(first.get("resourceId"), resumed.get("resourceId"));
        db.update("UPDATE wx_3d_resource_operation SET status='COMMITTED',committed_revision=1");
        assertEquals("COMMITTED", service.createUnity(body).get("status"));
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM wx_3d_resource WHERE unity_resource_id=23", Integer.class));
    }

    /** 匹配保留输入顺序，当前项目与租户外的编号不返回资源身份，修订变化拒绝旧替换。 */
    @Test void unityMatchingChecksDirectoryProjectOwnerPrefabAndRevision() throws Exception {
        var body = unityCreate();
        var first = service.createUnity(body);
        String id = (String) first.get("resourceId");
        db.update("UPDATE wx_3d_resource SET content_state='READY',current_revision=2,content_format='unity.assetbundle.v1' WHERE id=?", id);
        var batch = json.createObjectNode().put("unityProjectKey", "test-project");
        var items = batch.putArray("items");
        items.addObject().put("unityResourceId", "23").put("unityPrefabGuid", "a".repeat(32));
        items.addObject().put("unityResourceId", "23").put("unityPrefabGuid", "b".repeat(32));
        items.addObject().put("unityResourceId", "0").put("unityPrefabGuid", "a".repeat(32));
        assertEquals("UNAVAILABLE", json.valueToTree(service.matchUnity(batch)).path("items").get(0).path("status").asText());
        db.update("INSERT INTO wx_3d_model(id,resource_id,tenant_id,resource_belong,create_by) VALUES(1,?,'2','MINE',10)", id);
        var matches = json.valueToTree(service.matchUnity(batch)).path("items");
        assertEquals("MATCHED", matches.get(0).path("status").asText());
        assertEquals(id, matches.get(0).path("resourceId").asText());
        assertEquals("2", matches.get(0).path("currentRevision").asText());
        assertEquals("BINDING_CONFLICT", matches.get(1).path("status").asText());
        assertEquals("MISSING", matches.get(2).path("status").asText());

        var replace = body.deepCopy().put("operationId", UUID.randomUUID().toString())
                .put("operationType", "REPLACE").put("resourceId", id).put("expectedRevision", "1");
        replace.remove("metadata");
        assertEquals(2030001003, assertThrows(ServiceException.class, () -> service.createUnity(replace)).getCode());
        replace.put("expectedRevision", "2");
        assertEquals(id, service.createUnity(replace).get("resourceId"));

        var originalOperation = replace.path("operationId").asText();
        when(access.actor()).thenReturn(new ArtResourceAccess.Actor(11, 2));
        assertEquals(id, json.valueToTree(service.matchUnity(batch)).path("items").get(0).path("resourceId").asText());
        assertEquals(2030001001, assertThrows(ServiceException.class, () -> service.operation(originalOperation)).getCode());
        replace.put("operationId", UUID.randomUUID().toString());
        assertEquals(id, service.createUnity(replace).get("resourceId"));
        var duplicate = body.deepCopy().put("operationId", UUID.randomUUID().toString());
        assertEquals(2030001022, assertThrows(ServiceException.class, () -> service.createUnity(duplicate)).getCode());

        when(access.actor()).thenReturn(new ArtResourceAccess.Actor(21, 3));
        assertEquals("MISSING", json.valueToTree(service.matchUnity(batch)).path("items").get(0).path("status").asText());
        String otherId = (String) service.createUnity(body.deepCopy().put("operationId", UUID.randomUUID().toString())).get("resourceId");
        assertNotEquals(id, otherId);
        batch.put("unityProjectKey", "another-project");
        assertEquals("MISSING", json.valueToTree(service.matchUnity(batch)).path("items").get(0).path("status").asText());
    }

    /** 系统范围与运营操作者独立，权限不足不返回编号或修订。 */
    @Test void operationsAccountsShareSystemBindingAndRequireModelMaintenancePermission() throws Exception {
        when(access.unityModelScope(any())).thenReturn("GLOBAL_SYSTEM");
        var body = unityCreate();
        var first = service.createUnity(body);
        String id = (String) first.get("resourceId");
        db.update("UPDATE wx_3d_resource SET content_state='READY',current_revision=1,content_format='unity.assetbundle.v1' WHERE id=?", id);
        db.update("INSERT INTO wx_3d_model(id,resource_id,tenant_id,resource_belong,create_by) VALUES(1,?,'0','SYSTEM',10)", id);
        assertEquals("0", db.queryForObject("SELECT tenant_id FROM wx_3d_resource WHERE id=?", String.class, id));

        when(access.actor()).thenReturn(new ArtResourceAccess.Actor(31, 2));
        var batch = json.createObjectNode().put("unityProjectKey", "test-project");
        batch.putArray("items").addObject().put("unityResourceId", "23").put("unityPrefabGuid", "a".repeat(32));
        assertEquals(id, json.valueToTree(service.matchUnity(batch)).path("items").get(0).path("resourceId").asText());
        var replace = body.deepCopy().put("operationId", UUID.randomUUID().toString())
                .put("operationType", "REPLACE").put("resourceId", id).put("expectedRevision", "1");
        replace.remove("metadata");
        assertEquals(id, service.createUnity(replace).get("resourceId"));
        when(security.hasPermission("dim3d:model:edit")).thenReturn(false);
        assertEquals(2030001002, assertThrows(ServiceException.class, () -> service.matchUnity(batch)).getCode());
        assertEquals(2030001002, assertThrows(ServiceException.class, () -> service.createUnity(replace)).getCode());
        when(security.hasPermission("dim3d:model:add")).thenReturn(false);
        assertEquals(2030001002, assertThrows(ServiceException.class, () -> service.createUnity(body)).getCode());
    }

    /** 两笔不同操作并发争抢同一绑定，只保留已成功的资源和对应操作。 */
    @Test void concurrentUnityOperationsReserveOnlyOneBinding() throws Exception {
        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var start = new java.util.concurrent.CountDownLatch(1);
            var body = unityCreate();
            var duplicate = body.deepCopy().put("operationId", UUID.randomUUID().toString());
            java.util.concurrent.Callable<Integer> attempt = () -> unityCreateResult(start, body);
            var first = pool.submit(attempt);
            var second = pool.submit(() -> unityCreateResult(start, duplicate));
            start.countDown();
            assertEquals(Set.of(0, 2030001022), Set.of(first.get(), second.get()));
            assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM wx_3d_resource WHERE unity_resource_id=23", Integer.class));
            assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM wx_3d_resource_operation", Integer.class));
        } finally {
            pool.shutdownNow();
        }
    }

    private int unityCreateResult(java.util.concurrent.CountDownLatch start, com.fasterxml.jackson.databind.JsonNode body)
            throws InterruptedException {
        start.await();
        try {
            service.createUnity(body);
            return 0;
        } catch (ServiceException failure) {
            return failure.getCode();
        }
    }

    private com.fasterxml.jackson.databind.node.ObjectNode unityCreate() throws Exception {
        var body = (com.fasterxml.jackson.databind.node.ObjectNode) json.readTree(create());
        body.remove("resourceScope");
        body.put("sharedPackageId", SHARED_ID).put("sharedPackagePath", "car.bundle")
                .putObject("modelData").put("modelName", "汽车模板").put("category", "vehicle").put("assetName", "car");
        return body.put("unityProjectKey", "test-project").put("unityResourceId", "23").put("unityPrefabGuid", "a".repeat(32));
    }

    /** 旧工作台的逐模型上传请求不得绕过共享包登记进入资源事务。 */
    @Test void oldUnityRequestCannotStartAnOperation() throws Exception {
        var body = unityCreate();
        body.remove(List.of("sharedPackageId", "sharedPackagePath", "modelData"));
        assertEquals(400, assertThrows(ServiceException.class, () -> service.createUnity(body)).getCode());
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM wx_3d_resource_operation", Integer.class));
    }

    @Test void sameIdDifferentPayloadRejected()throws Exception{service.create(json.readTree(create()));assertThrows(ServiceException.class,()->service.create(json.readTree(create().replace("汽车模板","另一汽车"))));}
    @Test void forgedOwnerAndNumericIdRejected()throws Exception{assertThrows(ServiceException.class,()->service.create(json.readTree(create().replace("\"metadata\":","\"tenantId\":\"3\",\"metadata\":"))));assertThrows(ServiceException.class,()->service.create(json.readTree("{\"operationId\":\"6063365a-210b-486b-8c2d-928b10e66a39\",\"operationType\":\"REPLACE\",\"resourceId\":21,\"expectedRevision\":\"1\"}")));}
    @Test void crossTenantOperationHidden()throws Exception{service.create(json.readTree(create()));when(access.actor()).thenReturn(new ArtResourceAccess.Actor(20,3));assertThrows(ServiceException.class,()->service.operation("6063365a-210b-486b-8c2d-928b10e66a39"));}
    @Test void managedResourceRejectsLegacyWriter(){assertThrows(ServiceException.class,()->service.guardLegacyResource(21L));assertDoesNotThrow(()->service.guardLegacyResource(41L));}
    @Test void concurrentReplayCreatesOneResource()throws Exception{
        var pool=java.util.concurrent.Executors.newFixedThreadPool(2);
        try{
            var body=json.readTree(create());
            var first=pool.submit(()->service.create(body));var second=pool.submit(()->service.create(body));
            assertEquals(first.get().get("resourceId"),second.get().get("resourceId"));
            assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM wx_3d_resource_operation",Integer.class));
            assertEquals(6,db.queryForObject("SELECT COUNT(*) FROM wx_3d_resource",Integer.class));
        }finally{pool.shutdownNow();}
    }
    /** 使用真实清单校验器和SQL；签发器必须收到旧冻结前缀，不能回退到当前资源行。 */
    @Test void unreadOldFileAndRenewalRemainPinnedAfterReplacement()throws Exception{
        String hash=committedFixture();
        db.update("UPDATE wx_3d_resource SET current_revision=2,content_hash=?,storage_prefix='resources/new/' WHERE id=21","b".repeat(64));
        service.file("21","1",hash,"models/car");service.file("21","1",hash,"models/car");
        verify(signer,times(2)).sign("resources/old/frozen/","models/car");
        verify(signer,never()).sign(eq("resources/new/"),anyString());
    }
    @Test void fileNotInManifestCannotBeSigned()throws Exception{
        String hash=committedFixture();
        assertThrows(ServiceException.class,()->service.file("21","1",hash,"private-sidecar.json"));
        verifyNoInteractions(signer);
    }
    @Test void fileDigestAndRevisionMustMatchSnapshot()throws Exception{
        String hash=committedFixture();
        assertThrows(ServiceException.class,()->service.file("21","2",hash,"models/car"));
        assertThrows(ServiceException.class,()->service.file("21","1","b".repeat(64),"models/car"));
        verifyNoInteractions(signer);
    }
    @Test void crossTenantAndDeletedResourcesCannotRenew()throws Exception{
        String hash=committedFixture();
        when(access.actor()).thenReturn(new ArtResourceAccess.Actor(20,3));
        assertThrows(ServiceException.class,()->service.file("21","1",hash,"models/car"));
        when(access.actor()).thenReturn(new ArtResourceAccess.Actor(10,2));
        db.update("UPDATE wx_3d_resource SET del_flag='1' WHERE id=21");
        assertThrows(ServiceException.class,()->service.file("21","1",hash,"models/car"));
        verifyNoInteractions(store,signer);
    }
    @Test void pendingAndWrongScopeSnapshotsCannotBeSigned()throws Exception{
        String hash=committedFixture();
        db.update("UPDATE wx_3d_resource_operation SET status='VERIFYING'");
        assertThrows(ServiceException.class,()->service.file("21","1",hash,"models/car"));
        db.update("UPDATE wx_3d_resource_operation SET status='COMMITTED',tenant_id='3'");
        assertThrows(ServiceException.class,()->service.file("21","1",hash,"models/car"));
        verifyNoInteractions(signer);
    }
    @Test void changedManifestAndTraversalCannotBeSigned()throws Exception{
        String hash=committedFixture();
        when(store.readManifest(anyString(),anyString())).thenReturn("{}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertThrows(ServiceException.class,()->service.file("21","1",hash,"models/car"));
        for(String path:List.of("../secret","models/","/models/car","models//car"))
            assertThrows(ServiceException.class,()->service.file("21","1",hash,path));
        verifyNoInteractions(signer);
    }
    // 普通模型文件签发同样固定在已提交修订，不允许读取原 ZIP 或当前修订的对象。
    @Test void modelFilesUsePinnedModelManifestAndKeepAttachmentsPrivate() throws Exception {
        String hash=committedModelFixture("model.gltf.v1","test-loader");
        db.update("UPDATE wx_3d_resource SET current_revision=2,storage_prefix='resources/new/' WHERE id=21");
        service.file("21","1",hash,"models/texture.png");
        service.file("21","1",hash,"manifest.json");
        assertThrows(ServiceException.class,()->service.file("21","1",hash,"converted.zip"));
        verify(signer).sign("resources/old/frozen/","models/texture.png");
        verify(signer).sign("resources/old/frozen/","manifest.json");
        verifyNoMoreInteractions(signer);
    }

    @Test void modelSnapshotFormatAndCompatibilityMustMatchManifest() throws Exception {
        for(var fields:List.of(List.of("model.glb.v1","test-loader"),List.of("model.gltf.v1","different-loader"),
                List.of("unknown.format","test-loader"))) {
            String hash=committedModelFixture(fields.get(0),fields.get(1));
            assertThrows(ServiceException.class,()->service.file("21","1",hash,"models/texture.png"));
        }
        verifyNoInteractions(signer);
    }

    /** 原预览方法继续签发清单中的模型入口，单独调用签名能力时保持既有行为。 */
    @Test void modelPreviewSignsVerifiedEntryOnce() throws Exception {
        String hash = committedModelFixture("model.glb.v1", "test-loader", "model.glb.v1");
        db.update("UPDATE wx_3d_resource SET content_hash=? WHERE id=21", hash);
        when(signer.sign("resources/old/frozen/", "models/car.glb")).thenReturn(Map.of(
                "manifestUrl", "https://example.invalid/models/car.glb", "downloadExpiresAt", "2030-01-01T00:00:00Z"));
        var preview = service.modelPreview("21");
        assertEquals("https://example.invalid/models/car.glb", preview.get("modelFileUrl"));
        assertEquals("2030-01-01T00:00:00Z", preview.get("downloadExpiresAt"));
        verify(signer).sign("resources/old/frozen/", "models/car.glb");
        verify(store).readManifest("resources/old/frozen/", "manifest.json");
    }

    /** 两种模型格式均从真实清单提取相对入口，元信息读取只读取一份清单并跳过签名。 */
    @Test void modelRelativePathReadsVerifiedEntryWithoutSigning() throws Exception {
        for (String format : List.of("model.glb.v1", "model.gltf.v1")) {
            String hash = committedModelFixture(format, "test-loader", format);
            db.update("UPDATE wx_3d_resource SET content_hash=? WHERE id=21", hash);
            clearInvocations(store);
            String suffix = "model.glb.v1".equals(format) ? "glb" : "gltf";
            assertEquals("resources/old/frozen/models/car." + suffix, service.modelRelativePath("21"));
            verify(store).readManifest("resources/old/frozen/", "manifest.json");
            verifyNoMoreInteractions(store);
        }
        verifyNoInteractions(signer);
    }

    /** 新版简化前缀与旧版冻结前缀均按快照读取，新布局同样支持固定修订成员下载。 */
    @Test void compactModelPrefixSupportsRelativePathAndPinnedDownload() throws Exception {
        String prefix = "resources/TENANT_SHARED/2/21/" + UUID.randomUUID() + "/";
        String hash = committedModelFixture("model.glb.v1", "test-loader", "model.glb.v1", prefix);
        db.update("UPDATE wx_3d_resource SET content_hash=?,storage_prefix=? WHERE id=21", hash, prefix);
        assertEquals(prefix + "models/car.glb", service.modelRelativePath("21"));
        verifyNoInteractions(signer);
        assertNotNull(service.file("21", "1", hash, "models/car.glb").get("fileUrl"));
        verify(signer).sign(prefix, "models/car.glb");
    }

    @Test void modelPreviewRejectsInvisibleAndUncommittedResourcesBeforeStorageAccess() {
        for (String id : List.of("21", "31", "41", "51")) {
            assertThrows(ServiceException.class, () -> service.modelPreview(id));
            // 相对路径入口同样先完成权限和已提交状态校验，再读取存储清单。
            assertThrows(ServiceException.class, () -> service.modelRelativePath(id));
        }
        verifyNoInteractions(store, signer);
    }

    @Test void modelPreviewRejectsMismatchedFormatAndCompatibilityWithoutSigning() throws Exception {
        for (var fields : List.of(List.of("model.glb.v1", "test-loader"),
                List.of("model.gltf.v1", "different-loader"))) {
            String hash = committedModelFixture(fields.get(0), fields.get(1));
            db.update("UPDATE wx_3d_resource SET content_hash=? WHERE id=21", hash);
            assertThrows(ServiceException.class, () -> service.modelPreview("21"));
            assertThrows(ServiceException.class, () -> service.modelRelativePath("21"));
        }
        verifyNoInteractions(signer);
    }

    @Test void modelPreviewRejectsCorruptManifestWithoutSigning() throws Exception {
        String hash = committedModelFixture("model.gltf.v1", "test-loader");
        db.update("UPDATE wx_3d_resource SET content_hash=? WHERE id=21", hash);
        when(store.readManifest("resources/old/frozen/", "manifest.json")).thenReturn(new byte[]{1});
        assertThrows(ServiceException.class, () -> service.modelPreview("21"));
        assertThrows(ServiceException.class, () -> service.modelRelativePath("21"));
        verifyNoInteractions(signer);
    }

    private String committedModelFixture(String snapshotFormat,String compatibility) throws Exception {
        return committedModelFixture(snapshotFormat, compatibility, "model.gltf.v1");
    }

    /** 两种模型入口复用同一真实清单夹具，可独立构造快照格式不一致的拒绝用例。 */
    private String committedModelFixture(String snapshotFormat,String compatibility,String actualFormat) throws Exception {
        return committedModelFixture(snapshotFormat, compatibility, actualFormat, "resources/old/frozen/");
    }

    /** 用真实清单固定传入的存储前缀，覆盖新旧布局，避免读取测试隐式依赖旧路径层数。 */
    private String committedModelFixture(String snapshotFormat,String compatibility,String actualFormat,String prefix) throws Exception {
        String modelPath = "model.glb.v1".equals(actualFormat) ? "models/car.glb" : "models/car.gltf";
        var root=json.createObjectNode().put("schemaVersion","wx.model-resource.v1").put("resourceId","21")
                .put("contentFormat",actualFormat).put("platform","WebGL").put("appCompatibility","test-loader");
        root.putObject("entry").put("kind","MODEL").put("assetName","car").put("modelPath",modelPath);
        var files=root.putArray("files");
        for(String path:List.of(modelPath,"models/texture.png"))
            files.addObject().put("path",path).put("size","1").put("sha256","a".repeat(64));
        String hash=verifier.canonicalHash(root);
        root.put("contentHash",hash);
        byte[] bytes=json.writeValueAsBytes(root);
        var snapshot=json.createObjectNode();
        snapshot.putObject("resource").put("id","21").put("current_revision","1").put("content_hash",hash)
                .put("content_state","READY").put("del_flag","0").put("storage_prefix",prefix)
                .put("manifest_path","manifest.json").put("manifest_sha256",ArtResourceManifestVerifier.sha256(bytes))
                .put("content_format",snapshotFormat).put("platform","WebGL").put("app_compatibility",compatibility);
        db.update("DELETE FROM wx_3d_resource_operation WHERE id='old'");
        db.update("INSERT INTO wx_3d_resource_operation(id,resource_id,resource_scope,tenant_id,committed_revision,status,after_snapshot) VALUES('old',21,'TENANT_SHARED','2',1,'COMMITTED',?)",
                json.writeValueAsString(snapshot));
        when(store.readManifest(prefix,"manifest.json")).thenReturn(bytes);
        return hash;
    }
    private String committedFixture()throws Exception{
        var root=json.createObjectNode();
        root.put("schemaVersion","wx.art-resource.v1");root.put("resourceId","21");root.put("contentFormat","unity.assetbundle.v1");root.put("platform","WebGL");root.put("appCompatibility","test");
        var entry=root.putObject("entry");entry.put("kind","MODEL");entry.put("assetName","car");entry.put("packagePath","models/car");entry.put("nativeManifestPath","native");entry.put("catalogPath","catalog.json");entry.put("packManifestPath","packs.json");
        var files=root.putArray("files");
        for(String path:List.of("models/car","native","catalog.json","packs.json")){
            var file=files.addObject();file.put("path",path);file.put("size","1");file.put("sha256","a".repeat(64));
        }
        String hash=verifier.canonicalHash(root);root.put("contentHash",hash);
        byte[] bytes=json.writeValueAsBytes(root);
        var saved=json.createObjectNode().putObject("resource");
        saved.put("id","21");saved.put("current_revision","1");saved.put("content_hash",hash);saved.put("content_state","READY");saved.put("del_flag","0");
        saved.put("storage_prefix","resources/old/frozen/");saved.put("manifest_path","manifest.json");saved.put("manifest_sha256",ArtResourceManifestVerifier.sha256(bytes));
        var snapshot=json.createObjectNode();snapshot.set("resource",saved);
        db.update("INSERT INTO wx_3d_resource_operation(id,resource_id,resource_scope,tenant_id,committed_revision,status,after_snapshot) VALUES('old',21,'TENANT_SHARED','2',1,'COMMITTED',?)",json.writeValueAsString(snapshot));
        when(store.readManifest("resources/old/frozen/","manifest.json")).thenReturn(bytes);
        return hash;
    }

    @Test void nativeSnapshotCompatibilityCannotDifferFromVerifiedManifest() throws Exception {
        String hash = committedFixture();
        var snapshot = (com.fasterxml.jackson.databind.node.ObjectNode) json.readTree(
                db.queryForObject("SELECT after_snapshot FROM wx_3d_resource_operation WHERE id='old'", String.class));
        ((com.fasterxml.jackson.databind.node.ObjectNode) snapshot.get("resource")).put("app_compatibility", "wrong-loader");
        db.update("UPDATE wx_3d_resource_operation SET after_snapshot=? WHERE id='old'", snapshot.toString());
        assertThrows(ServiceException.class, () -> service.file("21", "1", hash, "models/car"));
        verifyNoInteractions(signer);
    }
    private String create(){return "{\"operationId\":\"6063365a-210b-486b-8c2d-928b10e66a39\",\"operationType\":\"CREATE\",\"resourceScope\":\"TENANT_SHARED\",\"metadata\":{\"resourceName\":\"汽车模板\",\"resourceType\":\"MODEL\",\"assetName\":\"car\"}}";}
}
