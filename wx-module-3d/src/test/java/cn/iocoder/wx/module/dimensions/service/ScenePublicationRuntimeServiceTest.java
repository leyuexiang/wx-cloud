package cn.iocoder.wx.module.dimensions.service;

import cn.iocoder.wx.framework.common.exception.ServiceException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ScenePublicationRuntimeServiceTest {
    private final ObjectMapper json = new ObjectMapper();
    private final ScenePublicationTicketService tickets = mock(ScenePublicationTicketService.class);
    private final ScenePublicationFileService files = mock(ScenePublicationFileService.class);
    private final ScenePublicationImageService images = mock(ScenePublicationImageService.class);
    private final ScenePublicationRuntimeService runtime = new ScenePublicationRuntimeService();

    /** 构造两个大整数编号和旧绑定镜像，覆盖选择性依赖、去重和票据失效。 */
    /** 桌面签发投影必须同时覆盖嵌套编号；相同缓存随后供网页读取时仍返回原网页编号。 */
    @Test void desktopProjectionDoesNotMutateWebSnapshot() throws Exception {
        ReflectionTestUtils.setField(runtime,"tickets",tickets);
        ReflectionTestUtils.setField(runtime,"files",files);
        ReflectionTestUtils.setField(runtime,"images",images);
        ReflectionTestUtils.setField(runtime,"json",json);
        Map<String,Object> identity=Map.of("publicationId","PUB-1","sceneId","13","revisionNo",2,"sourceHash","fixed");
        var snapshot=new java.util.HashMap<>(identity);
        snapshot.put("sceneJson","{}");snapshot.put("twoDJson","{}");
        snapshot.put("threeDJson","""
                {"objects":[{"instanceId":"123","resourceRefKeys":["model"]}]}
                """);
        snapshot.put("dependenciesJson","""
                {"resources":[{"resourceKey":"model","kind":"unity-model","assetId":"12","metadata":{"assetId":"12"}}]}
                """);
        for (String platform:List.of("StandaloneWindows64","WebGL")) {
            String id="WebGL".equals(platform)?"12":"14";
            var grant=new ScenePublicationTicketService.ResourceGrant("PUB-1",9,Instant.now().plusSeconds(60),platform);
            when(tickets.verify(platform)).thenReturn(identity);
            when(tickets.consumeSnapshot(platform)).thenReturn(snapshot);
            when(tickets.authorizeResources(platform)).thenReturn(grant);
            when(files.batch(grant,Set.of("model"))).thenReturn(List.of(Map.of("resourceKey","model","resourceId",id,"assetId",id,
                    "revision","1","contentHash","a".repeat(64),"manifestSha256","b".repeat(64))));
            var result=json.valueToTree(runtime.dependencies(platform,json.createArrayNode().add("123")));
            var resource=json.readTree(result.path("items").get(0).path("resources").get(0).asText());
            assertEquals(id,resource.path("assetId").asText());
            assertEquals(id,resource.path("metadata").path("assetId").asText());
        }
    }

    @Test
    void splitsVerifiedSnapshotAndReturnsOnlyActivatedInstances() throws Exception {
        ReflectionTestUtils.setField(runtime, "tickets", tickets);
        ReflectionTestUtils.setField(runtime, "files", files);
        ReflectionTestUtils.setField(runtime, "images", images);
        ReflectionTestUtils.setField(runtime, "json", json);
        Map<String, Object> identity = Map.of("publicationId", "PUB-1", "sceneId", "9007199254740996", "revisionNo", 2, "sourceHash", "fixed");
        var snapshot = new java.util.HashMap<>(identity);
        snapshot.put("sceneJson", """
                {"metadata":{"dataBindingOverflow":[{"bindingKey":"old","owner":{"domain":"twoD","ownerType":"instance","instanceId":"9007199254740993"}},
                {"bindingKey":"one","owner":{"domain":"twoD","ownerType":"instance","instanceId":"9007199254740993"}}]}}
                """);
        snapshot.put("threeDJson", """
                {"objects":[{"instanceId":"9007199254740994","resourceRefKeys":["model"]}]}
                """);
        snapshot.put("twoDJson", """
                {"components":[{"instanceId":"9007199254740993","resourceRefKeys":["img-a","img-b"]},
                    {"instanceId":"104c1e70-da9b-487a-bb68-cb18d33ca9e3"}]}
                """);
        snapshot.put("dependenciesJson", """
                {"resources":[{"resourceKey":"model","kind":"unity-model","assetId":"12"},
                {"resourceKey":"img-a","kind":"image","assetId":"13"},{"resourceKey":"img-b","kind":"image","assetId":"13"}],
                "dataBindings":[{"bindingKey":"one","owner":{"domain":"twoD","ownerType":"instance","instanceId":"9007199254740993"}}],
                "behaviors":[{"behaviorKey":"b1","owner":{"domain":"threeD","ownerType":"instance","instanceId":"9007199254740994"}}],
                "deviceBindings":[]}
                """);
        when(tickets.verify("token")).thenReturn(identity);
        when(tickets.consumeSnapshot("token")).thenReturn(snapshot);
        var grant = new ScenePublicationTicketService.ResourceGrant("PUB-1", 9, Instant.now().plusSeconds(60));
        when(tickets.authorizeResources("token")).thenReturn(grant);
        when(files.batch(grant, Set.of())).thenReturn(List.of());
        when(images.sign(grant, Map.of("img-a", "13", "img-b", "13"))).thenReturn(
                List.of(Map.of("resourceKey", "img-a"), Map.of("resourceKey", "img-b")));

        assertEquals(snapshot.get("twoDJson"), runtime.initial("token", "twoD").get("twoDJson"));
        assertFalse(runtime.initial("token", "sceneBasic").containsKey("dependenciesJson"));
        var result = json.valueToTree(runtime.dependencies("token", json.readTree("""
                ["9007199254740993","9007199254740993"]
                """)));
        var item = result.path("items").get(0);
        assertEquals(1, result.path("items").size());
        assertEquals("9007199254740993", item.path("instanceId").asText());
        assertEquals(2, item.path("resources").size());
        assertEquals(2, item.path("dataBindings").size());
        assertEquals(0, item.path("behaviors").size());
        assertEquals(2, result.path("resourceMetas").size());
        var migrated = json.valueToTree(runtime.dependencies("token", json.readTree("""
                ["104c1e70-da9b-487a-bb68-cb18d33ca9e3"]
                """)));
        assertEquals("104c1e70-da9b-487a-bb68-cb18d33ca9e3", migrated.path("items").get(0).path("instanceId").asText());
        verify(tickets, times(1)).consumeSnapshot("token");
        verify(files, never()).batch(grant, Set.of("model"));
        assertEquals(404, assertThrows(ServiceException.class,
                () -> runtime.dependencies("token", json.readTree("[\"17\"]"))).getCode());
        assertEquals(400, assertThrows(ServiceException.class,
                () -> runtime.dependencies("token", json.readTree("[17]"))).getCode());
        var excessive = json.createArrayNode();
        for (int index = 0; index < 129; index++) excessive.add("104c1e70-da9b-487a-bb68-cb18d33ca9e3");
        assertEquals(400, assertThrows(ServiceException.class, () -> runtime.dependencies("token", excessive)).getCode());
        when(tickets.verify("token")).thenThrow(new ServiceException(401, "访问票据已失效"));
        assertEquals(401, assertThrows(ServiceException.class, () -> runtime.initial("token", "twoD")).getCode());
    }

    /** 已落到依赖包的正式记录优先，旧文件的尾部只追加到同一拥有者的缺失项。 */
    @Test
    void normalizesOverflowWithoutLosingUnknownFields() throws Exception {
        ObjectNode scene = (ObjectNode) json.readTree("""
                {"metadata":{"extension":1,"dataBindingOverflow":[
                {"bindingKey":"same","owner":{"domain":"twoD","ownerType":"instance","instanceId":"100"},"extension":2},
                {"bindingKey":"last","owner":{"domain":"twoD","ownerType":"instance","instanceId":"100"},"extension":3}]}}
                """);
        ObjectNode dependencies = (ObjectNode) json.readTree("""
                {"dataBindings":[{"bindingKey":"same","owner":{"domain":"twoD","ownerType":"instance","instanceId":"100"},"extension":1}]}
                """);
        assertTrue(SceneFourPackageRules.mergeBindingOverflow(scene, dependencies));
        assertFalse(scene.path("metadata").has("dataBindingOverflow"));
        assertEquals(1, scene.path("metadata").path("extension").asInt());
        assertEquals(List.of(1, 3), java.util.stream.StreamSupport.stream(dependencies.path("dataBindings").spliterator(), false)
                .map(node -> node.path("extension").asInt()).toList());
    }
}
