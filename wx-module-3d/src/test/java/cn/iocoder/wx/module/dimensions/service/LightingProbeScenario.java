package cn.iocoder.wx.module.dimensions.service;

import cn.iocoder.wx.framework.common.exception.ServiceException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.util.ReflectionTestUtils.setField;

/** 从真实工作台快照生成播放器输入。资源上传已完成，使用隔离库验证后续创建、连续保存及停发后的固定授权。 */
final class LightingProbeScenario {
    private final ObjectMapper json = new ObjectMapper();
    private final ArtResourceManifestVerifier parser = new ArtResourceManifestVerifier();
    private final ArtResourceObjectStore store = mock(ArtResourceObjectStore.class);
    private final LightingProfiles profiles = new LightingProfiles();
    private final ScenePublicationFileService files = new ScenePublicationFileService();
    private final ScenePublicationTicketService tickets = mock(ScenePublicationTicketService.class);
    private final Dim3dSceneService scenes;
    private final JdbcTemplate jdbc;
    private final ScenePublicationService publications;
    private final Map<String,byte[]> manifests = new LinkedHashMap<>();

    LightingProbeScenario(JdbcTemplate jdbc, Dim3dSceneService scenes, ArtResourceAccess access) throws Exception {
        this.jdbc = jdbc;
        this.scenes = scenes;
        createTables();
        var tx = new DataSourceTransactionManager(Objects.requireNonNull(jdbc.getDataSource()));
        var dependencies = new ScenePublicationDependencyService();
        setField(dependencies, "jdbc", jdbc);
        setField(dependencies, "parser", parser);
        setField(dependencies, "lightingProfiles", profiles);
        setField(scenes, "lightingProfiles", profiles);
        setField(scenes, "lightingStore", store);
        setField(scenes, "lightingParser", parser);
        setField(scenes, "lightingDependencies", dependencies);
        setField(scenes, "lightingTransactions", tx);
        var target = new ScenePublicationService();
        setField(target, "jdbc", jdbc);
        setField(target, "access", access);
        setField(target, "dependencies", dependencies);
        var factory = new ProxyFactory(target);
        factory.addAdvice(new TransactionInterceptor(tx, new AnnotationTransactionAttributeSource()));
        publications = (ScenePublicationService) factory.getProxy();
        setField(files, "jdbc", jdbc);
        setField(files, "access", access);
        setField(files, "tickets", tickets);
        setField(files, "parser", parser);
    }

    private void createTables() throws Exception {
        jdbc.execute("ALTER TABLE wx_3d_scene_revision ADD COLUMN content_hash CHAR(64)");
        for (String migration : List.of("003-publication-audit", "004-publication-resource")) {
            String sql = Files.readString(Path.of("../deploy/test148/migrations/data09/" + migration + ".up.sql"))
                    .replace("ENGINE=InnoDB DEFAULT CHARSET=utf8mb4", "").replace(" COLLATE utf8mb4_bin", "");
            for (String part : sql.split(";")) if (!part.isBlank()) jdbc.execute(part);
        }
        jdbc.execute("ALTER TABLE wx_3d_scene_publication_resource ADD COLUMN platform VARCHAR(32) DEFAULT 'WebGL' NOT NULL");
        jdbc.execute("""
                CREATE TABLE wx_3d_resource(id BIGINT PRIMARY KEY,resource_scope VARCHAR(32),tenant_id VARCHAR(20),
                resource_type VARCHAR(20),current_revision BIGINT,del_flag CHAR,content_state VARCHAR(16),
                content_format VARCHAR(64),upload_source VARCHAR(64),platform VARCHAR(32))""");
        jdbc.execute("""
                CREATE TABLE wx_3d_resource_operation(id VARCHAR(36) PRIMARY KEY,resource_id BIGINT,committed_revision BIGINT,
                resource_scope VARCHAR(32),tenant_id VARCHAR(20),status VARCHAR(16),after_snapshot LONGTEXT,
                operator_id BIGINT,candidate_descriptor LONGTEXT)""");
        jdbc.execute("""
                CREATE TABLE wx_3d_art_binding(resource_id BIGINT,revision BIGINT,domain_id BIGINT,source_namespace VARCHAR(128),
                source_key VARCHAR(160),artifact_hash CHAR(64),manifest_sha256 CHAR(64),content_hash CHAR(64))""");
        jdbc.execute("""
                CREATE TABLE wx_3d_art_source(resource_id BIGINT,domain_id BIGINT,source_namespace VARCHAR(128),
                source_key VARCHAR(160),mapping_state VARCHAR(16),resource_kind VARCHAR(16))""");
        jdbc.execute("CREATE TABLE wx_3d_art_operation(id VARCHAR(36),request_json BLOB,artifact_hash CHAR(64))");
    }

    static Map<String,ArtResourceBindingManifest.Created> bindings(Path models, Map<String,String> ids) throws IOException {
        return new ArtResourceBindingManifest().createAll(Files.readAllBytes(models.resolve("artifact-set.json")), (path, max) -> {
            try { return Files.readAllBytes(models.resolve(path)); }
            catch (IOException error) { throw new UncheckedIOException(error); }
        }, ids);
    }

    private void register(String operation, byte[] raw, JsonNode candidate, LightingMetadata lighting) throws Exception {
        JsonNode main = json.readTree(raw);
        String id = main.path("resourceId").textValue();
        String prefix = "resources/fixture/" + id + "/";
        var snapshot = json.createObjectNode();
        var resource = snapshot.putObject("resource").put("id", id).put("current_revision", "1")
                .put("content_hash", main.path("contentHash").asText()).put("manifest_sha256", ArtResourceManifestVerifier.sha256(raw))
                .put("content_state", "READY").put("del_flag", "0").put("content_format", main.path("contentFormat").asText())
                .put("platform", "WebGL").put("app_compatibility", main.path("appCompatibility").asText())
                .put("storage_prefix", prefix).put("manifest_path", "manifest.json");
        if (lighting != null) {
            var verified = parser.verify(raw, id, ArtResourceManifestVerifier.sha256(raw));
            var light = ArtResourceClosureVerifier.inspectLighting(verified, lighting, parser).light();
            resource.set("lightingProfile", LightingProfiles.proof(light));
            when(store.lighting(prefix)).thenReturn(lighting);
        }
        jdbc.update("INSERT INTO wx_3d_resource VALUES(?,'GLOBAL_SYSTEM','0',?,1,'0','READY',?,'UNITY_EDITOR','WebGL')",
                id, lighting == null ? "MODEL" : "LIGHTING", main.path("contentFormat").textValue());
        jdbc.update("INSERT INTO wx_3d_resource_operation VALUES(?,?,1,'GLOBAL_SYSTEM','0','COMMITTED',?,2,?)",
                operation, id, snapshot.toString(), candidate.toString());
    }

    private ArtResourceBindingManifest.Verified model(Path root) throws Exception {
        var models = root.resolve("WebGL/models");
        var artifact = json.readTree(Files.readAllBytes(models.resolve("artifact-set.json")));
        String key = artifact.at("/entries/0/sourceKey").textValue();
        var created = bindings(models, Map.of(key, "100001")).get(key);
        var manifest = created.manifest();
        manifests.put(manifest.resourceId(), created.bytes());
        String batch = UUID.randomUUID().toString();
        register(UUID.randomUUID().toString(), created.bytes(), json.createObjectNode().put("batchOperationId",batch), null);
        String space = artifact.path("sourceNamespace").asText();
        jdbc.update("INSERT INTO wx_3d_art_source VALUES(?,1,?,?,'ACTIVE','MODEL')", manifest.resourceId(), space, key);
        jdbc.update("INSERT INTO wx_3d_art_binding VALUES(?,1,1,?,?,?,?,?)", manifest.resourceId(), space, key,
                manifest.artifactHash(), manifest.manifestSha256(), manifest.contentHash());
        var record = json.createObjectNode();
        record.set("artifactSet", artifact);
        String catalog = artifact.path("catalogPath").asText();
        record.putArray("metadata").addObject().put("path",catalog)
                .put("base64",Base64.getEncoder().encodeToString(Files.readAllBytes(models.resolve(catalog))));
        jdbc.update("INSERT INTO wx_3d_art_operation VALUES(?,?,?)", batch, json.writeValueAsBytes(record), manifest.artifactHash());
        return manifest;
    }

    private ObjectNode template(Path root, ArtResourceBindingManifest.Verified model) throws Exception {
        var request = (ObjectNode)json.readTree(Files.readAllBytes(root.resolve("request.json")));
        request.put("category", "测试");
        var deps = (ObjectNode)json.readTree(request.path("dependenciesJson").asText());
        var pins = deps.at("/lightingTemplate/platformManifests/WebGL/resources");
        var pin = (ObjectNode)pins.get(0);
        assertEquals(model.resourceId(), pin.path("assetId").asText());
        pin.put("contentHash", model.contentHash()).put("manifestSha256", model.manifestSha256());
        request.put("dependenciesJson", deps.toString());
        Path snapshot;
        try (var paths = Files.list(root.resolve("WebGL"))) {
            snapshot = paths.filter(path -> path.getFileName().toString().matches("s-[0-9a-f]{16}")).findFirst().orElseThrow();
        }
        var data = json.createObjectNode();
        for (String name : LightingMetadata.NAMES)
            data.put(name, Base64.getEncoder().encodeToString(Files.readAllBytes(snapshot.resolve(name))));
        var lighting = new LightingMetadata(data);
        register(request.at("/platformOperationIds/WebGL").asText(), lighting.read("manifest.json"), request, lighting);
        if (deps.at("/lightingTemplate/platformManifests/WebGL/requiredCapabilities").size() > 1) {
            profiles.web = "";
            assertThrows(ServiceException.class, () -> scenes.commitLighting(request));
        }
        profiles.web = "baked-color+light-probes@local,baked-color+reflection-probes@local,baked-color+light-probes+reflection-probes@local";
        var result = scenes.commitLighting(request);
        assertEquals(result, scenes.commitLighting(request));
        assertEquals(1, result.get("templateVersionNo"));
        assertEquals(409, assertThrows(ServiceException.class,
                () -> scenes.commitLighting(request.deepCopy().put("templateName", "换内容"))).getCode());
        return json.valueToTree(result);
    }

    private ObjectNode scene(String sceneId, JsonNode expected, boolean move) throws Exception {
        var result = json.createObjectNode().put("sceneId", sceneId);
        String lock = scenes.lock(sceneId, "本机光照验证").get("lockToken").toString();
        for (int i = 1; i <= 2; i++) {
            var old = (Map<?,?>)scenes.info(sceneId).get("currentRevision");
            var request = json.createObjectNode().put("sceneId", sceneId).put("lockToken", lock)
                    .put("requestId", UUID.randomUUID().toString()).put("baseRevisionNo", i).put("schemaVersion",1);
            for (String key : List.of("sceneJson", "threeDJson", "twoDJson", "dependenciesJson"))
                request.put(key, old.get(key).toString());
            var three = (ObjectNode)json.readTree(request.path("threeDJson").asText());
            var item = (ObjectNode)three.at("/objects/0");
            item.put("name", "编辑原件" + i);
            if (move) {
                var transform = (ObjectNode)item.path("transform");
                transform.putArray("position").add(1).add(0).add(0);
                transform.putArray("rotation").add(0).add(.15).add(0);
                transform.putArray("scale").add(1).add(1.1).add(1);
            }
            request.put("threeDJson", three.toString());
            var saved = scenes.save(request);
            assertEquals(i+1, saved.get("revisionNo"));
            assertEquals(saved.get("revisionId"), scenes.save(request).get("revisionId"));
        }
        var reopened = scenes.info(sceneId);
        var latest = (Map<?,?>)reopened.get("currentRevision");
        assertEquals(3, latest.get("revisionNo"));
        var deps = json.readTree(latest.get("dependenciesJson").toString());
        assertEquals(expected, deps.at("/lightingTemplate/platformManifests"));
        var item = json.readTree(latest.get("threeDJson").toString()).at("/objects/0");
        assertEquals("编辑原件2", item.path("name").asText());
        assertEquals("placement-trial", item.path("placementKey").asText());
        assertEquals(move ? 1 : 0, item.at("/transform/position/0").asInt());
        result.set("scene", json.valueToTree(reopened));

        String id = publications.publishCurrent(sceneId, 3, "publish-" + sceneId).get("publicationId").toString();
        assertEquals(id, publications.publishCurrent(sceneId, 3, "publish-" + sceneId).get("publicationId"));
        result.put("publicationId", id);
        var grant = new ScenePublicationTicketService.ResourceGrant(id, 2, Instant.now().plusSeconds(60));
        when(tickets.authorizeResources(id)).thenReturn(grant);
        var directory = files.list(id).get("resources");
        var light = deps.at("/lightingTemplate/lightingResourceKey").asText();
        var model = deps.at("/resources/0/resourceKey").asText();
        var body = json.createObjectNode().put("sceneId", sceneId).put("revisionNo", 3).put("platform","WebGL");
        body.putArray("resourceKeys").add(light).add(model);
        assertEquals(directory, files.draftResources(body).get("resources"));
        assertEquals(directory, files.batch(grant, Set.of(light, model)));
        result.set("catalog", json.valueToTree(directory));
        result.set("initial", json.valueToTree(files.batch(grant, Set.of(light))));
        result.set("increment", json.valueToTree(files.batch(grant, Set.of(model))));
        assertThrows(ServiceException.class, () -> files.batch(grant, Set.of("model/wrong")));
        assertThrows(ServiceException.class, () -> files.draftResources(body.deepCopy().put("platform","StandaloneWindows64")));
        return result;
    }

    void run(Path root, String group, Path output) throws Exception {
        var folder = root.resolve(group);
        var model = model(folder);
        var receipt = template(folder, model);
        exercise(root, group, output, model, receipt);
    }

    private void exercise(Path root, String group, Path output, ArtResourceBindingManifest.Verified model,
                          ObjectNode receipt) throws Exception {
        var result = json.createObjectNode();
        result.set("receipt", receipt);
        String template = receipt.path("id").asText();
        String templateScene = receipt.path("templateSceneId").asText();
        var create = json.createObjectNode().put("templateSceneId",templateScene).put("templateVersionNo",1)
                .put("name","网页光照场景").put("targetSceneType","local3d").put("requestId",UUID.randomUUID().toString());
        var created = scenes.createFromTemplate(create);
        assertEquals(created.get("sceneId"), scenes.createFromTemplate(create).get("sceneId"));
        String original = created.get("sceneId").toString();
        String copy = scenes.copy(original).get("sceneId").toString();
        assertNotEquals(original, copy);
        assertEquals("测试", jdbc.queryForObject("SELECT scene_category FROM wx_3d_scene WHERE id=?",String.class,original));
        result.set("first",json.valueToTree(scenes.info(original)));
        publications.publishCurrent(original, 1, "prior-" + original);
        if ("b".equals(group)) {
            var second = template(root.resolve("second"),model);
            assertNotEquals(template,second.path("id").asText());
            assertNotEquals(templateScene,second.path("templateSceneId").asText());
            result.set("second",second);
            // 两份模板共用已登记的模型绑定。新灯光同样走创建、复制、停发、保存和签发，不重登记模型。
            var primaryPins = receipt.at("/platformManifests/WebGL/resources");
            var nextPins = second.at("/platformManifests/WebGL/resources");
            assertEquals(primaryPins.get(0), nextPins.get(0));
            assertNotEquals(primaryPins.get(1), nextPins.get(1));
            exercise(root, "second", output, model, second);
        }
        profiles.web = "";
        var another = create.deepCopy().put("requestId",UUID.randomUUID().toString());
        if (!"e".equals(group)) assertThrows(ServiceException.class, () -> scenes.createFromTemplate(another));
        scenes.changeTemplateStatus(template,"OFFLINE");
        assertThrows(ServiceException.class, () -> scenes.createFromTemplate(another));
        var expected = receipt.path("platformManifests");
        var first = scene(original,expected,false);
        var duplicate = scene(copy,expected,true);
        assertEquals(first.path("catalog"), duplicate.path("catalog"));
        assertNotEquals(json.readTree(first.at("/scene/currentRevision/threeDJson").asText()).at("/objects/0/instanceId"),
                json.readTree(duplicate.at("/scene/currentRevision/threeDJson").asText()).at("/objects/0/instanceId"));
        result.set("original", first);
        result.set("copy", duplicate);
        if (output != null) {
            Path destination = Files.createDirectory(output.resolve(group));
            Files.write(destination.resolve("scenario.json"), json.writerWithDefaultPrettyPrinter().writeValueAsBytes(result));
            for (var file : manifests.entrySet()) Files.write(destination.resolve(file.getKey()+".json"), file.getValue());
        }
    }
}
