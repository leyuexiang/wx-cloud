package cn.iocoder.wx.module.dimensions.service;

import cn.iocoder.wx.framework.common.exception.ServiceException;
import cn.iocoder.wx.framework.security.core.service.SecurityFrameworkService;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.test.util.ReflectionTestUtils;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 使用真实数据库事务验证失败回滚、修订冲突和操作幂等；对象IO通过可控边界模拟。 */
class ArtResourceTransactionTest {
    private static final String SHARED_ID = "bb368685-504e-48e8-834e-58f9f79f31ed";
    JdbcTemplate db;ArtResourceService resources;ArtResourceTransactionService tx;ArtResourceObjectStore store;
    ArtResourceAccess access;ArtResourceClosureVerifier closure;ObjectMapper json=new ObjectMapper();ArtResourceManifestVerifier verifier=new ArtResourceManifestVerifier();
    Map<String,Object> operation;JsonNode commit;byte[] manifestBytes;
    @BeforeEach void setup()throws Exception{
        var data=new DriverManagerDataSource("jdbc:h2:mem:"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1","sa","");db=new JdbcTemplate(data);var manager=new DataSourceTransactionManager(data);
        db.execute("CREATE TABLE wx_3d_resource(id BIGINT PRIMARY KEY,resource_name VARCHAR(150),resource_type VARCHAR(20),asset_name VARCHAR(150),resource_relative_path VARCHAR(255),resource_scope VARCHAR(20),tenant_id VARCHAR(20),content_state VARCHAR(16),current_revision BIGINT DEFAULT 0,current_operation_id VARCHAR(36),content_hash VARCHAR(64),manifest_sha256 VARCHAR(64),storage_prefix VARCHAR(512),manifest_path VARCHAR(512),platform VARCHAR(20),content_format VARCHAR(32),app_compatibility VARCHAR(128),create_by BIGINT,update_by BIGINT,del_flag CHAR DEFAULT '0')");
        db.execute("CREATE TABLE wx_3d_resource_operation(id VARCHAR(36) PRIMARY KEY,resource_id BIGINT,operation_type VARCHAR(16),resource_scope VARCHAR(20),tenant_id VARCHAR(20),operator_id BIGINT,request_hash VARCHAR(64),expected_revision BIGINT,committed_revision BIGINT,status VARCHAR(16) DEFAULT 'UPLOADING',storage_prefix VARCHAR(512),candidate_descriptor CLOB,before_snapshot CLOB,after_snapshot CLOB,expires_at TIMESTAMP,error_code VARCHAR(64))");
        // 对齐生产增量，普通网页操作应维持空包引用，工作台替换在同一事务填写两列。
        db.execute("ALTER TABLE wx_3d_resource ADD (shared_package_id VARCHAR(36), shared_package_path VARCHAR(512))");
        db.execute("CREATE TABLE wx_3d_scene_publication_resource(id BIGINT PRIMARY KEY,resource_id BIGINT,resource_revision BIGINT)");
        for(String table:List.of("wx_3d_model","wx_3d_icon","wx_3d_template"))db.execute("CREATE TABLE "+table+"(id BIGINT PRIMARY KEY,resource_id BIGINT,tenant_id VARCHAR(20),del_flag CHAR DEFAULT '0',status VARCHAR(16) DEFAULT 'ONLINE')");
        access=mock(ArtResourceAccess.class);when(access.actor()).thenReturn(new ArtResourceAccess.Actor(10,2));store=mock(ArtResourceObjectStore.class);closure=mock(ArtResourceClosureVerifier.class);
        resources=new ArtResourceService();tx=new ArtResourceTransactionService();
        for(Object service:List.of(resources,tx)){ReflectionTestUtils.setField(service,"jdbc",db);ReflectionTestUtils.setField(service,"access",access);ReflectionTestUtils.setField(service,"json",json);ReflectionTestUtils.setField(service,"transactions",manager);}
        ReflectionTestUtils.setField(tx,"resources",resources);ReflectionTestUtils.setField(tx,"store",store);ReflectionTestUtils.setField(tx,"closure",closure);ReflectionTestUtils.setField(tx,"verifier",verifier);
        var signer=mock(ArtResourceUploadSigner.class);when(signer.sign(anyString(),anyString())).thenReturn("https://example.invalid/put");ReflectionTestUtils.setField(tx,"signer",signer);
        operation=create();prepare(operation);
    }
    Map<String,Object> create()throws Exception{return resources.create(json.readTree("{\"operationId\":\""+UUID.randomUUID()+"\",\"operationType\":\"CREATE\",\"resourceScope\":\"TENANT_SHARED\",\"metadata\":{\"resourceName\":\"汽车\",\"resourceType\":\"MODEL\",\"assetName\":\"car\"}}"));}
    void prepare(Map<String,Object> op)throws Exception{
        prepare(op, false);
    }
    void prepare(Map<String,Object> op, boolean shared)throws Exception{
        ObjectNode manifest=json.createObjectNode();manifest.put("schemaVersion","wx.art-resource.v1");manifest.put("resourceId",op.get("resourceId").toString());manifest.put("contentFormat","unity.assetbundle.v1");manifest.put("platform","WebGL");manifest.put("appCompatibility","test");
        ObjectNode entry=manifest.putObject("entry");entry.put("kind","MODEL");entry.put("assetName","car");entry.put("packagePath","car.bundle");entry.put("nativeManifestPath","native");entry.put("catalogPath","catalog.json");entry.put("packManifestPath","packs.json");
        ArrayNode files=manifest.putArray("files"),plan=json.createArrayNode();
        for(String path:List.of("car.bundle","native","catalog.json","packs.json")){ObjectNode f=files.addObject();f.put("path",path);f.put("size","1");f.put("sha256","a".repeat(64));ObjectNode upload=plan.addObject();upload.put("path",path);upload.put("size",1);upload.put("sha256","a".repeat(64));}
        manifest.put("contentHash",verifier.canonicalHash(manifest));manifestBytes=json.writeValueAsBytes(manifest);String hash=ArtResourceManifestVerifier.sha256(manifestBytes);
        ObjectNode f=plan.addObject();f.put("path","manifest.json");f.put("size",manifestBytes.length);f.put("sha256",hash);
        var request = json.createObjectNode();
        request.set("files", plan);
        if (shared) request.put("sharedPackagePath", "car.bundle");
        var targets = json.valueToTree(tx.uploadTargets(op.get("operationId").toString(), request)).path("targets");
        // 共享包沿用清单中的逻辑文件名，单资源操作只领到复用标记。
        if (shared) {
            assertTrue(targets.get(0).path("reused").asBoolean());
            assertFalse(targets.get(0).has("uploadUrl"));
        }
        commit=json.readTree("{\"manifestPath\":\"manifest.json\",\"manifestSha256\":\""+hash+"\",\"contentHash\":\""+manifest.get("contentHash").asText()+"\",\"contentFormat\":\"unity.assetbundle.v1\",\"platform\":\"WebGL\",\"appCompatibility\":\"test\"}");
        when(store.readManifest(anyString(),eq("manifest.json"))).thenReturn(manifestBytes);
    }
    String op(){return operation.get("operationId").toString();}
    String id(){return operation.get("resourceId").toString();}
    @Test void firstCommitUpdatesPointerSnapshotAndReceiptTogether(){var result=tx.commit(op(),commit);assertEquals("COMMITTED",result.get("status"));assertEquals("1",result.get("committedRevision"));assertEquals("READY",db.queryForObject("SELECT content_state FROM wx_3d_resource WHERE id=?",String.class,id()));assertNotNull(db.queryForObject("SELECT after_snapshot FROM wx_3d_resource_operation WHERE id=?",String.class,op()));}
    @Test void replayDoesNotFreezeOrIncrementAgain(){tx.commit(op(),commit);tx.commit(op(),commit);verify(store,times(1)).freeze(anyString(),anyString(),anyList());assertEquals(1L,db.queryForObject("SELECT current_revision FROM wx_3d_resource WHERE id=?",Long.class,id()));}
    @Test void differentCommitForSameOperationRejected(){tx.commit(op(),commit);ObjectNode changed=commit.deepCopy();changed.put("contentHash","b".repeat(64));assertThrows(ServiceException.class,()->tx.commit(op(),changed));}
    @Test void copyFailureKeepsOldPointer(){doThrow(new ServiceException(502,"合成存储错误")).when(store).freeze(anyString(),anyString(),anyList());assertThrows(ServiceException.class,()->tx.commit(op(),commit));assertEquals(0L,db.queryForObject("SELECT current_revision FROM wx_3d_resource WHERE id=?",Long.class,id()));assertEquals("FAILED",resources.operation(op()).get("status"));}
    @Test void retryFailedSamePayloadSucceeds(){doThrow(new ServiceException(502,"临时错误")).doNothing().when(store).freeze(anyString(),anyString(),anyList());assertThrows(ServiceException.class,()->tx.commit(op(),commit));assertEquals("COMMITTED",tx.commit(op(),commit).get("status"));}
    @Test void revisionConflictDoesNotOverwrite(){db.update("UPDATE wx_3d_resource SET current_revision=1 WHERE id=?",id());assertThrows(ServiceException.class,()->tx.commit(op(),commit));assertEquals("CONFLICT",resources.operation(op()).get("status"));assertEquals(1L,db.queryForObject("SELECT current_revision FROM wx_3d_resource WHERE id=?",Long.class,id()));}
    @Test void catalogueRejectionKeepsOldPointer(){doThrow(new ServiceException(400,"缺依赖")).when(closure).verify(anyString(),any());assertThrows(ServiceException.class,()->tx.commit(op(),commit));assertEquals(0L,db.queryForObject("SELECT current_revision FROM wx_3d_resource WHERE id=?",Long.class,id()));}
    @Test void cancelledOperationCannotCommit(){db.update("UPDATE wx_3d_resource_operation SET status='CANCELLED' WHERE id=?",op());assertThrows(ServiceException.class,()->tx.commit(op(),commit));verify(store,never()).freeze(anyString(),anyString(),anyList());}
    @Test void unauthorizedOperatorCannotCommit(){when(access.actor()).thenReturn(new ArtResourceAccess.Actor(20,3));assertThrows(ServiceException.class,()->tx.commit(op(),commit));verify(store,never()).freeze(anyString(),anyString(),anyList());}
    @Test void invalidTargetPlanCannotChangeBoundPlan()throws Exception{var body=json.readTree("{\"files\":[{\"path\":\"other.bundle\",\"size\":1,\"sha256\":\""+"a".repeat(64)+"\"}]}");assertThrows(ServiceException.class,()->tx.uploadTargets(op(),body));}
    @Test void receiptDatabaseFailureRollsBackPointer(){db.execute("ALTER TABLE wx_3d_resource_operation ADD CONSTRAINT fail_success CHECK(status<>'COMMITTED')");assertThrows(ServiceException.class,()->tx.commit(op(),commit));assertEquals(0L,db.queryForObject("SELECT current_revision FROM wx_3d_resource WHERE id=?",Long.class,id()));assertNull(db.queryForObject("SELECT current_operation_id FROM wx_3d_resource WHERE id=?",String.class,id()));}

    // 使用内存关系数据库验证封面可见范围、目录更新与模型修订是否共同提交。
    private String prepareUnityReplacement(long uploader) throws Exception {
        tx.commit(op(), commit);
        db.execute("ALTER TABLE wx_3d_resource ADD (upload_source VARCHAR(24), unity_project_key VARCHAR(64), unity_resource_id BIGINT, unity_prefab_guid VARCHAR(32))");
        db.execute("ALTER TABLE wx_3d_model ADD (resource_belong VARCHAR(12), cover_image_id BIGINT, update_by BIGINT, update_time TIMESTAMP, model_name VARCHAR(50), category VARCHAR(32))");
        db.execute("CREATE TABLE wx_infra_file(id BIGINT PRIMARY KEY, tenant_id BIGINT, uploader_id BIGINT, visibility_scope VARCHAR(20), type VARCHAR(40), size BIGINT, deleted TINYINT DEFAULT 0, update_time TIMESTAMP)");
        String guid = "a".repeat(32);
        db.update("UPDATE wx_3d_resource SET upload_source='UNITY_EDITOR',unity_project_key='project',unity_resource_id=7,unity_prefab_guid=? WHERE id=?", guid, id());
        db.update("INSERT INTO wx_3d_model(id,resource_id,tenant_id,resource_belong,cover_image_id,status) VALUES(1,?,'2','MINE',30,'OFFLINE')", id());
        db.update("INSERT INTO wx_infra_file(id,tenant_id,uploader_id,visibility_scope,type,size) VALUES(31,2,?,'PRIVATE_UPLOAD','image/png',256)", uploader);
        var images = new Dim3dImageResourceService();
        ReflectionTestUtils.setField(images,"jdbc",db);
        ReflectionTestUtils.setField(tx,"images",images);
        var security = mock(SecurityFrameworkService.class);
        when(security.hasPermission("dim3d:model:edit")).thenReturn(true);
        ReflectionTestUtils.setField(resources,"security",security);
        ReflectionTestUtils.setField(resources,"modelWriter",mock(Dim3dModelWriteService.class));
        var packages = mock(ArtResourcePackageService.class);
        when(packages.requireReady(SHARED_ID, "TENANT_SHARED", "2", "project")).thenReturn(
                new ArtResourcePackageService.SharedPackage(SHARED_ID, "TENANT_SHARED", "2", "project", "WebGL",
                        "test", "a".repeat(64), 1, "resources/shared-packages/TENANT_SHARED/2/" + SHARED_ID + "/", "package.ab", "READY"));
        ReflectionTestUtils.setField(resources,"packages",packages);
        ReflectionTestUtils.setField(tx,"packages",packages);
        when(access.unityModelScope(any())).thenReturn("TENANT_SHARED");
        var body = json.createObjectNode()
                .put("operationId",UUID.randomUUID().toString()).put("operationType","REPLACE")
                .put("resourceId",id()).put("expectedRevision","1").put("unityProjectKey","project")
                .put("unityResourceId","7").put("unityPrefabGuid",guid)
                .put("sharedPackageId",SHARED_ID).put("sharedPackagePath","car.bundle");
        body.putObject("modelData").put("modelName","新汽车").put("category","vehicle").put("assetName","car");
        var replacement = resources.createUnity(body);
        prepare(replacement, true);
        return replacement.get("operationId").toString();
    }

    @Test void unityReplacementUpdatesCoverAndRevisionAndReplaysSameReceipt() throws Exception {
        var replacement = prepareUnityReplacement(10);
        var body = ((ObjectNode) commit.deepCopy()).put("coverImageId","31");
        assertEquals("2",tx.commit(replacement,body).get("committedRevision"));
        assertEquals("2",tx.commit(replacement,body).get("committedRevision"));
        assertThrows(ServiceException.class, () -> tx.commit(replacement,body.deepCopy().put("coverImageId","32")));
        assertEquals(31L,db.queryForObject("SELECT cover_image_id FROM wx_3d_model WHERE id=1",Long.class));
        assertEquals("新汽车",db.queryForObject("SELECT model_name FROM wx_3d_model WHERE id=1",String.class));
        assertEquals(SHARED_ID,db.queryForObject("SELECT shared_package_id FROM wx_3d_resource WHERE id=?",String.class,id()));
        assertEquals("OFFLINE",db.queryForObject("SELECT status FROM wx_3d_model WHERE id=1",String.class));
        assertEquals("TENANT",db.queryForObject("SELECT visibility_scope FROM wx_infra_file WHERE id=31",String.class));
        verify(store,times(2)).freeze(anyString(),anyString(),anyList());
    }

    @Test void rejectedCoverKeepsOldRevisionAndCover() throws Exception {
        var replacement = prepareUnityReplacement(11);
        var body = ((ObjectNode) commit.deepCopy()).put("coverImageId","31");
        assertEquals(403,assertThrows(ServiceException.class, () -> tx.commit(replacement,body)).getCode());
        assertReplacementDidNotChangeCover(1L);
    }

    @Test void receiptFailureRollsBackNewCoverAndFileBinding() throws Exception {
        var replacement = prepareUnityReplacement(10);
        db.execute("ALTER TABLE wx_3d_resource_operation ADD CONSTRAINT fail_replacement_receipt CHECK (operation_type<>'REPLACE' OR status<>'COMMITTED')");
        var body = ((ObjectNode) commit.deepCopy()).put("coverImageId","31");
        assertEquals(2030001015,assertThrows(ServiceException.class, () -> tx.commit(replacement,body)).getCode());
        assertReplacementDidNotChangeCover(1L);
    }

    @Test void lateReplacementKeepsNewerRevisionAndItsCover() throws Exception {
        var replacement = prepareUnityReplacement(10);
        db.update("UPDATE wx_3d_resource SET current_revision=2 WHERE id=?",id());
        var body = ((ObjectNode) commit.deepCopy()).put("coverImageId","31");
        assertEquals(2030001003,assertThrows(ServiceException.class, () -> tx.commit(replacement,body)).getCode());
        assertReplacementDidNotChangeCover(2L);
    }

    @Test void unityReplacementWithoutCoverKeepsDirectoryCover() throws Exception {
        var replacement = prepareUnityReplacement(10);
        assertEquals("2",tx.commit(replacement,commit).get("committedRevision"));
        assertReplacementDidNotChangeCover(2L);
    }

    @Test void ordinaryOperationCannotBindCoverThroughCommit() {
        var body = ((ObjectNode) commit.deepCopy()).put("coverImageId","31");
        assertEquals(400,assertThrows(ServiceException.class, () -> tx.commit(op(),body)).getCode());
        verify(store,never()).freeze(anyString(),anyString(),anyList());
    }

    private void assertReplacementDidNotChangeCover(long revision) {
        assertEquals(revision,db.queryForObject("SELECT current_revision FROM wx_3d_resource WHERE id=?",Long.class,id()));
        assertEquals(30L,db.queryForObject("SELECT cover_image_id FROM wx_3d_model WHERE id=1",Long.class));
        assertEquals("PRIVATE_UPLOAD",db.queryForObject("SELECT visibility_scope FROM wx_infra_file WHERE id=31",String.class));
    }

    @Test void historicalPublicationReferencePreventsResourceDelete() throws Exception {
        tx.commit(op(), commit);
        db.update("INSERT INTO wx_3d_scene_publication_resource VALUES(1,?,1)", Long.parseLong(id()));
        var deletion = resources.create(json.readTree("{\"operationId\":\"" + UUID.randomUUID() + "\",\"operationType\":\"DELETE\",\"resourceId\":\"" + id() + "\",\"expectedRevision\":\"1\"}"));
        assertEquals(2030001020, assertThrows(ServiceException.class, () -> tx.commit(deletion.get("operationId").toString(), json.createObjectNode())).getCode());
        assertEquals("0", db.queryForObject("SELECT del_flag FROM wx_3d_resource WHERE id=?", String.class, id()));
        assertEquals(1L, db.queryForObject("SELECT current_revision FROM wx_3d_resource WHERE id=?", Long.class, id()));
        assertEquals("FAILED", db.queryForObject("SELECT status FROM wx_3d_resource_operation WHERE id=?", String.class, deletion.get("operationId")));
        assertEquals("2030001020", db.queryForObject("SELECT error_code FROM wx_3d_resource_operation WHERE id=?", String.class, deletion.get("operationId")));
    }

    @Test void resourceWithoutPublicationReferencesCanStillBeDeleted() throws Exception {
        tx.commit(op(), commit);
        var deletion = resources.create(json.readTree("{\"operationId\":\"" + UUID.randomUUID() + "\",\"operationType\":\"DELETE\",\"resourceId\":\"" + id() + "\",\"expectedRevision\":\"1\"}"));
        assertEquals("COMMITTED", tx.commit(deletion.get("operationId").toString(), json.createObjectNode()).get("status"));
        assertEquals("1", db.queryForObject("SELECT del_flag FROM wx_3d_resource WHERE id=?", String.class, id()));
        assertEquals(2L, db.queryForObject("SELECT current_revision FROM wx_3d_resource WHERE id=?", Long.class, id()));
    }
}
