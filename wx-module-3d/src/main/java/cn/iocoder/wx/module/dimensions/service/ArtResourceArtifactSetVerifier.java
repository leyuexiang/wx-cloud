package cn.iocoder.wx.module.dimensions.service;

import cn.iocoder.wx.framework.common.exception.ServiceException;
import cn.iocoder.wx.module.dimensions.exception.ArtResourceErrorCode;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.*;

/** 多入口美术产物的纯合同校验；不分配资源 ID、不鉴权、不写库或激活当前内容。 */
public final class ArtResourceArtifactSetVerifier {
    public static final int MAX_METADATA = 4 * 1024 * 1024;
    public static final String BAKED_SCENE_FORMAT = "unity.baked-scene-prefab.v1";
    public static final String BAKED_SCENE_DEPENDENCIES = "baked-scene-dependencies.json";
    private static final Map<String,String> KINDS = Map.of("Model","MODEL","Scene","SCENE","Sprite","SPRITE",
            "Texture","TEXTURE","Material","MATERIAL","LightingManifest","LIGHTING");
    private final ArtResourceManifestVerifier json = new ArtResourceManifestVerifier();
    private static final ObjectMapper CANONICAL_JSON = new ObjectMapper();
    @FunctionalInterface public interface MetadataReader { byte[] read(String path, int maximumBytes); }
    public record Entry(String sourceKey,String kind,String packId,String assetName,String sceneNodesPath,String bakedSceneDependenciesPath) {
        public Entry(String sourceKey,String kind,String packId,String assetName,String sceneNodesPath) {
            this(sourceKey,kind,packId,assetName,sceneNodesPath,null);
        }
    }
    public record ModelPin(String modelGuid, String resourceId, String revision, String contentHash,
                           String manifestSha256, List<String> packPaths) {
        public ModelPin { packPaths = List.copyOf(packPaths); }
    }
    public record Verified(String contentHash,String platform,String sourceNamespace,Map<String,Entry> entries,
                           List<ArtResourceManifestVerifier.FileSpec> files,long totalBytes,List<ModelPin> modelPins) {
        public Verified(String contentHash,String platform,String sourceNamespace,Map<String,Entry> entries,
                        List<ArtResourceManifestVerifier.FileSpec> files,long totalBytes) {
            this(contentHash,platform,sourceNamespace,entries,files,totalBytes,List.of());
        }
        public int entryCount() { return entries.size(); }
        public int fileCount() { return files.size(); }
    }

    public Verified verify(byte[] bytes, MetadataReader reader) {
        return verify(bytes, reader, false);
    }

    /** 候选快照核验入口。正式发布还需在资源事务中校验并保留全部固定的模型修订。 */
    public Verified verifyBakedSceneCandidate(byte[] bytes, MetadataReader reader) {
        return verify(bytes, reader, true);
    }

    private Verified verify(byte[] bytes, MetadataReader reader, boolean bakedScene) {
        JsonNode root=parse(bytes);
        fields(root,"schemaVersion sourceNamespace contentFormat platform unityVersion appCompatibility releaseManifestPath catalogPath packManifestPath nativeManifestPath entries files contentHash");
        String format = bakedScene ? BAKED_SCENE_FORMAT : "unity.assetbundle.v1";
        if(!text(root,"schemaVersion").equals("wx.artifact-set.v1") || !text(root,"contentFormat").equals(format)) fail();
        String platform=text(root,"platform"),space=text(root,"sourceNamespace");
        if(!Set.of("WebGL","StandaloneWindows64").contains(platform) || space.length()>128 || !space.matches("[A-Za-z0-9_./-]+")) fail();
        ArtResourceManifestVerifier.requirePath(space);
        if(text(root,"unityVersion").length()>128 || text(root,"appCompatibility").length()>128 ||
                !ArtResourceManifestVerifier.digest(text(root,"contentHash")) || !canonicalHash(root).equals(text(root,"contentHash"))) fail();
        Map<String,JsonNode> files=new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        List<ArtResourceManifestVerifier.FileSpec> declarations=new ArrayList<>();
        String previous=null;long total=0;
        for(JsonNode file:array(root,"files")) {
            fields(file,"path size sha256");String path=text(file,"path");ArtResourceManifestVerifier.requirePath(path);
            long size=size(file);
            if(path.equalsIgnoreCase("artifact-set.json") || path.toLowerCase(Locale.ROOT).startsWith("artifact-set.json/") || previous!=null && previous.compareTo(path)>=0 ||
                    size>(platform.equals("WebGL")?64L*1024*1024:2L*1024*1024*1024) ||
                    !ArtResourceManifestVerifier.digest(text(file,"sha256")) || files.putIfAbsent(path,file)!=null) fail();
            previous=path;total+=size;
            declarations.add(new ArtResourceManifestVerifier.FileSpec(path,size,text(file,"sha256")));
        }
        if(total>4L*1024*1024*1024) fail();
        for(String path:files.keySet()) for(int slash=path.indexOf('/');slash>=0;slash=path.indexOf('/',slash+1))
            if(files.containsKey(path.substring(0,slash))) fail();
        String releasePath=text(root,"releaseManifestPath"),catalogPath=text(root,"catalogPath"),packPath=text(root,"packManifestPath"),nativePath=text(root,"nativeManifestPath");
        Set<String> expected=new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        expected.addAll(List.of(releasePath,catalogPath,packPath,nativePath));
        if(expected.size()!=4 || !files.containsKey(nativePath) || !text(files.get(nativePath),"path").equals(nativePath) || size(files.get(nativePath))>MAX_METADATA) fail();
        JsonNode release=metadata(releasePath,files,reader),catalog=metadata(catalogPath,files,reader),packManifest=metadata(packPath,files,reader);
        if(number(release,"schemaVersion")!=1 || number(catalog,"schemaVersion")!=1 || number(packManifest,"schemaVersion")!=1 ||
                !text(catalog,"dependencySource").equals("assetBundleManifest") ||
                !text(release,"platform").equals(platform) || !text(catalog,"platform").equals(platform) || !text(packManifest,"platform").equals(platform) ||
                !text(release,"projectId").equals(text(catalog,"projectId")) || !text(release,"projectId").equals(text(packManifest,"projectId")) ||
                !text(release,"unityVersion").equals(text(root,"unityVersion")) || !text(release,"appCompatibility").equals(text(root,"appCompatibility")) ||
                release.hasNonNull("codeManifestFile") && (!release.path("codeManifestFile").isTextual() || !release.path("codeManifestFile").asText().isEmpty())) fail();
        Map<String,String> metadataPaths=Map.of("catalog",catalogPath,"packManifest",packPath,"bundleManifest",nativePath);
        metadataPaths.forEach((key,path)-> {
            if(!text(release,key+"File").equals(path) || number(release,key+"Size")!=size(files.get(path)) ||
                    !digest(text(release,key+"Sha256")).equals(text(files.get(path),"sha256"))) fail();
        });
        Map<String,JsonNode> packs=new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        Map<String,Set<String>> assets=new TreeMap<>(String.CASE_INSENSITIVE_ORDER),deps=new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        for(JsonNode pack:array(packManifest,"packs")) {
            String id=text(pack,"packId"),path=text(pack,"file");JsonNode file=files.get(path);
            ArtResourceManifestVerifier.requirePath(id);
            if(packs.putIfAbsent(id,pack)!=null || !expected.add(path) || file==null || !text(file,"path").equals(path) ||
                    number(pack,"size")!=size(file) || !digest(text(pack,"sha256")).equals(text(file,"sha256")) ||
                    !text(pack,"platform").equals(platform) || !text(pack,"unityHash").matches("[0-9a-fA-F]{32}")) fail();
            assets.put(id,strings(pack,"assetNames",true));deps.put(id,strings(pack,"dependencies",false));
        }
        graph(deps);
        Map<String,JsonNode> rows=new HashMap<>();Set<String> locations=new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        for(JsonNode row:array(catalog,"resources")) {
            String key=text(row,"key"),id=text(row,"packId"),name=text(row,"assetName");
            ArtResourceManifestVerifier.requirePath(key);
            if(rows.putIfAbsent(key,row)!=null || !packs.containsKey(id) || !assets.get(id).contains(name) ||
                    !name.equals(text(row,"assetPath")) || !locations.add(id+"\n"+name) ||
                    !strings(row,"dependencies",false).equals(deps.get(id)) ||
                    (bakedScene ? !text(row,"kind").equals("BakedScene") : !KINDS.containsKey(text(row,"kind")))) fail();
            text(row,"resourceVersion");
        }
        List<JsonNode> entries=array(root,"entries");previous=null;Map<String,Entry> checkedEntries=new LinkedHashMap<>();
        List<ModelPin> modelPins=List.of();
        if(entries.size()!=rows.size() || bakedScene && entries.size()!=1) fail();
        for(JsonNode entry:entries) {
            String key=text(entry,"sourceKey");JsonNode row=rows.get(key);
            if(row==null || previous!=null && previous.compareTo(key)>=0) fail();
            boolean scene=text(entry,"kind").equals("SCENE");
            String sceneMetadata = bakedScene ? "bakedSceneDependenciesPath" : "sceneNodesPath";
            fields(entry,"sourceKey kind packId assetName"+(scene?" "+sceneMetadata:""));
            if(!text(entry,"kind").equals(bakedScene ? "SCENE" : KINDS.get(text(row,"kind"))) || !text(entry,"packId").equals(text(row,"packId")) ||
                    !text(entry,"assetName").equals(text(row,"assetName"))) fail();
            if(scene) {
                String path=text(entry,sceneMetadata), name=text(entry,"assetName"), packId=text(entry,"packId");
                if(!expected.add(path) || name.length()>150) fail();
                if(bakedScene) {
                    if(!path.equals(BAKED_SCENE_DEPENDENCIES) || !name.startsWith("Assets/") || !name.endsWith("/baked-scene.asset")) fail();
                    ArtResourceManifestVerifier.requirePath(name);
                    if(!assets.get(packId).equals(Set.of(name,name.substring(0,name.lastIndexOf('/')+1)+"scene.prefab"))) fail();
                    Set<String> modelPackages=new HashSet<>();
                    deps.get(packId).forEach(id->modelPackages.add(text(packs.get(id),"file")));
                    modelPins=bakedSceneDependencies(metadata(path,files,reader),key,modelPackages);
                } else {
                    if(!ArtResourceManifestVerifier.scenePath(name) ||
                            assets.get(packId).stream().anyMatch(asset->!asset.toLowerCase(Locale.ROOT).endsWith(".unity"))) fail();
                    sceneNodes(metadata(path,files,reader),name);
                }
            }
            checkedEntries.put(key,new Entry(key,text(entry,"kind"),text(entry,"packId"),text(entry,"assetName"),
                    scene && !bakedScene ? text(entry,sceneMetadata) : null,
                    scene && bakedScene ? text(entry,sceneMetadata) : null));
            previous=key;
        }
        if(!expected.equals(files.keySet())) fail();
        // 返回独立的不可变描述，后续存储和绑定不能再读取被外部改写的原始 JsonNode。
        return new Verified(text(root,"contentHash"),platform,space,Collections.unmodifiableMap(checkedEntries),List.copyOf(declarations),total,modelPins);
    }

    private List<ModelPin> bakedSceneDependencies(JsonNode node, String sourceKey, Set<String> dependencyPackages) {
        fields(node,"schemaVersion sourceKey models");
        if(!text(node,"schemaVersion").equals("wx.baked-scene-dependencies.v1") || !text(node,"sourceKey").equals(sourceKey) ||
                !sourceKey.matches("scene/[0-9a-f]{32}") || sourceKey.equals("scene/"+"0".repeat(32)) ||
                !node.path("models").isArray() || node.path("models").size()>256) fail();
        String atlas="baked-lightmaps/"+sourceKey.substring(6);
        Map<String,String> modelPackages=new HashMap<>();
        boolean foundAtlas=false;
        for (String path : dependencyPackages) {
            if (!path.matches("content/[0-9a-f]{64}/.+")) fail();
            String logical=path.substring(73);
            if (logical.equals(atlas) && !foundAtlas) foundAtlas=true;
            else if (logical.matches("model-deps/[0-9a-f]{32}") && !logical.endsWith("0".repeat(32)))
                modelPackages.put(path,logical.substring(11));
            else if (logical.matches("model-shared/[0-9a-f]{24}")) modelPackages.put(path,null);
            else fail();
        }
        if (!foundAtlas) fail();
        Set<String> covered=new HashSet<>();
        String previousGuid=null;
        List<ModelPin> pins=new ArrayList<>();
        for(JsonNode model:node.path("models")) {
            fields(model,"modelGuid resourceId revision contentHash manifestSha256 modelPackPaths");
            String guid=text(model,"modelGuid");
            if(!guid.matches("[0-9a-f]{32}") || guid.equals("0".repeat(32)) || previousGuid!=null && previousGuid.compareTo(guid)>=0 ||
                    !ArtResourceManifestVerifier.digest(text(model,"contentHash")) ||
                    !ArtResourceManifestVerifier.digest(text(model,"manifestSha256"))) fail();
            String resourceId=text(model,"resourceId"), revision=text(model,"revision");
            bakedPositive(resourceId);
            bakedPositive(revision);
            JsonNode paths=model.path("modelPackPaths");
            if(!paths.isArray() || paths.isEmpty() || paths.size()>4096) fail();
            String previousPath=null;
            List<String> modelPaths=new ArrayList<>();
            for(JsonNode value:paths) {
                if(!value.isTextual()) fail();
                String path=value.asText();
                ArtResourceManifestVerifier.requirePath(path);
                if(!modelPackages.containsKey(path) || previousPath!=null && previousPath.compareTo(path)>=0 ||
                        modelPackages.get(path)!=null && !modelPackages.get(path).equals(guid)) fail();
                covered.add(path);
                modelPaths.add(path);
                previousPath=path;
            }
            pins.add(new ModelPin(guid,resourceId,revision,text(model,"contentHash"),text(model,"manifestSha256"),modelPaths));
            previousGuid=guid;
        }
        if (!covered.equals(modelPackages.keySet())) fail();
        return List.copyOf(pins);
    }

    private static void bakedPositive(String value) {
        try { if(!value.matches("[1-9][0-9]{0,18}") || Long.parseLong(value)<1) fail(); }
        catch(NumberFormatException ignored) { fail(); }
    }

    /** 与 C# 递归属性排序和字符串字段序列化一致；入口及文件数组顺序由合同显式约束。 */
    public String canonicalHash(JsonNode root) {
        try {
            var copy=root.deepCopy();((com.fasterxml.jackson.databind.node.ObjectNode)copy).remove("contentHash");
            return ArtResourceManifestVerifier.sha256(CANONICAL_JSON.writeValueAsBytes(sorted(copy)));
        } catch(ServiceException error) { throw error; }
        catch(Exception error) { throw ServiceException.of(ArtResourceErrorCode.INVALID_CLOSURE); }
    }
    private Object sorted(JsonNode node) {
        if(node.isObject()) { Map<String,Object> result=new TreeMap<>();node.fields().forEachRemaining(p->result.put(p.getKey(),sorted(p.getValue())));return result; }
        if(node.isArray()) { List<Object> result=new ArrayList<>();node.forEach(item->result.add(sorted(item)));return result; }
        if(node.isTextual()) return node.asText();
        if(node.isNumber()) return node.numberValue();
        if(node.isBoolean()) return node.asBoolean();
        if(node.isNull()) return null;
        fail();return null;
    }
    private JsonNode metadata(String path,Map<String,JsonNode> files,MetadataReader reader) {
        JsonNode file=files.get(path);
        if(file==null || !text(file,"path").equals(path) || size(file)>MAX_METADATA) fail();
        byte[] bytes=reader.read(path,MAX_METADATA);
        if(bytes==null || bytes.length!=size(file) || !ArtResourceManifestVerifier.sha256(bytes).equals(text(file,"sha256"))) fail();
        return parse(bytes);
    }
    private void sceneNodes(JsonNode node,String scenePath) {
        fields(node,"schemaVersion scenePath nodes");
        if(number(node,"schemaVersion")!=1 || !text(node,"scenePath").equals(scenePath) || !node.path("nodes").isArray() || node.path("nodes").size()>4096) fail();
        Set<String> ids=new HashSet<>();Set<List<String>> paths=new HashSet<>();
        for(JsonNode item:node.path("nodes")) {
            fields(item,"id hierarchy");String id=text(item,"id");
            if(!id.matches("[a-z0-9][a-z0-9._-]{0,127}") || !ids.add(id) || !item.path("hierarchy").isArray() || item.path("hierarchy").isEmpty() || item.path("hierarchy").size()>64) fail();
            List<String> path=new ArrayList<>();
            for(JsonNode part:item.path("hierarchy")) { if(!part.isTextual() || part.asText().isBlank() || part.asText().length()>256 || part.asText().chars().anyMatch(Character::isISOControl)) fail();path.add(part.asText()); }
            if(!paths.add(path)) fail();
        }
    }
    private void graph(Map<String,Set<String>> graph) {
        Map<String,Integer> remaining=new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        Map<String,List<String>> incoming=new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        graph.keySet().forEach(id->incoming.put(id,new ArrayList<>()));
        graph.forEach((id,dependencies)-> { remaining.put(id,dependencies.size());for(String dependency:dependencies) { if(!incoming.containsKey(dependency)) fail();incoming.get(dependency).add(id); } });
        // 与 Unity 的 GetAllDependencies 语义一致，位集复用已计算闭包，避免按每个模型重复遍历。
        Map<String,Integer> indices=new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        Map<String,BitSet> closures=new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        for(String id:graph.keySet()) { indices.put(id,indices.size());closures.put(id,new BitSet(graph.size())); }
        BitSet declared=new BitSet(graph.size());
        ArrayDeque<String> queue=new ArrayDeque<>();remaining.forEach((id,n)-> { if(n==0) queue.add(id); });int count=0;
        while(!queue.isEmpty()) {
            String id=queue.remove();count++;declared.clear();
            for(String dependency:graph.get(id)) declared.set(indices.get(dependency));
            if(!declared.equals(closures.get(id))) fail();
            for(String next:incoming.get(id)) {
                closures.get(next).or(closures.get(id));closures.get(next).set(indices.get(id));
                if(remaining.compute(next,(k,n)->n-1)==0) queue.add(next);
            }
        }
        if(count!=graph.size()) fail();
    }
    private JsonNode parse(byte[] bytes) {
        if(bytes==null || bytes.length==0 || bytes.length>MAX_METADATA) fail();
        JsonNode value=json.parse(bytes);depth(value,1);return value;
    }
    /** 在递归规范化之前限制容器深度，与 C# 的 JSON 读取器上限一致。 */
    private void depth(JsonNode node,int level) {
        if(node==null || !node.isObject() && !node.isArray()) return;
        if(level>32) fail();
        for(JsonNode child:node) depth(child,level+1);
    }
    private static void fields(JsonNode node,String fields) { Set<String> expected=Set.of(fields.split(" "));if(node==null || !node.isObject() || node.size()!=expected.size()) fail();for(String key:expected) if(!node.has(key)) fail(); }
    private static String text(JsonNode node,String key) {
        JsonNode value=node==null?null:node.get(key);
        if(value==null || !value.isTextual() || value.asText().isBlank() || value.asText().length()>512 || value.asText().chars().anyMatch(Character::isISOControl)) fail();
        String text=value.asText();
        for(int i=0;i<text.length();i++) { char c=text.charAt(i);if(Character.isHighSurrogate(c)) { if(++i>=text.length() || !Character.isLowSurrogate(text.charAt(i))) fail(); } else if(Character.isLowSurrogate(c)) fail(); }
        return text;
    }
    private static long number(JsonNode node,String key) { JsonNode value=node.get(key);if(value==null || !value.isIntegralNumber() || !value.canConvertToLong() || value.asLong()<=0) fail();return value.asLong(); }
    private static long size(JsonNode file) { String value=text(file,"size");if(!value.matches("[1-9][0-9]{0,9}")) fail();return Long.parseLong(value); }
    private static String digest(String value) { String hash=value.startsWith("sha256:")?value.substring(7):value;if(!ArtResourceManifestVerifier.digest(hash)) fail();return hash; }
    private static List<JsonNode> array(JsonNode node,String key) { JsonNode value=node.get(key);if(value==null || !value.isArray() || value.isEmpty() || value.size()>4096) fail();List<JsonNode> result=new ArrayList<>();for(JsonNode item:value) { if(!item.isObject()) fail();result.add(item); }return result; }
    private static Set<String> strings(JsonNode node,String key,boolean required) { JsonNode value=node.get(key);if(value==null || !value.isArray() || value.size()>4096 || required && value.isEmpty()) fail();Set<String> result=new TreeSet<>(String.CASE_INSENSITIVE_ORDER);for(JsonNode item:value) if(!item.isTextual() || item.asText().isBlank() || !result.add(item.asText())) fail();return result; }
    private static void fail() { throw ServiceException.of(ArtResourceErrorCode.INVALID_CLOSURE); }
}
