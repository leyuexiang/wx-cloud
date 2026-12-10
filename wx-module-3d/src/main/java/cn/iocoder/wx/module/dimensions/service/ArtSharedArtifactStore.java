package cn.iocoder.wx.module.dimensions.service;

import cn.iocoder.wx.framework.common.exception.ServiceException;
import jakarta.annotation.Resource;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.util.*;
import static cn.iocoder.wx.module.dimensions.exception.ArtResourceErrorCode.*;

/** 已验证对象只在可信域内共享。独立冻结尝试不会覆盖既有对象，数据库只选定一个有效索引。 */
@Component
public class ArtSharedArtifactStore {
    @Resource private JdbcTemplate jdbc;
    @Resource private ArtResourceObjectStore store;
    @Resource private ArtResourceDownloadSigner signer;
    public record Location(String prefix, String path) {}
    private static String key(ArtResourceManifestVerifier.FileSpec file) { return file.sha256() + ":" + file.size(); }
    private static void domain(String id) { if (!ArtResourceManifestVerifier.digest(id)) throw ServiceException.of(INVALID_CLOSURE); }

    /** 一次查询所需摘要，不扫描整个域的对象，也不对每个模型分别查询。 */
    public Map<String, Location> available(String domain, Collection<ArtResourceManifestVerifier.FileSpec> files) {
        domain(domain);
        var hashes = files.stream().map(ArtResourceManifestVerifier.FileSpec::sha256).distinct().sorted().toList();
        Map<String, Location> result = new HashMap<>();
        for (int start = 0; start < hashes.size(); start += 500) {
            var part = hashes.subList(start, Math.min(start + 500, hashes.size()));
            List<Object> args = new ArrayList<>(); args.add(domain); args.addAll(part);
            for (var row : jdbc.queryForList("SELECT sha256,object_size,storage_prefix,relative_path FROM wx_3d_art_object WHERE domain_id=? AND sha256 IN (" +
                    String.join(",", Collections.nCopies(part.size(), "?")) + ")", args.toArray()))
                result.put(row.get("sha256") + ":" + row.get("object_size"), new Location(row.get("storage_prefix").toString(), row.get("relative_path").toString()));
        }
        return result;
    }

    public List<ArtResourceManifestVerifier.FileSpec> missing(String domain, Collection<ArtResourceManifestVerifier.FileSpec> files,
                                                            Set<String> inlinePaths) {
        var available = available(domain, files);
        Map<String, ArtResourceManifestVerifier.FileSpec> unique = new LinkedHashMap<>();
        files.stream().sorted(Comparator.comparing(ArtResourceManifestVerifier.FileSpec::path)).forEach(file -> {
            if (!available.containsKey(key(file)) && !inlinePaths.contains(file.path())) unique.putIfAbsent(key(file), file);
        });
        return List.copyOf(unique.values());
    }

    /** 必须在发布短事务外执行；原始 JSON 可以由准备请求直接保留，大文件仍流式冻结。 */
    public void ensure(String domain, String staging, String attempt, Collection<ArtResourceManifestVerifier.FileSpec> files,
                       Map<String, byte[]> inline, Set<String> nativeFiles) {
        domain(domain);
        if (TransactionSynchronizationManager.isActualTransactionActive()) throw new IllegalStateException("共享文件校验不能在数据库事务内执行");
        if (attempt == null || !attempt.matches("[0-9a-f-]{36}")) throw ServiceException.of(INVALID_CLOSURE);
        var available = available(domain, files);
        Map<String, ArtResourceManifestVerifier.FileSpec> unique = new TreeMap<>();
        files.stream().sorted(Comparator.comparing(ArtResourceManifestVerifier.FileSpec::path)).forEach(file -> unique.putIfAbsent(key(file), file));
        for (var file : unique.values()) {
            Location location = available.get(key(file));
            if (location == null) {
                String prefix = "resources/artifacts/" + domain + "/" + attempt + "/objects/" + file.sha256() + "/";
                byte[] bytes = inline.get(file.path());
                if (bytes == null) store.freeze(staging, prefix, List.of(file));
                else {
                    if (bytes.length != file.size() || !ArtResourceManifestVerifier.sha256(bytes).equals(file.sha256())) throw ServiceException.of(CHECKSUM_MISMATCH);
                    store.writeFrozenManifest(prefix, file.path(), bytes);
                }
                try {
                    jdbc.update("INSERT INTO wx_3d_art_object(domain_id,sha256,object_size,storage_prefix,relative_path) VALUES(?,?,?,?,?)",
                            domain, file.sha256(), file.size(), prefix, file.path());
                    location = new Location(prefix, file.path());
                } catch (DuplicateKeyException concurrent) {
                    // 对象写入前缀独立；另一尝试已登记时只引用原索引，留下的孤立副本交由只读保留审计。
                    location = available(domain, List.of(file)).get(key(file));
                    if (location == null) throw ServiceException.of(RETRYABLE_DEPENDENCY);
                }
                available.put(key(file), location);
            }
            store.verifyAvailable(location.prefix(), new ArtResourceManifestVerifier.FileSpec(location.path(), file.size(), file.sha256()));
        }
        for (var file : files) if (nativeFiles.contains(file.path())) {
            Location location = available.get(key(file));
            store.verifyUnityHeader(location.prefix(), location.path());
        }
    }

    /** 由已授权固定修订的主清单事实调用；路径不是客户端直接决定的共享对象键。 */
    Location location(String domain, ArtResourceManifestVerifier.FileSpec file) {
        Location value = available(domain, List.of(file)).get(key(file));
        if (value == null) throw ServiceException.of(OBJECT_MISSING);
        store.verifyAvailable(value.prefix(), new ArtResourceManifestVerifier.FileSpec(value.path(), file.size(), file.sha256()));
        return value;
    }
    Map<String, String> sign(String domain, ArtResourceManifestVerifier.FileSpec file) {
        Location value = location(domain, file); var signed = signer.sign(value.prefix(), value.path());
        return Map.of("fileUrl", signed.get("manifestUrl"), "downloadExpiresAt", signed.get("downloadExpiresAt"));
    }
    void verify(String domain, ArtResourceManifestVerifier.FileSpec file) {
        Location value = location(domain, file);
        store.verifyObject(ArtResourceObjectStore.objectKey(value.prefix(), value.path()), file);
    }
    String revisionDomain(String resourceId, String revision, String scope, String owner, com.fasterxml.jackson.databind.JsonNode snapshot) {
        var rows = jdbc.queryForList("SELECT b.domain_id FROM wx_3d_art_binding b JOIN wx_3d_art_namespace n ON n.domain_id=b.domain_id AND n.source_namespace=b.source_namespace " +
                "WHERE b.resource_id=? AND b.revision=? AND b.manifest_prefix=? AND b.manifest_path=? AND b.manifest_sha256=? AND b.content_hash=? AND n.resource_scope=? AND n.tenant_id=?",
                resourceId, revision, snapshot.path("storage_prefix").asText(), snapshot.path("manifest_path").asText(), snapshot.path("manifest_sha256").asText(), snapshot.path("content_hash").asText(), scope, owner);
        if (rows.size() != 1) throw ServiceException.of(SNAPSHOT_UNAVAILABLE);
        return rows.get(0).get("domain_id").toString();
    }
    /** 恢复仍引用原不可变文件，为递增修订复制同域绑定；调用方已锁定资源行。 */
    void restoreBinding(String resourceId, long revision, Map<String, Object> previous) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) throw new IllegalStateException("恢复绑定必须与资源指针同事务提交");
        jdbc.update("INSERT INTO wx_3d_art_binding(resource_id,revision,domain_id,artifact_hash,source_namespace,source_key,pack_id,asset_name,manifest_prefix,manifest_path,manifest_sha256,content_hash) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)",
                resourceId, revision, previous.get("domain_id"), previous.get("artifact_hash"), previous.get("source_namespace"), previous.get("source_key"), previous.get("pack_id"), previous.get("asset_name"),
                previous.get("manifest_prefix"), previous.get("manifest_path"), previous.get("manifest_sha256"), previous.get("content_hash"));
        int updated = jdbc.update("UPDATE wx_3d_art_source SET artifact_hash=?,pack_id=?,asset_name=? WHERE resource_id=? AND domain_id=? AND source_namespace=? AND source_key=? AND mapping_state='ACTIVE'",
                previous.get("artifact_hash"), previous.get("pack_id"), previous.get("asset_name"), resourceId, previous.get("domain_id"), previous.get("source_namespace"), previous.get("source_key"));
        if (updated != 1) throw ServiceException.of(SNAPSHOT_UNAVAILABLE);
    }
}
