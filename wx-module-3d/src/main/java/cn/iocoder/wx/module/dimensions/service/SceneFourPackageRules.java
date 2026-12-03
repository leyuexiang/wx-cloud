package cn.iocoder.wx.module.dimensions.service;

import cn.iocoder.wx.framework.common.exception.ServiceException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 普通保存、模板保存和实例化共用的包级校验。实例编号始终用字符串处理。 */
final class SceneFourPackageRules {
    private SceneFourPackageRules() {}

    /** 同版旧快照只可能把场景级配置落到依赖包。显式空配置具有清空语义，始终以场景包为准。 */
    static boolean normalizeSceneGlobals(ObjectNode scene, ObjectNode dependencies) {
        boolean changed = false;
        for (String key : List.of("requestGlobalConfig", "publicRequests", "sceneActions")) {
            JsonNode legacy = dependencies.remove(key);
            if (!scene.has(key)) {
                if (legacy != null) scene.set(key, legacy);
                else if ("requestGlobalConfig".equals(key)) scene.putObject(key);
                else scene.putArray(key);
                changed = true;
            }
            if (legacy != null) changed = true;
            JsonNode value = scene.get(key);
            if ("requestGlobalConfig".equals(key) ? !value.isObject() : !value.isArray())
                throw bad("场景级请求或动作格式无效");
        }
        return changed;
    }

    /** 只有旧的绑定溢出字段需要重写；其余扩展及包原文由调用者保留。 */
    static boolean mergeBindingOverflow(ObjectNode scene, ObjectNode dependencies) {
        JsonNode metadata = scene.path("metadata");
        if (!(metadata instanceof ObjectNode values) || !values.has("dataBindingOverflow")) return false;
        JsonNode overflow = values.remove("dataBindingOverflow");
        if (!overflow.isArray() || !(dependencies.path("dataBindings") instanceof ArrayNode records))
            throw bad("历史绑定集合格式无效");
        Set<String> seen = new HashSet<>();
        // 标准依赖包中的绑定优先。历史镜像只用于恢复没有持久化到依赖包的项。
        for (JsonNode record : records) {
            String identity = bindingIdentity(record);
            if (identity != null) seen.add(identity);
        }
        for (JsonNode record : overflow) {
            String identity = bindingIdentity(record);
            if (identity == null) throw bad("历史绑定缺少拥有者或绑定编号");
            if (seen.add(identity)) records.add(record);
        }
        return true;
    }

    /** 旧导出可能保存已删除模型的资源归属。保留资源键和扩展，仅移除已不存在的实例关系。 */
    static boolean removeDanglingResourceOwners(JsonNode threeD, JsonNode twoD, ObjectNode dependencies) {
        Set<String> instanceIds = new HashSet<>();
        for (JsonNode nodes : List.of(threeD.path("objects"), threeD.path("components"), twoD.path("components"))) {
            for (JsonNode node : nodes) instanceIds.add(node.path("instanceId").asText());
        }
        boolean changed = false;
        for (JsonNode resource : dependencies.path("resources")) {
            if (!(resource.path("owners") instanceof ArrayNode owners)) continue;
            for (int i = owners.size() - 1; i >= 0; i--) {
                JsonNode owner = owners.get(i);
                String id = owner.path("instanceId").asText();
                if ("instance".equals(owner.path("ownerType").asText()) && !id.isBlank() && !instanceIds.contains(id)) {
                    owners.remove(i);
                    changed = true;
                }
            }
        }
        return changed;
    }

    static String bindingIdentity(JsonNode record) {
        JsonNode owner = record.path("owner");
        String domain = owner.path("domain").asText();
        String type = owner.path("ownerType").asText();
        String id = owner.path("instanceId").asText(owner.path("ownerKey").asText());
        String key = record.path("bindingKey").asText(record.path("id").asText());
        return domain.isBlank() || type.isBlank() || id.isBlank() || key.isBlank() ? null
                : domain + ":" + type + ":" + id + ":" + key;
    }

    static void validate(JsonNode scene, JsonNode threeD, JsonNode twoD, JsonNode dependencies) {
        validate(scene, threeD, twoD, dependencies, false);
    }

    static void validate(JsonNode scene, JsonNode threeD, JsonNode twoD, JsonNode dependencies, boolean validateActionTargets) {
        Map<String, String> instances = new HashMap<>();
        Set<String> modelResources = new HashSet<>();
        Set<String> imageResources = new HashSet<>();
        collectInstances(threeD.path("objects"), "threeD", instances, modelResources);
        collectInstances(threeD.path("components"), "threeD", instances, modelResources);
        collectInstances(twoD.path("components"), "twoD", instances, imageResources);
        Set<String> resourceKeys = new HashSet<>();
        Set<String> publicRequests = new HashSet<>();
        Set<String> bindingIds = new HashSet<>();
        for (JsonNode definition : scene.path("publicRequests")) {
            String key = definition.path("publicRequestKey").asText(definition.path("requestKey").asText(definition.path("id").asText()));
            if (key.isBlank() || !publicRequests.add(key)) throw bad("公共请求编号重复或无效");
        }
        for (String key : List.of("resources", "dataBindings", "behaviors", "deviceBindings")) {
            JsonNode records = dependencies.path(key);
            if (!records.isArray()) throw bad("实例依赖集合必须为数组");
            for (JsonNode record : records) {
                if (!record.isObject()) throw bad("实例依赖记录必须为对象");
                if ("resources".equals(key)) {
                    String id = record.path("resourceKey").asText(record.path("id").asText());
                    if (id.isBlank() || !resourceKeys.add(id)) throw bad("场景资源引用重复或无效");
                    for (JsonNode owner : record.path("owners")) validateOwner(owner, instances);
                } else {
                    validateOwner(record.path("owner"), instances);
                }
                if (validateActionTargets && "behaviors".equals(key)) {
                    for (JsonNode group : record.path("conditionGroups")) {
                        for (JsonNode action : group.path("actions")) validateTargets(action, instances);
                    }
                }
                if ("dataBindings".equals(key)) {
                    String id = bindingIdentity(record);
                    if (id != null && !bindingIds.add(id)) throw bad("同一实例的绑定编号重复");
                    String reference = record.path("source").path("publicRequestKey").asText(
                            record.path("source").path("requestConfig").path("publicRequestId").asText());
                    if (!reference.isBlank() && !publicRequests.contains(reference)) throw bad("绑定引用了不存在的公共请求");
                }
            }
        }
        if (!resourceKeys.containsAll(modelResources) || !resourceKeys.containsAll(imageResources)) throw bad("节点引用了未登记的资源键");
        if (validateActionTargets) {
            // 只处理合同声明的引用，扩展内容里的同名业务字段不属于模板实例身份。
            for (JsonNode action : scene.path("sceneActions")) validateTargets(action, instances);
        }
        Set<String> streamed = new HashSet<>();
        for (JsonNode chunk : threeD.path("streaming").path("chunks")) {
            for (JsonNode member : chunk.path("objectIds")) {
                String id = member.asText();
                if (!member.isTextual() || !"threeD".equals(instances.get(id)) || !streamed.add(id))
                    throw bad("区块实例不存在或归属重复");
            }
        }
    }

    private static void collectInstances(JsonNode nodes, String domain, Map<String, String> instances, Set<String> keys) {
        if (nodes.isMissingNode()) return;
        if (!nodes.isArray()) throw bad("实例集合必须为数组");
        for (JsonNode node : nodes) {
            JsonNode identity = node.path("instanceId");
            if (!identity.isTextual() || identity.asText().isBlank() || instances.putIfAbsent(identity.asText(), domain) != null)
                throw bad("场景实例编号重复或无效");
            for (JsonNode key : node.path("resourceRefKeys")) {
                if (!key.isTextual() || key.asText().isBlank()) throw bad("资源编号必须为字符串");
                keys.add(key.asText());
            }
        }
    }

    private static void validateOwner(JsonNode owner, Map<String, String> instances) {
        if ("instance".equals(owner.path("ownerType").asText())
                && !owner.path("domain").asText().equals(instances.get(owner.path("instanceId").asText())))
            throw bad("依赖引用了不存在或归属不符的实例");
    }

    private static void validateTargets(JsonNode action, Map<String, String> instances) {
        for (String key : List.of("targets", "observationTargets")) {
            for (JsonNode target : action.path(key)) validateOwner(target, instances);
        }
    }

    private static ServiceException bad(String message) {
        return new ServiceException(400, message);
    }
}
