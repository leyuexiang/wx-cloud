package cn.iocoder.wx.module.dimensions.service;

import cn.iocoder.wx.framework.common.exception.ServiceException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class LightingProfilesTest {
    final ObjectMapper json=new ObjectMapper();
    final LightingProfiles profiles=new LightingProfiles();
    ObjectNode profile(boolean directional) {
        var p=json.createObjectNode().put("lightmapsMode",directional?"CombinedDirectional":"NonDirectional");
        var caps=p.putArray("requiredCapabilities").add("baked-color");
        if (directional) caps.add("directional");
        return p;
    }
    @Test void singlePlatformUsesOnlyItsRealManifestAndRejectsGeographicOrUnknownTargets() {
        profiles.anchor=true;
        for (String platform:List.of("WebGL","StandaloneWindows64")) {
            var manifests=json.createObjectNode();
            manifests.set(platform,profile(false));
            assertEquals(List.of(platform),LightingProfiles.platforms(manifests));
            profiles.require(manifests,null);
            assertTrue(profiles.declared(manifests).geoHeadingDegrees().isEmpty());
            assertThrows(ServiceException.class,()->profiles.require(manifests,json.getNodeFactory().numberNode(0)));
            manifests.set(platform,profile(true));
            assertThrows(ServiceException.class,()->profiles.require(manifests,null));
        }
        var invalid=json.createObjectNode();
        assertThrows(ServiceException.class,()->profiles.require(invalid,null));
        invalid.set("other",profile(false));
        assertThrows(ServiceException.class,()->profiles.require(invalid,null));
        invalid.set("WebGL",profile(false));
        assertThrows(ServiceException.class,()->profiles.require(invalid,null));
    }

    /** 即使桌面没有任何配置，网页也只公告和接收明确验收过的完整组合。 */
    @Test void independentWebProfilesDoNotInferCoexistenceOrDesktop() {
        var manifests = json.createObjectNode();
        var both = profile(false);
        both.withArray("requiredCapabilities").add("light-probes").add("reflection-probes");
        manifests.set("WebGL", both);
        profiles.web = "baked-color+light-probes@local,baked-color+reflection-probes@local";
        assertThrows(ServiceException.class, () -> profiles.require(manifests, null));
        profiles.web += ",baked-color+light-probes+reflection-probes@local";
        profiles.require(manifests, null);
        assertThrows(ServiceException.class, () -> profiles.require(manifests, json.valueToTree(0)));
        assertEquals(1, profiles.advertised().size());
        var service = new ArtResourceBatchService();
        org.springframework.test.util.ReflectionTestUtils.setField(service, "access", org.mockito.Mockito.mock(ArtResourceAccess.class));
        org.springframework.test.util.ReflectionTestUtils.setField(service, "enabled", true);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "lightingProfiles", profiles);
        var lighting = service.capabilities().path("lighting");
        assertEquals(1, lighting.path("supportedProfiles").size());
        var web = lighting.path("platformProfiles").path("WebGL");
        assertEquals(4, web.size());
        assertEquals(both.path("requiredCapabilities"), web.get(3).path("requiredCapabilities"));
        manifests.set("StandaloneWindows64", both);
        assertThrows(ServiceException.class, () -> profiles.require(manifests, null));
        manifests.remove("WebGL");
        assertThrows(ServiceException.class, () -> profiles.require(manifests, null));
        profiles.web = "";
        manifests.removeAll().set("WebGL", both);
        assertFalse(profiles.declared(manifests).local());
        assertThrows(ServiceException.class, () -> profiles.require(manifests, null));
        assertEquals(1, service.capabilities().path("lighting").path("platformProfiles").path("WebGL").size());
    }

    @Test void anchorAndRotationHaveIndependentGates() {
        assertEquals(List.of(),profiles.advertised().get(0).geoHeadingDegrees());
        profiles.rotated=true;
        assertEquals(List.of(),profiles.advertised().get(0).geoHeadingDegrees());
        profiles.rotated=false;
        profiles.anchor=true;
        assertEquals(List.of(0),profiles.advertised().get(0).geoHeadingDegrees());
        profiles.rotated=true;
        assertEquals(List.of(0,90),profiles.advertised().get(0).geoHeadingDegrees());
    }
    @Test void neverCombineDifferentProfilesOrPlatforms() {
        var manifests=json.createObjectNode();
        manifests.set("WebGL",profile(true));
        manifests.set("StandaloneWindows64",profile(false));
        assertThrows(ServiceException.class,()->profiles.require(manifests,null));
        manifests.set("StandaloneWindows64",profile(true));
        profiles.anchor=profiles.rotated=true;
        profiles.web="baked-color+directional@local,baked-color+directional@0,baked-color+directional@90";
        profiles.windows="baked-color+light-probes@local";
        assertThrows(ServiceException.class,()->profiles.require(manifests,null));
        profiles.windows="baked-color+directional@local,baked-color+directional@0";
        profiles.require(manifests,json.valueToTree(0));
        assertThrows(ServiceException.class,()->profiles.require(manifests,json.valueToTree(90)));
        profiles.windows=profiles.web;
        profiles.require(manifests,json.valueToTree(90));
        assertEquals(2,profiles.advertised().size());
    }
    @Test void rejectsDuplicateUnknownAndWrongMode() {
        for (String name:List.of("directional","unknown","baked-color")) {
            var node=profile(true);
            node.withArray("requiredCapabilities").add(name);
            assertThrows(ServiceException.class,()->LightingProfiles.read(node));
        }
        assertThrows(ServiceException.class,()->LightingProfiles.read(profile(true).put("lightmapsMode","NonDirectional")));
    }
    @Test void probeCoefficientsAndPresenceMustMatch() {
        var node=profile(false).put("schemaVersion",2).put("directionSpace","template-local");
        node.withArray("requiredCapabilities").add("light-probes");
        node.putArray("mixedLights");
        node.putArray("reflectionProbes");
        var point=node.putArray("lightProbes").addObject();
        point.putArray("position").add(1).add(2).add(3);
        var coefficients=point.putArray("coefficients");
        for(int i=0;i<27;i++) coefficients.add(i);
        Runnable verify=()->ArtResourceClosureVerifier.verifyExtensions(node,LightingProfiles.sidecar(node),Map.of(),new HashSet<>(),new HashSet<>());
        verify.run();
        coefficients.remove(0);
        assertThrows(ServiceException.class,verify::run);
        node.putArray("lightProbes");
        assertThrows(ServiceException.class,verify::run);
        node.put("schemaVersion",1);
        assertThrows(ServiceException.class,verify::run);
    }
    @Test void masterRejectsGeographicAndBusinessState() {
        var scene=json.createObjectNode();
        scene.putArray("publicRequests");
        scene.putObject("requestGlobalConfig");
        scene.putArray("sceneActions");
        var deps=json.createObjectNode();
        deps.putObject("lightingTemplate");
        for (String key:List.of("behaviors","dataBindings","deviceBindings")) deps.putArray(key);
        Dim3dSceneService.requireLightingMaster(scene,deps);
        for (String key:List.of("geoAnchor","headingDegrees")) {
            var modified=deps.deepCopy();
            modified.withObjectProperty("lightingTemplate").put(key,0);
            assertThrows(ServiceException.class,()->Dim3dSceneService.requireLightingMaster(scene,modified));
        }
        for (String key:List.of("behaviors","dataBindings","deviceBindings")) {
            var modified=deps.deepCopy();
            modified.withArray(key).addObject();
            assertThrows(ServiceException.class,()->Dim3dSceneService.requireLightingMaster(scene,modified));
        }
        for (String key:List.of("publicRequests","sceneActions")) {
            var modified=scene.deepCopy();
            modified.withArray(key).addObject();
            assertThrows(ServiceException.class,()->Dim3dSceneService.requireLightingMaster(modified,deps));
        }
        scene.withObjectProperty("requestGlobalConfig").put("baseUrl","untrusted");
        assertThrows(ServiceException.class,()->Dim3dSceneService.requireLightingMaster(scene,deps));
    }

    /** 已为场景光照保留一个资源名额，同一模型的多次摆放只占一个模型名额。 */
    @Test void masterRespectsPlayerObjectAndPlatformResourceLimits() {
        var three=json.createObjectNode();
        var objects=three.putArray("objects");
        for (int i=0;i<1000;i++) {
            objects.addObject().put("instanceId","id-"+i).put("placementKey","p-"+i)
                    .put("targetType","model").putArray("resourceRefKeys").add("model/"+(i%255));
        }
        assertEquals(1000,Dim3dSceneService.lightingPlacements(three,true).size());
        objects.addObject().put("instanceId","extra").put("placementKey","extra")
                .put("targetType","model").putArray("resourceRefKeys").add("model/0");
        assertThrows(ServiceException.class,()->Dim3dSceneService.lightingPlacements(three,true));
        objects.remove(1000);
        ((ObjectNode)objects.get(999)).putArray("resourceRefKeys").add("model/255");
        assertThrows(ServiceException.class,()->Dim3dSceneService.lightingPlacements(three,true));
    }

    /** 直接提交独立光照清单也不能超过母版容量，旧整景不经过此入口。 */
    @Test void lightingManifestReservesRoomForTheSceneLight() throws Exception {
        var light=json.createObjectNode().put("schemaVersion",1).put("rendererSchemaVersion",1)
                .put("lightmapsMode","NonDirectional");
        light.putArray("lightmaps").addObject().put("localIndex",0).put("colorKey","color");
        var instances=light.putArray("instances");
        var identity=json.readTree("[1,0,0,0,0,1,0,0,0,0,1,0,0,0,0,1]");
        var renderer=json.createObjectNode().put("rendererStableId","mesh").put("localLightmapIndex",0);
        renderer.set("lightmapScaleOffset",json.readTree("[1,1,0,0]"));
        var placement=json.createObjectNode().put("policy","BakedWorld");
        placement.set("rootLocalToWorld",identity);
        placement.putArray("renderers").addObject().put("rendererStableId","mesh").set("localToRoot",identity);
        for (int i=0;i<=1000;i++) {
            var row=instances.addObject().put("instanceId","p-"+i).put("resourceVersion","v1").put("resourceKey","model/"+(i%255));
            row.set("placement",placement);
            row.putArray("renderers").add(renderer);
        }
        var owner=json.createObjectNode().put("key","scene").put("packId","light-pack");
        var texture=json.createObjectNode().put("kind","Texture").put("packId","map-pack");
        Runnable verify=()->ArtResourceClosureVerifier.verifyLighting(light,owner,Map.of("scene",owner,"color",texture),Set.of("light-pack","map-pack"));
        assertThrows(ServiceException.class,verify::run);
        instances.remove(1000);
        verify.run();
        ((ObjectNode)instances.get(999)).put("resourceKey","model/255");
        assertThrows(ServiceException.class,verify::run);
    }

    @Test void retainedOriginalCannotLoseKeyButDeletionAndUnboundCopyAreValid() {
        var initial=json.createObjectNode();
        initial.putArray("objects").addObject().put("instanceId","a").put("placementKey","piece")
                .put("targetType","model").putArray("resourceRefKeys").add("model/a");
        var copy=initial.deepCopy();
        var node=(ObjectNode)copy.path("objects").get(0);
        node.remove("placementKey");
        assertThrows(ServiceException.class,()->Dim3dSceneService.verifyPlacementEdit(initial,copy));
        node.put("instanceId","b");
        Dim3dSceneService.verifyPlacementEdit(initial,copy);
        node.put("placementKey","piece");
        assertThrows(ServiceException.class,()->Dim3dSceneService.verifyPlacementEdit(initial,copy));
        copy.putArray("objects");
        Dim3dSceneService.verifyPlacementEdit(initial,copy);
        Dim3dSceneService.verifyPlacementEdit(initial,initial);
    }

    @Test void unboundPlacementCannotSurviveSnapshotCropping() {
        var three=json.createObjectNode();
        three.putArray("objects").addObject().put("placementKey","part");
        assertThrows(ServiceException.class,()->Dim3dSceneService.rejectUnboundPlacements(three));
        three.putArray("objects");
        Dim3dSceneService.rejectUnboundPlacements(three);
    }
}
