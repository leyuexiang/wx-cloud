package cn.iocoder.wx.module.dimensions.service;

import cn.iocoder.wx.framework.common.exception.ServiceException;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.nio.charset.StandardCharsets;
import java.util.*;

/** 美术发布的来源证明。只读取已经冻结的上传结果，不接受调用方自报的模型版本和摆放映射。 */
record LightingSourceVerifier(JdbcTemplate jdbc, ArtResourceObjectStore store, ArtResourceManifestVerifier parser) {

    // 每个摆放都占用一个播放器对象，平台的 256 个资源名额还要为光照预留一项。
    static final int MAX_PLACEMENTS=1000;
    static final int MAX_MODELS=255;

    /** 逐一核验所选平台的清单摘要、光照键和模型映射，避免交叉拼装两个独立场景。 */
    record ModelProof(Map<String,String> versions,Map<String,String> singleManifests) {}

    ModelProof verify(long operator,JsonNode operations,JsonNode lighting,Map<String,String> placements,JsonNode three) {
        var operationIds=LightingProfiles.platforms(operations).stream().map(p->operations.get(p).asText()).toList();
        var rows=new NamedParameterJdbcTemplate(jdbc).queryForList("""
                SELECT id,after_snapshot FROM wx_3d_resource_operation
                WHERE id IN (:ids) AND resource_scope='GLOBAL_SYSTEM' AND tenant_id='0' AND operator_id=:operator AND status='COMMITTED'
                """,Map.of("ids",operationIds,"operator",operator));
        if (rows.size()!=operationIds.size()) throw invalid();
        Map<String,String> versions=new HashMap<>();
        String lightKey=lighting.path("lightingResourceKey").asText();
        if (!lightKey.matches("scene-lighting/[a-z0-9][a-z0-9._-]{0,127}")) throw invalid();
        Map<String,JsonNode> transforms=new HashMap<>();
        for (var object:three.path("objects")) transforms.put(object.path("placementKey").asText(),object.path("transform"));
        Map<String,Set<String>> first=null;
        for (var row:rows) {
            var saved=parser.parse(row.get("after_snapshot").toString().getBytes(StandardCharsets.UTF_8)).path("resource");
            String platform=saved.path("platform").asText();
            if (!row.get("id").equals(operations.path(platform).asText())
                    || !ArtResourceManifestVerifier.LIGHTING.equals(saved.path("content_format").asText())) throw invalid();
            String prefix=saved.path("storage_prefix").asText(),path=saved.path("manifest_path").asText();
            var metadata=store.lighting(prefix);
            var main=parser.verify(metadata.read(path),saved.path("id").asText(),saved.path("manifest_sha256").asText(),path);
            metadata.packages(main);
            if (!platform.equals(main.platform()) || !main.format().equals(ArtResourceManifestVerifier.LIGHTING)) throw invalid();
            String dataPath=main.entry().get("lightingManifestPath");
            var file=main.files().stream().filter(f->f.path().equals(dataPath)).findFirst().orElseThrow(LightingSourceVerifier::invalid);
            byte[] data=metadata.read(dataPath);
            if (data.length!=file.size() || !file.sha256().equals(ArtResourceManifestVerifier.sha256(data))) throw invalid();
            var root=parser.parse(data);
            if (!LightingProfiles.sidecar(root).equals(LightingProfiles.read(lighting.path("platformManifests").path(platform)))) throw invalid();
            if (!lightKey.equals("scene-lighting/"+root.path("sceneId").asText()) || root.path("instances").size()!=placements.size()) throw invalid();
            Map<String,Set<String>> renderers=new HashMap<>();
            for (var instance:root.path("instances")) {
                String model=instance.path("resourceKey").asText(), version=instance.path("resourceVersion").asText();
                String key=instance.path("instanceId").asText();
                String placement=placements.get(key);
                if (placement==null || !model.startsWith("model/") || !placement.endsWith(":"+model) || version.isBlank()) throw invalid();
                requireBakedTransform(transforms.get(key),instance.path("placement").path("rootLocalToWorld"));
                String old=versions.putIfAbsent(platform+":"+model,version);
                if (old!=null && !old.equals(version)) throw invalid();
                Set<String> ids=new HashSet<>();
                for (var item:instance.path("renderers"))
                    if (!ids.add(item.path("rendererStableId").asText())) throw invalid();
                if (ids.isEmpty() || renderers.put(key,ids)!=null) throw invalid();
            }
            // 两端纹理布局、压缩和网格版本可以不同，稳定摆放与渲染器键集必须相同。
            if (first!=null && !first.equals(renderers)) throw invalid();
            first=renderers;
        }
        return new ModelProof(versions,verifySingleSources(lighting,versions));
    }

    /** 历史单资源仅有网页包。锁外读取冻结目录，锁内用相同操作和清单摘要复验。 */
    private Map<String,String> verifySingleSources(JsonNode lighting,Map<String,String> versions) {
        if (!lighting.path("platformManifests").has("WebGL")) return Map.of();
        var entries=lighting.path("platformManifests").path("WebGL").path("resources");
        if (!entries.isArray() || entries.size()>256) throw invalid();
        Map<Long,JsonNode> models=new HashMap<>();
        for (var item:entries) if (item.path("resourceKey").asText().startsWith("model/")) {
            String id=item.path("assetId").asText();
            if (!ArtResourceManifestVerifier.positiveId(id) || models.put(Long.valueOf(id),item)!=null) throw invalid();
        }
        if (models.isEmpty()) throw invalid();
        var rows=new NamedParameterJdbcTemplate(jdbc).queryForList("""
                SELECT o.id,o.resource_id,o.after_snapshot FROM wx_3d_resource_operation o
                JOIN wx_3d_resource r ON r.id=o.resource_id AND r.current_revision=o.committed_revision
                WHERE o.resource_id IN (:ids) AND o.status='COMMITTED' AND o.tenant_id='0' AND o.resource_scope='GLOBAL_SYSTEM'
                  AND r.upload_source='UNITY_EDITOR' AND r.content_format='unity.assetbundle.v1'
                  AND r.del_flag='0' AND r.resource_type='MODEL' AND r.platform='WebGL'
                """,Map.of("ids",models.keySet()));
        Map<String,String> proofs=new HashMap<>();
        for (var row:rows) {
            var item=models.get(((Number)row.get("resource_id")).longValue());
            var snapshot=parser.parse(row.get("after_snapshot").toString().getBytes(StandardCharsets.UTF_8)).path("resource");
            String key=item.path("resourceKey").asText();
            if (!item.path("revision").asText().equals(snapshot.path("current_revision").asText())
                    || !item.path("manifestSha256").asText().equals(snapshot.path("manifest_sha256").asText())
                    || !singleVersion(snapshot,store,parser,key).equals(versions.get("WebGL:"+key))) throw invalid();
            proofs.put(row.get("id").toString(),snapshot.path("manifest_sha256").asText());
        }
        return proofs;
    }

    static String singleVersion(JsonNode snapshot,ArtResourceObjectStore store,ArtResourceManifestVerifier parser,String key) {
        if (!"WebGL".equals(snapshot.path("platform").asText())
                || !"unity.assetbundle.v1".equals(snapshot.path("content_format").asText())
                || snapshot.path("unity_project_key").asText("").isBlank() || snapshot.path("unity_prefab_guid").asText("").isBlank()
                || !key.equals("model/"+snapshot.path("unity_resource_id").asText())) throw invalid();
        String prefix=snapshot.path("storage_prefix").asText(),path=snapshot.path("manifest_path").asText();
        if (!prefix.startsWith("resources/") || !prefix.endsWith("/")) throw invalid();
        ArtResourceManifestVerifier.requirePath(prefix.substring(0,prefix.length()-1));
        ArtResourceManifestVerifier.requirePath(path);
        var main=parser.verify(store.readManifest(prefix,path),snapshot.path("id").asText(),snapshot.path("manifest_sha256").asText(),path);
        if (!"MODEL".equals(main.kind()) || !"unity.assetbundle.v1".equals(main.format()) || !"WebGL".equals(main.platform())
                || !main.contentHash().equals(snapshot.path("content_hash").asText())) throw invalid();
        String catalogPath=main.entry().get("catalogPath");
        var file=main.files().stream().filter(f->f.path().equals(catalogPath)).findFirst().orElseThrow(LightingSourceVerifier::invalid);
        byte[] bytes=store.readManifest(prefix,catalogPath);
        if (bytes.length!=file.size() || !file.sha256().equals(ArtResourceManifestVerifier.sha256(bytes))) throw invalid();
        var catalog=parser.parse(bytes);
        if (!"WebGL".equals(catalog.path("platform").asText())) throw invalid();
        String version=null;
        for (var item:catalog.path("resources")) if (key.equals(item.path("key").asText())) {
            if (version!=null || !main.entry().get("assetName").equals(item.path("assetName").asText())
                    || !snapshot.path("unity_project_key").asText().equals(item.path("unityProjectKey").asText())
                    || !snapshot.path("unity_prefab_guid").asText().equalsIgnoreCase(item.path("unityPrefabGuid").asText())
                    || !snapshot.path("unity_resource_id").asText().equals(item.path("legacyId").asText())) throw invalid();
            version=item.path("resourceVersion").textValue();
            if (version==null || version.isBlank()) throw invalid();
        }
        if (version==null) throw invalid();
        return version;
    }

    /** 固定模型必须来自对应批次的已验目录。按操作号去重，只解码一次目录，避免按模型重复下载目录。 */
    static void verifyModels(JdbcTemplate jdbc,ArtResourceManifestVerifier parser,List<ScenePublicationDependencyService.Pin> pins,
                             ModelProof proof) {
        Map<String,String> expected=proof.versions();
        Map<String,ScenePublicationDependencyService.Pin> models=new HashMap<>();
        for (var pin:pins) if (pin.key().startsWith("model/")) models.put(pin.operation(),pin);
        if (models.size()!=expected.size() || models.isEmpty()) throw invalid();
        for (var entry:proof.singleManifests().entrySet()) {
            var pin=models.remove(entry.getKey());
            if (pin==null || !"WebGL".equals(pin.platform()) || !entry.getValue().equals(pin.manifestHash())) throw invalid();
            var snapshot=parser.parse(pin.snapshot().getBytes(StandardCharsets.UTF_8)).path("resource");
            var identity=jdbc.queryForList("""
                    SELECT id FROM wx_3d_resource WHERE id=? AND current_revision=? AND upload_source='UNITY_EDITOR'
                       AND unity_project_key=? AND unity_resource_id=? AND unity_prefab_guid=? AND manifest_sha256=?
                       AND tenant_id='0' AND resource_scope='GLOBAL_SYSTEM' AND platform='WebGL' FOR UPDATE
                    """,pin.resource(),pin.revision(),snapshot.path("unity_project_key").asText(),
                    snapshot.path("unity_resource_id").asText(),snapshot.path("unity_prefab_guid").asText(),pin.manifestHash());
            if (identity.size()!=1) throw invalid();
        }
        if (models.isEmpty()) return;
        var query=new NamedParameterJdbcTemplate(jdbc);
        var rows=query.queryForList("""
                SELECT o.id,o.candidate_descriptor,b.source_key,b.artifact_hash,b.manifest_sha256,b.content_hash
                FROM wx_3d_resource_operation o JOIN wx_3d_art_binding b
                ON b.resource_id=o.resource_id AND b.revision=o.committed_revision
                JOIN wx_3d_art_source a ON a.resource_id=b.resource_id AND a.domain_id=b.domain_id
                    AND a.source_namespace=b.source_namespace AND a.source_key=b.source_key AND a.mapping_state='ACTIVE'
                JOIN wx_3d_resource r ON r.id=b.resource_id AND r.current_revision=b.revision
                WHERE o.id IN (:operations) AND o.status='COMMITTED' AND a.resource_kind='MODEL'
                ORDER BY b.resource_id FOR UPDATE
                """,Map.of("operations",models.keySet()));
        if (rows.size()!=models.size()) throw invalid();
        Map<String,Set<String>> byBatch=new HashMap<>();
        Map<String,String> hashes=new HashMap<>();
        for (var row:rows) {
            var pin=models.get(row.get("id"));
            var snapshot=parser.parse(pin.snapshot().getBytes(StandardCharsets.UTF_8)).path("resource");
            if (!pin.key().equals(row.get("source_key")) || !pin.hash().equals(row.get("content_hash"))
                    || !pin.manifestHash().equals(row.get("manifest_sha256"))
                    || !ArtResourceBindingManifest.FORMAT.equals(snapshot.path("content_format").asText())) throw invalid();
            String batch=parser.parse(row.get("candidate_descriptor").toString().getBytes(StandardCharsets.UTF_8)).path("batchOperationId").asText();
            if (batch.isBlank()) throw invalid();
            byBatch.computeIfAbsent(batch,k->new HashSet<>()).add(pin.key());
            String prior=hashes.put(batch,row.get("artifact_hash").toString());
            if (prior!=null && !prior.equals(hashes.get(batch))) throw invalid();
        }
        // 流式处理每个原批次，避免同时保留全部历史上传请求。
        query.query("""
                SELECT id,request_json,artifact_hash FROM wx_3d_art_operation WHERE id IN (:ids)
                """,Map.of("ids",byBatch.keySet()),(org.springframework.jdbc.core.RowCallbackHandler)rs->{
            String id=rs.getString("id");
            if (!hashes.get(id).equals(rs.getString("artifact_hash"))) throw invalid();
            var request=ArtResourceBatchService.parseStoredRequest(rs.getBytes("request_json"));
            var keys=byBatch.get(id);
            for (var metadata:request.path("metadata")) {
                if (!metadata.path("path").asText().equals(request.path("artifactSet").path("catalogPath").asText())) continue;
                var catalog=parser.parse(Base64.getDecoder().decode(metadata.path("base64").asText()));
                String platform=catalog.path("platform").asText();
                for (var item:catalog.path("resources")) {
                    String key=item.path("key").asText();
                    if (keys.remove(key) && !item.path("resourceVersion").asText().equals(expected.get(platform+":"+key))) throw invalid();
                }
            }
        });
        if (byBatch.values().stream().anyMatch(keys->!keys.isEmpty())) throw invalid();
    }

    /** 仅制作母版核对列主序烘焙矩阵。实例派生后允许编辑器移动，不再经过该发布校验。
     * 按网页本地内禀 XYZ 弧度计算旋转矩阵，并逐列乘以缩放，容许单精度烘焙误差。 */
    static void requireBakedTransform(JsonNode transform,JsonNode matrix) {
        if (transform==null || !"local".equals(transform.path("kind").asText()) || !matrix.isArray() || matrix.size()!=16) throw invalid();
        var pos=transform.path("position");var rot=transform.path("rotation");var scale=transform.path("scale");
        for (var v:List.of(pos,rot,scale)) {
            if (!v.isArray() || v.size()!=3) throw invalid();
            for (var n:v) if (!n.isNumber() || !Double.isFinite(n.asDouble())) throw invalid();
        }
        double x=rot.get(0).asDouble(),y=rot.get(1).asDouble(),z=rot.get(2).asDouble();
        double a=Math.cos(x),b=Math.sin(x),c=Math.cos(y),d=Math.sin(y),e=Math.cos(z),f=Math.sin(z);
        double[] axes={c*e,a*f+b*e*d,b*f-a*e*d, -c*f,a*e-b*f*d,b*e+a*f*d, d,-b*c,a*c};
        // 与播放器逐列比较向量差的平方。齐次行必须精确满足仿射约束，不能借浮点容差引入透视。
        double distance=0;
        for (int i=0;i<16;i++) {
            var value=matrix.get(i);
            if (!value.isNumber() || !Float.isFinite(value.floatValue())) throw invalid();
            int column=i/4, row=i%4;
            if (row==3) {
                if (value.asDouble()!=(column==3?1:0) || !(distance<1e-10)) throw invalid();
                distance=0;
                continue;
            }
            double expected=column<3 ? axes[column*3+row]*scale.get(column).asDouble() : pos.get(row).asDouble();
            double delta=value.floatValue()-(float)expected;
            distance+=delta*delta;
        }
    }

    private static ServiceException invalid() {
        return new ServiceException(409,"光照来源、摆放或模型网格版本不一致，请重新发布对应模型和光照");
    }
}
