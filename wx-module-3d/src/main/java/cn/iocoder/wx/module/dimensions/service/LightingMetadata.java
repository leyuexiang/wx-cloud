package cn.iocoder.wx.module.dimensions.service;

import cn.iocoder.wx.framework.common.exception.ServiceException;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.*;
import static cn.iocoder.wx.module.dimensions.exception.ArtResourceErrorCode.*;

/** 与上传计划一起保存在操作记录中。保留原始字节，避免数据库重排字段或改写浮点数。 */
final class LightingMetadata {
    static final String FIELD="lightingMetadata";
    static final String MAIN="manifest.json";
    static final int MAX_LIGHTING_BYTES = 1_048_576;
    static final Set<String> NAMES=Set.of(MAIN,"ArtPackManifest.json","ArtResourceCatalog.json","lighting.json");
    private final Map<String,byte[]> bytes=new HashMap<>();
    private final JsonNode encoded;

    LightingMetadata(JsonNode data) {
        if (data==null || !data.isObject() || data.size()!=NAMES.size()) throw ServiceException.of(INVALID_CLOSURE);
        int total=0;
        for (String name:NAMES) {
            String value=data.path(name).textValue();
            if (value==null || value.isEmpty() || (total+=value.length())>ArtResourceManifestVerifier.MAX_MANIFEST_BYTES)
                throw ServiceException.of(INVALID_CLOSURE);
            try {
                byte[] raw=Base64.getDecoder().decode(value);
                if (!Base64.getEncoder().encodeToString(raw).equals(value)
                        || ("lighting.json".equals(name) && raw.length > MAX_LIGHTING_BYTES)) throw ServiceException.of(INVALID_CLOSURE);
                bytes.put(name,raw);
            } catch (IllegalArgumentException e) { throw ServiceException.of(INVALID_CLOSURE); }
        }
        encoded=data;
    }
    /** 入口会限制原始请求字节数。内部重试路径也测量带实际编号、编码元数据及物理包列表的完整正文。 */
    static void requirePlanSize(JsonNode plan) {
        if (plan.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8).length > ArtResourceManifestVerifier.MAX_MANIFEST_BYTES)
            throw ServiceException.of(INVALID_CLOSURE);
    }

    String response() { return encoded.toString(); }
    byte[] read(String path) {
        if (!bytes.containsKey(path)) throw ServiceException.of(INVALID_CLOSURE);
        return bytes.get(path);
    }

    /** 主清单先由通用校验器核对资源编号与摘要。这里只返回需要写入对象存储的物理包。 */
    List<ArtResourceManifestVerifier.FileSpec> packages(ArtResourceManifestVerifier.Verified main) {
        if (!ArtResourceManifestVerifier.LIGHTING.equals(main.format()) ||
                !"ArtPackManifest.json".equals(main.entry().get("packManifestPath")) ||
                !"ArtResourceCatalog.json".equals(main.entry().get("catalogPath")) ||
                !"lighting.json".equals(main.entry().get("lightingManifestPath")) ||
                NAMES.contains(main.entry().get("packagePath"))) throw ServiceException.of(INVALID_CLOSURE);
        var physical=new ArrayList<ArtResourceManifestVerifier.FileSpec>();
        var found=new HashSet<String>();
        for (var file:main.files()) {
            if (!NAMES.contains(file.path())) { physical.add(file); continue; }
            var raw=read(file.path());
            if (MAIN.equals(file.path()) || !found.add(file.path()) || file.size()!=raw.length ||
                    !ArtResourceManifestVerifier.sha256(raw).equals(file.sha256())) throw ServiceException.of(CHECKSUM_MISMATCH);
        }
        if (found.size()!=NAMES.size()-1 || physical.isEmpty()) throw ServiceException.of(INVALID_CLOSURE);
        return physical;
    }
}
