package cn.iocoder.wx.module.dimensions.service;

import java.nio.file.Files;
import java.nio.file.Path;

/** 从测试工作目录向上定位版本化合同，兼容模块级构建和仓库根目录启动。 */
final class ArtContractFixtures {
    private ArtContractFixtures() {}

    /** 单包无探针旧合同，用于验证签发清单的字节与测试操作一致。 */
    static void basicLighting(com.fasterxml.jackson.databind.node.ObjectNode data,
                              com.fasterxml.jackson.databind.node.ArrayNode files, String pack) {
        var descriptions = java.util.Map.of(
                "ArtPackManifest.json", """
                {"schemaVersion":1,"projectId":"trial","platform":"WebGL","packs":[
                  {"packId":"colors","file":"%s","size":10,"platform":"WebGL","sha256":"%s",
                   "unityHash":"%s","dependencies":[],"assetNames":["light","color"]}]}
                """.formatted(pack, "a".repeat(64), "b".repeat(32)),
                "ArtResourceCatalog.json", """
                {"schemaVersion":1,"projectId":"trial","platform":"WebGL","resources":[
                  {"key":"scene-lighting/trial","packId":"colors","kind":"LightingManifest","resourceVersion":"v1","assetName":"light","dependencies":[]},
                  {"key":"texture/color","packId":"colors","kind":"Texture","resourceVersion":"v1","assetName":"color","dependencies":[]}]}
                """,
                "lighting.json", """
                {"schemaVersion":1,"sceneId":"trial","lightingVersion":"v1","rendererSchemaVersion":1,"lightmapsMode":"NonDirectional",
                 "lightmaps":[{"localIndex":0,"colorKey":"texture/color","directionalKey":"","shadowMaskKey":""}],
                 "instances":[{"instanceId":"one","resourceKey":"model/1","resourceVersion":"model-version",
                 "placement":{"policy":"BakedWorld","rootLocalToWorld":[1,0,0,0,0,1,0,0,0,0,1,0,0,0,0,1],
                   "renderers":[{"rendererStableId":"part","localToRoot":[1,0,0,0,0,1,0,0,0,0,1,0,0,0,0,1]}]},
                 "renderers":[{"rendererStableId":"part","localLightmapIndex":0,"lightmapScaleOffset":[1,1,0,0]}]}]}
                """);
        new java.util.TreeMap<>(descriptions).forEach((path, text) -> {
            byte[] bytes = text.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            data.put(path, java.util.Base64.getEncoder().encodeToString(bytes));
            files.addObject().put("path", path).put("size", Integer.toString(bytes.length))
                    .put("sha256", ArtResourceManifestVerifier.sha256(bytes));
        });
    }


    static Path repositoryFile(String relativePath) {
        for (Path dir = Path.of("").toAbsolutePath(); dir != null; dir = dir.getParent()) {
            Path candidate = dir.resolve(relativePath);
            if (Files.exists(candidate)) return candidate;
        }
        throw new IllegalStateException("缺少版本化测试夹具：" + relativePath);
    }
}
