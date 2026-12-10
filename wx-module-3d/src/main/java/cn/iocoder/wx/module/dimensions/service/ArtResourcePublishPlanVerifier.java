package cn.iocoder.wx.module.dimensions.service;

import cn.iocoder.wx.framework.common.exception.ServiceException;
import cn.iocoder.wx.module.dimensions.exception.ArtResourceErrorCode;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.*;

import static cn.iocoder.wx.module.dimensions.exception.ArtResourceErrorCode.*;

/**
 * 多资源发布的纯计划校验：只接收已校验产物和服务端可信快照，不鉴权、不分配 ID、不提交数据库。
 * BAR-03 在准备及组提交时都须在当前授权下重新取得快照，不能把此结果当成永久授权。
 */
public final class ArtResourcePublishPlanVerifier {
    private static final int MAX_BYTES = 4 * 1024 * 1024;
    private static final int MAX_BINDINGS = 4096;
    private static final Set<String> ROOT = Set.of("schemaVersion", "operationId", "resourceScope",
            "sourceNamespace", "artifactHash", "groups", "planHash");
    private static final String UUID_PATTERN = "[0-9a-f]{8}-[0-9a-f]{4}-[1-5][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}";
    private final ArtResourceManifestVerifier parser = new ArtResourceManifestVerifier();
    private final ArtResourceArtifactSetVerifier canonical = new ArtResourceArtifactSetVerifier();
    private static final ObjectMapper JSON = new ObjectMapper();

    /** 授权域只能由接入层通过真实认证、归属和下载策略确定，不从请求 JSON 反序列化。 */
    public record Domain(String scope, String owner, String policyKey) {}

    /** 当前来源映射的内容和目录事实；删除保留墓碑，避免来源键被当作新资源重建。 */
    public record Current(Domain domain, String resourceId, long revision, String kind, String artifactHash,
                          String packId, String assetName, String resourceName, String category, boolean deleted) {}

    /** 必须包含该域、该命名空间的完整映射，不能只查询本次选中的模型。 */
    public record Snapshot(Domain domain, String sourceNamespace, Map<String, Current> current,
                           Map<String, Set<String>> enabledCategories) {
        public Snapshot {
            current = Map.copyOf(current);
            Map<String, Set<String>> categories = new HashMap<>();
            enabledCategories.forEach((kind, values) -> categories.put(kind, Set.copyOf(values)));
            enabledCategories = Map.copyOf(categories);
        }
    }

    public record Metadata(String resourceName, String category) {}
    public record Binding(String sourceKey, String action, String resourceId, Long expectedRevision, String expectedMetadataHash,
                          ArtResourceArtifactSetVerifier.Entry entry, Metadata metadata,
                          boolean contentChanged, boolean metadataChanged) {}
    public record Group(String groupId, List<Binding> bindings, boolean retainsOldContent) {
        public Group { bindings = List.copyOf(bindings); }
    }
    public record Verified(String operationId, String planHash, String artifactHash, Domain domain,
                           String sourceNamespace, List<Group> groups, int bindingCount) {
        public Verified { groups = List.copyOf(groups); }
    }
    private record OldPack(String artifactHash, String packId) {
        // 与原生包图的比较器一致，大小写别名不能拆开同一物理包的影响范围。
        private OldPack { packId = packId.toLowerCase(Locale.ROOT); }
    }

    public Verified verify(byte[] bytes, ArtResourceArtifactSetVerifier.Verified artifact, Snapshot snapshot) {
        if (bytes == null || bytes.length == 0 || bytes.length > MAX_BYTES || artifact == null || snapshot == null) invalid();
        JsonNode root = parser.parse(bytes);
        depth(root, 1);
        fields(root, ROOT);
        if (!"wx.art-publish-plan.v1".equals(text(root, "schemaVersion", 32))) invalid();
        String operation = uuid(text(root, "operationId", 36));
        String space = text(root, "sourceNamespace", 128);
        path(space);
        if (!space.equals(artifact.sourceNamespace()) || !space.equals(snapshot.sourceNamespace())) invalid();
        Domain domain = snapshot.domain();
        validateDomain(domain);
        if (!text(root, "resourceScope", 20).equals(domain.scope())) fail(NOT_VISIBLE);
        String artifactHash = digest(text(root, "artifactHash", 64));
        String planHash = digest(text(root, "planHash", 64));
        if (!artifactHash.equals(artifact.contentHash()) || !planHash.equals(planHash(root))) fail(CHECKSUM_MISMATCH);

        // 一次索引旧包及其映射，后续按包检查同组确认，不按每个模型反复扫描全部映射。
        Map<OldPack, List<String>> oldPackages = new HashMap<>();
        Map<String, String> currentMetadataHashes = new HashMap<>();
        Set<String> mappedResources = new HashSet<>();
        if (snapshot.current().size() > 65536) invalid();
        snapshot.current().forEach((key, value) -> {
            path(key);
            if (value == null || !domain.equals(value.domain())) fail(NOT_VISIBLE);
            positive(value.resourceId());
            if (!mappedResources.add(value.resourceId()) || value.revision() < 1) invalid();
            digest(value.artifactHash()); path(value.packId());
            if (!Set.of("MODEL", "SCENE").contains(value.kind())) invalid();
            currentMetadataHashes.put(key, metadataHash(value.resourceName(), value.category()));
            if (!value.deleted()) oldPackages.computeIfAbsent(new OldPack(value.artifactHash(), value.packId()),
                    ignored -> new ArrayList<>()).add(key);
        });

        JsonNode rows = array(root, "groups", 256);
        List<Group> groups = new ArrayList<>();
        Map<String, String> selectedGroups = new HashMap<>();
        Map<String, String> newPackageGroups = new HashMap<>();
        Map<OldPack, String> replacedOldPackages = new HashMap<>();
        Set<String> resourceIds = new HashSet<>();
        String previousGroup = null;
        int count = 0;
        for (JsonNode row : rows) {
            fields(row, Set.of("groupId", "bindings"));
            String groupId = uuid(text(row, "groupId", 36));
            if (previousGroup != null && previousGroup.compareTo(groupId) >= 0) invalid();
            previousGroup = groupId;
            List<Binding> bindings = new ArrayList<>();
            String previousSource = null;
            boolean retained = false;
            for (JsonNode binding : array(row, "bindings", MAX_BINDINGS)) {
                if (++count > MAX_BINDINGS) invalid();
                String source = text(binding, "sourceKey", 512);
                path(source);
                if (previousSource != null && previousSource.compareTo(source) >= 0 ||
                        selectedGroups.putIfAbsent(source, groupId) != null) invalid();
                previousSource = source;
                String action = text(binding, "action", 16);
                boolean create = "CREATE".equals(action), keep = "KEEP".equals(action);
                if (!create && !keep && !"REPLACE".equals(action)) invalid();
                fields(binding, create ? Set.of("action", "sourceKey", "metadata") : keep ?
                        Set.of("action", "sourceKey", "resourceId", "expectedRevision", "expectedMetadataHash") :
                        Set.of("action", "sourceKey", "resourceId", "expectedRevision", "expectedMetadataHash", "metadata"));
                Current current = snapshot.current().get(source);
                ArtResourceArtifactSetVerifier.Entry entry = artifact.entries().get(source);
                if (!keep && (entry == null || !Set.of("MODEL", "SCENE").contains(entry.kind()))) invalid();
                String id = null, expectedMetadata = null;
                Long revision = null;
                if (create) {
                    if (current != null) fail(REVISION_CONFLICT);
                } else {
                    id = text(binding, "resourceId", 19); positive(id);
                    revision = positive(text(binding, "expectedRevision", 19));
                    expectedMetadata = digest(text(binding, "expectedMetadataHash", 64));
                    if (current == null || !id.equals(current.resourceId())) fail(NOT_VISIBLE);
                    if (current.deleted()) fail(RESOURCE_DELETED);
                    if (revision != current.revision() || !expectedMetadata.equals(currentMetadataHashes.get(source)))
                        fail(REVISION_CONFLICT);
                    if (!resourceIds.add(id)) invalid();
                    if (!keep && !entry.kind().equals(current.kind())) invalid();
                }
                Metadata metadata = keep ? null : metadata(binding.get("metadata"));
                if (!keep && !snapshot.enabledCategories().getOrDefault(entry.kind(), Set.of()).contains(metadata.category())) invalid();
                boolean changed = !keep && (create || !artifactHash.equals(current.artifactHash()) ||
                        !entry.packId().equals(current.packId()) || !entry.assetName().equals(current.assetName()));
                boolean metadataChanged = !keep && (create || !metadata.resourceName().equals(current.resourceName()) ||
                        !metadata.category().equals(current.category()));
                if (changed && !create && current.revision() == Long.MAX_VALUE) fail(REVISION_CONFLICT);
                if (!keep) {
                    sameGroup(newPackageGroups, entry.packId().toLowerCase(Locale.ROOT), groupId);
                    if (!create) sameGroup(replacedOldPackages, new OldPack(current.artifactHash(), current.packId()), groupId);
                }
                retained |= keep;
                bindings.add(new Binding(source, action, id, revision, expectedMetadata, keep ? null : entry, metadata, changed, metadataChanged));
            }
            groups.add(new Group(groupId, bindings, retained));
        }
        // 被替换旧包的所有活动映射必须同组显式确认，包括新产物已删除或移走的入口。
        replacedOldPackages.forEach((pack, group) -> {
            for (String sibling : oldPackages.get(pack)) if (!group.equals(selectedGroups.get(sibling))) invalid();
        });
        return new Verified(operation, planHash, artifactHash, domain, space, groups, count);
    }

    /** 计划摘要包括目录修改和预期修订，但不包含自身摘要；规范序列化复用产物合同。 */
    public String planHash(JsonNode root) {
        if (root == null || !root.isObject()) { invalid(); }
        depth(root, 1);
        ObjectNode copy = ((ObjectNode) root).deepCopy();
        copy.remove("planHash");
        return canonical.canonicalHash(copy);
    }

    /** 仅覆盖本版会写的目录字段；加入其它可写字段时必须升级并发合同。 */
    public String metadataHash(String name, String category) {
        ObjectNode value = JSON.createObjectNode().put("resourceName", name).put("category", category);
        metadata(value);
        return canonical.canonicalHash(value);
    }

    private static Metadata metadata(JsonNode value) {
        fields(value, Set.of("resourceName", "category"));
        String name = text(value, "resourceName", 150), category = text(value, "category", 128);
        if (!category.matches("[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}")) invalid();
        return new Metadata(name, category);
    }
    private static void validateDomain(Domain domain) {
        if (domain == null || domain.policyKey() == null || domain.policyKey().isBlank() || domain.policyKey().length() > 256) invalid();
        if ("GLOBAL_SYSTEM".equals(domain.scope())) {
            if (!"0".equals(domain.owner())) invalid();
        } else if ("TENANT_SHARED".equals(domain.scope())) positive(domain.owner());
        else invalid();
    }
    private static <T> void sameGroup(Map<T, String> index, T key, String group) {
        String previous = index.putIfAbsent(key, group);
        if (previous != null && !previous.equals(group)) invalid();
    }
    private static void fields(JsonNode value, Set<String> names) {
        if (value == null || !value.isObject() || value.size() != names.size()) invalid();
        for (String name : names) if (!value.has(name)) invalid();
    }
    private static JsonNode array(JsonNode root, String key, int maximum) {
        JsonNode value = root.get(key);
        if (value == null || !value.isArray() || value.isEmpty() || value.size() > maximum) invalid();
        return value;
    }
    private static String text(JsonNode root, String key, int maximum) {
        JsonNode value = root == null ? null : root.get(key);
        if (value == null || !value.isTextual()) invalid();
        String result = value.asText();
        if (result.isBlank() || result.length() > maximum || result.chars().anyMatch(Character::isISOControl)) invalid();
        for (int i = 0; i < result.length(); i++) {
            char c = result.charAt(i);
            if (Character.isHighSurrogate(c)) {
                if (++i >= result.length() || !Character.isLowSurrogate(result.charAt(i))) invalid();
            } else if (Character.isLowSurrogate(c)) invalid();
        }
        return result;
    }
    private static long positive(String value) {
        if (value == null || !value.matches("[1-9][0-9]{0,18}")) invalid();
        try { return Long.parseLong(value); }
        catch (NumberFormatException error) { invalid(); return 0; }
    }
    private static void path(String value) { ArtResourceManifestVerifier.requirePath(value); }
    private static String uuid(String value) { if (!value.matches(UUID_PATTERN)) invalid(); return value; }
    private static String digest(String value) { if (!ArtResourceManifestVerifier.digest(value)) invalid(); return value; }
    private static void depth(JsonNode node, int level) {
        if (!node.isContainerNode()) return;
        if (level > 32) invalid();
        for (JsonNode child : node) depth(child, level + 1);
    }
    private static void invalid() { fail(INVALID_CLOSURE); }
    private static void fail(ArtResourceErrorCode code) { throw ServiceException.of(code); }
}
