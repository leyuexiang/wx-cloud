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
        var result = create(Path.of("contracts/art01/artifact-set-fixtures/models"), Map.of("model/0-0", "100", "model/0-1", "101", "model/1-0", "102"));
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
        var value = create(Path.of("contracts/art01/artifact-set-fixtures/scene"), Map.of("scene/apartment", "200")).get("scene/apartment");
        assertEquals("SCENE", value.manifest().kind());
        assertTrue(json.readTree(value.bytes()).path("requiredCapabilities").toString().contains("native-scene-v1"));
        assertTrue(value.manifest().files().stream().anyMatch(file -> file.path().equals("scene-nodes.json")));
    }
    @Test void unknownSourceAndDuplicateIdRejected() {
        Path root = Path.of("contracts/art01/artifact-set-fixtures/models");
        assertThrows(ServiceException.class, () -> create(root, Map.of("unknown", "100")));
        assertThrows(ServiceException.class, () -> create(root, Map.of("model/0-0", "100", "model/0-1", "100")));
    }
    @Test void unknownCapabilityRejectedEvenWithRecomputedHash() throws Exception {
        var value = create(Path.of("contracts/art01/artifact-set-fixtures/models"), Map.of("model/0-0", "100")).get("model/0-0");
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
}
