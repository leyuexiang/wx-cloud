package cn.iocoder.wx.module.dimensions.service;

import cn.iocoder.wx.framework.common.exception.ServiceException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 使用真实绑定 SQL 与清单解析，存储和签名边界替换为受控测试对象。 */
class ScenePublicationFileServiceTest {
    private ScenePublicationFileService service;
    private ArtResourcePackageService packages;
    private ScenePublicationTicketService tickets;
    private ArtResourceObjectStore store;
    private ArtResourceDownloadSigner signer;
    private JdbcTemplate jdbc;
    private ScenePublicationTicketService.ResourceGrant grant;
    private ArtResourceAccess access;

    @BeforeEach void setup() throws Exception {
        jdbc = new JdbcTemplate(new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", ""));
        jdbc.execute("CREATE TABLE wx_3d_scene_publication_resource(publication_id VARCHAR(64),tenant_id BIGINT,resource_key VARCHAR(160),resource_id BIGINT,resource_revision BIGINT,content_hash VARCHAR(64),manifest_sha256 VARCHAR(64),operation_id VARCHAR(36),resource_scope VARCHAR(32),resource_tenant_id VARCHAR(20),snapshot_json CLOB,platform VARCHAR(32))");
        jdbc.execute("CREATE TABLE wx_3d_resource(id BIGINT,resource_scope VARCHAR(32),tenant_id VARCHAR(20),del_flag CHAR,content_state VARCHAR(16),current_revision BIGINT,resource_type VARCHAR(16) DEFAULT 'MODEL')");
        jdbc.execute("CREATE TABLE wx_3d_resource_operation(id VARCHAR(36),resource_id BIGINT,committed_revision BIGINT,resource_scope VARCHAR(32),tenant_id VARCHAR(20),status VARCHAR(16),after_snapshot CLOB)");
        var parser = new ArtResourceManifestVerifier();
        var json = new ObjectMapper();
        var manifest = json.createObjectNode().put("schemaVersion", "wx.art-resource.v1").put("resourceId", "21")
                .put("contentFormat", "unity.assetbundle.v1").put("platform", "WebGL").put("appCompatibility", "test");
        manifest.putObject("entry").put("kind", "MODEL").put("assetName", "car").put("packagePath", "models/car")
                .put("nativeManifestPath", "native").put("catalogPath", "catalog.json").put("packManifestPath", "packs.json");
        var files = manifest.putArray("files");
        for (String path : List.of("models/car", "native", "catalog.json", "packs.json"))
            files.addObject().put("path", path).put("size", "1").put("sha256", "a".repeat(64));
        String hash = parser.canonicalHash(manifest);
        manifest.put("contentHash", hash);
        byte[] bytes = json.writeValueAsBytes(manifest);
        String manifestHash = ArtResourceManifestVerifier.sha256(bytes);
        var snapshot = json.createObjectNode();
        snapshot.putObject("resource").put("id", "21").put("current_revision", "1").put("content_hash", hash)
                .put("manifest_sha256", manifestHash).put("content_state", "READY").put("del_flag", "0")
                .put("content_format", "unity.assetbundle.v1").put("platform", "WebGL").put("app_compatibility", "test")
                .put("storage_prefix", "resources/old/").put("manifest_path", "manifest.json");
        jdbc.update("INSERT INTO wx_3d_scene_publication_resource VALUES('PUB-1',2,'model',21,1,?,?,'operation','TENANT_SHARED','2',?,'WebGL')", hash, manifestHash, snapshot.toString());
        jdbc.update("INSERT INTO wx_3d_resource(id,resource_scope,tenant_id,del_flag,content_state,current_revision) VALUES(21,'TENANT_SHARED','2','0','READY',2)");
        jdbc.update("INSERT INTO wx_3d_resource_operation VALUES('operation',21,1,'TENANT_SHARED','2','COMMITTED',?)", snapshot.toString());
        tickets = mock(ScenePublicationTicketService.class);
        grant = new ScenePublicationTicketService.ResourceGrant("PUB-1", 2, Instant.now().plusSeconds(60));
        when(tickets.authorizeResources("ticket")).thenReturn(grant);
        store = mock(ArtResourceObjectStore.class);
        when(store.readManifest("resources/old/", "manifest.json")).thenReturn(bytes);
        signer = mock(ArtResourceDownloadSigner.class);
        when(signer.signUntil(anyString(), anyString(), any())).thenReturn(Map.of("manifestUrl", "https://example.invalid/unit-file", "downloadExpiresAt", grant.expiresAt().toString()));
        access = mock(ArtResourceAccess.class);
        var resources = new ArtResourceService();
        packages = mock(ArtResourcePackageService.class);
        ReflectionTestUtils.setField(resources, "verifier", parser);
        ReflectionTestUtils.setField(resources, "modelVerifier", new ModelResourceManifestVerifier());
        ReflectionTestUtils.setField(resources, "store", store);
        ReflectionTestUtils.setField(resources, "access", access);
        ReflectionTestUtils.setField(resources, "packages", packages);
        service = new ScenePublicationFileService();
        ReflectionTestUtils.setField(service, "jdbc", jdbc);
        ReflectionTestUtils.setField(service, "tickets", tickets);
        ReflectionTestUtils.setField(service, "resources", resources);
        ReflectionTestUtils.setField(service, "parser", parser);
        ReflectionTestUtils.setField(service, "store", store);
        ReflectionTestUtils.setField(service, "signer", signer);
    }

    @Test void draftPinsRequireExactOwnershipEvenWithCaseInsensitiveColumns() throws Exception {
        // 草稿表与历史资源表的文本列排序规则可能不同。模拟宽松比较，确保跨表归属仍按原文核对。
        jdbc.execute("ALTER TABLE wx_3d_resource ALTER COLUMN resource_scope VARCHAR_IGNORECASE(32)");
        jdbc.execute("CREATE TABLE wx_3d_scene(id BIGINT,tenant_id BIGINT,deleted INT)");
        jdbc.execute("CREATE TABLE wx_3d_scene_revision(tenant_id BIGINT,scene_id BIGINT,revision_no INT)");
        jdbc.execute("CREATE TABLE wx_3d_scene_revision_resource(tenant_id BIGINT,scene_id BIGINT,revision_no INT,platform VARCHAR(32),resource_key VARCHAR(160),resource_id BIGINT,resource_revision BIGINT,operation_id VARCHAR(36))");
        jdbc.update("INSERT INTO wx_3d_scene VALUES(31,2,0)");
        jdbc.update("INSERT INTO wx_3d_scene_revision VALUES(2,31,1)");
        jdbc.update("INSERT INTO wx_3d_scene_revision_resource VALUES(2,31,1,'WebGL','model',21,1,'operation')");
        ReflectionTestUtils.setField(service,"access",access);
        when(access.actor()).thenReturn(new ArtResourceAccess.Actor(1,2));
        var body=new ObjectMapper().createObjectNode().put("sceneId","31").put("revisionNo",1).put("platform","WebGL");
        body.putArray("resourceKeys").add("model");
        var rows=(List<?>)service.draftResources(body).get("resources");
        assertEquals("1",((Map<?,?>)rows.get(0)).get("revision"));
        jdbc.update("UPDATE wx_3d_resource SET resource_scope='tenant_shared'");
        assertThrows(ServiceException.class,()->service.draftResources(body));
        jdbc.update("UPDATE wx_3d_resource SET resource_scope='TENANT_SHARED',tenant_id='3'");
        assertThrows(ServiceException.class,()->service.draftResources(body));
    }

    @Test void listAndFileKeepHistoricalVersionWithoutLoginIdentity() {
        var list = (List<?>) service.list("ticket").get("resources");
        assertEquals(1, list.size());
        assertEquals("1", ((Map<?, ?>) list.get(0)).get("revision"));
        assertFalse(list.toString().contains("storage_prefix"));
        service.file("ticket", "model", "manifest.json");
        service.file("ticket", "model", "models/car");
        verify(signer).signUntil("resources/old/", "manifest.json", grant.expiresAt());
        verify(signer).signUntil("resources/old/", "models/car", grant.expiresAt());
        verify(store).verifyAvailable(eq("resources/old/"), argThat(file -> file.path().equals("models/car") && file.size() == 1));
        verifyNoInteractions(access);
    }

    @Test void lightingReturnsInlineDataOnlyWithAuthorizedEntryBundle() throws Exception {
        var json=new ObjectMapper();
        var main=json.createObjectNode().put("schemaVersion","wx.art-resource.v1").put("resourceId","21")
                .put("contentFormat",ArtResourceManifestVerifier.LIGHTING).put("platform","WebGL").put("appCompatibility","test");
        main.putObject("entry").put("kind","LIGHTING").put("assetName","light").put("packagePath","textures")
                .put("catalogPath","ArtResourceCatalog.json").put("packManifestPath","ArtPackManifest.json")
                .put("lightingManifestPath","lighting.json");
        var data=json.createObjectNode();
        var files=main.putArray("files");
        ArtContractFixtures.basicLighting(data, files, "textures");
        files.addObject().put("path","textures").put("size","10").put("sha256","a".repeat(64));
        String hash=new ArtResourceManifestVerifier().canonicalHash(main);
        byte[] raw=json.writeValueAsBytes(main.put("contentHash",hash));
        var digest=ArtResourceManifestVerifier.sha256(raw);
        data.put("manifest.json",Base64.getEncoder().encodeToString(raw));
        var snapshot=json.readTree(jdbc.queryForObject("SELECT snapshot_json FROM wx_3d_scene_publication_resource",String.class));
        ((com.fasterxml.jackson.databind.node.ObjectNode)snapshot.get("resource")).put("content_format",ArtResourceManifestVerifier.LIGHTING)
                .put("manifest_sha256",digest).put("content_hash",hash);
        jdbc.update("UPDATE wx_3d_scene_publication_resource SET resource_key='light',content_hash=?,manifest_sha256=?,snapshot_json=?",hash,digest,snapshot.toString());
        jdbc.update("UPDATE wx_3d_resource_operation SET after_snapshot=?",snapshot.toString());
        when(store.lighting("resources/old/")).thenReturn(new LightingMetadata(data));
        var signed=service.file("ticket","light","manifest.json");
        assertEquals(data,json.readTree(signed.get("lightingMetadata")));
        verify(signer).signUntil("resources/old/","textures",grant.expiresAt());
        assertThrows(ServiceException.class,()->service.file("ticket","light","lighting.json"));
        verifyNoMoreInteractions(signer);
    }

    @Test void frozenProbeRevisionCanRenewOnlyItsOwnKeyAndPackages() throws Exception {
        var json = new ObjectMapper();
        var inline = json.createObjectNode();
        for (String name : LightingMetadata.NAMES) {
            try (var input = getClass().getResourceAsStream("/lighting/probes/" + name)) {
                inline.put(name, Base64.getEncoder().encodeToString(Objects.requireNonNull(input).readAllBytes()));
            }
        }
        var data = new LightingMetadata(inline);
        var main = (com.fasterxml.jackson.databind.node.ObjectNode) json.readTree(data.read("manifest.json"));
        main.put("resourceId", "21");
        String hash = new ArtResourceManifestVerifier().canonicalHash(main);
        byte[] raw = json.writeValueAsBytes(main.put("contentHash", hash));
        String digest = ArtResourceManifestVerifier.sha256(raw);
        inline.put("manifest.json", Base64.getEncoder().encodeToString(raw));
        var proof = LightingProfiles.proof(json.readTree(data.read("lighting.json")));
        String key = proof.path("resourceKey").textValue();
        var snapshot = json.readTree(jdbc.queryForObject("SELECT snapshot_json FROM wx_3d_scene_publication_resource", String.class));
        var resource = (com.fasterxml.jackson.databind.node.ObjectNode) snapshot.get("resource");
        resource.put("content_format", ArtResourceManifestVerifier.LIGHTING)
                .put("app_compatibility", main.path("appCompatibility").textValue())
                .put("manifest_sha256", digest).put("content_hash", hash).set("lightingProfile", proof);
        jdbc.update("UPDATE wx_3d_resource SET resource_type='LIGHTING'");
        jdbc.update("UPDATE wx_3d_scene_publication_resource SET resource_key=?, content_hash=?, manifest_sha256=?, snapshot_json=?",
                key, hash, digest, snapshot.toString());
        jdbc.update("UPDATE wx_3d_resource_operation SET after_snapshot=?", snapshot.toString());
        when(store.lighting("resources/old/")).thenReturn(new LightingMetadata(inline));

        // 当前指针已升到 2，固定发布仍应按第一次提交的内容签发，即使新建组合默认停用。
        assertEquals(inline, json.readTree(service.file("ticket", key, "manifest.json").get("lightingMetadata")));
        var packs = json.readTree(data.read("ArtPackManifest.json")).path("packs");
        assertEquals(4, packs.size());
        for (var pack : packs) {
            String path = pack.path("file").textValue();
            assertFalse(service.file("ticket", key, path).containsKey("lightingMetadata"));
        }
        verify(signer, times(5)).signUntil(eq("resources/old/"), anyString(), eq(grant.expiresAt()));
        assertThrows(ServiceException.class, () -> service.file("ticket", key, "lighting.json"));
        jdbc.update("UPDATE wx_3d_scene_publication_resource SET resource_key='scene-lighting/other'");
        assertThrows(ServiceException.class, () -> service.file("ticket", "scene-lighting/other", "manifest.json"));
        jdbc.update("UPDATE wx_3d_scene_publication_resource SET resource_key=?,manifest_sha256=?", key, "a".repeat(64));
        assertThrows(ServiceException.class, () -> service.file("ticket", key, "manifest.json"));
        jdbc.update("UPDATE wx_3d_scene_publication_resource SET manifest_sha256=?", digest);
        resource.remove("lightingProfile");
        jdbc.update("UPDATE wx_3d_scene_publication_resource SET snapshot_json=?", snapshot.toString());
        jdbc.update("UPDATE wx_3d_resource_operation SET after_snapshot=?", snapshot.toString());
        assertThrows(ServiceException.class, () -> service.file("ticket", key, "manifest.json"));
        verifyNoMoreInteractions(signer);
    }

    @Test void traversalUnknownResourceAndPrivateSidecarsNeverSign() {
        assertThrows(ServiceException.class, () -> service.file("ticket", "other", "models/car"));
        assertThrows(ServiceException.class, () -> service.file("ticket", "model", "../secret"));
        assertThrows(ServiceException.class, () -> service.file("ticket", "model", "converted.zip"));
        verifyNoInteractions(signer);
    }

    /** 修订更新后，已发布场景仍从其快照解析共享包，并在原资源目录签发专属清单。 */
    @Test void historicalSharedPackageUsesItsFrozenObject() throws Exception {
        String id = "bb368685-504e-48e8-834e-58f9f79f31ed";
        String prefix = "resources/shared-packages/TENANT_SHARED/2/" + id + "/";
        var snapshot = new ObjectMapper().readTree(jdbc.queryForObject(
                "SELECT snapshot_json FROM wx_3d_scene_publication_resource", String.class));
        var resource = (com.fasterxml.jackson.databind.node.ObjectNode) snapshot.get("resource");
        resource.put("shared_package_id", id).put("shared_package_path", "models/car").put("unity_project_key", "project");
        jdbc.update("UPDATE wx_3d_resource_operation SET after_snapshot=?", snapshot.toString());
        jdbc.update("UPDATE wx_3d_scene_publication_resource SET snapshot_json=?", snapshot.toString());
        when(packages.requireSnapshotPackage(eq(id), any())).thenReturn(new ArtResourcePackageService.SharedPackage(
                id, "TENANT_SHARED", "2", "project", "WebGL", "test", "a".repeat(64), 1, prefix, "package.ab", "READY"));

        service.file("ticket", "model", "models/car");
        service.file("ticket", "model", "catalog.json");
        verify(signer).signUntil(prefix, "package.ab", grant.expiresAt());
        verify(signer).signUntil("resources/old/", "catalog.json", grant.expiresAt());
        verify(store).verifyAvailable(eq(prefix), argThat(file -> file.path().equals("package.ab") && file.size() == 1));
    }

    @Test void unavailableOrChangedBindingIsRejected() {
        jdbc.update("UPDATE wx_3d_resource SET del_flag='1'");
        assertThrows(ServiceException.class, () -> service.list("ticket"));
        assertThrows(ServiceException.class, () -> service.file("ticket", "model", "manifest.json"));
        jdbc.update("UPDATE wx_3d_resource SET del_flag='0'");
        jdbc.update("UPDATE wx_3d_resource_operation SET after_snapshot='{}'");
        assertThrows(ServiceException.class, () -> service.file("ticket", "model", "manifest.json"));
        verifyNoInteractions(signer);
    }

    /** 模型改归属后，既有票据仍限原已发布快照和授权租户。 */
    @Test void modelScopeChangeKeepsFrozenPublicationVersion() {
        jdbc.update("UPDATE wx_3d_resource SET resource_scope='GLOBAL_SYSTEM',tenant_id='0',current_revision=3");
        service.file("ticket", "model", "manifest.json");
        verify(signer).signUntil("resources/old/", "manifest.json", grant.expiresAt());
        when(tickets.authorizeResources("ticket")).thenReturn(
                new ScenePublicationTicketService.ResourceGrant("PUB-1", 3, grant.expiresAt()));
        assertThrows(ServiceException.class, () -> service.file("ticket", "model", "manifest.json"));
    }

    @Test void wrongTenantGrantCannotReachAnotherPublicationBindings() {
        when(tickets.authorizeResources("ticket")).thenReturn(new ScenePublicationTicketService.ResourceGrant("PUB-1", 3, grant.expiresAt()));
        assertEquals(List.of(), service.list("ticket").get("resources"));
        assertThrows(ServiceException.class, () -> service.file("ticket", "model", "manifest.json"));
        verifyNoInteractions(store, signer);
    }

    @Test void revokedDuringManifestReadCannotCreateNewSignedUrl() {
        when(tickets.authorizeResources("ticket")).thenReturn(grant).thenThrow(new ServiceException(401, "访问票据已失效"));
        assertThrows(ServiceException.class, () -> service.file("ticket", "model", "models/car"));
        verifyNoInteractions(signer);
    }

    @Test void corruptManifestOrMissingMemberCannotSign() {
        doThrow(new ServiceException(404, "测试成员缺失")).when(store).verifyAvailable(anyString(), any());
        assertThrows(ServiceException.class, () -> service.file("ticket", "model", "models/car"));
        when(store.readManifest(anyString(), anyString())).thenReturn("{}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertThrows(ServiceException.class, () -> service.file("ticket", "model", "manifest.json"));
        verifyNoInteractions(signer);
    }
}
