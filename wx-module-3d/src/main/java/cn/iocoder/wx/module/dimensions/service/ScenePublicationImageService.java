package cn.iocoder.wx.module.dimensions.service;

import cn.iocoder.wx.framework.common.exception.ServiceException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.minio.GetPresignedObjectUrlArgs;
import io.minio.MinioClient;
import io.minio.http.Method;
import jakarta.annotation.Resource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/** 普通图片按不可变依赖包中的文件号查询，复用已授权的租户文件范围和受控存储配置。 */
@Service
class ScenePublicationImageService {
    @Resource private JdbcTemplate jdbc;
    @Resource private ObjectMapper json;
    @Value("${dim3d.resource.download-region:us-east-1}") private String region;

    /** 发布时验证文件号确实为当前租户可使用的图片，拒绝借场景票据读取私有上传。 */
    void validate(Set<Long> fileIds, long tenant) {
        if (!fileIds.isEmpty()) rows(fileIds, tenant);
    }

    List<Map<String, Object>> sign(ScenePublicationTicketService.ResourceGrant grant, Map<String, String> keys) {
        if (keys.isEmpty()) return List.of();
        Set<Long> ids = keys.values().stream().map(ScenePublicationImageService::fileId).collect(Collectors.toSet());
        Map<Long, Map<String, Object>> indexed = rows(ids, grant.tenant());
        Map<Object, Storage> stores = new HashMap<>();
        Map<Long, String> urls = new HashMap<>();
        for (long id : ids) {
            var row = indexed.get(id);
            Storage storage = stores.computeIfAbsent(row.get("config_id"), ignored -> storage(row.get("config").toString()));
            urls.put(id, signFile(grant.expiresAt(), row.get("path").toString(), storage));
        }
        // 同一文件可被多个组件和资源键引用。只签名一次，再按发布内资源键返回元数据。
        List<Map<String, Object>> result = new ArrayList<>(keys.size());
        keys.forEach((key, id) -> result.add(Map.of("resourceKey", key, "assetId", id, "kind", "image", "url", urls.get(fileId(id)))));
        return result;
    }

    private Map<Long, Map<String, Object>> rows(Set<Long> ids, long tenant) {
        if (ids.size() > 256) throw invalid();
        var rows = new NamedParameterJdbcTemplate(jdbc).queryForList("""
                SELECT f.id,f.path,f.config_id,c.config FROM wx_infra_file f
                JOIN wx_infra_file_config c ON c.id=f.config_id AND c.deleted=0 AND c.storage=20
                WHERE f.id IN (:ids) AND f.deleted=0 AND f.type LIKE 'image/%' AND f.size>0
                AND ((f.visibility_scope='GLOBAL' AND f.tenant_id=0) OR (f.visibility_scope='TENANT' AND f.tenant_id=:tenant))
                """, Map.of("ids", ids, "tenant", tenant));
        if (rows.size() != ids.size()) throw invalid();
        Map<Long, Map<String, Object>> indexed = new HashMap<>();
        for (var row : rows) indexed.put(((Number) row.get("id")).longValue(), row);
        return indexed;
    }

    private Storage storage(String value) {
        try {
            JsonNode config = json.readTree(value);
            URI uri = URI.create(config.path("endpoint").asText());
            if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null || uri.getRawUserInfo() != null
                    || uri.getRawQuery() != null || uri.getRawFragment() != null
                    || !(uri.getPath().isEmpty() || "/".equals(uri.getPath()))) throw invalid();
            return new Storage(MinioClient.builder().endpoint(uri.toString()).region(region)
                    .credentials(config.path("accessKey").asText(), config.path("accessSecret").asText()).build(), config.path("bucket").asText());
        } catch (Exception error) {
            throw invalid();
        }
    }

    private static String signFile(Instant expiresAt, String path, Storage storage) {
        // 租户上传目录使用随机文件名。只接受存储键，并为签名服务预留一秒时钟余量。
        if (path.isBlank() || path.startsWith("/") || path.contains("..") || path.contains("\\") || path.length() > 512) throw invalid();
        int seconds = (int) Math.min(300, Duration.between(Instant.now(), expiresAt).getSeconds() - 1);
        if (seconds < 1) throw new ServiceException(401, "访问票据已失效");
        try {
            return storage.client().getPresignedObjectUrl(GetPresignedObjectUrlArgs.builder().method(Method.GET)
                    .bucket(storage.bucket()).object(path).expiry(seconds, TimeUnit.SECONDS).build());
        } catch (Exception error) {
            throw invalid();
        }
    }

    static long fileId(String value) {
        try {
            long id = Long.parseLong(value);
            if (id < 1 || !Long.toString(id).equals(value)) throw invalid();
            return id;
        } catch (NumberFormatException error) {
            throw invalid();
        }
    }

    private record Storage(MinioClient client, String bucket) {}

    private static ServiceException invalid() {
        return new ServiceException(409, "发布图片引用缺失、无权访问或存储不可用");
    }
}
