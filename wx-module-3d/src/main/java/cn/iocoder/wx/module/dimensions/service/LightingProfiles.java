package cn.iocoder.wx.module.dimensions.service;

import cn.iocoder.wx.framework.common.exception.ServiceException;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.*;

/** 按两端实测组合精确求交。不同能力组合、平台和朝向之间均不能借用验收结果。 */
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
    /** 单平台仅开放普通场景的基础烘焙。双平台仍要求能力完全一致，拒绝未知平台。 */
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
            if (!BASE.equals(profile)) throw invalid();
            return new Support(profile.lightmapsMode(),profile.requiredCapabilities(),true,List.of());
        }
        if (!profile.equals(read(manifests.get(selected.get(1))))) throw invalid();
        return support(profile);
    }
    static Profile sidecar(JsonNode node) {
        var version=node.path("schemaVersion");
        if (!version.isInt()) throw invalid();
        if (version.asInt()==1 && BASE.lightmapsMode().equals(node.path("lightmapsMode").textValue())) {
            for (String key:List.of("requiredCapabilities","directionSpace","mixedLights","lightProbes","reflectionProbes"))
                if (node.has(key)) throw invalid();
            return BASE;
        }
        if (version.asInt()!=2 || !"template-local".equals(node.path("directionSpace").textValue())) throw invalid();
        var profile=read(node);
        if (profile.equals(BASE)) throw invalid();
        return profile;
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
