package cn.iocoder.wx.module.dimensions.service;

import cn.iocoder.wx.framework.common.exception.ServiceException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Objects;
import java.util.Map;
import java.util.HashMap;
import java.util.HashSet;
import java.util.function.BiConsumer;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 使用网页工作台实际导出的四份原始清单。包头和对象存储另由集成验收核对。 */
class LightingProbeDeliveryTest {
    private final ObjectMapper json = new ObjectMapper();
    private final ArtResourceManifestVerifier manifest = new ArtResourceManifestVerifier();

    private byte[] read(Path path, String file) throws IOException {
        if (path != null) return Files.readAllBytes(path.resolve(file));
        try (var input = getClass().getResourceAsStream("/lighting/probes/" + file)) {
            return Objects.requireNonNull(input, file).readAllBytes();
        }
    }

    private void checkDelivery(Path path, int expectedPacks) throws IOException {
        var data = json.createObjectNode();
        for (var name : LightingMetadata.NAMES)
            data.put(name, Base64.getEncoder().encodeToString(read(path, name)));
        var inline = new LightingMetadata(data);
        var raw = inline.read("manifest.json");
        var verified = manifest.verify(raw, json.readTree(raw).path("resourceId").textValue(), ArtResourceManifestVerifier.sha256(raw));
        assertEquals(expectedPacks, inline.packages(verified).size());
        var closure = new ArtResourceClosureVerifier();
        var store = mock(ArtResourceObjectStore.class);
        ReflectionTestUtils.setField(closure, "store", store);
        ReflectionTestUtils.setField(closure, "manifest", manifest);
        closure.verify("fixture", verified, null, null, inline);
        verify(store, times(expectedPacks)).verifyUnityHeader(eq("fixture"), anyString());
    }

    /** 保留同一布局与文件集合，逐项改变一种声明，验证不能混用两个烘焙结果。 */
    private void mutate(BiConsumer<ObjectNode,
            Map<String, JsonNode>> change) throws IOException {
        var light = (ObjectNode) json.readTree(read(null, "lighting.json"));
        var catalog = json.readTree(read(null, "ArtResourceCatalog.json"));
        var resources = new HashMap<String, JsonNode>();
        var packs = new HashSet<String>();
        for (var row : catalog.path("resources")) {
            resources.put(row.path("key").asText(), row);
            packs.add(row.path("packId").asText());
        }
        var owner = resources.get("scene-lighting/" + light.path("sceneId").asText());
        Runnable verify = () -> ArtResourceClosureVerifier.verifyLighting(light, owner, resources, packs);
        verify.run();
        change.accept(light, resources);
        assertThrows(ServiceException.class, verify::run);
    }

    @Test void rejectsTextureDimensionAndBakeSubstitution() throws IOException {
        mutate((light, resources) -> object(resources.get(light.path("reflectionProbes").get(0).path("cubemapKey").asText()))
                .put("textureDimension", "Tex2D"));
        mutate((light, resources) -> object(resources.get(light.path("lightmaps").get(0).path("colorKey").asText()))
                .put("textureDimension", "Cube"));
        mutate((light, resources) -> object(resources.get(light.path("lightProbesKey").asText())).put("bakeId", "a".repeat(32)));
        mutate((light, resources) -> object(resources.get(light.path("lightProbesKey").asText())).put("sourceSha256", "sha256:" + "e".repeat(64)));
        mutate((light, resources) -> light.put("bakeOutputSha256", "sha256:" + "f".repeat(64)));
        mutate((light, resources) -> light.put("bakeInputSha256", "sha256:" + "e".repeat(64)));
        mutate((light, resources) -> object(light.path("lightProbes").get(0)).withArray("coefficients").set(0, json.valueToTree(17)));
        mutate((light, resources) -> object(light.path("reflectionProbes").get(0)).put("importance", 103));
        mutate((light, resources) -> object(light.path("instances").get(0)).put("resourceVersion", "another"));
    }

    private static ObjectNode object(JsonNode row) {
        return (ObjectNode) row;
    }

    @Test void enforcesDecodedManifestAndWholeRequestByteLimits() throws IOException {
        var data = json.createObjectNode();
        for (String key : LightingMetadata.NAMES) data.put(key, "e30=");
        data.put("lighting.json", Base64.getEncoder().encodeToString(new byte[1_048_576]));
        assertEquals(1_048_576, new LightingMetadata(data).read("lighting.json").length);
        data.put("lighting.json", Base64.getEncoder().encodeToString(new byte[1_048_577]));
        assertThrows(ServiceException.class, () -> new LightingMetadata(data));

        var plan = json.createObjectNode();
        var file = plan.putArray("files").addObject().put("path", "p").put("size", 1).put("sha256", "b".repeat(64));
        var encoded = plan.putObject("lightingMetadata");
        for (var key : LightingMetadata.NAMES)
            encoded.put(key, Base64.getEncoder().encodeToString(new byte[786_300]));
        file.put("path", "p".repeat(4_194_305 - json.writeValueAsBytes(plan).length));
        assertEquals(4_194_304, json.writeValueAsBytes(plan).length);
        LightingMetadata.requirePlanSize(plan);
        manifest.parse(json.writeValueAsBytes(plan));
        file.put("path", file.get("path").textValue() + "p");
        assertThrows(ServiceException.class, () -> LightingMetadata.requirePlanSize(plan));
        assertThrows(ServiceException.class, () -> manifest.parse(json.writeValueAsBytes(plan)));
    }

    @Test void validatesProbeArrayBoundsIndependentlyOfFileLimits() throws IOException {
        var light = object(json.readTree(read(null, "lighting.json")));
        var points = light.withArray("lightProbes");
        var resources = new HashMap<String, JsonNode>();
        for (var row : json.readTree(read(null, "ArtResourceCatalog.json")).path("resources"))
            resources.put(row.get("key").textValue(), row);
        Runnable check = () -> ArtResourceClosureVerifier.verifyExtensions(light, LightingProfiles.sidecar(light),
                resources, new HashSet<>(), new HashSet<>());
        while (points.size() < 4096) points.add(points.get(0));
        check.run();
        points.add(points.get(0));
        assertThrows(ServiceException.class, check::run);
        var point = points.get(0);
        points.removeAll().add(point);
        var probes = light.withArray("reflectionProbes");
        while (probes.size() < 4096)
            probes.add(object(probes.get(0)).deepCopy().put("probeKey", "p-" + probes.size()));
        check.run();
        probes.add(object(probes.get(0)).deepCopy().put("probeKey", "last"));
        assertThrows(ServiceException.class, check::run);
    }

    @Test void rejectsReflectionGeometryAndPointErrors() throws IOException {
        mutate((light, resources) -> object(light.get("reflectionProbes").get(1)).put("probeKey",
                light.get("reflectionProbes").get(0).get("probeKey").textValue()));
        mutate((light, resources) -> object(light.get("reflectionProbes").get(0)).putArray("rotation").add(0).add(1).add(0).add(0));
        mutate((light, resources) -> object(light.get("reflectionProbes").get(0)).putArray("size").add(1).add(-1).add(1));
        mutate((light, resources) -> object(resources.get(light.get("reflectionProbes").get(0).get("cubemapKey").asText()))
                .put("cubemapResolution", 256));
        mutate((light, resources) -> light.withArray("lightProbes").add(light.get("lightProbes").get(0)));
        mutate((light, resources) -> light.withArray("lightProbes").forEach(p -> object(p).withArray("position").set(2, json.valueToTree(0))));
        mutate((light, resources) -> light.withArray("reflectionProbes")
                .add(object(light.get("reflectionProbes").get(0)).deepCopy().put("probeKey", "third")));
    }

    @Test void acceptsWorkbenchProbeDelivery() throws IOException {
        checkDelivery(null, 4);
        // 可选接入同一轮工作台独立发布的四套正式编号快照。
        String root = System.getProperty("lighting.fixtureRoot");
        if (root != null) {
            for (String name : new String[]{"b","c","d","e"}) {
                try (var children = Files.list(Path.of(root, name, "WebGL"))) {
                    var deliveries = children.filter(p -> p.getFileName().toString().startsWith("s-")).toList();
                    assertEquals(1, deliveries.size());
                    checkDelivery(deliveries.get(0), name.equals("b") ? 4 : name.equals("e") ? 1 : 3);
                }
            }
        }
    }
}
