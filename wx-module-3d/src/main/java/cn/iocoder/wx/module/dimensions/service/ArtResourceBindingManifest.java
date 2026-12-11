package cn.iocoder.wx.module.dimensions.service;

import cn.iocoder.wx.framework.common.exception.ServiceException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.*;
import static cn.iocoder.wx.module.dimensions.exception.ArtResourceErrorCode.*;

/** 从一个已验证的完整产物批量投影精确资源入口；不复制 AB，不把完整索引当作额外文件授权。 */
public final class ArtResourceBindingManifest {
    public static final String FORMAT = "unity.assetbundle-set.v1";
    public static final long MAX_RUNTIME_FILE_BYTES = 64L * 1024 * 1024;
    private static final ObjectMapper JSON = new ObjectMapper();
    private final ArtResourceManifestVerifier parser = new ArtResourceManifestVerifier();
    private final ArtResourceArtifactSetVerifier artifacts = new ArtResourceArtifactSetVerifier();
    private static final Set<String> ROOT = Set.of("schemaVersion", "resourceId", "contentHash", "contentFormat",
            "platform", "appCompatibility", "artifactHash", "unityVersion", "requiredCapabilities", "entry", "files");
    public record Verified(String resourceId, String manifestSha256, String contentHash, String artifactHash,
                           String platform, String compatibility, String unityVersion, String kind,
                           Map<String, String> entry, List<ArtResourceManifestVerifier.FileSpec> files) {
        public Verified { entry = Map.copyOf(entry); files = List.copyOf(files); }
    }
    public record Created(byte[] bytes, Verified manifest) {
        public Created { bytes = bytes.clone(); }
        @Override public byte[] bytes() { return bytes.clone(); }
    }

    public Map<String, Created> createAll(byte[] artifactBytes, ArtResourceArtifactSetVerifier.MetadataReader reader,
                                         Map<String, String> resourceIds) {
        return createAll(artifactBytes, reader, resourceIds, false);
    }

    /** 投影用于跨端核验的候选绑定。固定模型修订的授权及保留由正式发布事务负责。 */
    public Created createBakedSceneCandidate(byte[] artifactBytes, ArtResourceArtifactSetVerifier.MetadataReader reader,
                                             String sourceKey, String resourceId) {
        return createAll(artifactBytes, reader, Map.of(sourceKey, resourceId), true).get(sourceKey);
    }

    private Map<String, Created> createAll(byte[] artifactBytes, ArtResourceArtifactSetVerifier.MetadataReader reader,
                                          Map<String, String> resourceIds, boolean bakedScene) {
        if (resourceIds == null || resourceIds.isEmpty() || resourceIds.size() > 4096) invalid();
        Map<String, byte[]> metadata = new HashMap<>();
        // 完整图只校验一次；所有模型复用同一份已核验元数据，不能在逐模型投影期间读到不同版本。
        ArtResourceArtifactSetVerifier.MetadataReader memoized = (path, maximum) -> metadata.computeIfAbsent(path, key -> {
            byte[] bytes = reader.read(key, maximum); return bytes == null ? null : bytes.clone();
        });
        var artifact = bakedScene ? artifacts.verifyBakedSceneCandidate(artifactBytes, memoized) : artifacts.verify(artifactBytes, memoized);
        JsonNode source = parser.parse(artifactBytes);
        String packPath = source.path("packManifestPath").asText();
        JsonNode packs = parser.parse(metadata.get(packPath));
        Map<String, JsonNode> byPack = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        for (JsonNode pack : packs.path("packs")) byPack.put(pack.path("packId").asText(), pack);
        Map<String, ArtResourceManifestVerifier.FileSpec> declarations = new HashMap<>();
        artifact.files().forEach(file -> declarations.put(file.path(), file));
        Map<String, List<ArtResourceManifestVerifier.FileSpec>> closures = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        Set<String> ids = new HashSet<>();
        Map<String, Created> result = new LinkedHashMap<>();
        for (var binding : new TreeMap<>(resourceIds).entrySet()) {
            String id = binding.getValue(); positive(id);
            if (!ids.add(id)) invalid();
            var entry = artifact.entries().get(binding.getKey());
            if (entry == null || !Set.of("MODEL", "SCENE").contains(entry.kind())) invalid();
            requireSupportedEntry(artifact, entry);
            List<ArtResourceManifestVerifier.FileSpec> closure = closures.computeIfAbsent(entry.packId(), packId -> {
                JsonNode pack = byPack.get(packId);
                TreeSet<String> paths = new TreeSet<>();
                paths.add(source.path("catalogPath").asText()); paths.add(packPath);
                paths.add(source.path("nativeManifestPath").asText()); paths.add(pack.path("file").asText());
                for (JsonNode dependency : pack.path("dependencies")) paths.add(byPack.get(dependency.asText()).path("file").asText());
                return paths.stream().map(declarations::get).toList();
            });
            TreeMap<String, ArtResourceManifestVerifier.FileSpec> selected = new TreeMap<>();
            closure.forEach(file -> selected.put(file.path(), file));
            if (selected.values().stream().anyMatch(file -> file.size() > MAX_RUNTIME_FILE_BYTES)) invalid();
            if (entry.sceneNodesPath() != null) selected.put(entry.sceneNodesPath(), declarations.get(entry.sceneNodesPath()));
            if (entry.bakedSceneDependenciesPath() != null)
                selected.put(entry.bakedSceneDependenciesPath(), declarations.get(entry.bakedSceneDependenciesPath()));
            ObjectNode root = JSON.createObjectNode().put("schemaVersion", "wx.art-resource.v2")
                    .put("resourceId", id).put("contentFormat", bakedScene ? ArtResourceArtifactSetVerifier.BAKED_SCENE_FORMAT : FORMAT)
                    .put("platform", artifact.platform())
                    .put("appCompatibility", source.path("appCompatibility").asText()).put("artifactHash", artifact.contentHash())
                    .put("unityVersion", source.path("unityVersion").asText());
            var capabilities = root.putArray("requiredCapabilities"); capabilities.add("artifact-entry-v1");
            if (entry.kind().equals("SCENE")) capabilities.add(bakedScene ? "baked-scene-prefab-v1" : "native-scene-v1");
            var target = root.putObject("entry").put("kind", entry.kind()).put("sourceKey", entry.sourceKey())
                    .put("packId", entry.packId()).put("assetName", entry.assetName())
                    .put("packagePath", byPack.get(entry.packId()).path("file").asText())
                    .put("nativeManifestPath", source.path("nativeManifestPath").asText())
                    .put("catalogPath", source.path("catalogPath").asText()).put("packManifestPath", packPath);
            if (entry.sceneNodesPath() != null) target.put("sceneNodesPath", entry.sceneNodesPath());
            if (entry.bakedSceneDependenciesPath() != null) target.put("bakedSceneDependenciesPath", entry.bakedSceneDependenciesPath());
            var files = root.putArray("files");
            for (var file : selected.values()) files.addObject().put("path", file.path()).put("size", Long.toString(file.size())).put("sha256", file.sha256());
            root.put("contentHash", artifacts.canonicalHash(root));
            try {
                byte[] bytes = JSON.writeValueAsBytes(root);
                result.put(entry.sourceKey(), new Created(bytes, verify(bytes, id, ArtResourceManifestVerifier.sha256(bytes), "resource-binding.json", bakedScene)));
            } catch (ServiceException error) { throw error; }
            catch (Exception error) { throw ServiceException.of(INVALID_CLOSURE); }
        }
        return Collections.unmodifiableMap(result);
    }

    /** 当前消费者尚未为多入口附属灯光声明能力，发布前拒绝，旧单模型灯光链路保持可用。 */
    static void requireSupportedEntry(ArtResourceArtifactSetVerifier.Verified artifact, ArtResourceArtifactSetVerifier.Entry entry) {
        if (entry.kind().equals("MODEL") && entry.sourceKey().startsWith("model/") &&
                artifact.entries().containsKey("lighting-manifest/" + entry.sourceKey().substring(6))) invalid();
    }

    /** 固定修订读取时的结构及字节校验；发布阶段另须用 createAll 证明与完整制作产物的关联。 */
    public Verified verify(byte[] bytes, String expectedId, String expectedSha256, String manifestPath) {
        return verify(bytes, expectedId, expectedSha256, manifestPath, false);
    }

    static boolean isSharedFormat(Object format) {
        return FORMAT.equals(format) || ArtResourceArtifactSetVerifier.BAKED_SCENE_FORMAT.equals(format);
    }

    Verified verifyStored(byte[] bytes, String id, String digest, String path, String format) {
        if (!isSharedFormat(format)) invalid();
        return verify(bytes, id, digest, path, ArtResourceArtifactSetVerifier.BAKED_SCENE_FORMAT.equals(format));
    }

    private Verified verify(byte[] bytes, String expectedId, String expectedSha256, String manifestPath, boolean bakedScene) {
        positive(expectedId); ArtResourceManifestVerifier.requirePath(manifestPath);
        if (bytes == null || bytes.length == 0 || bytes.length > ArtResourceManifestVerifier.MAX_MANIFEST_BYTES) invalid();
        String sha = ArtResourceManifestVerifier.sha256(bytes);
        if (!ArtResourceManifestVerifier.digest(expectedSha256) || !sha.equals(expectedSha256)) throw ServiceException.of(CHECKSUM_MISMATCH);
        JsonNode root = parser.parse(bytes); depth(root, 1); fields(root, ROOT);
        String format = bakedScene ? ArtResourceArtifactSetVerifier.BAKED_SCENE_FORMAT : FORMAT;
        if (!text(root, "schemaVersion", 32).equals("wx.art-resource.v2") || !text(root, "contentFormat", 64).equals(format) ||
                !text(root, "resourceId", 19).equals(expectedId)) invalid();
        String platform = text(root, "platform", 32), hash = text(root, "contentHash", 64), artifactHash = text(root, "artifactHash", 64);
        if (!Set.of("WebGL", "StandaloneWindows64").contains(platform) || !ArtResourceManifestVerifier.digest(hash) ||
                !ArtResourceManifestVerifier.digest(artifactHash) || !artifacts.canonicalHash(root).equals(hash)) invalid();
        String compatibility = text(root, "appCompatibility", 128), unityVersion = text(root, "unityVersion", 128);
        JsonNode entry = root.get("entry"); String kind = text(entry, "kind", 20);
        if (bakedScene ? !kind.equals("SCENE") : !Set.of("MODEL", "SCENE").contains(kind)) invalid();
        Set<String> entryFields = new HashSet<>(Set.of("kind", "sourceKey", "packId", "assetName", "packagePath", "nativeManifestPath", "catalogPath", "packManifestPath"));
        if (kind.equals("SCENE")) entryFields.add(bakedScene ? "bakedSceneDependenciesPath" : "sceneNodesPath");
        fields(entry, entryFields);
        List<String> expectedCapabilities = kind.equals("SCENE") ?
                List.of("artifact-entry-v1", bakedScene ? "baked-scene-prefab-v1" : "native-scene-v1") : List.of("artifact-entry-v1");
        JsonNode caps = root.get("requiredCapabilities");
        if (!caps.isArray() || caps.size() != expectedCapabilities.size()) invalid();
        for (int i = 0; i < caps.size(); i++) if (!caps.get(i).isTextual() || !caps.get(i).asText().equals(expectedCapabilities.get(i))) invalid();
        String assetName = text(entry, "assetName", kind.equals("SCENE") ? 150 : 512);
        if (!assetName.startsWith("Assets/") || assetName.contains("\\") || Arrays.stream(assetName.split("/", -1)).anyMatch(part -> part.isEmpty() || part.equals(".") || part.equals("..")) ||
                kind.equals("SCENE") && !assetName.endsWith(bakedScene ? "/baked-scene.asset" : ".unity")) invalid();
        if (bakedScene && !text(entry, "bakedSceneDependenciesPath", 512).equals(ArtResourceArtifactSetVerifier.BAKED_SCENE_DEPENDENCIES)) invalid();
        Map<String, String> checkedEntry = new TreeMap<>();
        entryFields.forEach(key -> {
            String value = text(entry, key, key.equals("assetName") ? 512 : 512);
            if (key.endsWith("Path") || key.equals("sourceKey") || key.equals("packId")) ArtResourceManifestVerifier.requirePath(value);
            checkedEntry.put(key, value);
        });
        JsonNode files = root.get("files");
        if (!files.isArray() || files.isEmpty() || files.size() > 4096) invalid();
        Map<String, ArtResourceManifestVerifier.FileSpec> checked = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        List<ArtResourceManifestVerifier.FileSpec> result = new ArrayList<>(); String previous = null; long total = 0;
        for (JsonNode file : files) {
            fields(file, Set.of("path", "size", "sha256"));
            String path = text(file, "path", 512), size = text(file, "size", 10), digest = text(file, "sha256", 64);
            ArtResourceManifestVerifier.requirePath(path);
            if (!size.matches("[1-9][0-9]{0,9}") || !ArtResourceManifestVerifier.digest(digest)) invalid();
            long count = Long.parseLong(size);
            if (count > (platform.equals("WebGL") ? 64L * 1024 * 1024 : 2L * 1024 * 1024 * 1024) ||
                    manifestPath.equalsIgnoreCase(path) || previous != null && previous.compareTo(path) >= 0) invalid();
            var spec = new ArtResourceManifestVerifier.FileSpec(path, count, digest);
            if (checked.putIfAbsent(path, spec) != null) invalid();
            result.add(spec); previous = path; total += count;
        }
        if (total > 4L * 1024 * 1024 * 1024) invalid();
        for (String path : checked.keySet()) for (int slash = path.indexOf('/'); slash >= 0; slash = path.indexOf('/', slash + 1))
            if (checked.containsKey(path.substring(0, slash))) invalid();
        Set<String> paths = new HashSet<>();
        for (var field : checkedEntry.entrySet()) if (field.getKey().endsWith("Path")) {
            var spec = checked.get(field.getValue());
            if (spec == null || !spec.path().equals(field.getValue()) || !paths.add(field.getValue()) ||
                    !field.getKey().equals("packagePath") && spec.size() > ArtResourceManifestVerifier.MAX_MANIFEST_BYTES) invalid();
        }
        return new Verified(expectedId, sha, hash, artifactHash, platform, compatibility, unityVersion, kind, checkedEntry, result);
    }
    private static void positive(String value) {
        try { if (value == null || !value.matches("[1-9][0-9]{0,18}") || Long.parseLong(value) < 1) invalid(); }
        catch (NumberFormatException error) { invalid(); }
    }
    private static void fields(JsonNode node, Set<String> fields) {
        if (node == null || !node.isObject() || node.size() != fields.size()) invalid();
        for (String key : fields) if (!node.has(key)) invalid();
    }
    private static String text(JsonNode node, String field, int maximum) {
        JsonNode value = node == null ? null : node.get(field);
        if (value == null || !value.isTextual() || value.asText().isBlank() || value.asText().length() > maximum || value.asText().chars().anyMatch(Character::isISOControl)) invalid();
        String result = value.asText();
        for (int i = 0; i < result.length(); i++) {
            char c = result.charAt(i);
            if (Character.isHighSurrogate(c)) { if (++i >= result.length() || !Character.isLowSurrogate(result.charAt(i))) invalid(); }
            else if (Character.isLowSurrogate(c)) invalid();
        }
        return result;
    }
    private static void depth(JsonNode node, int level) {
        if (node == null || !node.isContainerNode()) return;
        if (level > 32) invalid(); for (JsonNode child : node) depth(child, level + 1);
    }
    private static void invalid() { throw ServiceException.of(INVALID_CLOSURE); }
}
