package cn.iocoder.wx.module.dimensions.service;

import cn.iocoder.wx.framework.common.exception.ServiceException;
import jakarta.annotation.Resource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.*;

import static cn.iocoder.wx.module.dimensions.exception.ArtResourceErrorCode.INVALID_CLOSURE;
import static cn.iocoder.wx.module.dimensions.exception.ArtResourceErrorCode.SNAPSHOT_UNAVAILABLE;

/** 固定场景修订采用的模型内容，跨模型替换保留原有绑定与可重建性。 */
@Service
class ArtBakedSceneModelPins {
    @Resource private JdbcTemplate jdbc;
    @Resource private ArtResourceObjectStore store;
    private final ArtResourceBindingManifest manifests = new ArtResourceBindingManifest();

    private record ModelRevision(String id, String revision) {}
    private record Snapshot(String prefix, String path, String digest, String hash) {}

    /** 大文件核验阶段校验实际上游绑定，不在数据库锁内读取对象存储。 */
    void verify(ArtResourceArtifactSetVerifier.Verified artifact, ArtResourcePublishPlanVerifier.Domain domain,
                String compatibility) {
        if (artifact.modelPins().isEmpty()) return;
        var snapshots = read(artifact.modelPins(), domain, false);
        Map<ModelRevision, Map<String, ArtResourceManifestVerifier.FileSpec>> byRevision = new HashMap<>();
        Map<String, ArtResourceManifestVerifier.FileSpec> sceneFiles = new HashMap<>();
        artifact.files().forEach(file -> sceneFiles.put(file.path(), file));
        for (var pin : artifact.modelPins()) {
            var revision = new ModelRevision(pin.resourceId(), pin.revision());
            var files = byRevision.computeIfAbsent(revision, ignored -> {
                var snapshot = snapshots.get(revision);
                var checked = manifests.verify(store.readManifest(snapshot.prefix(), snapshot.path()),
                        revision.id(), snapshot.digest(), snapshot.path());
                if (!"MODEL".equals(checked.kind()) || !snapshot.hash().equals(checked.contentHash()) ||
                        !artifact.platform().equals(checked.platform()) || !compatibility.equals(checked.compatibility()))
                    throw ServiceException.of(INVALID_CLOSURE);
                Map<String, ArtResourceManifestVerifier.FileSpec> modelFiles = new HashMap<>();
                checked.files().forEach(file -> modelFiles.put(file.path(), file));
                return modelFiles;
            });
            for (String path : pin.packPaths()) {
                var file = sceneFiles.get(path);
                if (file == null || !file.equals(files.get(path))) throw ServiceException.of(INVALID_CLOSURE);
            }
        }
    }

    /** 必须在提交事务内调用。与删除共用模型资源锁，固定快照允许期间出现新修订。 */
    void lock(List<ArtResourceArtifactSetVerifier.ModelPin> pins, ArtResourcePublishPlanVerifier.Domain domain) {
        if (!pins.isEmpty()) read(pins, domain, true);
    }

    void save(String sceneId, long sceneRevision, List<ArtResourceArtifactSetVerifier.ModelPin> pins) {
        if (pins.isEmpty()) return;
        jdbc.batchUpdate("INSERT INTO wx_3d_art_scene_model_pin(scene_resource_id,scene_revision,model_guid,model_resource_id,model_revision) " +
                        "VALUES(?,?,?,?,?)", pins, 256, (statement,pin) -> {
                    statement.setString(1,sceneId); statement.setLong(2,sceneRevision); statement.setString(3,pin.modelGuid());
                    statement.setString(4,pin.resourceId()); statement.setString(5,pin.revision());
                });
    }

    private Map<ModelRevision, Snapshot> read(List<ArtResourceArtifactSetVerifier.ModelPin> pins,
                                               ArtResourcePublishPlanVerifier.Domain domain, boolean locked) {
        // 统一按数值资源编号加锁，防止多个场景同时引用同一批模型时颠倒锁序。
        Map<Long, String> ids = new TreeMap<>();
        for (var pin : pins) ids.put(Long.parseLong(pin.resourceId()), pin.resourceId());
        String placeholders = String.join(",", Collections.nCopies(ids.size(), "?"));
        Map<String, Map<String, Object>> models = new HashMap<>();
        var rows = jdbc.queryForList("SELECT id,resource_scope,tenant_id FROM wx_3d_resource WHERE id IN (" + placeholders +
                ") AND resource_type='MODEL' AND content_state='READY' AND del_flag='0' ORDER BY id" +
                (locked ? " FOR UPDATE" : ""), ids.values().toArray());
        for (var row : rows) {
            boolean shared = "GLOBAL_SYSTEM".equals(row.get("resource_scope")) && "0".equals(row.get("tenant_id").toString());
            boolean tenant = "TENANT_SHARED".equals(domain.scope()) && domain.scope().equals(row.get("resource_scope")) &&
                    domain.owner().equals(row.get("tenant_id").toString());
            if (shared || tenant) models.put(row.get("id").toString(), row);
        }
        if (models.size() != ids.size()) throw ServiceException.of(SNAPSHOT_UNAVAILABLE);

        var revisions = new LinkedHashSet<ModelRevision>();
        pins.forEach(pin -> revisions.add(new ModelRevision(pin.resourceId(), pin.revision())));
        List<String> conditions = new ArrayList<>();
        List<String> arguments = new ArrayList<>();
        for (var revision : revisions) {
            conditions.add("(b.resource_id=? AND b.revision=?)");
            arguments.add(revision.id()); arguments.add(revision.revision());
        }
        var bindings = jdbc.queryForList("SELECT b.resource_id,b.revision,b.manifest_prefix,b.manifest_path,b.manifest_sha256," +
                "b.content_hash,n.resource_scope,n.tenant_id FROM wx_3d_art_binding b JOIN wx_3d_art_namespace n " +
                "ON n.domain_id=b.domain_id AND n.source_namespace=b.source_namespace WHERE (" + String.join(" OR ", conditions) +
                ") ORDER BY b.resource_id,b.revision", arguments.toArray());
        Map<ModelRevision, Snapshot> snapshots = new HashMap<>();
        for (var binding : bindings) {
            String id = binding.get("resource_id").toString(), revision = binding.get("revision").toString();
            var model = models.get(id);
            if (!Objects.equals(binding.get("resource_scope"), model.get("resource_scope")) ||
                    !Objects.equals(binding.get("tenant_id"), model.get("tenant_id")) ||
                    snapshots.put(new ModelRevision(id, revision),
                            new Snapshot(binding.get("manifest_prefix").toString(), binding.get("manifest_path").toString(),
                                    binding.get("manifest_sha256").toString(), binding.get("content_hash").toString())) != null)
                throw ServiceException.of(SNAPSHOT_UNAVAILABLE);
        }
        for (var pin : pins) {
            var snapshot = snapshots.get(new ModelRevision(pin.resourceId(), pin.revision()));
            if (snapshot == null || !pin.contentHash().equals(snapshot.hash()) || !pin.manifestSha256().equals(snapshot.digest()))
                throw ServiceException.of(SNAPSHOT_UNAVAILABLE);
        }
        return snapshots;
    }
}
