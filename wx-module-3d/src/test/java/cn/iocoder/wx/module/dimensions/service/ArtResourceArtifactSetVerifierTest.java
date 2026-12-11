package cn.iocoder.wx.module.dimensions.service;

import cn.iocoder.wx.framework.common.exception.ServiceException;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import org.junit.jupiter.api.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.function.Consumer;
import static org.junit.jupiter.api.Assertions.*;

/** 固定 C# 规范字节夹具及真实产物互验；文件存储和 Player 原生加载不由本用例替代。 */
class ArtResourceArtifactSetVerifierTest {
    final ObjectMapper json=new ObjectMapper();
    final ArtResourceArtifactSetVerifier verifier=new ArtResourceArtifactSetVerifier();
    ObjectNode root;Map<String,byte[]> metadata;byte[] original;

    @BeforeEach void load() throws Exception {
        loadDirectory(ArtContractFixtures.repositoryFile("contracts/art01/artifact-set-fixtures/models"));
    }
    void loadDirectory(Path directory) throws Exception {
        original=Files.readAllBytes(directory.resolve("artifact-set.json"));
        root=(ObjectNode)json.readTree(original);metadata=new HashMap<>();
        for(String key:List.of("releaseManifestPath","catalogPath","packManifestPath")) {
            String path=root.path(key).asText();metadata.put(path,Files.readAllBytes(directory.resolve(path)));
        }
        for(JsonNode entry:root.path("entries")) if(entry.has("sceneNodesPath")) {
            String path=entry.path("sceneNodesPath").asText();metadata.put(path,Files.readAllBytes(directory.resolve(path)));
        }
    }
    ArtResourceArtifactSetVerifier.Verified verify() throws Exception {
        return verifier.verify(json.writeValueAsBytes(root),(path,max)->metadata.get(path));
    }
    void sign() { root.put("contentHash",verifier.canonicalHash(root)); }
    void reject(Consumer<ObjectNode> change) throws Exception { change.accept(root);sign();assertThrows(ServiceException.class,()->verify()); }
    void setMetadata(String path,JsonNode value) throws Exception {
        byte[] bytes=json.writeValueAsBytes(value);metadata.put(path,bytes);declaration(path,bytes);
        String releasePath=root.path("releaseManifestPath").asText();
        ObjectNode release=(ObjectNode)json.readTree(metadata.get(releasePath));
        String field=path.equals(root.path("catalogPath").asText())?"catalog":path.equals(root.path("packManifestPath").asText())?"packManifest":null;
        if(field!=null) {
            release.put(field+"Size",bytes.length).put(field+"Sha256","sha256:"+ArtResourceManifestVerifier.sha256(bytes));
            byte[] updated=json.writeValueAsBytes(release);metadata.put(releasePath,updated);declaration(releasePath,updated);
        }
        sign();
    }
    void declaration(String path,byte[] bytes) {
        for(JsonNode item:root.path("files")) if(item.path("path").asText().equals(path))
            ((ObjectNode)item).put("size",Integer.toString(bytes.length)).put("sha256",ArtResourceManifestVerifier.sha256(bytes));
    }

    @Test void csharpCanonicalFixturePassesWithoutPlatformRewrite() throws Exception {
        var checked=verifier.verify(original,(path,max)->metadata.get(path));
        assertEquals("StandaloneWindows64",checked.platform());assertEquals(3,checked.entryCount());assertEquals(7,checked.fileCount());
        assertThrows(UnsupportedOperationException.class,()->checked.entries().clear());
        assertThrows(UnsupportedOperationException.class,()->checked.files().clear());
        assertEquals(root.path("contentHash").asText(),verifier.canonicalHash(root));
    }
    @Test void newBusinessSceneFieldRejected() throws Exception { reject(r->r.put("businessSceneId","42")); }
    @Test void tenantCannotBeDeclaredByArtifact() throws Exception { reject(r->r.put("tenantId","2")); }
    @Test void duplicateEntryRejected() throws Exception { reject(r->((ArrayNode)r.get("entries")).set(1,r.get("entries").get(0).deepCopy())); }
    @Test void missingEntryRejected() throws Exception { reject(r->((ArrayNode)r.get("entries")).remove(0)); }
    @Test void wrongAssetRejected() throws Exception { reject(r->((ObjectNode)r.get("entries").get(0)).put("assetName","Assets/Other.prefab")); }
    @Test void wrongEntryPackageRejected() throws Exception { reject(r->((ObjectNode)r.get("entries").get(0)).put("packId","shared/materials")); }
    @Test void platformCannotBeRewritten() throws Exception { reject(r->r.put("platform","WebGL")); }
    @Test void scopeCannotBeInferredFromNamespace() throws Exception { reject(r->r.put("sourceNamespace","../other-tenant")); }
    @Test void unsafeFilePathRejected() throws Exception { reject(r->((ObjectNode)r.get("files").get(0)).put("path","../escape")); }
    @Test void numericSizeRejected() throws Exception { reject(r->((ObjectNode)r.get("files").get(0)).put("size",10)); }
    @Test void prefixedFileDigestRejected() throws Exception { reject(r->{var f=(ObjectNode)r.get("files").get(0);f.put("sha256","sha256:"+f.path("sha256").asText());}); }
    @Test void duplicateFileRejected() throws Exception { reject(r->((ArrayNode)r.get("files")).add(r.get("files").get(0).deepCopy())); }
    @Test void undeclaredExtraFileRejected() throws Exception { reject(r->((ArrayNode)r.get("files")).addObject().put("path","z-extra").put("size","1").put("sha256","a".repeat(64))); }
    @Test void manifestCannotIncludeItself() throws Exception { reject(r->((ObjectNode)r.get("files").get(0)).put("path","artifact-set.json")); }
    @Test void manifestNameCannotBecomePackageDirectory() throws Exception {
        String packPath=root.path("packManifestPath").asText();var packs=(ObjectNode)json.readTree(metadata.get(packPath));
        for(JsonNode pack:packs.path("packs")) if(pack.path("file").asText().equals("shared/materials.ab"))
            ((ObjectNode)pack).put("file","artifact-set.json/part.ab");
        for(JsonNode file:root.path("files")) if(file.path("path").asText().equals("shared/materials.ab"))
            ((ObjectNode)file).put("path","artifact-set.json/part.ab");
        List<JsonNode> files=new ArrayList<>();root.path("files").forEach(files::add);
        files.sort(Comparator.comparing(file->file.path("path").asText()));
        root.putArray("files").addAll(files);setMetadata(packPath,packs);
        assertThrows(ServiceException.class,()->verify());
    }
    @Test void entryOrderIsCanonical() throws Exception { reject(r->{var a=(ArrayNode)r.get("entries");JsonNode first=a.get(0).deepCopy();a.set(0,a.get(2).deepCopy());a.set(2,first);}); }
    @Test void changedMetadataBytesRejected() { metadata.put(root.path("catalogPath").asText(),"{}".getBytes(StandardCharsets.UTF_8));assertThrows(ServiceException.class,()->verify()); }
    @Test void orphanPackageDependencyRejected() throws Exception {
        String path=root.path("packManifestPath").asText();var packs=(ObjectNode)json.readTree(metadata.get(path));
        ((ObjectNode)packs.path("packs").get(0)).putArray("dependencies").add("missing/package");
        setMetadata(path,packs);assertThrows(ServiceException.class,()->verify());
    }
    @Test void omittedResourcePackageDependencyRejected() throws Exception {
        String path=root.path("catalogPath").asText();var catalog=(ObjectNode)json.readTree(metadata.get(path));
        for(JsonNode row:catalog.path("resources")) ((ObjectNode)row).putArray("dependencies");
        setMetadata(path,catalog);assertThrows(ServiceException.class,()->verify());
    }
    @Test void directDependencyCannotOmitNativeTransitiveClosure() throws Exception {
        String packPath=root.path("packManifestPath").asText(),catalogPath=root.path("catalogPath").asText();
        var packs=(ObjectNode)json.readTree(metadata.get(packPath));
        for(JsonNode pack:packs.path("packs")) if(pack.path("packId").asText().equals("models/together"))
            ((ObjectNode)pack).putArray("dependencies").add("models/separate");
        var catalog=(ObjectNode)json.readTree(metadata.get(catalogPath));
        for(JsonNode row:catalog.path("resources")) if(row.path("packId").asText().equals("models/together"))
            ((ObjectNode)row).putArray("dependencies").add("models/separate");
        setMetadata(packPath,packs);setMetadata(catalogPath,catalog);
        assertThrows(ServiceException.class,()->verify());
    }
    @Test void completeNativeTransitiveClosurePasses() throws Exception {
        String packPath=root.path("packManifestPath").asText(),catalogPath=root.path("catalogPath").asText();
        var packs=(ObjectNode)json.readTree(metadata.get(packPath));
        for(JsonNode pack:packs.path("packs")) if(pack.path("packId").asText().equals("models/together"))
            ((ObjectNode)pack).putArray("dependencies").add("models/separate").add("shared/materials");
        var catalog=(ObjectNode)json.readTree(metadata.get(catalogPath));
        for(JsonNode row:catalog.path("resources")) if(row.path("packId").asText().equals("models/together"))
            ((ObjectNode)row).putArray("dependencies").add("models/separate").add("shared/materials");
        setMetadata(packPath,packs);setMetadata(catalogPath,catalog);assertEquals(3,verify().entryCount());
    }
    @Test void nativeManifestDeclarationCannotBeRebound() throws Exception {
        String path=root.path("releaseManifestPath").asText();var release=(ObjectNode)json.readTree(metadata.get(path));
        release.put("bundleManifestSha256","sha256:"+"b".repeat(64));setMetadata(path,release);
        assertThrows(ServiceException.class,()->verify());
    }
    @Test void codeManifestCannotHideAsObject() throws Exception {
        String path=root.path("releaseManifestPath").asText();var release=(ObjectNode)json.readTree(metadata.get(path));
        release.putObject("codeManifestFile");setMetadata(path,release);assertThrows(ServiceException.class,()->verify());
    }
    @Test void packageSizeOverflowRejected() throws Exception {
        String path=root.path("packManifestPath").asText();var packs=(ObjectNode)json.readTree(metadata.get(path));
        ((ObjectNode)packs.path("packs").get(0)).put("size",new java.math.BigInteger("99999999999999999999999999999"));
        setMetadata(path,packs);assertThrows(ServiceException.class,()->verify());
    }
    @Test void malformedUtf8BomDuplicateAndTrailingJsonRejected() throws Exception {
        String text=new String(original,StandardCharsets.UTF_8);
        for(byte[] bytes:List.of(new byte[]{(byte)0xc3,0x28},("\ufeff"+text).getBytes(StandardCharsets.UTF_8),
                (text+"{}").getBytes(StandardCharsets.UTF_8),text.replaceFirst("\\{","{\"schemaVersion\":\"duplicate\",").getBytes(StandardCharsets.UTF_8)))
            assertThrows(ServiceException.class,()->verifier.verify(bytes,(path,max)->metadata.get(path)));
    }
    @Test void sceneTechnicalNodesPassAndWrongLocatorFails() throws Exception {
        loadDirectory(ArtContractFixtures.repositoryFile("contracts/art01/artifact-set-fixtures/scene"));
        assertEquals(1,verify().entryCount());
        String path=root.path("entries").get(0).path("sceneNodesPath").asText();
        var nodes=(ObjectNode)json.readTree(metadata.get(path));nodes.put("scenePath","Assets/Other.unity");
        setMetadata(path,nodes);assertThrows(ServiceException.class,()->verify());
    }
    @Test void actualUnitySnapshotPassesUnchanged() throws Exception {
        String directory=System.getProperty("bar.artifact.root");
        Assumptions.assumeTrue(directory!=null,"需要显式提供 C# 生成的真实生产快照");
        loadDirectory(Path.of(directory));var checked=verify();
        assertEquals("StandaloneWindows64",checked.platform());assertEquals(3,checked.entryCount());assertEquals(7,checked.fileCount());
    }
}
