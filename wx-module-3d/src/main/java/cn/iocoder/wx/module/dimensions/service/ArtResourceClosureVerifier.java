package cn.iocoder.wx.module.dimensions.service;

import cn.iocoder.wx.framework.common.exception.ServiceException;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.annotation.Resource;
import org.springframework.stereotype.Component;
import java.util.*;
import static cn.iocoder.wx.module.dimensions.exception.ArtResourceErrorCode.*;

/** 将包图、资源目录与灯光绑定到同一已冻结文件集；不在后端伪造Unity原生加载证明。 */
@Component
public class ArtResourceClosureVerifier {
    @Resource private ArtResourceObjectStore store;
    @Resource private ArtResourceManifestVerifier manifest;
    public void verify(String prefix, ArtResourceManifestVerifier.Verified verified) {
        verify(prefix, verified, null, null);
    }

    /** 绑定发布从原有闭包校验已定位的入口核对构建身份，旧资源闭包不增加必填字段。 */
    void verify(String prefix, ArtResourceManifestVerifier.Verified verified, JsonNode binding) {
        verify(prefix, verified, binding, null);
    }

    /** 多个模型资源可映射到同一物理包对象；只有入口包改从共享前缀读取，目录及依赖清单仍按资源校验。 */
    void verify(String prefix, ArtResourceManifestVerifier.Verified verified, JsonNode binding,
                ArtResourcePackageService.SharedPackage sharedPackage) {
        verify(prefix,verified,binding,sharedPackage,null);
    }

    void verify(String prefix, ArtResourceManifestVerifier.Verified verified, JsonNode binding,
                ArtResourcePackageService.SharedPackage sharedPackage, LightingMetadata metadata) {
        boolean independent = ArtResourceManifestVerifier.LIGHTING.equals(verified.format());
        if (independent != (metadata != null)) fail();
        if (independent) {
            if (sharedPackage != null || binding != null) fail();
            var delivery = inspectLighting(verified, metadata, manifest);
            for (var file : delivery.files()) store.verifyUnityHeader(prefix, file.path());
            return;
        }
        var packs = manifest.parse(store.readManifest(prefix, verified.entry().get("packManifestPath")));
        var catalog = manifest.parse(store.readManifest(prefix, verified.entry().get("catalogPath")));
        var checked = inspectIndex(verified, packs, catalog);
        var resources = checked.resources();
        var owner = checked.owner();
        store.verifyUnityHeader(prefix, verified.entry().get("nativeManifestPath"));
        for (var file : checked.paths()) {
            if (sharedPackage != null && file.equals(verified.entry().get("packagePath"))) {
                var declared = checked.files().get(file);
                if (declared.size() != sharedPackage.size() || !declared.sha256().equals(sharedPackage.sha256())) fail();
                store.verifyUnityHeader(sharedPackage.prefix(),sharedPackage.objectPath());
            } else store.verifyUnityHeader(prefix,file);
        }
        if (owner == null || !text(owner, "kind").equalsIgnoreCase(verified.kind().equals("COMPOSITION") ? "Model" : verified.kind())) fail();
        if (binding != null) verifyUnityBinding(verified, owner, binding);
        if (sharedPackage != null && (verified.entry().containsKey("lightingManifestPath") || resources.size() != 1)) fail();
        if ("SCENE".equals(verified.kind())) {
            verifyScene(prefix, verified, owner, checked.packs(), resources, checked.paths(), checked.files());
            return;
        }
        if (verified.entry().containsKey("lightingManifestPath")) {
            JsonNode light = manifest.parse(store.readManifest(prefix, verified.entry().get("lightingManifestPath")));
            lighting(light, owner, resources);
        } else if (resources.values().stream().anyMatch(row -> text(row, "kind").equalsIgnoreCase("Lighting"))) fail();
    }

    record LightingFiles(ArtResourceManifestVerifier.Verified main, JsonNode light,
                         List<ArtResourceManifestVerifier.FileSpec> files) {}

    /** 只根据冻结清单核对全部文件和能力。签发上传地址时尚无物理对象，提交时另外回读原生包头。 */
    static LightingFiles inspectLighting(ArtResourceManifestVerifier.Verified main, LightingMetadata metadata,
                                         ArtResourceManifestVerifier parser) {
        var physical = metadata.packages(main);
        var packs = parser.parse(metadata.read(main.entry().get("packManifestPath")));
        var catalog = parser.parse(metadata.read(main.entry().get("catalogPath")));
        var checked = inspectIndex(main, packs, catalog);
        var owner = checked.owner();
        if (owner == null || !"LightingManifest".equals(text(owner, "kind"))
                || !text(packs, "projectId").equals(text(catalog, "projectId"))) fail();
        var paths = checked.paths();
        if (paths.size() != physical.size() || !physical.stream().allMatch(file -> paths.contains(file.path()))) fail();
        verifyLightingPacks(checked.packs(), checked.resources());
        byte[] raw = metadata.read(main.entry().get("lightingManifestPath"));
        JsonNode light = parser.parse(raw);
        if (light.has("bakeId") && (!"WebGL".equals(main.platform())
                || !("sha256:" + ArtResourceManifestVerifier.sha256(raw)).equals(text(owner, "sourceSha256")))) fail();
        verifyLighting(light, owner, checked.resources(), checked.packs().keySet());
        return new LightingFiles(main, light, physical);
    }

    private record Index(Map<String, ArtResourceManifestVerifier.FileSpec> files, Map<String, JsonNode> packs,
                         Map<String, JsonNode> resources, Set<String> paths, JsonNode owner) {}

    private static Index inspectIndex(ArtResourceManifestVerifier.Verified verified, JsonNode packs, JsonNode catalog) {
        Map<String, ArtResourceManifestVerifier.FileSpec> files = new HashMap<>();
        verified.files().forEach(file -> files.put(file.path(), file));
        boolean independent = ArtResourceManifestVerifier.LIGHTING.equals(verified.format());
        version(packs);version(catalog);
        if(!verified.platform().equals(text(packs,"platform")) || !verified.platform().equals(text(catalog,"platform"))) fail();
        Map<String,JsonNode> packIndex=index(packs.get("packs"),"packId");
        Map<String,JsonNode> resources=index(catalog.get("resources"),"key");
        Map<String,Set<String>> packDependencies=new HashMap<>();
        Set<String> paths=new HashSet<>();
        for(JsonNode pack:packIndex.values()){
            String file=text(pack,"file");var actual=files.get(file);
            if(actual==null || !paths.add(file) || !hash(text(pack,"sha256")).equals(actual.sha256())
                || !pack.path("size").isIntegralNumber() || !pack.path("size").canConvertToLong() || pack.path("size").asLong()!=actual.size()
                || !text(pack,"unityHash").matches("[0-9a-fA-F]{32}") || !verified.platform().equals(text(pack,"platform")))fail();
            strings(pack.get("assetNames"));
            packDependencies.put(text(pack,"packId"),strings(pack.get("dependencies")));
        }
        // Unity 资源目录保存的是所属包的原生传递依赖，不能按业务资源键再次建图。
        // 包依赖只解析一次，同包多个模型复用同一集合；循环与悬空仍由包图校验拒绝。
        graph(packDependencies);
        JsonNode owner=null;
        for(JsonNode resource:resources.values()){
            JsonNode pack=packIndex.get(text(resource,"packId"));
            if(pack==null || !independent && strings(pack.get("assetNames")).stream().noneMatch(name->name.equalsIgnoreCase(text(resource,"assetName"))))fail();
            if(!strings(resource.get("dependencies")).equals(packDependencies.get(text(resource,"packId"))))fail();
            text(resource,"resourceVersion");
            if(text(resource,"assetName").equals(verified.entry().get("assetName"))
                && text(pack,"file").equals(verified.entry().get("packagePath"))) {
                if(owner!=null)fail();owner=resource;
            }
        }
        return new Index(files, packIndex, resources, paths, owner);
    }

    /** 包名与目录一一核对。原生包会把路径改为小写，不能借大小写差异重复声明同一资产。 */
    static void verifyLightingPacks(Map<String,JsonNode> packs,Map<String,JsonNode> resources) {
        Map<String,Set<String>> names=new HashMap<>();
        for (var resource:resources.values()) {
            var expected=names.computeIfAbsent(text(resource,"packId"),k->new TreeSet<>(String.CASE_INSENSITIVE_ORDER));
            if (!expected.add(text(resource,"assetName"))) fail();
        }
        if (!names.keySet().equals(packs.keySet())) fail();
        packs.forEach((id,pack)->{
            var expected=names.get(id);
            if (!strings(pack.get("dependencies")).isEmpty()) fail();
            for (String name:strings(pack.get("assetNames"))) if (!expected.remove(name)) fail();
            if (!expected.isEmpty()) fail();
        });
    }

    /** 清单内局部图集编号必须连续。渲染器身份只在同一摆放中唯一，允许同模型复用。 */
    static void verifyLighting(JsonNode light, JsonNode owner, Map<String,JsonNode> resources, Set<String> packs) {
        var profile=LightingProfiles.sidecar(light);
        if (light.path("rendererSchemaVersion").asInt()!=1 || !light.path("lightmaps").isArray()
                || light.path("lightmaps").isEmpty() || light.path("lightmaps").size()>128) fail();
        Set<String> used = new HashSet<>(Set.of(text(owner,"key")));
        Set<String> selected = new HashSet<>(Set.of(text(owner,"packId")));
        int count=0;
        for (var map : light.path("lightmaps")) {
            if (!map.path("localIndex").isInt() || map.path("localIndex").asInt()!=count++) fail();
            texture(map,"colorKey",true,resources,used,selected);
            texture(map,"directionalKey",profile.has("directional"),resources,used,selected);
            texture(map,"shadowMaskKey",profile.has("shadow-mask"),resources,used,selected);
        }
        if (!LightingProfiles.BASE.equals(profile)) {
            verifyExtensions(light,profile,resources,used,selected);
            // 原生光照资产单独分包，与绑定文本、颜色图和反射立方体逐项核对归属。
            if (profile.has("light-probes")) {
                String key = text(light, "lightProbesKey");
                var probes = resources.get(key);
                if (!key.equals("lighting-probes/" + text(light, "sceneId")) || probes == null
                        || !"LightProbes".equals(text(probes, "kind")) || !used.add(key)) fail();
                selected.add(text(probes, "packId"));
            }
        }
        if (!used.equals(resources.keySet()) || !selected.equals(packs)) fail();
        var instances=index(light.get("instances"),"instanceId");
        // 独立光照在上传提交时即核对业务播放器容量，重复摆放只消耗一个模型名额。
        if (instances.size()>LightingSourceVerifier.MAX_PLACEMENTS) fail();
        Set<String> modelKeys=new HashSet<>();
        int rendererCount=0;
        for (var instance:instances.values()) {
            modelKeys.add(text(instance,"resourceKey"));
            if (modelKeys.size()>LightingSourceVerifier.MAX_MODELS) fail();
            text(instance,"resourceVersion");
            var renderers=index(instance.get("renderers"),"rendererStableId");
            var placement=instance.path("placement");
            if (!"BakedWorld".equals(text(placement,"policy"))) fail();
            numbers(placement.get("rootLocalToWorld"),16,false);
            var transforms=index(placement.get("renderers"),"rendererStableId");
            rendererCount+=renderers.size();
            if (renderers.isEmpty() || rendererCount>16384 || !transforms.keySet().equals(renderers.keySet())) fail();
            for (var item:transforms.values()) numbers(item.get("localToRoot"),16,false);
            for (var renderer:renderers.values()) {
                var local=renderer.path("localLightmapIndex");
                var scale=renderer.path("lightmapScaleOffset");
                if (!local.isInt() || local.asInt()<0 || local.asInt()>=count || !scale.isArray() || scale.size()!=4) fail();
                numbers(scale,4,true);
            }
        }
        if (profile.has("light-probes") || profile.has("reflection-probes"))
            LightingProbeDelivery.check(light, owner, resources);
        else if (resources.values().stream().anyMatch(row -> row.has("sourceSha256") || row.has("bakeId")
                || row.has("textureDimension") || row.has("cubemapResolution"))) fail();
    }

    private void verifyScene(String prefix, ArtResourceManifestVerifier.Verified verified, JsonNode owner,
                             Map<String,JsonNode> packs, Map<String,JsonNode> resources, Set<String> paths,
                             Map<String,ArtResourceManifestVerifier.FileSpec> files) {
        if (resources.size() != 1) fail();
        String entrance = text(owner, "packId");
        if (!strings(owner.get("dependencies")).equals(strings(packs.get(entrance).get("dependencies")))) fail();
        Set<String> reachable = new HashSet<>();
        ArrayDeque<String> pending = new ArrayDeque<>();
        reachable.add(entrance);
        pending.add(entrance);
        // 目录只有一个原生场景。纹理等依赖由包图管理，必须全部从入口可达。
        while (!pending.isEmpty()) {
            for (String dependency : strings(packs.get(pending.remove()).get("dependencies"))) {
                if (reachable.add(dependency)) pending.add(dependency);
            }
        }
        if (!reachable.equals(packs.keySet())) fail();
        for (String key : List.of("nativeManifestPath","catalogPath","packManifestPath","sceneNodesPath")) {
            String path = verified.entry().get(key);
            if (path == null || !paths.add(path)) fail();
        }
        if (!paths.equals(files.keySet())) fail();
        JsonNode document = manifest.parse(store.readManifest(prefix, verified.entry().get("sceneNodesPath")));
        version(document);
        if (!document.isObject() || document.size() != 3 || !verified.entry().get("assetName").equals(text(document,"scenePath"))) fail();
        JsonNode nodes = document.get("nodes");
        if (nodes == null || !nodes.isArray() || nodes.size() > 4096) fail();
        Set<String> ids = new HashSet<>();
        Set<List<String>> hierarchies = new HashSet<>();
        for (JsonNode node : nodes) {
            String id = text(node, "id");
            if (!node.isObject() || node.size() != 2 || !id.matches("[a-z0-9][a-z0-9._-]{0,127}") || !ids.add(id)) fail();
            JsonNode hierarchy = node.get("hierarchy");
            array(hierarchy, 64);
            List<String> names = new ArrayList<>(hierarchy.size());
            for (JsonNode segment : hierarchy) {
                String value = segment.asText();
                if (!segment.isTextual() || value.isBlank() || value.length() > 256 || value.codePoints().anyMatch(Character::isISOControl)) fail();
                names.add(value);
            }
            if (!hierarchies.add(names)) fail();
        }
    }

    private static void verifyUnityBinding(ArtResourceManifestVerifier.Verified verified, JsonNode owner, JsonNode binding) {
        String localId = text(binding, "unityResourceId");
        JsonNode modelData=binding.get("modelData");
        if (!"MODEL".equals(verified.kind()) || !("model/" + localId).equals(text(owner, "key"))
                || !localId.equals(text(owner, "legacyId"))
                || !text(binding, "unityProjectKey").equals(text(owner, "unityProjectKey"))
                || !text(binding, "unityPrefabGuid").equalsIgnoreCase(text(owner, "unityPrefabGuid"))
                || modelData!=null&&!text(modelData,"assetName").equals(text(owner,"assetName"))) {
            throw ServiceException.of(UNITY_BINDING_CONFLICT);
        }
    }

    private static void lighting(JsonNode light,JsonNode owner,Map<String,JsonNode> resources){
        version(light);
        if(integer(light.get("rendererSchemaVersion"))!=1 || !text(light,"ownerResourceKey").equals(text(owner,"key"))
            || !text(light,"ownerResourceVersion").equals(text(owner,"resourceVersion"))
            || !"NonDirectional".equals(text(light,"lightmapsMode"))
            || !Set.of("ResourceInternal","FixedPresentation").contains(text(light,"bakeScope")))fail();
        text(light,"lightingVersion");
        JsonNode maps=light.get("lightmaps");array(maps,128);
        Set<Integer> indices=new HashSet<>();
        for(JsonNode map:maps){
            int index=integer(map.get("localIndex"));
            if(index<0 || index>=maps.size() || !indices.add(index))fail();
            JsonNode texture=resources.get(text(map,"colorKey"));
            if(texture==null || !"Texture".equals(text(texture,"kind")))fail();
            for(String key:List.of("directionalKey","shadowMaskKey"))if(map.has(key) && !map.get(key).asText().isEmpty())fail();
        }
        JsonNode renderers=light.get("renderers");array(renderers,16384);
        Set<String> ids=new HashSet<>();
        for(JsonNode row:renderers){
            String id=text(row,"rendererStableId");
            if(!id.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,127}") || !ids.add(id) || !indices.contains(integer(row.get("localLightmapIndex"))))fail();
            numbers(row.get("lightmapScaleOffset"),4,true);
        }
        JsonNode placement=light.get("placement");
        if(placement==null || !"BakedWorld".equals(text(placement,"policy")))fail();
        numbers(placement.get("rootLocalToWorld"),16,false);
        JsonNode placed=placement.get("renderers");array(placed,16384);Set<String> mapped=new HashSet<>();
        for(JsonNode row:placed){if(!mapped.add(text(row,"rendererStableId")))fail();numbers(row.get("localToRoot"),16,false);}
        if(!mapped.equals(ids))fail();
    }
    /** 复用Unity已有包清单的sha256:表示，外层主清单仍使用纯64位小写摘要。 */
    private static String hash(String value){String result=value.startsWith("sha256:")?value.substring(7):value;if(!ArtResourceManifestVerifier.digest(result))fail();return result;}
    private static void graph(Map<String,Set<String>> index){
        Map<String,Integer> remaining=new HashMap<>();Map<String,List<String>> incoming=new HashMap<>();
        for(var row:index.entrySet()){
            Set<String> deps=row.getValue();remaining.put(row.getKey(),deps.size());
            for(String dep:deps){if(!index.containsKey(dep))fail();incoming.computeIfAbsent(dep,k->new ArrayList<>()).add(row.getKey());}
        }
        ArrayDeque<String> queue=new ArrayDeque<>();remaining.forEach((key,value)->{if(value==0)queue.add(key);});int count=0;
        while(!queue.isEmpty()){String key=queue.remove();count++;for(String next:incoming.getOrDefault(key,List.of()))if(remaining.compute(next,(k,n)->n-1)==0)queue.add(next);}
        if(count!=index.size())fail();
    }
    private static Map<String,JsonNode> index(JsonNode rows,String key){
        array(rows,4096);Map<String,JsonNode> result=new HashMap<>();
        for(JsonNode row:rows){String id=text(row,key);if(result.putIfAbsent(id,row)!=null)fail();}return result;
    }
    private static Set<String> strings(JsonNode rows){
        if(rows==null || !rows.isArray() || rows.size()>4096)fail();Set<String> result=new HashSet<>();
        for(JsonNode row:rows)if(!row.isTextual() || row.asText().isBlank() || !result.add(row.asText()))fail();return result;
    }
    private static void texture(JsonNode row,String field,boolean required,Map<String,JsonNode> resources,
                                Set<String> used,Set<String> selected) {
        if (!required) {
            if (row.has(field) && !"".equals(row.path(field).textValue())) fail();
            return;
        }
        String key=text(row,field);
        var texture=resources.get(key);
        if (texture==null || !"Texture".equals(text(texture,"kind"))) fail();
        used.add(key);
        selected.add(text(texture,"packId"));
    }

    static void verifyExtensions(JsonNode light,LightingProfiles.Profile profile,Map<String,JsonNode> resources,
                                 Set<String> used,Set<String> selected) {
        for (var entry:Map.of("mixedLights","shadow-mask","lightProbes","light-probes","reflectionProbes","reflection-probes").entrySet()) {
            var rows=light.path(entry.getKey());
            if (!rows.isArray() || rows.size()>4096 || rows.isEmpty()==profile.has(entry.getValue())) fail();
        }
        if (!light.get("mixedLights").isEmpty()) for (var row:index(light.get("mixedLights"),"lightKey").values()) {
            pose(row);
            numbers(row.get("color"),4,false);
            if (!Set.of("Directional","Point","Spot").contains(text(row,"type"))
                    || !Set.of("None","Hard","Soft").contains(text(row,"shadows"))) fail();
            bounded(row,"intensity",Float.MAX_VALUE);
            bounded(row,"range",Float.MAX_VALUE);
            bounded(row,"shadowStrength",1);
            bounded(row,"innerSpotAngle",bounded(row,"spotAngle",180));
            var channel=row.path("occlusionMaskChannel");
            var index=row.path("probeOcclusionLightIndex");
            if (!channel.isInt() || channel.asInt()<0 || channel.asInt()>3 || !index.isInt() || index.asInt() < -1) fail();
        }
        for (var row:light.path("lightProbes")) {
            numbers(row.get("position"),3,false);
            numbers(row.get("coefficients"),27,false);
        }
        if (!light.get("reflectionProbes").isEmpty()) for (var row:index(light.get("reflectionProbes"),"probeKey").values()) {
            pose(row);
            numbers(row.get("center"),3,false);
            numbers(row.get("size"),3,false);
            for (var value:row.get("size")) if (value.asDouble()<=0) fail();
            bounded(row,"intensity",Float.MAX_VALUE);
            bounded(row,"blendDistance",Float.MAX_VALUE);
            if (!row.path("boxProjection").isBoolean() || !row.path("importance").isInt()) fail();
            texture(row,"cubemapKey",true,resources,used,selected);
        }
    }
    private static void pose(JsonNode row) {
        numbers(row.get("position"),3,false);
        numbers(row.get("rotation"),4,false);
        double norm=0;
        for (var value:row.get("rotation")) norm+=value.asDouble()*value.asDouble();
        if (Math.abs(norm-1)>0.0001) fail();
    }
    private static double bounded(JsonNode row,String field,double max) {
        var number=row.path(field);
        double value=number.asDouble();
        if (!number.isNumber() || !Double.isFinite(value) || value<0 || value>max) fail();
        return value;
    }
    private static void numbers(JsonNode rows,int length,boolean uv){
        if(rows==null || !rows.isArray() || rows.size()!=length)fail();
        for(int i=0;i<length;i++)if(!rows.get(i).isNumber() || !Double.isFinite(rows.get(i).asDouble()) || Math.abs(rows.get(i).asDouble())>Float.MAX_VALUE || (uv&&i<2&&(float)rows.get(i).asDouble()<=0))fail();
        if(length==16){
            double[] m=new double[16];for(int i=0;i<16;i++)m[i]=rows.get(i).asDouble();
            // 与Unity生产端一致，固定布局必须是可逆仿射变换。
            if(m[3]!=0||m[7]!=0||m[11]!=0||m[15]!=1)fail();
            double determinant=m[0]*(m[5]*m[10]-m[9]*m[6])-m[4]*(m[1]*m[10]-m[9]*m[2])+m[8]*(m[1]*m[6]-m[5]*m[2]);
            if(Math.abs(determinant)<1e-12)fail();
        }
    }
    private static int integer(JsonNode node){if(node==null||!node.isIntegralNumber()||!node.canConvertToInt())fail();return node.asInt();}
    private static void array(JsonNode rows,int max){if(rows==null||!rows.isArray()||rows.isEmpty()||rows.size()>max)fail();}
    private static void version(JsonNode node){if(node==null||!node.path("schemaVersion").isIntegralNumber()||node.path("schemaVersion").asInt()!=1)fail();}
    private static String text(JsonNode node,String key){JsonNode v=node==null?null:node.get(key);if(v==null||!v.isTextual()||v.asText().isBlank())fail();return v.asText();}
    private static void fail(){throw ServiceException.of(INVALID_CLOSURE);}
}
