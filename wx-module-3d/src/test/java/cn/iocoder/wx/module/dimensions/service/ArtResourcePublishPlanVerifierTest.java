package cn.iocoder.wx.module.dimensions.service;

import cn.iocoder.wx.framework.common.exception.ServiceException;
import cn.iocoder.wx.module.dimensions.exception.ArtResourceErrorCode;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

/** 计划校验覆盖来源身份、目录并发和同包影响；不以纯函数替代数据库原子提交与鉴权。 */
class ArtResourcePublishPlanVerifierTest {
    private final ObjectMapper json = new ObjectMapper();
    private final ArtResourcePublishPlanVerifier verifier = new ArtResourcePublishPlanVerifier();
    private final ArtResourcePublishPlanVerifier.Domain domain =
            new ArtResourcePublishPlanVerifier.Domain("TENANT_SHARED", "42", "tenant-42-policy-v1");
    private final Map<String, ArtResourcePublishPlanVerifier.Current> current = new LinkedHashMap<>();
    private ArtResourceArtifactSetVerifier.Verified artifact;
    private ObjectNode plan;
    private static final String GROUP = "00000000-0000-4000-8000-000000000001";
    private static final String GROUP2 = "00000000-0000-4000-8000-000000000002";

    @BeforeEach void load() throws Exception {
        Path directory = ArtContractFixtures.repositoryFile("contracts/art01/artifact-set-fixtures/models");
        artifact = new ArtResourceArtifactSetVerifier().verify(Files.readAllBytes(directory.resolve("artifact-set.json")),
                (path, max) -> {
                    try { return Files.readAllBytes(directory.resolve(path)); }
                    catch (Exception ex) { throw new IllegalStateException(ex); }
                });
        plan = json.createObjectNode().put("schemaVersion", "wx.art-publish-plan.v1")
                .put("operationId", "10000000-0000-4000-8000-000000000001")
                .put("resourceScope", "TENANT_SHARED").put("sourceNamespace", artifact.sourceNamespace())
                .put("artifactHash", artifact.contentHash());
        plan.putArray("groups").addObject().put("groupId", GROUP).putArray("bindings");
        create("model/0-0"); create("model/0-1"); create("model/1-0");
    }

    private ArrayNode bindings() { return (ArrayNode) plan.path("groups").get(0).path("bindings"); }
    private ObjectNode create(String source) {
        ObjectNode row = bindings().addObject().put("action", "CREATE").put("sourceKey", source);
        row.putObject("metadata").put("resourceName", "水泵甲").put("category", "equipment");
        return row;
    }
    private void existing(String source, String id, String oldPack) {
        var entry = artifact.entries().get(source);
        current.put(source, new ArtResourcePublishPlanVerifier.Current(domain, id, 5, entry.kind(),
                "a".repeat(64), oldPack, entry.assetName(), "旧水泵", "equipment", false));
    }
    private void replace(int index) {
        ObjectNode row = (ObjectNode) bindings().get(index);
        var value = current.get(row.path("sourceKey").asText());
        row.put("action", "REPLACE").put("resourceId", value.resourceId()).put("expectedRevision", "5")
                .put("expectedMetadataHash", verifier.metadataHash(value.resourceName(), value.category()));
    }
    private void keep(int index) {
        replace(index); ObjectNode row = (ObjectNode) bindings().get(index);
        row.put("action", "KEEP"); row.remove("metadata");
    }
    private ArtResourcePublishPlanVerifier.Verified verify() throws Exception {
        plan.put("planHash", verifier.planHash(plan));
        return verifier.verify(json.writeValueAsBytes(plan), artifact,
                new ArtResourcePublishPlanVerifier.Snapshot(domain, artifact.sourceNamespace(), current,
                        Map.of("MODEL", Set.of("equipment"), "SCENE", Set.of("equipment"))));
    }
    private void rejected(Consumer<ObjectNode> change, ArtResourceErrorCode code) throws Exception {
        change.accept(plan);
        ServiceException error = assertThrows(ServiceException.class, this::verify);
        assertEquals(code.getCode(), error.getCode());
    }

    @Test void threeCreatesShareOneVerifiedArtifact() throws Exception {
        var checked = verify(); assertEquals(3, checked.bindingCount()); assertEquals(1, checked.groups().size());
        assertTrue(checked.groups().get(0).bindings().stream().allMatch(b -> b.resourceId() == null));
        assertThrows(UnsupportedOperationException.class, () -> checked.groups().clear());
        assertThrows(UnsupportedOperationException.class, () -> checked.groups().get(0).bindings().clear());
    }
    @Test void scopeCannotBeChosenOutsideTrustedDomain() throws Exception {
        rejected(p -> p.put("resourceScope", "GLOBAL_SYSTEM"), ArtResourceErrorCode.NOT_VISIBLE);
    }
    @Test void clientTenantFieldRejected() throws Exception { rejected(p -> p.put("tenantId", "43"), ArtResourceErrorCode.INVALID_CLOSURE); }
    @Test void businessSceneFieldRejected() throws Exception { rejected(p -> p.put("businessSceneId", "3"), ArtResourceErrorCode.INVALID_CLOSURE); }
    @Test void artifactHashMustMatch() throws Exception { rejected(p -> p.put("artifactHash", "b".repeat(64)), ArtResourceErrorCode.CHECKSUM_MISMATCH); }
    @Test void sourceNamespaceMustMatch() throws Exception { rejected(p -> p.put("sourceNamespace", "other/source"), ArtResourceErrorCode.INVALID_CLOSURE); }
    @Test void unknownSourceCannotCreate() throws Exception { rejected(p -> ((ObjectNode) bindings().get(2)).put("sourceKey", "z/missing"), ArtResourceErrorCode.INVALID_CLOSURE); }
    @Test void mappedSourceCannotBeCreatedAgain() throws Exception {
        existing("model/0-0", "100", "old/a"); rejected(p -> {}, ArtResourceErrorCode.REVISION_CONFLICT);
    }
    @Test void createCannotChooseResourceId() throws Exception {
        rejected(p -> ((ObjectNode) bindings().get(0)).put("resourceId", "100"), ArtResourceErrorCode.INVALID_CLOSURE);
    }
    @Test void duplicateSourceAcrossGroupsRejected() throws Exception {
        rejected(p -> p.withArray("groups").addObject().put("groupId", GROUP2).putArray("bindings").add(bindings().get(0).deepCopy()), ArtResourceErrorCode.INVALID_CLOSURE);
    }
    @Test void groupOrderMustBeCanonical() throws Exception {
        rejected(p -> p.withArray("groups").insert(0, p.path("groups").get(0).deepCopy()), ArtResourceErrorCode.INVALID_CLOSURE);
    }
    @Test void sameNewEntryPackCannotSplitGroups() throws Exception {
        JsonNode moved = bindings().remove(1);
        plan.withArray("groups").addObject().put("groupId", GROUP2).putArray("bindings").add(moved);
        assertEquals(ArtResourceErrorCode.INVALID_CLOSURE.getCode(), assertThrows(ServiceException.class, this::verify).getCode());
    }
    @Test void differentEntryPacksMayCommitIndependently() throws Exception {
        JsonNode moved = bindings().remove(2);
        plan.withArray("groups").addObject().put("groupId", GROUP2).putArray("bindings").add(moved);
        assertEquals(2, verify().groups().size());
    }
    @Test void changedMetadataDoesNotChangeArtifactIdentity() throws Exception {
        String before = verify().planHash(); ((ObjectNode) bindings().get(0).path("metadata")).put("resourceName", "改名");
        var after = verify(); assertNotEquals(before, after.planHash()); assertEquals(artifact.contentHash(), after.artifactHash());
    }
    @Test void disabledCategoryRejected() throws Exception {
        rejected(p -> ((ObjectNode) bindings().get(0).path("metadata")).put("category", "disabled"), ArtResourceErrorCode.INVALID_CLOSURE);
    }
    @Test void staleRevisionRejectsWholePlan() throws Exception {
        existing("model/0-0", "100", "old/a"); replace(0);
        rejected(p -> ((ObjectNode) bindings().get(0)).put("expectedRevision", "4"), ArtResourceErrorCode.REVISION_CONFLICT);
    }
    @Test void staleDirectoryRejectsWholePlan() throws Exception {
        existing("model/0-0", "100", "old/a"); replace(0);
        rejected(p -> ((ObjectNode) bindings().get(0)).put("expectedMetadataHash", "c".repeat(64)), ArtResourceErrorCode.REVISION_CONFLICT);
    }
    @Test void sourceMappingCannotBeStolenByAnotherId() throws Exception {
        existing("model/0-0", "100", "old/a"); replace(0);
        rejected(p -> ((ObjectNode) bindings().get(0)).put("resourceId", "101"), ArtResourceErrorCode.NOT_VISIBLE);
    }
    @Test void missingOldSiblingRequiresExplicitAcknowledgement() throws Exception {
        existing("model/0-0", "100", "old/a"); existing("model/0-1", "101", "old/a");
        replace(0); bindings().remove(1);
        rejected(p -> {}, ArtResourceErrorCode.INVALID_CLOSURE);
    }
    @Test void keepOldSiblingIsExplicitAndRetainsOldContent() throws Exception {
        existing("model/0-0", "100", "old/a"); existing("model/0-1", "101", "old/a");
        replace(0); keep(1);
        assertTrue(verify().groups().get(0).retainsOldContent());
    }
    @Test void sourceRemovedFromNewArtifactCanBeKept() throws Exception {
        existing("model/0-0", "100", "old/a"); existing("model/0-1", "101", "old/a");
        current.put("model/removed", current.remove("model/0-1"));
        replace(0); ((ObjectNode) bindings().get(1)).put("sourceKey", "model/removed");
        // 排序后确认缺失入口只允许 KEEP，不会隐式删除旧资源。
        JsonNode old = bindings().remove(1); bindings().add(old); keep(2);
        assertTrue(verify().groups().get(0).retainsOldContent());
    }
    @Test void deletedSourceCannotBeRecreated() throws Exception {
        var entry = artifact.entries().get("model/0-0");
        current.put("model/0-0", new ArtResourcePublishPlanVerifier.Current(domain, "100", 5, "MODEL", "a".repeat(64),
                entry.packId(), entry.assetName(), "旧名", "equipment", true));
        rejected(p -> {}, ArtResourceErrorCode.REVISION_CONFLICT);
    }
    @Test void numericIdsRejected() throws Exception {
        existing("model/0-0", "100", "old/a"); replace(0);
        rejected(p -> ((ObjectNode) bindings().get(0)).put("resourceId", 100), ArtResourceErrorCode.INVALID_CLOSURE);
    }
    @Test void overflowRevisionRejected() throws Exception {
        existing("model/0-0", "100", "old/a"); replace(0);
        rejected(p -> ((ObjectNode) bindings().get(0)).put("expectedRevision", "9223372036854775808"), ArtResourceErrorCode.INVALID_CLOSURE);
    }
    @Test void invalidUuidRejected() throws Exception { rejected(p -> p.put("operationId", "not-an-id"), ArtResourceErrorCode.INVALID_CLOSURE); }
    @Test void duplicateJsonPropertiesRejected() throws Exception {
        verify(); String raw = json.writeValueAsString(plan).replace("\"resourceScope\":", "\"resourceScope\":\"TENANT_SHARED\",\"resourceScope\":");
        assertThrows(ServiceException.class, () -> verifier.verify(raw.getBytes(StandardCharsets.UTF_8), artifact,
                new ArtResourcePublishPlanVerifier.Snapshot(domain, artifact.sourceNamespace(), current, Map.of())));
    }
    @Test void tamperedPlanHashRejected() throws Exception {
        verify(); plan.put("planHash", "0".repeat(64));
        var snapshot = new ArtResourcePublishPlanVerifier.Snapshot(domain, artifact.sourceNamespace(), current, Map.of());
        assertEquals(ArtResourceErrorCode.CHECKSUM_MISMATCH.getCode(), assertThrows(ServiceException.class,
                () -> verifier.verify(json.writeValueAsBytes(plan), artifact, snapshot)).getCode());
    }

    @Test void frozenCrossLanguageFixturesPass() throws Exception {
        Path fixtures = ArtContractFixtures.repositoryFile("contracts/art01/publish-plan-fixtures");
        var snapshot = new ArtResourcePublishPlanVerifier.Snapshot(domain, artifact.sourceNamespace(), current,
                Map.of("MODEL", Set.of("equipment")));
        byte[] bytes = Files.readAllBytes(fixtures.resolve("create-models.json"));
        assertEquals(json.readTree(bytes).path("planHash").asText(), verifier.verify(bytes, artifact, snapshot).planHash());
        existing("model/0-0", "100", "old/a"); existing("model/0-1", "101", "old/a");
        snapshot = new ArtResourcePublishPlanVerifier.Snapshot(domain, artifact.sourceNamespace(), current,
                Map.of("MODEL", Set.of("equipment")));
        bytes = Files.readAllBytes(fixtures.resolve("replace-and-keep.json"));
        assertTrue(verifier.verify(bytes, artifact, snapshot).groups().get(0).retainsOldContent());
        JsonNode metadata = json.readTree(Files.readAllBytes(fixtures.resolve("metadata-hash.json")));
        assertEquals(metadata.path("metadataHash").asText(), verifier.metadataHash(
                metadata.path("metadata").path("resourceName").asText(), metadata.path("metadata").path("category").asText()));
    }
    @Test void metadataOnlyChangeDoesNotMarkContentChanged() throws Exception {
        var entry = artifact.entries().get("model/0-0");
        current.put("model/0-0", new ArtResourcePublishPlanVerifier.Current(domain, "100", 5, "MODEL", artifact.contentHash(),
                entry.packId(), entry.assetName(), "旧水泵", "equipment", false));
        replace(0);
        var binding = verify().groups().get(0).bindings().get(0);
        assertFalse(binding.contentChanged()); assertTrue(binding.metadataChanged());
    }
    @Test void crossDomainSnapshotRejected() throws Exception {
        var entry = artifact.entries().get("model/0-0");
        var other = new ArtResourcePublishPlanVerifier.Domain("TENANT_SHARED", "43", "other");
        current.put("model/0-0", new ArtResourcePublishPlanVerifier.Current(other, "100", 5, "MODEL", "a".repeat(64),
                entry.packId(), entry.assetName(), "旧水泵", "equipment", false));
        rejected(p -> {}, ArtResourceErrorCode.NOT_VISIBLE);
    }
    @Test void duplicateResourceMappingRejected() throws Exception {
        existing("model/0-0", "100", "old/a"); existing("model/0-1", "100", "old/a");
        rejected(p -> {}, ArtResourceErrorCode.INVALID_CLOSURE);
    }
    @Test void keepDoesNotEditMetadataOrRequireEnabledOldCategory() throws Exception {
        existing("model/0-0", "100", "old/a"); keep(0); bindings().remove(2); bindings().remove(1);
        plan.put("planHash", verifier.planHash(plan));
        var snapshot = new ArtResourcePublishPlanVerifier.Snapshot(domain, artifact.sourceNamespace(), current, Map.of());
        var checked = verifier.verify(json.writeValueAsBytes(plan), artifact, snapshot);
        assertNull(checked.groups().get(0).bindings().get(0).metadata());
    }
    @Test void oldSiblingInAnotherGroupRejected() throws Exception {
        existing("model/0-0", "100", "old/a"); existing("model/0-1", "101", "old/a"); replace(0); keep(1);
        JsonNode sibling = bindings().remove(1);
        plan.withArray("groups").addObject().put("groupId", GROUP2).putArray("bindings").add(sibling);
        rejected(p -> {}, ArtResourceErrorCode.INVALID_CLOSURE);
    }
    @Test void invalidNameAndBlankNameRejected() throws Exception {
        rejected(p -> ((ObjectNode) bindings().get(0).path("metadata")).put("resourceName", "\n"), ArtResourceErrorCode.INVALID_CLOSURE);
    }
    @Test void controlCharacterInNameRejected() throws Exception {
        rejected(p -> ((ObjectNode) bindings().get(0).path("metadata")).put("resourceName", "泵\u0000"), ArtResourceErrorCode.INVALID_CLOSURE);
    }
    @Test void unknownBindingActionRejected() throws Exception {
        rejected(p -> ((ObjectNode) bindings().get(0)).put("action", "DELETE"), ArtResourceErrorCode.INVALID_CLOSURE);
    }
    @Test void bindingOrderMustBeCanonical() throws Exception {
        rejected(p -> { JsonNode first = bindings().remove(0); bindings().add(first); }, ArtResourceErrorCode.INVALID_CLOSURE);
    }
    @Test void sourceTypeCannotChangeInPlace() throws Exception {
        var entry = artifact.entries().get("model/0-0");
        current.put("model/0-0", new ArtResourcePublishPlanVerifier.Current(domain, "100", 5, "SCENE", "a".repeat(64),
                entry.packId(), "Assets/Old.unity", "旧水泵", "equipment", false));
        replace(0); rejected(p -> {}, ArtResourceErrorCode.INVALID_CLOSURE);
    }
    @Test void sceneCandidateCanCreateAsIndependentResource() throws Exception {
        Path directory = ArtContractFixtures.repositoryFile("contracts/art01/artifact-set-fixtures/scene");
        artifact = new ArtResourceArtifactSetVerifier().verify(Files.readAllBytes(directory.resolve("artifact-set.json")),
                (path, max) -> { try { return Files.readAllBytes(directory.resolve(path)); } catch (Exception ex) { throw new IllegalStateException(ex); } });
        plan.put("sourceNamespace", artifact.sourceNamespace()).put("artifactHash", artifact.contentHash());
        bindings().removeAll(); create("scene/apartment");
        assertEquals("SCENE", verify().groups().get(0).bindings().get(0).entry().kind());
    }
    @Test void requestByteBudgetEnforced() {
        assertThrows(ServiceException.class, () -> verifier.verify(new byte[4 * 1024 * 1024 + 1], artifact,
                new ArtResourcePublishPlanVerifier.Snapshot(domain, artifact.sourceNamespace(), current, Map.of())));
    }
    @Test void whitespaceBodyReturnsContractError() {
        assertThrows(ServiceException.class, () -> verifier.verify("   ".getBytes(StandardCharsets.UTF_8), artifact,
                new ArtResourcePublishPlanVerifier.Snapshot(domain, artifact.sourceNamespace(), current, Map.of())));
    }
    @Test void maximumContentRevisionCannotOverflow() throws Exception {
        var entry = artifact.entries().get("model/0-0");
        current.put("model/0-0", new ArtResourcePublishPlanVerifier.Current(domain, "100", Long.MAX_VALUE, "MODEL", "a".repeat(64),
                entry.packId(), entry.assetName(), "旧水泵", "equipment", false));
        replace(0); ((ObjectNode) bindings().get(0)).put("expectedRevision", Long.toString(Long.MAX_VALUE));
        rejected(p -> {}, ArtResourceErrorCode.REVISION_CONFLICT);
    }
    @Test void trustedGlobalDomainNeedsNoClientTenantField() throws Exception {
        plan.put("resourceScope", "GLOBAL_SYSTEM"); plan.put("planHash", verifier.planHash(plan));
        var global = new ArtResourcePublishPlanVerifier.Domain("GLOBAL_SYSTEM", "0", "global-policy-v1");
        var snapshot = new ArtResourcePublishPlanVerifier.Snapshot(global, artifact.sourceNamespace(), Map.of(),
                Map.of("MODEL", Set.of("equipment")));
        assertEquals(global, verifier.verify(json.writeValueAsBytes(plan), artifact, snapshot).domain());
    }
    @Test void sameTenantDifferentDownloadPolicyCannotShareSnapshot() throws Exception {
        var entry = artifact.entries().get("model/0-0");
        var otherPolicy = new ArtResourcePublishPlanVerifier.Domain("TENANT_SHARED", "42", "restricted-policy-v2");
        current.put("model/0-0", new ArtResourcePublishPlanVerifier.Current(otherPolicy, "100", 5, "MODEL", "a".repeat(64),
                entry.packId(), entry.assetName(), "旧水泵", "equipment", false));
        rejected(p -> {}, ArtResourceErrorCode.NOT_VISIBLE);
    }
    @Test void actualUnityArtifactBuildsThreeEntryPlanWithoutPlatformRewrite() throws Exception {
        String source = System.getProperty("bar.artifact.root");
        org.junit.jupiter.api.Assumptions.assumeTrue(source != null, "需要真实产物快照参数");
        Path directory = Path.of(source);
        artifact = new ArtResourceArtifactSetVerifier().verify(Files.readAllBytes(directory.resolve("artifact-set.json")),
                (path, max) -> { try { return Files.readAllBytes(directory.resolve(path)); } catch (Exception ex) { throw new IllegalStateException(ex); } });
        assertEquals("StandaloneWindows64", artifact.platform());
        plan.put("sourceNamespace", artifact.sourceNamespace()).put("artifactHash", artifact.contentHash());
        bindings().removeAll(); artifact.entries().keySet().stream().sorted().forEach(this::create);
        assertEquals(3, verify().bindingCount()); assertTrue(current.isEmpty());
    }
    @Test void samePhysicalPackDifferentCaseStillCannotSplitGroups() throws Exception {
        // 原生包校验沿用不区分大小写的包 ID 关联；计划必须使用同样的物理身份规则。
        var entries = new LinkedHashMap<>(artifact.entries());
        var entry = entries.get("model/0-1");
        entries.put(entry.sourceKey(), new ArtResourceArtifactSetVerifier.Entry(entry.sourceKey(), entry.kind(),
                entry.packId().toUpperCase(java.util.Locale.ROOT), entry.assetName(), entry.sceneNodesPath()));
        artifact = new ArtResourceArtifactSetVerifier.Verified(artifact.contentHash(), artifact.platform(),
                artifact.sourceNamespace(), Map.copyOf(entries), artifact.files(), artifact.totalBytes());
        JsonNode moved = bindings().remove(1);
        plan.withArray("groups").addObject().put("groupId", GROUP2).putArray("bindings").add(moved);
        rejected(p -> {}, ArtResourceErrorCode.INVALID_CLOSURE);
    }
    @Test void oldPhysicalPackDifferentCaseStillRequiresSiblingAcknowledgement() throws Exception {
        existing("model/0-0", "100", "old/a"); existing("model/0-1", "101", "OLD/A"); replace(0);
        bindings().remove(1); rejected(p -> {}, ArtResourceErrorCode.INVALID_CLOSURE);
    }
}
