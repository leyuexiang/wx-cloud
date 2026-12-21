package cn.iocoder.wx.module.dimensions.service;

import cn.iocoder.wx.framework.common.exception.ServiceException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

/** 精确入口与完整索引分离，实际 AB 生命周期和画面另由 Unity 验收。 */
class ArtResourceBindingManifestTest {
    private final ArtResourceBindingManifest bindings = new ArtResourceBindingManifest();
    private final ObjectMapper json = new ObjectMapper();
    private Map<String, ArtResourceBindingManifest.Created> create(Path root, Map<String, String> ids) throws Exception {
        return bindings.createAll(Files.readAllBytes(root.resolve("artifact-set.json")), (path, max) -> {
            try { return Files.readAllBytes(root.resolve(path)); } catch (Exception error) { throw new IllegalStateException(error); }
        }, ids);
    }
    @Test void siblingsHaveOwnIdentityAndSharePhysicalFiles() throws Exception {
        var result = create(ArtContractFixtures.repositoryFile("contracts/art01/artifact-set-fixtures/models"), Map.of("model/0-0", "100", "model/0-1", "101", "model/1-0", "102"));
        var a = result.get("model/0-0").manifest(); var b = result.get("model/0-1").manifest();
        assertNotEquals(a.contentHash(), b.contentHash()); assertEquals(a.files(), b.files());
        assertEquals(5, a.files().size()); assertFalse(a.files().stream().anyMatch(file -> file.path().equals("models/separate.ab")));
        assertEquals("Assets/美术/泵甲.prefab", a.entry().get("assetName"));
        assertEquals("Assets/美术/泵乙.prefab", b.entry().get("assetName"));
        assertThrows(UnsupportedOperationException.class, result::clear);
        byte[] copy = result.get("model/0-0").bytes(); copy[0] = 0;
        assertNotEquals(0, result.get("model/0-0").bytes()[0]);
    }
    @Test void sceneIncludesTechnicalNodesAndExplicitCapability() throws Exception {
        var value = create(ArtContractFixtures.repositoryFile("contracts/art01/artifact-set-fixtures/scene"), Map.of("scene/apartment", "200")).get("scene/apartment");
        assertEquals("SCENE", value.manifest().kind());
        assertTrue(json.readTree(value.bytes()).path("requiredCapabilities").toString().contains("native-scene-v1"));
        assertTrue(value.manifest().files().stream().anyMatch(file -> file.path().equals("scene-nodes.json")));
    }
    @Test void unknownSourceAndDuplicateIdRejected() {
        Path root = ArtContractFixtures.repositoryFile("contracts/art01/artifact-set-fixtures/models");
        assertThrows(ServiceException.class, () -> create(root, Map.of("unknown", "100")));
        assertThrows(ServiceException.class, () -> create(root, Map.of("model/0-0", "100", "model/0-1", "100")));
    }
    @Test void legacyAttachedLightingNeedsExplicitConsumerUpgrade() {
        var model = new ArtResourceArtifactSetVerifier.Entry("model/pump", "MODEL", "models/pump", "Assets/pump.prefab", null);
        var lighting = new ArtResourceArtifactSetVerifier.Entry("lighting-manifest/pump", "LIGHTING", "lighting/pump", "Assets/light.json", null);
        var artifact = new ArtResourceArtifactSetVerifier.Verified("a".repeat(64), "WebGL", "art/test",
                Map.of(model.sourceKey(), model, lighting.sourceKey(), lighting), List.of(), 0);
        assertThrows(ServiceException.class, () -> ArtResourceBindingManifest.requireSupportedEntry(artifact, model));
    }
    @Test void unknownCapabilityRejectedEvenWithRecomputedHash() throws Exception {
        var value = create(ArtContractFixtures.repositoryFile("contracts/art01/artifact-set-fixtures/models"), Map.of("model/0-0", "100")).get("model/0-0");
        ObjectNode root = (ObjectNode) json.readTree(value.bytes()); root.withArray("requiredCapabilities").add("future-unknown");
        root.put("contentHash", new ArtResourceArtifactSetVerifier().canonicalHash(root));
        byte[] raw = json.writeValueAsBytes(root);
        assertThrows(ServiceException.class, () -> bindings.verify(raw, "100", ArtResourceManifestVerifier.sha256(raw), "resource-binding.json"));
    }
    @Test void actualArtifactCanExportRuntimeBindings() throws Exception {
        String root = System.getProperty("bar.artifact.root");
        org.junit.jupiter.api.Assumptions.assumeTrue(root != null);
        Path source = Path.of(root); var artifact = json.readTree(Files.readAllBytes(source.resolve("artifact-set.json")));
        Map<String, String> ids = new TreeMap<>(); int id = 100;
        for (var entry : artifact.path("entries")) ids.put(entry.path("sourceKey").asText(), Integer.toString(id++));
        var result = create(source, ids); assertEquals(3, result.size());
        // 只在显式指定的新 D 盘证据目录导出，供 C# 和 Unity 真实元数据路径互验。
        String output = System.getProperty("bar.binding.output");
        if (output != null) {
            Path destination = Path.of(output).toAbsolutePath();
            assertTrue(destination.startsWith(Path.of("D:/UnityProject/jtyf-dts-webgpu/artifacts/Builds/latest")));
            Files.createDirectory(destination);
            for (var value : result.values()) Files.write(destination.resolve(value.manifest().resourceId() + ".json"), value.bytes());
        }
    }
    @Test void reproduceFrozenWebLightingModelManifests() throws Exception {
        String modelDirectory = System.getProperty("lighting.legacyModels");
        String directoryFile = System.getProperty("lighting.legacyCatalog");
        org.junit.jupiter.api.Assumptions.assumeTrue(modelDirectory != null && directoryFile != null);
        var catalog = json.readTree(Files.readAllBytes(Path.of(directoryFile)));
        var ids = new TreeMap<String,String>();
        catalog.fields().forEachRemaining(entry -> {
            if (entry.getKey().startsWith("model/")) ids.put(entry.getKey(),entry.getValue().path("resourceId").textValue());
        });
        var actual = create(Path.of(modelDirectory), ids);
        assertEquals(ids.keySet(), actual.keySet());
        for (var item : actual.entrySet()) {
            var pinned = catalog.path(item.getKey());
            var manifest = item.getValue().manifest();
            assertEquals(pinned.path("contentHash").asText(),manifest.contentHash());
            assertEquals(pinned.path("manifestSha256").asText(),manifest.manifestSha256());
        }
        String output = System.getProperty("lighting.runtimeOutput");
        if (output != null) {
            var folder = Path.of(output).toAbsolutePath().normalize();
            assertTrue(folder.startsWith(Path.of("D:/UnityProject/jtyf-dts-webgpu/artifacts/Builds/latest/acceptance")));
            Files.createDirectory(folder);
            for (var item : actual.values())
                Files.write(folder.resolve(item.manifest().resourceId() + ".json"),item.bytes());
        }
    }

    @Test void actualSceneAndModelShareDependencyWithoutSharingResourceIdentity() throws Exception {
        String value = System.getProperty("bar.scene.root"); org.junit.jupiter.api.Assumptions.assumeTrue(value != null);
        Path root = Path.of(value);
        var result = create(root, Map.of("model/sample", "200", "scene/sample", "201"));
        assertEquals(2, result.size());
        var model = result.get("model/sample").manifest(); var scene = result.get("scene/sample").manifest();
        assertEquals("SCENE", scene.kind()); assertEquals("MODEL", model.kind());
        assertEquals(4, scene.files().stream().filter(file -> model.files().contains(file)).count());
        String output = System.getProperty("bar.scene.output");
        if (output != null) {
            Path destination = Path.of(output).toAbsolutePath(); assertTrue(destination.startsWith(Path.of("D:/UnityProject/jtyf-dts-webgpu/artifacts/Builds/latest")));
            Files.createDirectory(destination);
            for (var binding : result.values()) Files.write(destination.resolve(binding.manifest().resourceId() + ".json"), binding.bytes());
        }
    }
}
