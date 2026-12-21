package cn.iocoder.wx.module.dimensions.service;

import cn.iocoder.wx.framework.common.exception.ServiceException;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.*;

/** 网页单独公告已验证的完整组合，旧公告仍只表示两端交集。 */
@Component
final class LightingProfiles {
    private static final List<String> ORDER=List.of("baked-color","directional","shadow-mask","light-probes","reflection-probes");
    static final Profile BASE=new Profile("NonDirectional",List.of("baked-color"));
    @Value("${dim3d.lighting.gis-verified:false}")
    boolean anchor;
    @Value("${dim3d.lighting.gis-90-verified:false}")
    boolean rotated;
    @Value("${dim3d.lighting.web-verified:}")
    String web="";
    @Value("${dim3d.lighting.windows-verified:}")
    String windows="";

    record Profile(String lightmapsMode,List<String> requiredCapabilities) {
        String key() { return String.join("+",requiredCapabilities); }
        boolean has(String key) { return requiredCapabilities.contains(key); }
    }
    record Support(String lightmapsMode,List<String> requiredCapabilities,boolean local,List<Integer> geoHeadingDegrees) {}

    static Profile read(JsonNode node) {
        var caps=node.path("requiredCapabilities");
        if (!caps.isArray() || caps.isEmpty() || caps.size()>ORDER.size() || !"baked-color".equals(caps.get(0).textValue())) throw invalid();
        List<String> keys=new ArrayList<>();
        int last=-1;
        for (var item:caps) {
            if (!item.isTextual() || ORDER.indexOf(item.textValue())<=last) throw invalid();
            keys.add(item.textValue());
            last=ORDER.indexOf(item.textValue());
        }
        String mode=keys.contains("directional")?"CombinedDirectional":"NonDirectional";
        if (!mode.equals(node.path("lightmapsMode").textValue())) throw invalid();
        return new Profile(mode,List.copyOf(keys));
    }
    /** 平台从实际清单取得，禁止用另一平台或空对象补齐。 */
    static List<String> platforms(JsonNode collection) {
        if (!collection.isObject() || collection.isEmpty()) throw invalid();
        var selected=List.of("StandaloneWindows64","WebGL").stream().filter(collection::has).toList();
        if (selected.size()!=collection.size()) throw invalid();
        return selected;
    }
    Support declared(JsonNode manifests) {
        var selected=platforms(manifests);
        var profile=read(manifests.get(selected.get(0)));
        if (selected.size()==1) {
            if ("WebGL".equals(selected.get(0)) && webProfile(profile)) return webSupport(profile);
            if (!BASE.equals(profile)) throw invalid();
            return new Support(profile.lightmapsMode(), profile.requiredCapabilities(), true, List.of());
        }
        if (!profile.equals(read(manifests.get(selected.get(1))))) throw invalid();
        return support(profile);
    }
    static Profile sidecar(JsonNode node) {
        var version=node.path("schemaVersion");
        if (!version.isInt()) throw invalid();
        if (version.asInt()==1 && BASE.lightmapsMode().equals(node.path("lightmapsMode").textValue())) {
            for (String key:List.of("requiredCapabilities","directionSpace","mixedLights","lightProbes","reflectionProbes",
                    "bakeId","bakeInputSha256","bakeOutputSha256","lightProbesKey"))
                if (node.has(key)) throw invalid();
            return BASE;
        }
        if (version.asInt()!=2 || !"template-local".equals(node.path("directionSpace").textValue())) throw invalid();
        var profile=read(node);
        if (profile.equals(BASE)) throw invalid();
        return profile;
    }
    // 普通场景仅验证了非方向性颜色图与两类探针。网页开关不推导地理、桌面或其他组合。
    private static boolean webProfile(Profile profile) {
        return "NonDirectional".equals(profile.lightmapsMode()) && !profile.has("shadow-mask");
    }

    private Support webSupport(Profile profile) {
        boolean enabled = BASE.equals(profile) || Arrays.asList(web.split(",")).contains(profile.key() + "@local");
        return new Support(profile.lightmapsMode(), profile.requiredCapabilities(), enabled, List.of());
    }

    List<Support> advertisedWeb() {
        var result = new ArrayList<Support>();
        for (int bits = 0; bits < 4; bits++) {
            var keys = new ArrayList<>(BASE.requiredCapabilities());
            if ((bits & 1) != 0) keys.add("light-probes");
            if ((bits & 2) != 0) keys.add("reflection-probes");
            var support = webSupport(new Profile("NonDirectional", List.copyOf(keys)));
            if (support.local()) result.add(support);
        }
        return result;
    }

    /** 禁止用平台交集代替网页公告。此处只控制新上传和提交，读取已冻结资源不经过开关。 */
    void requireUpload(String platform, JsonNode light) {
        var profile = sidecar(light);
        if (profile.has("light-probes") || profile.has("reflection-probes")) {
            if (!"WebGL".equals(platform) || !webProfile(profile) || !webSupport(profile).local()) throw invalid();
        }
    }

    /** 按已通过文件闭包校验的清单生成，调用者的声明不能直接进入修订证明。 */
    static JsonNode proof(JsonNode light) {
        var profile = sidecar(light);
        var proof = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode()
                .put("resourceKey", "scene-lighting/" + light.path("sceneId").asText())
                .put("lightmapsMode", profile.lightmapsMode());
        var caps = proof.putArray("requiredCapabilities");
        profile.requiredCapabilities().forEach(caps::add);
        return proof;
    }

    /** 新建与发布母版仍调用 require。历史实例允许在停发后使用已锁定的网页修订。 */
    void requireFixed(JsonNode manifests, JsonNode heading) {
        var selected = platforms(manifests);
        if (heading == null && selected.equals(List.of("WebGL")) && webProfile(read(manifests.get("WebGL")))) return;
        require(manifests, heading);
    }

    /** 旧的基础修订没有能力证明。探针组合必须有同一操作写入的证明，反向降为基础也不允许。 */
    static void verifyProof(JsonNode snapshot, String key, Profile expected) {
        var proof = snapshot.path("lightingProfile");
        if (proof.isMissingNode() && !expected.has("light-probes") && !expected.has("reflection-probes")) return;
        if (!key.equals(proof.path("resourceKey").textValue()) || !expected.equals(read(proof))) throw invalid();
    }

    private boolean both(Profile profile,String suffix) {
        String key=profile.key()+"@"+suffix;
        return Arrays.asList(web.split(",")).contains(key) && Arrays.asList(windows.split(",")).contains(key);
    }
    Support support(Profile profile) {
        boolean base=BASE.equals(profile);
        boolean local=base || both(profile,"local");
        boolean zero=local && anchor && (base || both(profile,"0"));
        boolean ninety=zero && rotated && (base || both(profile,"90"));
        return new Support(profile.lightmapsMode(),profile.requiredCapabilities(),local,
                ninety?List.of(0,90):zero?List.of(0):List.of());
    }
    void require(JsonNode manifests,JsonNode heading) {
        var supported=declared(manifests);
        if (!supported.local() || heading!=null && (!heading.isNumber()
                || supported.geoHeadingDegrees().stream().noneMatch(n->n.doubleValue()==heading.asDouble()))) throw invalid();
    }
    List<Support> advertised() {
        List<Support> result=new ArrayList<>();
        for (int mask=1;mask<32;mask+=2) {
            List<String> keys=new ArrayList<>();
            for (int i=0;i<ORDER.size();i++) if ((mask & (1<<i))!=0) keys.add(ORDER.get(i));
            var supported=support(new Profile(keys.contains("directional")?"CombinedDirectional":"NonDirectional",List.copyOf(keys)));
            if (supported.local()) result.add(supported);
        }
        return result;
    }
    private static ServiceException invalid() { return new ServiceException(400,"光照能力、平台或地理朝向未通过所选平台验证"); }
}
