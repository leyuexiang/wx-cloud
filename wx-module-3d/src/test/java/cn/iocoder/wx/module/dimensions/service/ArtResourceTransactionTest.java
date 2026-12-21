package cn.iocoder.wx.module.dimensions.service;

import cn.iocoder.wx.framework.common.exception.ServiceException;
import cn.iocoder.wx.framework.security.core.service.SecurityFrameworkService;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.test.util.ReflectionTestUtils;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.TimeUnit;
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
        // 模拟生产有效绑定索引，由数据库在删除和恢复时同步释放或占用编号。
        db.execute("ALTER TABLE wx_3d_resource ADD (upload_source VARCHAR(24), unity_project_key VARCHAR(64), unity_resource_id BIGINT, unity_prefab_guid VARCHAR(32))");
        db.execute("ALTER TABLE wx_3d_resource ADD unity_active_resource_id BIGINT GENERATED ALWAYS AS (CASE WHEN del_flag='0' THEN unity_resource_id ELSE NULL END)");
        db.execute("CREATE UNIQUE INDEX test_unity_binding ON wx_3d_resource(resource_scope,tenant_id,unity_project_key,unity_active_resource_id)");
        // 旧单模型也可能被后续草稿引用，删除必须查询所有格式的保留关系。
        db.execute("CREATE TABLE wx_3d_scene_revision_resource(resource_id BIGINT NOT NULL)");
        db.execute("CREATE TABLE wx_3d_scene_publication_resource(id BIGINT PRIMARY KEY,resource_id BIGINT,resource_revision BIGINT)");
        for(String table:List.of("wx_3d_model","wx_3d_icon","wx_3d_template"))db.execute("CREATE TABLE "+table+"(id BIGINT PRIMARY KEY,resource_id BIGINT,tenant_id VARCHAR(20),del_flag CHAR DEFAULT '0',status VARCHAR(16) DEFAULT 'ONLINE')");
        db.execute("ALTER TABLE wx_3d_model ADD resource_belong VARCHAR(12)");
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
    @Test void legacyModelVersionComesOnlyFromFrozenCatalogAndBinding() throws Exception {
        var catalog=json.createObjectNode().put("platform","WebGL");
        var owner=catalog.putArray("resources").addObject().put("assetName","car").put("key","model/23")
                .put("unityProjectKey","project").put("legacyId","23").put("unityPrefabGuid","a".repeat(32))
                .put("resourceVersion","mesh-v1");
        byte[] data=json.writeValueAsBytes(catalog);
        var manifest=(ObjectNode)json.readTree(manifestBytes);
        for (var item:manifest.path("files")) if ("catalog.json".equals(item.path("path").asText()))
            ((ObjectNode)item).put("size",Integer.toString(data.length)).put("sha256",ArtResourceManifestVerifier.sha256(data));
        manifest.put("contentHash",verifier.canonicalHash(manifest));
        byte[] bytes=json.writeValueAsBytes(manifest);
        var snapshot=json.createObjectNode().put("platform","WebGL").put("content_format","unity.assetbundle.v1")
                .put("id",id()).put("unity_project_key","project").put("unity_resource_id","23").put("unity_prefab_guid","a".repeat(32))
                .put("storage_prefix","resources/frozen/").put("manifest_path","manifest.json")
                .put("manifest_sha256",ArtResourceManifestVerifier.sha256(bytes)).put("content_hash",manifest.path("contentHash").asText());
        when(store.readManifest("resources/frozen/","manifest.json")).thenReturn(bytes);
        when(store.readManifest("resources/frozen/","catalog.json")).thenReturn(data);
        assertEquals("mesh-v1",LightingSourceVerifier.singleVersion(snapshot,store,verifier,"model/23"));
        assertThrows(ServiceException.class,()->LightingSourceVerifier.singleVersion(snapshot,store,verifier,"model/24"));
        for (var field:List.of("platform","unity_project_key","unity_resource_id","unity_prefab_guid","manifest_sha256","content_hash")) {
            var forged=snapshot.deepCopy().put(field,"changed");
            assertThrows(ServiceException.class,()->LightingSourceVerifier.singleVersion(forged,store,verifier,"model/23"));
        }
        owner.put("resourceVersion","mesh-v2");
        when(store.readManifest("resources/frozen/","catalog.json")).thenReturn(json.writeValueAsBytes(catalog));
        assertThrows(ServiceException.class,()->LightingSourceVerifier.singleVersion(snapshot,store,verifier,"model/23"));
    }

    /** 真实工作台元数据代入数据库分配的编号。错误资源和缺包均不得先获得上传地址。 */
    @Test void probePlanIsCheckedBeforeSigningAndCommit() throws Exception {
        var inline = json.createObjectNode();
        for (String name : LightingMetadata.NAMES) {
            try (var stream = getClass().getResourceAsStream("/lighting/probes/" + name)) {
                inline.put(name, Base64.getEncoder().encodeToString(Objects.requireNonNull(stream).readAllBytes()));
            }
        }
        var main = (ObjectNode) json.readTree(new LightingMetadata(inline).read("manifest.json"));
        var request = json.createObjectNode().put("operationId", UUID.randomUUID().toString())
                .put("operationType", "CREATE").put("resourceScope", "GLOBAL_SYSTEM");
        request.putObject("metadata").put("resourceName", "probe").put("resourceType", "LIGHTING")
                .put("assetName", main.path("entry").path("assetName").asText());
        operation = resources.create(request);
        var profiles = new LightingProfiles();
        profiles.web = "baked-color+light-probes+reflection-probes@local";
        ReflectionTestUtils.setField(tx, "lightingProfiles", profiles);
        var plan = json.createObjectNode();
        var files = plan.putArray("files");
        for (var file : main.path("files")) if (!LightingMetadata.NAMES.contains(file.path("path").asText()))
            files.add(((ObjectNode) file).deepCopy().put("size", file.path("size").asLong()));
        plan.set("lightingMetadata", inline);
        assertThrows(ServiceException.class, () -> tx.uploadTargets(op(), plan));
        main.put("resourceId", operation.get("resourceId").toString());
        main.put("contentHash", verifier.canonicalHash(main));
        byte[] raw = json.writeValueAsBytes(main);
        inline.put("manifest.json", Base64.getEncoder().encodeToString(raw));
        var missing = plan.deepCopy();
        missing.withArray("files").remove(0);
        assertThrows(ServiceException.class, () -> tx.uploadTargets(op(), missing));
        profiles.web = "baked-color+light-probes@local,baked-color+reflection-probes@local";
        assertThrows(ServiceException.class, () -> tx.uploadTargets(op(), plan));
        assertNull(db.queryForObject("SELECT candidate_descriptor FROM wx_3d_resource_operation WHERE id=?",String.class,op()));
        profiles.web = "baked-color+light-probes+reflection-probes@local";
        assertEquals(4, ((List<?>)tx.uploadTargets(op(),plan).get("targets")).size());
        profiles.web = "";
        assertThrows(ServiceException.class, () -> tx.uploadTargets(op(), plan));
        var body = json.createObjectNode().put("manifestPath","manifest.json").put("manifestSha256",ArtResourceManifestVerifier.sha256(raw))
                .put("contentHash",main.path("contentHash").asText()).put("platform","WebGL")
                .put("contentFormat",ArtResourceManifestVerifier.LIGHTING).put("appCompatibility",main.path("appCompatibility").asText());
        assertThrows(ServiceException.class, () -> tx.commit(op(),body));
        verify(store, never()).freeze(anyString(), anyString(), anyList());
        profiles.web = "baked-color+light-probes+reflection-probes@local";
        var real = new ArtResourceClosureVerifier();
        ReflectionTestUtils.setField(real,"store",store);
        ReflectionTestUtils.setField(real,"manifest",verifier);
        ReflectionTestUtils.setField(tx,"closure",real);
        assertEquals("COMMITTED",tx.commit(op(),body).get("status"));
        profiles.web = "";
        assertEquals("COMMITTED",tx.commit(op(),body).get("status"));
        verify(store).freeze(anyString(),anyString(),argThat(rows -> rows.size() == 4));
        var frozen = json.readTree(db.queryForObject(
                "SELECT after_snapshot FROM wx_3d_resource_operation WHERE id=?", String.class, op()));
        var proof = frozen.path("resource").path("lightingProfile");
        assertEquals("scene-lighting/" + json.readTree(new LightingMetadata(inline).read("lighting.json")).path("sceneId").asText(),
                proof.path("resourceKey").asText());
        assertEquals(3, proof.path("requiredCapabilities").size());
    }

    @Test void onlyPhysicalLightingPacksAreFrozenAndMetadataIsPinned() throws Exception {
        var request=json.createObjectNode().put("operationId",UUID.randomUUID().toString())
                .put("operationType","CREATE").put("resourceScope","GLOBAL_SYSTEM");
        request.putObject("metadata").put("resourceName","light").put("resourceType","LIGHTING").put("assetName","light");
        operation=resources.create(request);
        var plan=json.createObjectNode();
        var data=plan.putObject("lightingMetadata");
        var main=json.createObjectNode().put("schemaVersion","wx.art-resource.v1").put("platform","WebGL")
                .put("resourceId",operation.get("resourceId").toString()).put("appCompatibility","test")
                .put("contentFormat",ArtResourceManifestVerifier.LIGHTING);
        main.putObject("entry").put("kind","LIGHTING").put("assetName","light").put("packagePath","light.ab")
                .put("packManifestPath","ArtPackManifest.json").put("catalogPath","ArtResourceCatalog.json")
                .put("lightingManifestPath","lighting.json");
        var files=main.putArray("files");
        ArtContractFixtures.basicLighting(data, files, "light.ab");
        var pack=files.addObject().put("path","light.ab").put("size","10").put("sha256","a".repeat(64));
        plan.putArray("files").add(pack.deepCopy().put("size",10));
        main.put("contentHash",verifier.canonicalHash(main));
        var raw=json.writeValueAsBytes(main);
        data.put("manifest.json",Base64.getEncoder().encodeToString(raw));
        var targets=(List<?>)tx.uploadTargets(op(),plan).get("targets");
        assertEquals(1,targets.size());
        var changed=plan.deepCopy();
        ((ObjectNode)changed.get("lightingMetadata")).put("lighting.json","W10=");
        assertThrows(ServiceException.class,()->tx.uploadTargets(op(),changed));
        assertThrows(ServiceException.class,()->new LightingMetadata(changed.get("lightingMetadata")).packages(
                verifier.verify(raw,operation.get("resourceId").toString(),ArtResourceManifestVerifier.sha256(raw),"manifest.json")));
        var body=json.createObjectNode().put("manifestPath","manifest.json").put("manifestSha256",ArtResourceManifestVerifier.sha256(raw))
                .put("contentHash",main.path("contentHash").asText()).put("platform","WebGL")
                .put("contentFormat",ArtResourceManifestVerifier.LIGHTING).put("appCompatibility","test");
        assertEquals("COMMITTED",tx.commit(op(),body).get("status"));
        assertEquals("COMMITTED",tx.commit(op(),body).get("status"));
        verify(store).freeze(anyString(),anyString(),argThat(rows->rows.size()==1 && rows.get(0).path().equals("light.ab")));
        verify(store,never()).readManifest(anyString(),anyString());
        var reader=new ArtResourceObjectStore();
        ReflectionTestUtils.setField(reader,"json",json);
        ReflectionTestUtils.setField(reader,"jdbc",db);
        var prefix=db.queryForObject("SELECT storage_prefix FROM wx_3d_resource WHERE current_operation_id=?",String.class,op());
        assertArrayEquals(raw,reader.lighting(prefix).read("manifest.json"));
        assertThrows(ServiceException.class,()->reader.lighting(prefix.replace("/frozen/","/frozen/bad")));
    }

    @Test void lightingLeaseReplayAndExpiry() throws Exception {
        var request=json.createObjectNode().put("operationId",UUID.randomUUID().toString())
                .put("operationType","CREATE").put("resourceScope","GLOBAL_SYSTEM");
        request.putObject("metadata").put("resourceName","light").put("resourceType","LIGHTING").put("assetName","light");
        operation=resources.create(request);
        // 旧文件模式不应获得任何上传地址。以下构造调度中的任务，仅检查租约到期和重放行为。
        assertThrows(ServiceException.class,()->prepare(operation));
        ((ObjectNode)commit).put("contentFormat",ArtResourceManifestVerifier.LIGHTING);
        assertNull(db.queryForObject("SELECT candidate_descriptor FROM wx_3d_resource_operation WHERE id=?",String.class,op()));
        var state=json.createObjectNode();
        state.putArray("filePlan");
        state.set("commit",commit);
        long lease=Instant.now().getEpochSecond()+300;
        state.put("leaseUntil",lease);
        db.update("UPDATE wx_3d_resource_operation SET status='VERIFYING',candidate_descriptor=? WHERE id=?",state.toString(),op());
        assertEquals(Instant.ofEpochSecond(lease).toString(),tx.commit(op(),commit).get("leaseUntil"));
        verify(store,never()).readManifest(anyString(),anyString());
        state.put("leaseUntil",0);
        db.update("UPDATE wx_3d_resource_operation SET candidate_descriptor=? WHERE id=?",state.toString(),op());
        // 租约到期后拒绝缺少内联清单的光照提交，不回退到对象存储中的散文件。
        assertThrows(ServiceException.class,()->tx.commit(op(),commit));
        verify(store,never()).readManifest(anyString(),anyString());
        db.update("UPDATE wx_3d_resource_operation SET expires_at='2020-01-01 00:00:00' WHERE id=?",op());
        assertEquals("EXPIRED",resources.operation(op()).get("status"));
        db.update("UPDATE wx_3d_resource_operation SET status='VERIFYING' WHERE id=?",op());
        var replay=resources.create(request);
        assertEquals("EXPIRED",replay.get("status"));
        assertFalse(replay.containsKey("leaseUntil"));
        assertThrows(ServiceException.class,()->tx.commit(op(),commit));
    }

    String op(){return operation.get("operationId").toString();}
    String id(){return operation.get("resourceId").toString();}

    /** 实体包通过真实服务和 H2 状态事务。对象存储边界采用隔离文件目录，验证每个实际包的字节。 */
    @Test void avp8SceneFirstPublishWithRealBundles() throws Exception {
        String sourcePath=System.getProperty("art.avp8.source"), frozenPath=System.getProperty("art.avp8.frozen");
        String snapshotTool=System.getProperty("art.avp8.snapshotTool");
        Assumptions.assumeTrue(sourcePath!=null && frozenPath!=null && snapshotTool!=null,
                "需提供 Unity 构建目录、快照生成工具和冻结输出目录");
        Path source=Path.of(sourcePath), frozen=Path.of(frozenPath);
        Files.createDirectory(frozen);
        var release=json.readTree(Files.readAllBytes(source.resolve("ArtReleaseManifest.json")));
        var catalogue=json.readTree(Files.readAllBytes(source.resolve(release.get("catalogFile").asText())));
        var owner=catalogue.get("resources").get(0);
        String scenePath=owner.get("assetName").asText();
        ObjectNode create=json.createObjectNode().put("operationId",UUID.randomUUID().toString())
                .put("operationType","CREATE").put("resourceScope","TENANT_SHARED");
        create.putObject("metadata").put("resourceName","AVP8 平衡档").put("resourceType","SCENE").put("assetName",scenePath);
        var sceneOperation=resources.create(create);
        String id=sceneOperation.get("resourceId").toString(), op=sceneOperation.get("operationId").toString();

        // 服务端先分配 ID，Unity 工作台快照实现据此生成待提交的原始文件。
        Path snapshot=frozen.resolveSibling(frozen.getFileName()+"-upload");
        Path snapshotLog=frozen.resolveSibling(frozen.getFileName()+"-upload.log");
        Process prepare=new ProcessBuilder("dotnet",snapshotTool,"--prepare-scene",source.toString(),snapshot.toString(),
                id,owner.get("key").asText()).redirectErrorStream(true).redirectOutput(snapshotLog.toFile()).start();
        try {
            assertTrue(prepare.waitFor(90,TimeUnit.SECONDS),"Unity 上传快照生成超时");
            assertEquals(0,prepare.exitValue(),()->"Unity 上传快照生成失败，查看 "+snapshotLog);
        } finally {
            if(prepare.isAlive()) prepare.destroyForcibly();
        }
        byte[] bytes=Files.readAllBytes(snapshot.resolve("manifest.json"));
        JsonNode manifest=json.readTree(bytes);
        JsonNode files=manifest.get("files");
        assertEquals(46,files.size());
        String hash=manifest.get("contentHash").asText();
        ArrayNode plans=json.createArrayNode();
        files.forEach(file->plans.addObject().put("path",file.get("path").asText())
                .put("size",file.get("size").asLong()).put("sha256",file.get("sha256").asText()));
        String manifestHash=ArtResourceManifestVerifier.sha256(bytes);
        plans.addObject().put("path","manifest.json").put("size",bytes.length).put("sha256",manifestHash);
        var targets=tx.uploadTargets(op,json.createObjectNode().set("files",plans));
        assertEquals(47,((List<?>)targets.get("targets")).size());
        ObjectNode payload=json.createObjectNode().put("manifestPath","manifest.json").put("manifestSha256",manifestHash)
                .put("contentHash",hash).put("contentFormat","unity.assetbundle.v1").put("platform","WebGL")
                .put("appCompatibility",manifest.get("appCompatibility").asText());

        var actualClosure=new ArtResourceClosureVerifier();
        ReflectionTestUtils.setField(actualClosure,"store",store);
        ReflectionTestUtils.setField(actualClosure,"manifest",verifier);
        ReflectionTestUtils.setField(tx,"closure",actualClosure);
        ReflectionTestUtils.setField(resources,"store",store);
        ReflectionTestUtils.setField(resources,"verifier",verifier);
        var downloader=mock(ArtResourceDownloadSigner.class);
        when(downloader.sign(anyString(),anyString())).thenAnswer(call->Map.of(
                "manifestUrl","https://localhost/avp8/"+call.getArgument(1,String.class),
                "downloadExpiresAt",Instant.now().plusSeconds(1800).toString()));
        ReflectionTestUtils.setField(resources,"signer",downloader);
        when(store.readManifest(anyString(),anyString())).thenAnswer(call -> {
            String prefix=call.getArgument(0), path=call.getArgument(1);
            return prefix.startsWith("resources/staging/") && path.equals("manifest.json") ? bytes : Files.readAllBytes(frozen.resolve(path));
        });
        doAnswer(call -> {
            List<ArtResourceManifestVerifier.FileSpec> declarations=call.getArgument(2);
            for(var declaration:declarations){
                Path target=frozen.resolve(declaration.path());
                Files.createDirectories(target.getParent());
                Files.copy(snapshot.resolve(declaration.path()),target);
                assertEquals(declaration.size(),Files.size(target));
                assertEquals(declaration.sha256(),digest(target));
            }
            return null;
        }).when(store).freeze(anyString(),anyString(),anyList());
        doAnswer(call -> {
            try(var input=Files.newInputStream(frozen.resolve(call.getArgument(1,String.class)))){
                assertArrayEquals(new byte[]{85,110,105,116,121,70,83,0},input.readNBytes(8));
            }
            return null;
        }).when(store).verifyUnityHeader(anyString(),anyString());

        var receipt=tx.commit(op,payload);
        assertEquals("COMMITTED",receipt.get("status"));
        assertEquals("1",receipt.get("committedRevision"));
        assertEquals("COMMITTED",tx.commit(op,payload).get("status"));
        verify(store,times(1)).freeze(anyString(),anyString(),anyList());
        var descriptor=resources.current(id);
        assertEquals(hash,descriptor.get("contentHash"));
        assertEquals(manifestHash,descriptor.get("manifestSha256"));
        assertEquals("https://localhost/avp8/scene-nodes.json",resources.file(id,"1",hash,"scene-nodes.json").get("fileUrl"));
        assertThrows(ServiceException.class,()->resources.file(id,"1",hash,"other.bundle"));
        when(access.actor()).thenReturn(new ArtResourceAccess.Actor(20,3));
        assertThrows(ServiceException.class,()->resources.current(id));
        Files.write(frozen.resolve("descriptor.json"),json.writeValueAsBytes(descriptor));
        Files.write(frozen.resolve("receipt.json"),json.writeValueAsBytes(receipt));
    }

    private static String digest(Path file) throws Exception {
        var sha=MessageDigest.getInstance("SHA-256");
        try(var input=Files.newInputStream(file); var sink=new DigestOutputStream(OutputStream.nullOutputStream(),sha)) {
            input.transferTo(sink);
        }
        return HexFormat.of().formatHex(sha.digest());
    }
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
        db.execute("ALTER TABLE wx_3d_model ADD (cover_image_id BIGINT, update_by BIGINT, update_time TIMESTAMP, model_name VARCHAR(50), category VARCHAR(32))");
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
        configureReadyUnityPackage();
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

    /** 即便当前格式是普通单模型，已登记过历史修订也不能绕开删除保护。 */
    @Test void revisionPinProtectsLegacyModel() throws Exception {
        tx.commit(op(),commit);
        db.update("INSERT INTO wx_3d_scene_revision_resource VALUES(?)",Long.parseLong(id()));
        var deletion=resources.create(json.createObjectNode().put("operationId",UUID.randomUUID().toString())
                .put("operationType","DELETE").put("resourceId",id()).put("expectedRevision","1"));
        assertEquals(2030001020,assertThrows(ServiceException.class,
                ()->tx.commit(deletion.get("operationId").toString(),json.createObjectNode())).getCode());
        assertEquals("0",db.queryForObject("SELECT del_flag FROM wx_3d_resource WHERE id=?",String.class,id()));
    }

    @Test void resourceWithoutPublicationReferencesCanStillBeDeleted() throws Exception {
        tx.commit(op(), commit);
        var deletion = resources.create(json.readTree("{\"operationId\":\"" + UUID.randomUUID() + "\",\"operationType\":\"DELETE\",\"resourceId\":\"" + id() + "\",\"expectedRevision\":\"1\"}"));
        assertEquals("COMMITTED", tx.commit(deletion.get("operationId").toString(), json.createObjectNode()).get("status"));
        assertEquals("1", db.queryForObject("SELECT del_flag FROM wx_3d_resource WHERE id=?", String.class, id()));
        assertEquals(2L, db.queryForObject("SELECT current_revision FROM wx_3d_resource WHERE id=?", Long.class, id()));
    }

    /** 网页删除提交后，已失败的新建申请可按原操作号重新申请同一本地编号。 */
    @Test void deletedUnityModelReleasesBindingForRejectedCreateRetry() throws Exception {
        var create = publishBoundUnityFixture();
        assertEquals(2030001022, assertThrows(ServiceException.class, () -> resources.createUnity(create)).getCode());

        var deletion = deleteBoundFixture();
        assertEquals("MISSING", matchBoundFixture(create).path("status").asText());
        var recreated = resources.createUnity(create);
        assertNotEquals(id(), recreated.get("resourceId"));
        assertEquals(recreated.get("resourceId"), resources.createUnity(create).get("resourceId"));
        assertEquals("UNAVAILABLE", matchBoundFixture(create).path("status").asText());
        prepare(recreated, true);
        assertEquals("COMMITTED", tx.commit(create.path("operationId").asText(), commit).get("status"));
        db.update("INSERT INTO wx_3d_model(id,resource_id,tenant_id,resource_belong) VALUES(2,?,'2','MINE')", recreated.get("resourceId"));
        var match = matchBoundFixture(create);
        assertEquals("MATCHED", match.path("status").asText());
        assertEquals(recreated.get("resourceId"), match.path("resourceId").asText());
        assertEquals(7L, db.queryForObject("SELECT unity_resource_id FROM wx_3d_resource WHERE id=?", Long.class, id()));
        assertEquals("1", db.queryForObject("SELECT del_flag FROM wx_3d_model WHERE id=1", String.class));
        assertEquals("COMMITTED", resources.operation(deletion).get("status"));
    }

    /** 旧资源恢复不能覆盖已占用编号的新建申请，提交失败后旧资源和目录仍为删除态。 */
    @Test void restoreKeepsDeletedModelHiddenWhenItsBindingHasBeenReused() {
        var create = publishBoundUnityFixture();
        String deletion = deleteBoundFixture();
        String restore = requestRestore(deletion);
        var recreated = resources.createUnity(create);

        assertEquals(2030001025, assertThrows(ServiceException.class, () -> tx.commit(restore, json.createObjectNode())).getCode());
        assertEquals("FAILED", resources.operation(restore).get("status"));
        assertEquals("1", db.queryForObject("SELECT del_flag FROM wx_3d_resource WHERE id=?", String.class, id()));
        assertEquals("1", db.queryForObject("SELECT del_flag FROM wx_3d_model WHERE id=1", String.class));
        assertEquals(recreated.get("resourceId"), resources.createUnity(create).get("resourceId"));
    }

    /** 没有新资源占用时，历史资源沿用原编号恢复到原目录，之后仍禁止同号新建。 */
    @Test void restoreReclaimsUnoccupiedBinding() {
        var create = publishBoundUnityFixture();
        String deletion = deleteBoundFixture();
        assertEquals("COMMITTED", tx.commit(requestRestore(deletion), json.createObjectNode()).get("status"));
        assertEquals(id(), matchBoundFixture(create).path("resourceId").asText());
        assertEquals(2030001022, assertThrows(ServiceException.class, () -> resources.createUnity(create)).getCode());
    }

    private ObjectNode publishBoundUnityFixture() {
        // 旧资源先走原有发布事务，再补齐绑定与目录数据，模拟增量上线前已发布的模型。
        tx.commit(op(), commit);
        String guid = "a".repeat(32);
        db.update("UPDATE wx_3d_resource SET upload_source='UNITY_EDITOR',unity_project_key='project',unity_resource_id=7,unity_prefab_guid=? WHERE id=?", guid, id());
        db.update("INSERT INTO wx_3d_model(id,resource_id,tenant_id,resource_belong) VALUES(1,?,'2','MINE')", id());
        var security = mock(SecurityFrameworkService.class);
        when(security.hasPermission(anyString())).thenReturn(true);
        ReflectionTestUtils.setField(resources,"security",security);
        ReflectionTestUtils.setField(resources,"modelWriter",mock(Dim3dModelWriteService.class));
        configureReadyUnityPackage();
        when(access.unityModelScope(any())).thenReturn("TENANT_SHARED");
        var create = json.createObjectNode().put("operationId", UUID.randomUUID().toString()).put("operationType", "CREATE")
                .put("unityProjectKey", "project").put("unityResourceId", "7").put("unityPrefabGuid", guid)
                .put("sharedPackageId", SHARED_ID).put("sharedPackagePath", "car.bundle");
        create.putObject("metadata").put("resourceName", "汽车").put("resourceType", "MODEL").put("assetName", "car");
        create.putObject("modelData").put("modelName", "汽车").put("category", "vehicle").put("assetName", "car");
        return create;
    }

    /** 共享包的存储回读由现有包服务测试覆盖，这里固定返回已就绪的单个包。 */
    private void configureReadyUnityPackage() {
        var packages = mock(ArtResourcePackageService.class);
        when(packages.requireReady(SHARED_ID, "TENANT_SHARED", "2", "project")).thenReturn(
                new ArtResourcePackageService.SharedPackage(SHARED_ID, "TENANT_SHARED", "2", "project", "WebGL",
                        "test", "a".repeat(64), 1, "resources/shared-packages/TENANT_SHARED/2/" + SHARED_ID + "/", "package.ab", "READY"));
        ReflectionTestUtils.setField(resources,"packages",packages);
        ReflectionTestUtils.setField(tx,"packages",packages);
    }

    private JsonNode matchBoundFixture(ObjectNode create) {
        var match = json.createObjectNode().put("unityProjectKey", create.path("unityProjectKey").asText());
        match.putArray("items").addObject().put("unityResourceId", create.path("unityResourceId").asText())
                .put("unityPrefabGuid", create.path("unityPrefabGuid").asText());
        return json.valueToTree(resources.matchUnity(match)).path("items").get(0);
    }

    private String deleteBoundFixture() {
        var request = json.createObjectNode().put("operationId", UUID.randomUUID().toString())
                .put("operationType", "DELETE").put("resourceId", id()).put("expectedRevision", "1");
        String deletion = resources.create(request).get("operationId").toString();
        assertEquals("COMMITTED", tx.commit(deletion, json.createObjectNode()).get("status"));
        return deletion;
    }

    private String requestRestore(String deletion) {
        var request = json.createObjectNode().put("operationId", UUID.randomUUID().toString())
                .put("operationType", "RESTORE").put("resourceId", id()).put("expectedRevision", "2")
                .put("snapshotOperationId", deletion);
        return resources.create(request).get("operationId").toString();
    }
}
