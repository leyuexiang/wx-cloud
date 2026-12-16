package cn.iocoder.wx.module.dimensions.service;

import cn.iocoder.wx.framework.common.exception.ServiceException;
import cn.iocoder.wx.framework.common.pojo.CommonResult;
import cn.iocoder.wx.module.system.api.dict.DictDataApi;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.test.util.ReflectionTestUtils;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import static cn.iocoder.wx.module.dimensions.exception.ArtResourceErrorCode.INVALID_CLOSURE;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 真实 SQL 事务及生产冻结边界；本机对象字节替代远程存储，不替代共享环境或 Unity 画面验收。 */
class ArtResourceBatchServiceTest {
    JdbcTemplate db; DataSourceTransactionManager manager; ArtResourceBatchService batches; ArtSharedArtifactStore shared;
    ArtResourceAccess access; DictDataApi dictionaries; LocalStore store; ArtResourceUploadSigner signer;
    ArtResourceDownloadSigner downloads;
    final ObjectMapper json = new ObjectMapper(); ObjectNode request; Map<String, byte[]> files;
    final String group = "00000000-0000-4000-8000-000000000001";
    static class LocalStore extends ArtResourceObjectStore {
        final Map<String, byte[]> objects = new ConcurrentHashMap<>();
        CountDownLatch entered, release;
        final java.util.concurrent.atomic.AtomicBoolean gated = new java.util.concurrent.atomic.AtomicBoolean();
        @Override protected boolean exists(String key) { return objects.containsKey(key); }
        @Override protected InputStream open(String key) throws Exception {
            byte[] bytes = objects.get(key); if (bytes == null) throw new FileNotFoundException(key); return new ByteArrayInputStream(bytes);
        }
        @Override protected long size(String key) throws Exception { if (!objects.containsKey(key)) throw new FileNotFoundException(key); return objects.get(key).length; }
        @Override protected void write(String key, InputStream input, long size) throws Exception {
            assertFalse(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());
            objects.put(key, input.readAllBytes());
            if (entered != null && gated.compareAndSet(false, true)) { entered.countDown(); assertTrue(release.await(20, TimeUnit.SECONDS)); }
        }
    }
    @BeforeEach void setup() throws Exception {
        var data = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        db = new JdbcTemplate(data); manager = new DataSourceTransactionManager(data);
        db.execute("CREATE TABLE wx_3d_resource(id BIGINT PRIMARY KEY,resource_name VARCHAR(150),resource_type VARCHAR(20),asset_name VARCHAR(150),resource_relative_path VARCHAR(255),resource_scope VARCHAR(20),tenant_id VARCHAR(20),content_state VARCHAR(16),current_revision BIGINT DEFAULT 0,current_operation_id VARCHAR(36),content_hash VARCHAR(64),manifest_sha256 VARCHAR(64),storage_prefix VARCHAR(512),manifest_path VARCHAR(512),platform VARCHAR(20),content_format VARCHAR(32),app_compatibility VARCHAR(128),create_by BIGINT,update_by BIGINT,del_flag CHAR DEFAULT '0')");
        db.execute("CREATE TABLE wx_3d_resource_operation(id VARCHAR(36) PRIMARY KEY,resource_id BIGINT,operation_type VARCHAR(16) CHECK(operation_type IN ('CREATE','REPLACE','DELETE','RESTORE')),resource_scope VARCHAR(20),tenant_id VARCHAR(20),operator_id BIGINT,request_hash VARCHAR(64),expected_revision BIGINT,committed_revision BIGINT,status VARCHAR(16) DEFAULT 'UPLOADING',storage_prefix VARCHAR(512),candidate_descriptor CLOB,before_snapshot CLOB,after_snapshot CLOB,expires_at TIMESTAMP,error_code VARCHAR(64))");
        // 对齐单模型共享包新增列，批量资源恢复时必须继续保留空引用。
        db.execute("ALTER TABLE wx_3d_resource ADD (shared_package_id VARCHAR(36),shared_package_path VARCHAR(512))");
        db.execute("CREATE UNIQUE INDEX operation_resource ON wx_3d_resource_operation(id,resource_id)");
        db.execute("ALTER TABLE wx_3d_resource ADD CONSTRAINT ck_dim3d_resource_ready CHECK(content_state<>'READY' OR platform='WebGL')");
        db.execute("ALTER TABLE wx_3d_resource ADD CONSTRAINT current_operation_resource FOREIGN KEY(current_operation_id,id) REFERENCES wx_3d_resource_operation(id,resource_id)");
        db.execute("CREATE TABLE wx_3d_model(id BIGINT PRIMARY KEY,resource_id BIGINT,model_file_id BIGINT,model_name VARCHAR(50),category VARCHAR(32),resource_belong VARCHAR(16),is_paid VARCHAR(16),status VARCHAR(16),tenant_id VARCHAR(20),data_user_id BIGINT,create_by BIGINT,update_by BIGINT,del_flag CHAR DEFAULT '0')");
        for (String table : List.of("wx_3d_icon", "wx_3d_template")) db.execute("CREATE TABLE " + table + "(id BIGINT PRIMARY KEY,resource_id BIGINT,tenant_id VARCHAR(20),status VARCHAR(16),del_flag CHAR DEFAULT '0')");
        db.execute("CREATE TABLE wx_3d_scene_publication_resource(id BIGINT PRIMARY KEY,resource_id BIGINT)");
        // 删除保护需同时查询模板/草稿引用和旧发布引用。
        db.execute("CREATE TABLE wx_3d_scene_revision_resource(resource_id BIGINT NOT NULL)");
        String ddl = Files.readString(ArtContractFixtures.repositoryFile("deploy/test148/migrations/base-art01/001-base-art-publish.up.sql"));
        // H2 默认字符串区分大小写；只移除 MySQL 引擎和显式字符集语法，约束及 SQL 仍实际执行。
        ddl = ddl.replaceAll("(?m)^--.*$", "").replace(" CHARACTER SET ascii COLLATE ascii_bin", "")
                .replace(" ENGINE=InnoDB DEFAULT CHARSET=utf8mb4", "")
                .replace("DROP CHECK ck_dim3d_resource_ready", "DROP CONSTRAINT ck_dim3d_resource_ready")
                .replace(" AS BINARY)", " AS VARBINARY(512))");
        for (String statement : ddl.split(";")) if (!statement.isBlank()) db.execute(statement);
        access = mock(ArtResourceAccess.class); when(access.actor()).thenReturn(new ArtResourceAccess.Actor(7, 42));
        dictionaries = mock(DictDataApi.class); when(dictionaries.validateDictDataList(anyString(), anyCollection())).thenReturn(CommonResult.success(true));
        store = new LocalStore(); signer = mock(ArtResourceUploadSigner.class); when(signer.sign(anyString(), anyString())).thenReturn("https://upload.invalid/object");
        shared = new ArtSharedArtifactStore(); ReflectionTestUtils.setField(shared, "jdbc", db); ReflectionTestUtils.setField(shared, "store", store);
        downloads = mock(ArtResourceDownloadSigner.class);
        when(downloads.sign(anyString(), anyString())).thenReturn(Map.of("manifestUrl", "https://download.invalid/file", "downloadExpiresAt", "2030-01-01T00:00:00Z"));
        ReflectionTestUtils.setField(shared, "signer", downloads);
        batches = service(); load();
    }
    ArtResourceBatchService service() {
        var service = new ArtResourceBatchService();
        ReflectionTestUtils.setField(service, "jdbc", db); ReflectionTestUtils.setField(service, "transactions", manager);
        ReflectionTestUtils.setField(service, "access", access); ReflectionTestUtils.setField(service, "dictionaries", dictionaries);
        ReflectionTestUtils.setField(service, "store", store); ReflectionTestUtils.setField(service, "shared", shared); ReflectionTestUtils.setField(service, "uploads", signer);
        ReflectionTestUtils.setField(service, "enabled", true);
        return service;
    }
    void load() throws Exception {
        Path root = ArtContractFixtures.repositoryFile("contracts/art01/artifact-set-fixtures/models");
        ObjectNode artifact = (ObjectNode) json.readTree(Files.readAllBytes(root.resolve("artifact-set.json")));
        ObjectNode plan = (ObjectNode) json.readTree(Files.readAllBytes(ArtContractFixtures.repositoryFile("contracts/art01/publish-plan-fixtures/create-models.json")));
        plan.put("operationId", UUID.randomUUID().toString()); sign(plan);
        request = json.createObjectNode(); request.set("plan", plan); request.set("artifactSet", artifact);
        var metadata = request.putArray("metadata"); files = new HashMap<>();
        for (var file : artifact.path("files")) {
            String path = file.path("path").asText(); byte[] bytes;
            if (path.endsWith(".json")) bytes = Files.readAllBytes(root.resolve(path));
            else bytes = ("UnityFS\0" + (path.endsWith(".ab") ? path.substring(0, path.length() - 3) : path)).getBytes(StandardCharsets.UTF_8);
            assertEquals(file.path("sha256").asText(), ArtResourceManifestVerifier.sha256(bytes)); files.put(path, bytes);
            if (path.endsWith(".json")) metadata.addObject().put("path", path).put("base64", Base64.getEncoder().encodeToString(bytes));
        }
    }
    void sign(ObjectNode plan) { plan.put("planHash", new ArtResourcePublishPlanVerifier().planHash(plan)); }
    String operation() { return request.path("plan").path("operationId").asText(); }
    ObjectNode prepare() throws Exception { return batches.prepare(json.writeValueAsBytes(request)); }
    void upload(ObjectNode prepared) throws Exception {
        String domain = db.queryForObject("SELECT domain_id FROM wx_3d_art_operation WHERE id=?", String.class, operation());
        for (JsonNode path : prepared.path("missingFiles")) store.objects.put("resources/staging/art-batches/" + domain + "/" + operation() + "/" + path.asText(), files.get(path.asText()));
    }
    ObjectNode commit(String id) { return batches.commit(operation(), id, json.createObjectNode().put("planHash", request.path("plan").path("planHash").asText())); }
    ObjectNode publish() throws Exception { var prepared = prepare(); upload(prepared); return commit(group); }
    List<String> ids(ObjectNode receipt) {
        List<String> result = new ArrayList<>(); receipt.path("groups").forEach(g -> g.path("bindings").forEach(b -> result.add(b.path("resourceId").asText()))); return result;
    }
    int count(String table) { return db.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class); }
    ArtResourceService resources() {
        var resources = new ArtResourceService();
        ReflectionTestUtils.setField(resources, "jdbc", db); ReflectionTestUtils.setField(resources, "access", access);
        ReflectionTestUtils.setField(resources, "store", store); ReflectionTestUtils.setField(resources, "shared", shared);
        ReflectionTestUtils.setField(resources, "signer", downloads); ReflectionTestUtils.setField(resources, "verifier", new ArtResourceManifestVerifier());
        ReflectionTestUtils.setField(resources, "json", json); ReflectionTestUtils.setField(resources, "transactions", manager);
        return resources;
    }
    ArtResourceTransactionService legacy(ArtResourceService resources) {
        var transactions = new ArtResourceTransactionService();
        ReflectionTestUtils.setField(transactions, "jdbc", db); ReflectionTestUtils.setField(transactions, "access", access);
        ReflectionTestUtils.setField(transactions, "store", store); ReflectionTestUtils.setField(transactions, "shared", shared);
        ReflectionTestUtils.setField(transactions, "resources", resources); ReflectionTestUtils.setField(transactions, "verifier", new ArtResourceManifestVerifier());
        ReflectionTestUtils.setField(transactions, "json", json); ReflectionTestUtils.setField(transactions, "transactions", manager);
        return transactions;
    }

    @Test void threeModelsPublishWithOnePhysicalFileSetAndAtomicDirectory() throws Exception {
        var prepared = prepare(); assertEquals(4, prepared.path("missingFiles").size()); assertEquals(3, count("wx_3d_resource")); assertEquals(0, count("wx_3d_model"));
        upload(prepared); var receipt = commit(group); assertEquals("COMMITTED", receipt.path("status").asText());
        assertEquals(3, new HashSet<>(ids(receipt)).size()); assertEquals(3, count("wx_3d_model")); assertEquals(6, count("wx_3d_art_object"));
        assertEquals(3, count("wx_3d_art_binding")); assertEquals(3, count("wx_3d_resource_operation"));
        assertEquals(3, db.queryForObject("SELECT COUNT(*) FROM wx_3d_resource WHERE content_state='READY' AND current_revision=1", Integer.class));
        assertEquals(6, store.objects.keySet().stream().filter(key -> key.contains("/objects/")).count());
    }

    /** 用合法夹具验证批量准备入口的文件大小声明，物理包字节校验由上传提交及真实产物验收覆盖。 */
    @ParameterizedTest
    @CsvSource({"StandaloneWindows64, 67108864, true", "StandaloneWindows64, 67108865, false",
            "WebGL, 67108864, true", "WebGL, 67108865, false"})
    void prepareChecksSelectedRuntimeFileSizeOnEachPlatform(String platform, long size, boolean accepted) throws Exception {
        String runtimePath = "models/together.ab";
        var artifact = (ObjectNode) request.path("artifactSet");
        var declarations = new HashMap<String, ObjectNode>();
        artifact.path("files").forEach(file -> declarations.put(file.path("path").asText(), (ObjectNode) file));
        artifact.put("platform", platform);
        declarations.get(runtimePath).put("size", Long.toString(size));

        String packPath = artifact.path("packManifestPath").asText();
        var packs = (ObjectNode) json.readTree(files.get(packPath));
        packs.put("platform", platform);
        for (var item : packs.path("packs")) {
            var pack = (ObjectNode) item;
            pack.put("platform", platform);
            if (runtimePath.equals(pack.path("file").asText())) pack.put("size", size);
        }
        String catalogPath = artifact.path("catalogPath").asText();
        var catalog = ((ObjectNode) json.readTree(files.get(catalogPath))).put("platform", platform);
        String releasePath = artifact.path("releaseManifestPath").asText();
        var release = ((ObjectNode) json.readTree(files.get(releasePath))).put("platform", platform);

        // 平台和大小变更会影响相关清单摘要。全部重算，保证失败来自大小校验。
        byte[] catalogBytes = json.writeValueAsBytes(catalog);
        byte[] packBytes = json.writeValueAsBytes(packs);
        release.put("catalogSize", catalogBytes.length).put("catalogSha256", "sha256:" + ArtResourceManifestVerifier.sha256(catalogBytes));
        release.put("packManifestSize", packBytes.length).put("packManifestSha256", "sha256:" + ArtResourceManifestVerifier.sha256(packBytes));
        var metadataBytes = Map.of(catalogPath, catalogBytes, packPath, packBytes, releasePath, json.writeValueAsBytes(release));
        var metadata = request.putArray("metadata");
        metadataBytes.forEach((path, bytes) -> {
            declarations.get(path).put("size", Integer.toString(bytes.length)).put("sha256", ArtResourceManifestVerifier.sha256(bytes));
            metadata.addObject().put("path", path).put("base64", Base64.getEncoder().encodeToString(bytes));
        });
        var verifier = new ArtResourceArtifactSetVerifier();
        String artifactHash = verifier.canonicalHash(artifact);
        artifact.put("contentHash", artifactHash);
        var plan = ((ObjectNode) request.path("plan")).put("artifactHash", artifactHash);
        sign(plan);

        if (accepted) {
            var prepared = prepare();
            assertEquals("PREPARED", prepared.path("receipt").path("status").asText());
            assertTrue(Arrays.asList(json.convertValue(prepared.path("missingFiles"), String[].class)).contains(runtimePath));
        } else {
            // 桌面候选可在制作归档中超过上限，只有进入发布准备才触发运行时限制。
            if ("StandaloneWindows64".equals(platform)) {
                assertDoesNotThrow(() -> verifier.verify(json.writeValueAsBytes(artifact), (path, max) -> metadataBytes.get(path)));
            }
            assertEquals(INVALID_CLOSURE.getCode(), assertThrows(ServiceException.class, this::prepare).getCode());
            assertEquals(0, count("wx_3d_art_operation"));
        }
    }

    @Test void replayAndRestartKeepReservedIdsAndOriginalCommittedReceipt() throws Exception {
        var first = prepare(); assertEquals(ids((ObjectNode) first.path("receipt")), ids((ObjectNode) prepare().path("receipt")));
        upload(first); var committed = commit(group); int objects = store.objects.size();
        batches = service(); assertEquals(committed, batches.query(operation())); assertEquals(committed, commit(group));
        assertEquals(objects, store.objects.size()); assertEquals(3, count("wx_3d_resource"));
    }
    @Test void changedPlanCannotReuseOperationId() throws Exception {
        prepare(); ((ObjectNode) request.path("plan").path("groups").get(0).path("bindings").get(0).path("metadata")).put("resourceName", "另一个名称");
        sign((ObjectNode) request.path("plan")); assertThrows(ServiceException.class, this::prepare); assertEquals(3, count("wx_3d_resource"));
    }
    @Test void cancelledUnpublishedSourcesReuseIdsWithoutOverwritingLiveReservation() throws Exception {
        var first = prepare(); List<String> original = ids((ObjectNode) first.path("receipt"));
        String previous = operation(); ((ObjectNode) request.path("plan")).put("operationId", UUID.randomUUID().toString()); sign((ObjectNode) request.path("plan"));
        assertThrows(ServiceException.class, this::prepare); assertEquals(3, count("wx_3d_resource"));
        batches.cancel(previous); var next = prepare(); assertEquals(original, ids((ObjectNode) next.path("receipt"))); assertEquals(3, count("wx_3d_resource"));
    }
    @Test void directoryFailureRollsBackEntireGroupThenRetryUsesVerifiedObjects() throws Exception {
        var prepared = prepare(); upload(prepared);
        db.execute("ALTER TABLE wx_3d_model ADD CONSTRAINT reject_directory CHECK(model_name<>'水泵甲')");
        assertEquals("FAILED", commit(group).path("status").asText()); assertEquals(0, count("wx_3d_model")); assertEquals(0, count("wx_3d_art_binding"));
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM wx_3d_resource WHERE content_state='READY'", Integer.class));
        assertEquals(6, count("wx_3d_art_object"));
        db.execute("ALTER TABLE wx_3d_model DROP CONSTRAINT reject_directory");
        assertEquals("COMMITTED", commit(group).path("status").asText()); assertEquals(6, count("wx_3d_art_object")); assertEquals(3, count("wx_3d_model"));
    }
    @Test void otherTenantAndOtherOperatorCannotRecoverOperation() throws Exception {
        prepare(); when(access.actor()).thenReturn(new ArtResourceAccess.Actor(7, 43)); assertThrows(ServiceException.class, () -> batches.query(operation()));
        when(access.actor()).thenReturn(new ArtResourceAccess.Actor(8, 42)); assertThrows(ServiceException.class, () -> batches.query(operation()));
    }
    @Test void unplannedUploadPathIsNeverSigned() throws Exception {
        prepare(); ObjectNode body = json.createObjectNode(); body.putArray("paths").add("private/other.bin");
        assertThrows(ServiceException.class, () -> batches.uploadTargets(operation(), body)); verifyNoInteractions(signer);
    }
    @Test void missingObjectFailsWithoutMakingPendingModelsVisible() throws Exception {
        prepare(); assertEquals("FAILED", commit(group).path("status").asText()); assertEquals(0, count("wx_3d_model"));
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM wx_3d_resource WHERE content_state='READY'", Integer.class));
    }
    @Test void twoPreparationsOfSameOperationAllocateOnce() throws Exception {
        byte[] bytes = json.writeValueAsBytes(request); var pool = Executors.newFixedThreadPool(2);
        try {
            var a = pool.submit(() -> batches.prepare(bytes)); var b = pool.submit(() -> batches.prepare(bytes));
            assertEquals(ids((ObjectNode) a.get().path("receipt")), ids((ObjectNode) b.get().path("receipt")));
            assertEquals(3, count("wx_3d_resource")); assertEquals(1, count("wx_3d_art_operation"));
        } finally { pool.shutdownNow(); }
    }
    @Test void separateGroupsReportPartialThenComplete() throws Exception {
        var groups = (ArrayNode) request.path("plan").path("groups"); var bindings = (ArrayNode) groups.get(0).path("bindings");
        JsonNode last = bindings.remove(2); String second = "00000000-0000-4000-8000-000000000002";
        groups.addObject().put("groupId", second).putArray("bindings").add(last); sign((ObjectNode) request.path("plan"));
        var prepared = prepare(); upload(prepared);
        assertEquals("PARTIAL", commit(group).path("status").asText()); assertEquals(2, count("wx_3d_model"));
        assertEquals("COMMITTED", commit(second).path("status").asText()); assertEquals(3, count("wx_3d_model"));
    }
    @Test void sourceCatalogUsesStableIdsAndDirectoryFacts() throws Exception {
        var receipt = publish(); var source = batches.sources("TENANT_SHARED", "source/pumps").path("sources"); assertEquals(3, source.size());
        assertEquals(new HashSet<>(ids(receipt)), new HashSet<>(List.of(source.get(0).path("resourceId").asText(), source.get(1).path("resourceId").asText(), source.get(2).path("resourceId").asText())));
        assertTrue(source.get(0).has("metadataHash"));
    }
    @Test void fixedRevisionSignsOnlySelectedMemberFromSharedObjectIndex() throws Exception {
        var receipt = publish(); String id = ids(receipt).get(0); var resources = resources();
        var descriptor = resources.current(id, ArtResourceBindingManifest.FORMAT); String hash = descriptor.get("contentHash").toString();
        clearInvocations(downloads);
        resources.file(id, "1", hash, "models/together.ab");
        var object = db.queryForMap("SELECT storage_prefix,relative_path FROM wx_3d_art_object WHERE sha256=?", ArtResourceManifestVerifier.sha256(files.get("models/together.ab")));
        verify(downloads).sign(object.get("storage_prefix").toString(), object.get("relative_path").toString());
        assertThrows(ServiceException.class, () -> resources.file(id, "1", hash, "models/separate.ab"));
        assertThrows(ServiceException.class, () -> resources.file(id, "1", hash, "ArtReleaseManifest.json"));
        verifyNoMoreInteractions(downloads);
    }
    @Test void oldSingleReplaceCannotBypassBatchButDeleteAndRestoreKeepSharedReferences() throws Exception {
        var receipt = publish(); String id = ids(receipt).get(0); var resources = resources(); var tx = legacy(resources);
        ObjectNode change = json.createObjectNode().put("operationId", UUID.randomUUID().toString()).put("operationType", "REPLACE").put("resourceId", id).put("expectedRevision", "1");
        assertThrows(ServiceException.class, () -> resources.create(change));
        String snapshot = db.queryForObject("SELECT id FROM wx_3d_resource_operation WHERE resource_id=? AND committed_revision=1", String.class, id);
        change.put("operationId", UUID.randomUUID().toString()).put("operationType", "DELETE");
        var deletion = resources.create(change); tx.commit(deletion.get("operationId").toString(), json.createObjectNode());
        assertThrows(ServiceException.class, () -> resources.current(id, ArtResourceBindingManifest.FORMAT)); assertEquals(6, count("wx_3d_art_object"));
        change.put("operationId", UUID.randomUUID().toString()).put("operationType", "RESTORE").put("expectedRevision", "2").put("snapshotOperationId", snapshot);
        var restore = resources.create(change); tx.commit(restore.get("operationId").toString(), json.createObjectNode());
        var current = resources.current(id, ArtResourceBindingManifest.FORMAT); assertEquals("3", current.get("currentRevision"));
        var restored = db.queryForMap("SELECT shared_package_id,shared_package_path FROM wx_3d_resource WHERE id=?", id);
        assertNull(restored.get("shared_package_id")); assertNull(restored.get("shared_package_path"));
        resources.file(id, "3", current.get("contentHash").toString(), "models/together.ab");
        assertEquals(6, count("wx_3d_art_object")); assertEquals(3, count("wx_3d_model")); assertEquals(4, count("wx_3d_art_binding"));
    }
    @Test void expiredReservationCanBeRepreparedWithSameId() throws Exception {
        var previous = prepare(); List<String> reserved = ids((ObjectNode) previous.path("receipt"));
        db.update("UPDATE wx_3d_art_operation SET expires_at=0 WHERE id=?", operation());
        ((ObjectNode) request.path("plan")).put("operationId", UUID.randomUUID().toString()); sign((ObjectNode) request.path("plan"));
        assertEquals(reserved, ids((ObjectNode) prepare().path("receipt"))); assertEquals(3, count("wx_3d_resource"));
    }
    @Test void activeValidationLeaseReturnsProgressThenExpiredLeaseCanRecover() throws Exception {
        var prepared = prepare(); upload(prepared);
        db.update("UPDATE wx_3d_art_group SET status='VERIFYING',attempt_id=?,lease_until=?", UUID.randomUUID().toString(), java.time.Instant.now().plusSeconds(100).getEpochSecond());
        assertEquals("RUNNING", commit(group).path("status").asText()); assertEquals(0, count("wx_3d_art_object"));
        db.update("UPDATE wx_3d_art_group SET lease_until=0"); assertEquals("COMMITTED", commit(group).path("status").asText());
    }
    void replacementPlan() {
        var catalog = batches.sources("TENANT_SHARED", request.path("plan").path("sourceNamespace").asText()).path("sources");
        Map<String, JsonNode> sources = new HashMap<>(); catalog.forEach(row -> sources.put(row.path("sourceKey").asText(), row));
        ObjectNode plan = (ObjectNode) request.path("plan"); plan.put("operationId", UUID.randomUUID().toString());
        for (JsonNode row : plan.path("groups").get(0).path("bindings")) {
            var source = sources.get(row.path("sourceKey").asText());
            ((ObjectNode) row).put("action", "REPLACE").put("resourceId", source.path("resourceId").asText())
                    .put("expectedRevision", source.path("revision").asText()).put("expectedMetadataHash", source.path("metadataHash").asText());
        }
        sign(plan);
    }
    @Test void directoryOnlyChangesKeepIdsAndContentRevisions() throws Exception {
        var initial = publish(); replacementPlan();
        for (JsonNode row : request.path("plan").path("groups").get(0).path("bindings")) ((ObjectNode) row.path("metadata")).put("resourceName", "目录新名称");
        sign((ObjectNode) request.path("plan")); var prepared = prepare(); assertEquals(0, prepared.path("missingFiles").size());
        var changed = commit(group); assertEquals("COMMITTED", changed.path("status").asText()); assertEquals(ids(initial), ids(changed));
        assertEquals(3, count("wx_3d_resource_operation")); assertEquals(3, count("wx_3d_art_binding"));
        var descriptor = resources().current(ids(changed).get(0), ArtResourceBindingManifest.FORMAT);
        assertEquals("1", descriptor.get("currentRevision")); assertEquals("目录新名称", descriptor.get("resourceName"));
    }
    @Test void staleDirectoryConflictsWholeGroupAndKeepsOtherModels() throws Exception {
        var initial = publish(); replacementPlan(); prepare();
        db.update("UPDATE wx_3d_model SET model_name='另一操作者的新名称' WHERE resource_id=?", ids(initial).get(0));
        var receipt = commit(group); assertEquals("CONFLICT", receipt.path("groups").get(0).path("status").asText());
        assertEquals(3, count("wx_3d_resource_operation")); assertEquals(3, db.queryForObject("SELECT COUNT(*) FROM wx_3d_resource WHERE current_revision=1", Integer.class));
    }
    @Test void sameBytesInAnotherTenantStillRequireOwnUploadAndIndex() throws Exception {
        publish(); when(access.actor()).thenReturn(new ArtResourceAccess.Actor(7, 43));
        ((ObjectNode) request.path("plan")).put("operationId", UUID.randomUUID().toString()); sign((ObjectNode) request.path("plan"));
        var own = prepare(); assertEquals(4, own.path("missingFiles").size()); upload(own);
        assertEquals("COMMITTED", commit(group).path("status").asText()); assertEquals(12, count("wx_3d_art_object"));
    }
    @Test void cancelledInflightAttemptCannotPublishLateOrAllocateDifferentIds() throws Exception {
        var prepared = prepare(); upload(prepared); List<String> reserved = ids((ObjectNode) prepared.path("receipt"));
        store.entered = new CountDownLatch(1); store.release = new CountDownLatch(1); var pool = Executors.newSingleThreadExecutor();
        try {
            Future<ObjectNode> running = pool.submit(() -> commit(group)); assertTrue(store.entered.await(10, TimeUnit.SECONDS));
            batches.cancel(operation()); store.release.countDown();
            assertEquals("CANCELLED", running.get(20, TimeUnit.SECONDS).path("status").asText()); assertEquals(0, count("wx_3d_model"));
            ((ObjectNode) request.path("plan")).put("operationId", UUID.randomUUID().toString()); sign((ObjectNode) request.path("plan"));
            var next = prepare(); assertEquals(reserved, ids((ObjectNode) next.path("receipt"))); assertEquals(0, next.path("missingFiles").size());
            assertEquals("COMMITTED", commit(group).path("status").asText()); assertEquals(3, count("wx_3d_resource"));
        } finally { store.release.countDown(); pool.shutdownNow(); }
    }
    @Test void staleLeaseCannotOverwriteSuccessfulRecovery() throws Exception {
        var prepared = prepare(); upload(prepared); store.entered = new CountDownLatch(1); store.release = new CountDownLatch(1);
        var pool = Executors.newSingleThreadExecutor();
        try {
            Future<ObjectNode> first = pool.submit(() -> commit(group)); assertTrue(store.entered.await(10, TimeUnit.SECONDS));
            db.update("UPDATE wx_3d_art_group SET lease_until=0"); var recovered = commit(group); assertEquals("COMMITTED", recovered.path("status").asText());
            store.release.countDown(); assertEquals(recovered, first.get(20, TimeUnit.SECONDS));
            assertEquals(3, count("wx_3d_resource_operation")); assertEquals(3, count("wx_3d_art_binding")); assertEquals(6, count("wx_3d_art_object"));
        } finally { store.release.countDown(); pool.shutdownNow(); }
    }
    @Test void disabledBatchApiDoesNotReserveAnything() {
        ReflectionTestUtils.setField(batches, "enabled", false);
        assertThrows(ServiceException.class, this::prepare); assertEquals(0, count("wx_3d_resource")); assertFalse(batches.capabilities().path("enabled").asBoolean());
    }
    @Test void actualUnityBytesFreezeThroughRealSqlGroupCommit() throws Exception {
        String actual = System.getProperty("bar.artifact.root"); org.junit.jupiter.api.Assumptions.assumeTrue(actual != null);
        actualPublish(Path.of(actual), 3, System.getProperty("bar.batch.output"));
    }
    @Test void oneHundredModelsShareTenEntrancePackages() throws Exception {
        String actual = System.getProperty("bar.capacity.root"); org.junit.jupiter.api.Assumptions.assumeTrue(actual != null);
        actualPublish(Path.of(actual), 100, System.getProperty("bar.capacity.output"));
    }
    void actualPublish(Path root, int expectedModels, String output) throws Exception {
        ObjectNode artifact = (ObjectNode) json.readTree(Files.readAllBytes(root.resolve("artifact-set.json")));
        assertEquals(expectedModels, artifact.path("entries").size());
        request.set("artifactSet", artifact); ObjectNode plan = (ObjectNode) request.path("plan");
        plan.put("sourceNamespace", artifact.path("sourceNamespace").asText()).put("artifactHash", artifact.path("contentHash").asText());
        var bindings = ((ObjectNode) plan.path("groups").get(0)).putArray("bindings");
        for (JsonNode entry : artifact.path("entries")) bindings.addObject().put("action", "CREATE").put("sourceKey", entry.path("sourceKey").asText())
                .putObject("metadata").put("resourceName", "真实生产模型").put("category", "equipment");
        sign(plan); files = new HashMap<>(); var metadata = request.putArray("metadata");
        Set<String> metadataPaths = Set.of(artifact.path("releaseManifestPath").asText(), artifact.path("catalogPath").asText(), artifact.path("packManifestPath").asText());
        for (JsonNode file : artifact.path("files")) {
            String path = file.path("path").asText(); assertTrue(file.path("size").asLong() < 4 * 1024 * 1024);
            byte[] bytes = Files.readAllBytes(root.resolve(path)); files.put(path, bytes);
            if (metadataPaths.contains(path)) metadata.addObject().put("path", path).put("base64", Base64.getEncoder().encodeToString(bytes));
        }
        var receipt = publish(); assertEquals("COMMITTED", receipt.path("status").asText());
        // 释放主清单只用于完整制作预检，其余唯一文件投影至共享对象，各模型只有独立的小描述。
        assertEquals(artifact.path("files").size() - 1, count("wx_3d_art_object"));
        assertEquals(expectedModels == 100 ? 11 : 3, count("wx_3d_art_pack_identity")); assertEquals(expectedModels, count("wx_3d_model"));
        assertEquals(expectedModels, new HashSet<>(ids(receipt)).size());
        if (output != null) {
            Path destination = Path.of(output).toAbsolutePath(); assertTrue(destination.startsWith(Path.of("D:/UnityProject/jtyf-dts-webgpu/artifacts/Builds/latest")));
            Files.createDirectory(destination); Files.createDirectory(destination.resolve("bindings"));
            Files.writeString(destination.resolve("receipt.json"), json.writerWithDefaultPrettyPrinter().writeValueAsString(receipt));
            for (var row : db.queryForList("SELECT resource_id,manifest_prefix,manifest_path FROM wx_3d_art_binding ORDER BY resource_id"))
                Files.write(destination.resolve("bindings").resolve(row.get("resource_id") + ".json"), store.readManifest(row.get("manifest_prefix").toString(), row.get("manifest_path").toString()));
        }
    }
}
