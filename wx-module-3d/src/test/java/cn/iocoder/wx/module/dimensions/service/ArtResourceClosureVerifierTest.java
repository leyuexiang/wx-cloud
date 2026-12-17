package cn.iocoder.wx.module.dimensions.service;

import cn.iocoder.wx.framework.common.exception.ServiceException;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import org.junit.jupiter.api.*;
import org.springframework.test.util.ReflectionTestUtils;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 依赖、包索引和固定烘焙关联校验，不冒充Unity原生加载测试。 */
class ArtResourceClosureVerifierTest {
    ObjectMapper json=new ObjectMapper();ArtResourceClosureVerifier closure;ArtResourceObjectStore store;
    ObjectNode packs,catalog,light;boolean lighting;
    @BeforeEach void setup()throws Exception{
        store=mock(ArtResourceObjectStore.class);closure=new ArtResourceClosureVerifier();ReflectionTestUtils.setField(closure,"store",store);ReflectionTestUtils.setField(closure,"manifest",new ArtResourceManifestVerifier());
        packs=(ObjectNode)json.readTree("{\"schemaVersion\":1,\"platform\":\"WebGL\",\"packs\":[{\"packId\":\"car\",\"file\":\"car.bundle\",\"sha256\":\""+"a".repeat(64)+"\",\"size\":10,\"unityHash\":\""+"0".repeat(32)+"\",\"platform\":\"WebGL\",\"dependencies\":[],\"assetNames\":[\"car\",\"lightmap\"]}]}");
        catalog=(ObjectNode)json.readTree("{\"schemaVersion\":1,\"platform\":\"WebGL\",\"resources\":[{\"key\":\"model/car\",\"kind\":\"Model\",\"packId\":\"car\",\"assetName\":\"car\",\"resourceVersion\":\"v1\",\"dependencies\":[]},{\"key\":\"texture/light\",\"kind\":\"Texture\",\"packId\":\"car\",\"assetName\":\"lightmap\",\"resourceVersion\":\"v1\",\"dependencies\":[]}]}");
        light=(ObjectNode)json.readTree("{\"schemaVersion\":1,\"rendererSchemaVersion\":1,\"ownerResourceKey\":\"model/car\",\"ownerResourceVersion\":\"v1\",\"lightingVersion\":\"l1\",\"bakeScope\":\"ResourceInternal\",\"lightmapsMode\":\"NonDirectional\",\"lightmaps\":[{\"localIndex\":0,\"colorKey\":\"texture/light\",\"directionalKey\":\"\",\"shadowMaskKey\":\"\"}],\"renderers\":[{\"rendererStableId\":\"renderer-1\",\"localLightmapIndex\":0,\"lightmapScaleOffset\":[1,1,0,0]}],\"placement\":{\"policy\":\"BakedWorld\",\"rootLocalToWorld\":[1,0,0,0,0,1,0,0,0,0,1,0,0,0,0,1],\"renderers\":[{\"rendererStableId\":\"renderer-1\",\"localToRoot\":[1,0,0,0,0,1,0,0,0,0,1,0,0,0,0,1]}]}}");
    }
    void verify() throws Exception { verify(null); }

    /** 同一原生包同时装入绑定文本和六张颜色图，所有逻辑文件来自操作记录。 */
    @Test void onePhysicalBundleWithSixLightmaps() throws Exception {
        packs.put("projectId","1");
        catalog.put("projectId","1");
        var names=(ArrayNode)packs.path("packs").get(0).path("assetNames");
        names.removeAll().add("light");
        var rows=catalog.putArray("resources");
        rows.addObject().put("key","scene-lighting/test").put("kind","LightingManifest").put("assetName","light")
                .put("packId","car").put("resourceVersion","v1").putArray("dependencies");
        var maps=light.putArray("lightmaps");
        for(int i=0;i<6;i++) {
            names.add("map"+i);
            rows.addObject().put("key","texture/"+i).put("kind","Texture").put("assetName","Map"+i)
                    .put("packId","car").put("resourceVersion","v1").putArray("dependencies");
            maps.addObject().put("localIndex",i).put("colorKey","texture/"+i);
        }
        var instance=light.putArray("instances").addObject().put("instanceId","one").put("resourceKey","model/1").put("resourceVersion","1");
        instance.set("placement",light.remove("placement"));
        instance.set("renderers",light.remove("renderers"));
        var files=new ArrayList<ArtResourceManifestVerifier.FileSpec>();
        files.add(new ArtResourceManifestVerifier.FileSpec("car.bundle",10,"a".repeat(64)));
        var data=json.createObjectNode().put("manifest.json","e30=");
        for (var row:Map.of("ArtPackManifest.json",packs,"ArtResourceCatalog.json",catalog,"lighting.json",light).entrySet()) {
            var raw=json.writeValueAsBytes(row.getValue());
            data.put(row.getKey(),Base64.getEncoder().encodeToString(raw));
            files.add(new ArtResourceManifestVerifier.FileSpec(row.getKey(),raw.length,ArtResourceManifestVerifier.sha256(raw)));
        }
        var entry=Map.of("assetName","light","packagePath","car.bundle","packManifestPath","ArtPackManifest.json",
                "catalogPath","ArtResourceCatalog.json","lightingManifestPath","lighting.json");
        var main=new ArtResourceManifestVerifier.Verified("1","a".repeat(64),"b".repeat(64),"test","LIGHTING",entry,
                files,10,"WebGL",ArtResourceManifestVerifier.LIGHTING);
        var metadata=new LightingMetadata(data);
        assertEquals(1,metadata.packages(main).size());
        closure.verify("resources/frozen/",main,null,null,metadata);
        org.mockito.Mockito.verify(store).verifyUnityHeader("resources/frozen/","car.bundle");
        org.mockito.Mockito.verify(store,never()).readManifest(anyString(),anyString());
    }

    @Test void lightingPackRequiresExactAssetsEvenWhenGrouped() throws Exception {
        var pack=packs.path("packs").get(0);
        var records=new HashMap<String,JsonNode>();
        catalog.path("resources").forEach(row->records.put(row.path("key").asText(),row));
        var index=Map.of("car",pack);
        ArtResourceClosureVerifier.verifyLightingPacks(index,records);
        var names=(ArrayNode)pack.get("assetNames");
        names.add("unlisted");
        assertThrows(ServiceException.class,()->ArtResourceClosureVerifier.verifyLightingPacks(index,records));
        names.remove(2);
        names.remove(1);
        assertThrows(ServiceException.class,()->ArtResourceClosureVerifier.verifyLightingPacks(index,records));
        names.add("LIGHTMAP");
        ArtResourceClosureVerifier.verifyLightingPacks(index,records);
        names.add("lightmap");
        assertThrows(ServiceException.class,()->ArtResourceClosureVerifier.verifyLightingPacks(index,records));
        names.remove(2);
        ((ArrayNode)pack.get("dependencies")).add("external");
        assertThrows(ServiceException.class,()->ArtResourceClosureVerifier.verifyLightingPacks(index,records));
    }

    void verify(JsonNode binding)throws Exception{
        when(store.readManifest("resources/frozen/","packs.json")).thenReturn(json.writeValueAsBytes(packs));when(store.readManifest("resources/frozen/","catalog.json")).thenReturn(json.writeValueAsBytes(catalog));when(store.readManifest("resources/frozen/","lighting.json")).thenReturn(json.writeValueAsBytes(light));
        Map<String,String> entry=new HashMap<>(Map.of("packagePath","car.bundle","assetName","car","nativeManifestPath","native","catalogPath","catalog.json","packManifestPath","packs.json"));if(lighting)entry.put("lightingManifestPath","lighting.json");
        // 文件声明独立于目录里的摘要，保留错误摘要用例的检测能力。
        var files=new ArrayList<ArtResourceManifestVerifier.FileSpec>();
        for (JsonNode pack : packs.get("packs")) files.add(new ArtResourceManifestVerifier.FileSpec(pack.path("file").asText(),10,"a".repeat(64)));
        closure.verify("resources/frozen/",new ArtResourceManifestVerifier.Verified("1","a".repeat(64),"b".repeat(64),"test","MODEL",entry,files,files.size()*10L), binding);
    }
    /** 已冻结的目录入口必须是申请的项目、编号和资产本体。旧无绑定闭包沿用原测试。 */
    @Test void freezesOnlyTheRequestedBoundModel() throws Exception {
        var entry = (ObjectNode) catalog.get("resources").get(0);
        entry.put("key", "model/0").put("legacyId", "0").put("unityProjectKey", "project")
                .put("unityPrefabGuid", "a".repeat(32));
        var binding = json.createObjectNode().put("unityResourceId", "0").put("unityProjectKey", "project")
                .put("unityPrefabGuid", "a".repeat(32));
        verify(binding);
        for (String field : List.of("key", "legacyId", "unityProjectKey", "unityPrefabGuid")) {
            String original = entry.path(field).asText();
            entry.put(field, "other");
            assertThrows(ServiceException.class, () -> verify(binding));
            entry.put(field, original);
        }
    }

    @Test void plainModelPasses()throws Exception{verify();}
    @Test void existingUnityHashPrefixAndAssetCaseAreCompatible()throws Exception{((ObjectNode)packs.get("packs").get(0)).put("sha256","sha256:"+"a".repeat(64));((ArrayNode)packs.get("packs").get(0).get("assetNames")).set(0,json.getNodeFactory().textNode("CAR"));verify();}
    @Test void realLinkedNonDirectionalLayoutPasses()throws Exception{lighting=true;verify();}
    @Test void missingPackDependencyRejected(){((ArrayNode)packs.get("packs").get(0).get("dependencies")).add("missing");assertThrows(ServiceException.class,()->verify());}
    @Test void packageCycleRejected(){((ArrayNode)packs.get("packs").get(0).get("dependencies")).add("car");assertThrows(ServiceException.class,()->verify());}
    @Test void resourceSelfKeyCannotBePackageDependency(){((ArrayNode)catalog.get("resources").get(0).get("dependencies")).add("model/car");assertThrows(ServiceException.class,()->verify());}
    @Test void stalePackageHashRejected(){((ObjectNode)packs.get("packs").get(0)).put("sha256","b".repeat(64));assertThrows(ServiceException.class,()->verify());}
    @Test void assetNotInPackageRejected(){((ObjectNode)catalog.get("resources").get(0)).put("assetName","missing");assertThrows(ServiceException.class,()->verify());}
    @Test void lightingWrongModelRejected(){lighting=true;light.put("ownerResourceVersion","v2");assertThrows(ServiceException.class,()->verify());}
    @Test void shadowmaskRejected(){lighting=true;((ObjectNode)light.get("lightmaps").get(0)).put("shadowMaskKey","texture/light");assertThrows(ServiceException.class,()->verify());}
    @Test void directionalRejected(){lighting=true;light.put("lightmapsMode","CombinedDirectional");assertThrows(ServiceException.class,()->verify());}
    @Test void missingTextureRejected(){lighting=true;((ObjectNode)light.get("lightmaps").get(0)).put("colorKey","texture/missing");assertThrows(ServiceException.class,()->verify());}
    @Test void wrongPlacementRejected(){lighting=true;((ObjectNode)light.get("placement")).put("policy","Arbitrary");assertThrows(ServiceException.class,()->verify());}
    @Test void rendererSetMismatchRejected(){lighting=true;((ObjectNode)light.get("placement").get("renderers").get(0)).put("rendererStableId","other");assertThrows(ServiceException.class,()->verify());}
    @Test void singularLayoutRejected(){lighting=true;((ArrayNode)light.get("placement").get("rootLocalToWorld")).set(0,json.getNodeFactory().numberNode(0));assertThrows(ServiceException.class,()->verify());}
    @Test void nonAffineLayoutRejected(){lighting=true;((ArrayNode)light.get("placement").get("rootLocalToWorld")).set(15,json.getNodeFactory().numberNode(2));assertThrows(ServiceException.class,()->verify());}
    @Test void numericStringSchemaRejected(){lighting=true;light.put("rendererSchemaVersion","1");assertThrows(ServiceException.class,()->verify());}
    @Test void invalidUvScaleRejected(){lighting=true;((ArrayNode)light.get("renderers").get(0).get("lightmapScaleOffset")).set(0,json.getNodeFactory().numberNode(0));assertThrows(ServiceException.class,()->verify());}

    /** 资源目录依赖来自 Unity 包图，包内多个模型必须引用相同的传递包依赖。 */
    private void crossPackModels() {
        var entrance=(ObjectNode)packs.get("packs").get(0);
        entrance.putArray("dependencies").add("shared/materials");
        ((ArrayNode)entrance.get("assetNames")).add("car-b");
        var shared=entrance.deepCopy();
        shared.put("packId","shared/materials").put("file","shared.bundle");
        shared.putArray("dependencies");shared.putArray("assetNames").add("material");
        ((ArrayNode)packs.get("packs")).add(shared);
        ((ArrayNode)catalog.get("resources").get(0).get("dependencies")).add("shared/materials");
        ((ArrayNode)catalog.get("resources").get(1).get("dependencies")).add("shared/materials");
        var second=catalog.get("resources").get(0).deepCopy();
        ((ObjectNode)second).put("key","model/car-b").put("assetName","car-b");
        ((ArrayNode)catalog.get("resources")).add(second);
    }

    @Test void modelsInOnePackCanShareExternalPackageDependencies() throws Exception { crossPackModels();verify(); }
    @Test void missingResourcePackageDependencyRejected() {
        crossPackModels();
        for(JsonNode resource:catalog.get("resources")) ((ObjectNode)resource).putArray("dependencies");
        assertThrows(ServiceException.class,()->verify());
    }
    @Test void resourceKeyCannotReplacePackageDependency() {
        crossPackModels();
        for(JsonNode resource:catalog.get("resources")) ((ObjectNode)resource).putArray("dependencies");
        ((ObjectNode)catalog.get("resources").get(0)).putArray("dependencies").add("texture/light");
        assertThrows(ServiceException.class,()->verify());
    }
    @Test void duplicateResourcePackageDependencyRejected() {
        crossPackModels();((ArrayNode)catalog.get("resources").get(0).get("dependencies")).add("shared/materials");
        assertThrows(ServiceException.class,()->verify());
    }
    @Test void sharedPackageCycleRejected() {
        crossPackModels();((ObjectNode)packs.get("packs").get(1)).putArray("dependencies").add("car");
        assertThrows(ServiceException.class,()->verify());
    }

    /** 使用真实生产构建的包图；非 Web 平台仅在内存适配平台门禁，不代表该原生包可在 Web 加载。 */
    @Test void unityGeneratedMultiModelCatalogUsesPackageIds() throws Exception {
        String root=System.getProperty("bar.fixture.root");
        Assumptions.assumeTrue(root!=null,"需要显式提供 Unity 实际构建产物");
        var directory=java.nio.file.Path.of(root);
        packs=(ObjectNode)json.readTree(java.nio.file.Files.readAllBytes(directory.resolve("ArtPackManifest.json")));
        catalog=(ObjectNode)json.readTree(java.nio.file.Files.readAllBytes(directory.resolve("ArtResourceCatalog.json")));
        assertEquals(3,catalog.get("resources").size());
        assertTrue(catalog.get("resources").get(0).get("dependencies").size()>0);
        // 此用例隔离包图合同，原始文件、包 ID、依赖、资产路径及摘要均保持不变。
        // 平台兼容仍由原有平台门禁测试和目标 Player 原生验收负责。
        packs.put("platform","WebGL");catalog.put("platform","WebGL");
        for(JsonNode pack:packs.get("packs")) ((ObjectNode)pack).put("platform","WebGL");
        when(store.readManifest("resources/frozen/","packs.json")).thenReturn(json.writeValueAsBytes(packs));
        when(store.readManifest("resources/frozen/","catalog.json")).thenReturn(json.writeValueAsBytes(catalog));
        var files=new ArrayList<ArtResourceManifestVerifier.FileSpec>();
        for(JsonNode pack:packs.get("packs")) files.add(new ArtResourceManifestVerifier.FileSpec(pack.path("file").asText(),
                java.nio.file.Files.size(directory.resolve(pack.path("file").asText())),pack.path("sha256").asText().replace("sha256:","")));
        int checked=0;
        for(JsonNode model:catalog.get("resources")) {
            String file=null;
            for(JsonNode pack:packs.get("packs")) if(pack.path("packId").equals(model.path("packId"))) file=pack.path("file").asText();
            assertNotNull(file);
            var entry=Map.of("packagePath",file,"assetName",model.path("assetName").asText(),"nativeManifestPath","native",
                    "catalogPath","catalog.json","packManifestPath","packs.json");
            closure.verify("resources/frozen/",new ArtResourceManifestVerifier.Verified("1","a".repeat(64),"b".repeat(64),"test","MODEL",entry,files,files.stream().mapToLong(ArtResourceManifestVerifier.FileSpec::size).sum()));
            checked++;
        }
        assertEquals(3,checked);
    }

    /** 原生场景携带自己的烘焙数据，公开节点随同一个冻结修订验证。 */
    private void verifyScene(String nodes, boolean orphan) throws Exception {
        String scene = "Assets/AVP8.unity", prefix = "resources/frozen/";
        String digest = "a".repeat(64);
        var root = (ObjectNode) packs.get("packs").get(0);
        root.put("packId", "avp8").putArray("assetNames").add(scene);
        if (orphan) ((ArrayNode) packs.get("packs")).add(root.deepCopy().put("packId", "orphan").put("file", "other.bundle"));
        catalog.putArray("resources").addObject().put("key", "scene/avp8").put("kind", "Scene")
                .put("packId", "avp8").put("assetName", scene).put("resourceVersion", "v1").putArray("dependencies");
        when(store.readManifest(prefix,"packs.json")).thenReturn(json.writeValueAsBytes(packs));
        when(store.readManifest(prefix,"catalog.json")).thenReturn(json.writeValueAsBytes(catalog));
        when(store.readManifest(prefix,"scene-nodes.json")).thenReturn(nodes.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        var paths = new ArrayList<>(List.of("car.bundle", "native", "catalog.json", "packs.json", "scene-nodes.json"));
        if (orphan) paths.add("other.bundle");
        var files = paths.stream().map(path -> new ArtResourceManifestVerifier.FileSpec(path,10,digest)).toList();
        var entry = Map.of("packagePath","car.bundle","assetName",scene,"nativeManifestPath","native",
                "catalogPath","catalog.json","packManifestPath","packs.json","sceneNodesPath","scene-nodes.json");
        closure.verify(prefix,new ArtResourceManifestVerifier.Verified("1",digest,digest,"test","SCENE",entry,files,files.size()*10L));
    }

    private static final String SCENE_NODES = """
            {"schemaVersion":1,"scenePath":"Assets/AVP8.unity","nodes":[{"id":"guestroom-furniture","hierarchy":["3D FURNITURE","GUESTROOM"]}]}
            """;
    @Test void nativeSceneNodesBelongToFrozenClosure() throws Exception { verifyScene(SCENE_NODES,false); }
    @Test void orphanSceneBundleIsRejected() { assertThrows(ServiceException.class,()->verifyScene(SCENE_NODES,true)); }
    @Test void sceneNodesMustMatchEntry() { assertThrows(ServiceException.class,()->verifyScene(SCENE_NODES.replace("AVP8.unity","Another.unity"),false)); }
}
