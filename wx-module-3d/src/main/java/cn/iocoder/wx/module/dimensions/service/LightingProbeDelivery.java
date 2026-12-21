package cn.iocoder.wx.module.dimensions.service;

import cn.iocoder.wx.framework.common.exception.ServiceException;
import com.fasterxml.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.regex.Pattern;

import static cn.iocoder.wx.module.dimensions.exception.ArtResourceErrorCode.INVALID_CLOSURE;

/** 第二版网页探针交付。通用校验器已检查基础结构、数组上限、映射和矩阵。 */
final class LightingProbeDelivery {
    private static final Pattern ID = Pattern.compile("[a-zA-Z0-9][a-zA-Z0-9._-]{0,127}");
    private static final Pattern HASH = Pattern.compile("sha256:[a-f0-9]{64}");
    private static final Pattern GUID = Pattern.compile("[a-f0-9]{32}");
    private static final int MAX_REFLECTIONS = 2, CUBE_SIZE = 128;

    private final MessageDigest digest;
    private final Map<String, JsonNode> resources;
    private final Map<String, String> packRoles = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
    private final String scene, batch, version;

    private LightingProbeDelivery(JsonNode light, Map<String, JsonNode> resources) {
        this.resources = resources;
        scene = text(light, "sceneId");
        batch = text(light, "bakeId");
        version = text(light, "lightingVersion");
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static void check(JsonNode light, JsonNode owner, Map<String, JsonNode> resources) {
        new LightingProbeDelivery(light, resources).verify(light, owner);
    }

    private void verify(JsonNode light, JsonNode owner) {
        fields(light, "schemaVersion", "sceneId", "lightingVersion", "rendererSchemaVersion", "lightmapsMode",
                "lightmaps", "instances", "requiredCapabilities", "directionSpace", "mixedLights", "bakeId",
                "bakeInputSha256", "bakeOutputSha256", "lightProbesKey", "lightProbes", "reflectionProbes");
        require(ID.matcher(scene).matches() && scene.equals(scene.toLowerCase(Locale.ROOT))
                && GUID.matcher(batch).matches() && !batch.equals("0".repeat(32))
                && HASH.matcher(text(light, "bakeInputSha256")).matches()
                && HASH.matcher(text(light, "bakeOutputSha256")).matches()
                && light.path("rendererSchemaVersion").isInt()
                && "NonDirectional".equals(light.path("lightmapsMode").textValue())
                && light.path("mixedLights").isEmpty() && !LightingProfiles.sidecar(light).has("shadow-mask"));
        require(asset("scene-lighting/" + scene, "LightingManifest", null) == owner);
        string("scene-lighting-v2");
        string(scene);
        string(version);
        string(batch);
        string(text(light, "bakeInputSha256"));
        integer(light.get("lightmaps").size());
        for (var map : light.get("lightmaps")) {
            fields(map, "localIndex", "colorKey", "directionalKey", "shadowMaskKey");
            require("".equals(map.path("directionalKey").textValue()) && "".equals(map.path("shadowMaskKey").textValue()));
            source(text(map, "colorKey"), "Texture", "Tex2D");
        }
        placements(light.get("instances"));
        probes(light);
        require(("sha256:" + HexFormat.of().formatHex(digest.digest())).equals(text(light, "bakeOutputSha256")));
    }

    private void placements(JsonNode rows) {
        integer(rows.size());
        var versions = new HashMap<String, String>();
        for (var item : ordered(rows, "instanceId").values()) {
            fields(item, "instanceId", "resourceKey", "resourceVersion", "renderers", "placement");
            var key = text(item, "resourceKey");
            var modelVersion = text(item, "resourceVersion");
            require(key.startsWith("model/") && key.length() > 6 && key.equals(key.toLowerCase(Locale.ROOT)));
            var previous = versions.putIfAbsent(key, modelVersion);
            require(previous == null || previous.equals(modelVersion));
            string(text(item, "instanceId"));
            string(key);
            string(modelVersion);
            var placement = item.get("placement");
            fields(placement, "policy", "rootLocalToWorld", "renderers");
            vector(placement.get("rootLocalToWorld"));
            var transforms = ordered(placement.get("renderers"), "rendererStableId");
            var renderers = item.get("renderers");
            integer(renderers.size());
            for (var renderer : ordered(renderers, "rendererStableId").values()) {
                fields(renderer, "rendererStableId", "localLightmapIndex", "lightmapScaleOffset");
                String id = text(renderer, "rendererStableId");
                var local = transforms.get(id);
                fields(local, "rendererStableId", "localToRoot");
                string(id);
                integer(renderer.get("localLightmapIndex").intValue());
                vector(renderer.get("lightmapScaleOffset"));
                vector(local.get("localToRoot"));
            }
        }
    }

    private void probes(JsonNode light) {
        var points = light.get("lightProbes");
        integer(points.size());
        if (points.isEmpty()) {
            require("".equals(light.path("lightProbesKey").textValue()));
        } else {
            source(text(light, "lightProbesKey"), "LightProbes", null);
            Set<Point> unique = new LinkedHashSet<>();
            for (var point : points) {
                fields(point, "position", "coefficients");
                var position = point.get("position");
                require(unique.add(new Point(number(position.get(0)), number(position.get(1)), number(position.get(2)))));
                vector(position);
                vector(point.get("coefficients"));
            }
            require(spansVolume(unique));
        }
        var reflections = light.get("reflectionProbes");
        require(reflections.size() <= MAX_REFLECTIONS);
        integer(reflections.size());
        for (var row : ordered(reflections, "probeKey").values()) {
            fields(row, "probeKey", "position", "rotation", "center", "size", "intensity", "blendDistance",
                    "boxProjection", "importance", "cubemapKey");
            string(text(row, "probeKey"));
            for (int i = 0; i < 4; i++) require(number(row.get("rotation").get(i)) == (i == 3 ? 1 : 0));
            vector(row.get("position"));
            vector(row.get("rotation"));
            vector(row.get("center"));
            vector(row.get("size"));
            scalar(row.get("intensity"));
            scalar(row.get("blendDistance"));
            digest.update((byte) (row.get("boxProjection").booleanValue() ? 1 : 0));
            integer(row.get("importance").intValue());
            String key = text(row, "cubemapKey");
            String prefix = "lighting/" + scene + "/cube-";
            require(key.startsWith(prefix) && GUID.matcher(key.substring(prefix.length())).matches());
            source(key, "Texture", "Cube");
            integer(CUBE_SIZE);
        }
    }

    private JsonNode asset(String key, String kind, String dimension) {
        var item = resources.get(key);
        require(item != null && kind.equals(text(item, "kind")) && batch.equals(text(item, "bakeId"))
                && version.equals(text(item, "resourceVersion")) && HASH.matcher(text(item, "sourceSha256")).matches()
                && item.path("dependencies").isArray() && item.get("dependencies").isEmpty());
        if (dimension == null) require(!item.has("textureDimension"));
        else require(dimension.equals(item.path("textureDimension").textValue()));
        if ("Cube".equals(dimension)) {
            var size = item.path("cubemapResolution");
            require(size.isInt() && size.intValue() == CUBE_SIZE);
        } else require(!item.has("cubemapResolution"));
        String role = dimension == null ? kind : dimension;
        String old = packRoles.putIfAbsent(text(item, "packId"), role);
        require(old == null || old.equals(role));
        return item;
    }

    private void source(String key, String kind, String dimension) {
        string(key);
        string(text(asset(key, kind, dimension), "sourceSha256"));
    }

    private record Point(double x, double y, double z) {}

    /** 按原生顺序取边和法向，线性检查是否至少有一点在平面外。 */
    private static boolean spansVolume(Set<Point> points) {
        if (points.size() < 4) return false;
        var iterator = points.iterator();
        var p = iterator.next();
        var q = iterator.next();
        double x = q.x - p.x, y = q.y - p.y, z = q.z - p.z;
        for (var r : points) {
            double u = r.x - p.x, v = r.y - p.y, w = r.z - p.z;
            double a = y*w - z*v, b = z*u - x*w, c = x*v - y*u;
            if (a == 0 && b == 0 && c == 0) continue;
            return points.stream().anyMatch(t -> a*(t.x-p.x) + b*(t.y-p.y) + c*(t.z-p.z) != 0);
        }
        return false;
    }

    private static Map<String, JsonNode> ordered(JsonNode rows, String field) {
        var result = new TreeMap<String, JsonNode>();
        for (var row : rows) {
            var id = text(row, field);
            require(ID.matcher(id).matches() && result.putIfAbsent(id, row) == null);
        }
        return result;
    }

    // 与制作端的二进制摘要一致。字符串前缀为字节数，整数和单精度数均用小端四字节。
    private void string(String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        integer(bytes.length);
        digest.update(bytes);
    }

    private void integer(int value) {
        for (int i = 0; i < 32; i += 8) digest.update((byte) (value >>> i));
    }

    private static float number(JsonNode value) {
        require(value != null && value.isNumber());
        double raw = value.doubleValue();
        float result = (float) raw;
        require(Float.isFinite(result) && (result != 0 || raw == 0));
        return result == 0 ? 0f : result;
    }

    private void scalar(JsonNode value) { integer(Float.floatToIntBits(number(value))); }

    private void vector(JsonNode values) { values.forEach(this::scalar); }

    private static void fields(JsonNode row, String... names) {
        require(row != null && row.isObject() && row.size() == names.length);
        for (var name : names) require(row.hasNonNull(name));
    }

    private static String text(JsonNode row, String key) {
        String value = row.path(key).textValue();
        require(value != null && !value.isBlank());
        return value;
    }

    private static void require(boolean ok) {
        if (!ok) throw ServiceException.of(INVALID_CLOSURE);
    }
}
