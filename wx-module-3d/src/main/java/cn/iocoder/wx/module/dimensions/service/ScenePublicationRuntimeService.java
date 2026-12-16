package cn.iocoder.wx.module.dimensions.service;

import cn.iocoder.wx.framework.common.exception.ServiceException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.Resource;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.regex.Pattern;

/** 将固定四包投影到首屏和实例批次。每次请求重新验证票据，缓存只保留发布摘要绑定的数据。 */
@Service
public class ScenePublicationRuntimeService {
    private static final int MAX_BATCH_SIZE = 128;
    private static final int MAX_CACHED_SNAPSHOTS = 8;
    private static final int MAX_CACHED_CHARACTERS = 12 * 1024 * 1024;
    // 旧仓储快照的二维实例采用 UUID，三维及后续实例化可采用数字字符串。
    private static final Pattern INSTANCE_ID = Pattern.compile("[A-Za-z0-9_.:-]{1,128}");
    private static final List<String> DEPENDENCY_KEYS = List.of("resources", "dataBindings", "behaviors", "deviceBindings");
    private static final Map<String, String> INITIAL_KEYS = Map.of("sceneBasic", "sceneJson", "threeD", "threeDJson", "twoD", "twoDJson");

    @Resource private ScenePublicationTicketService tickets;
    @Resource private ScenePublicationFileService files;
    @Resource private ScenePublicationImageService images;
    @Resource private ObjectMapper json;

    // 最多保留八个活跃场景。资源签名及票据始终不进入缓存。
    private final Map<String, Snapshot> snapshots = new LinkedHashMap<>(16, 0.75f, true);
    private final Map<String, CompletableFuture<Snapshot>> pending = new HashMap<>();
    private int cachedCharacters;

    public Map<String, Object> initial(String ticket, String part) {
        String key = INITIAL_KEYS.get(part);
        if (key == null) throw new ServiceException(404, "发布包不存在");
        Snapshot snapshot = verifiedSnapshot(ticket);
        Map<String, Object> source = snapshot.source();
        // 首屏独立投影光照，无需等待第一个模型分块。严禁修改按发布编号缓存的原始快照。
        if ("threeD".equals(part) && ((String)source.get("dependenciesJson")).contains("lightingTemplate")) {
            try {
                var lighting=(com.fasterxml.jackson.databind.node.ObjectNode)json.readTree((String)source.get("dependenciesJson")).get("lightingTemplate");
                if (lighting!=null) {
                    var grant=tickets.authorizeResources(ticket);
                    if (!grant.publicationId().equals(source.get("publicationId"))) throw damaged();
                    var manifest=lighting.path("platformManifests").get(grant.platform());
                    if (manifest==null) throw damaged();
                    lighting.putObject("platformManifests").set(grant.platform(),manifest);
                    return Map.of("publicationId",source.get("publicationId"),"sceneId",source.get("sceneId"),
                            "revisionNo",source.get("revisionNo"),key,source.get(key),"lightingTemplate",lighting,
                            "resources",files.batch(grant,Set.of(lighting.path("lightingResourceKey").asText())));
                }
            } catch (IOException e) { throw damaged(); }
        }
        return Map.of("publicationId", source.get("publicationId"), "sceneId", source.get("sceneId"),
                "revisionNo", source.get("revisionNo"), key, source.get(key));
    }

    public Map<String, Object> dependencies(String ticket, JsonNode body) {
        Snapshot snapshot = verifiedSnapshot(ticket);
        if (body == null || !body.isArray() || body.isEmpty() || body.size() > MAX_BATCH_SIZE)
            throw new ServiceException(400, "实例批次必须包含 1 至 128 个实例编号");
        Set<String> ids = new LinkedHashSet<>();
        for (JsonNode value : body) {
            if (!value.isTextual() || !INSTANCE_ID.matcher(value.asText()).matches())
                throw new ServiceException(400, "实例编号必须为字符串");
            ids.add(value.asText());
        }
        Index index = snapshot.index(this);
        List<Map<String, Object>> items = new ArrayList<>(ids.size());
        Set<String> modelKeys = new LinkedHashSet<>();
        Map<String, String> imageKeys = new LinkedHashMap<>();
        for (String id : ids) {
            Item instance = index.byInstance().get(id);
            if (instance == null) throw new ServiceException(404, "发布中不存在该实例");
            var item = new LinkedHashMap<String, Object>();
            item.put("instanceId", id);
            for (String key : DEPENDENCY_KEYS) {
                item.put(key, instance.records().getOrDefault(key, List.of()));
            }
            for (String key : instance.resources()) {
                JsonNode resource = index.resources().get(key);
                String kind = resource.path("kind").asText();
                if ("unity-model".equals(kind)) modelKeys.add(key);
                else if ("image".equals(kind)) imageKeys.put(key, resource.path("assetId").asText());
            }
            items.add(item);
        }
        List<Map<String, Object>> resourceMetas = new ArrayList<>();
        if (!modelKeys.isEmpty() || !imageKeys.isEmpty()) {
            var grant = tickets.authorizeResources(ticket);
            if (!grant.publicationId().equals(snapshot.source().get("publicationId")))
                throw new ServiceException(401, "访问票据已失效");
            resourceMetas.addAll(files.batch(grant, modelKeys));
            if (!"WebGL".equals(grant.platform())) {
                // 每种模型只投影一次，实例记录引用按当前票据授权的编号，与资源目录保持一致。
                Map<String,String> projected=new HashMap<>();
                for (var meta:resourceMetas) {
                    String key=meta.get("resourceKey").toString();
                    com.fasterxml.jackson.databind.node.ObjectNode model=index.resources().get(key).deepCopy();
                    for (String field:List.of("assetId","revision","contentHash","manifestSha256"))
                        model.put(field,meta.get(field).toString());
                    // 网页编辑器会在 metadata 冗余写入身份，桌面响应的同义字段也必须来自同一条固定引用。
                    if (model.has("resourceId")) model.put("resourceId",meta.get("resourceId").toString());
                    if (model.get("metadata") instanceof com.fasterxml.jackson.databind.node.ObjectNode metadata)
                        for (String field:List.of("assetId","resourceId","revision","contentHash","manifestSha256","platform"))
                            if (metadata.has(field)) metadata.put(field,meta.get(field).toString());
                    projected.put(key,model.toString());
                }
                for (var item:items) {
                    List<String> records=new ArrayList<>();
                    for (String key:index.byInstance().get(item.get("instanceId")).resources()) {
                        String record=projected.get(key);
                        records.add(record!=null?record:index.resources().get(key).toString());
                    }
                    item.put("resources",records);
                }
            }
            resourceMetas.addAll(images.sign(grant, imageKeys));
            // 文件签名过程中也可能撤销发布。再次读取准入后才交付本批地址。
            if (!grant.equals(tickets.authorizeResources(ticket))) throw new ServiceException(401, "访问票据已失效");
        }
        return Map.of("publicationId", snapshot.source().get("publicationId"), "items", items, "resourceMetas", resourceMetas);
    }

    private Snapshot verifiedSnapshot(String ticket) {
        var grant = tickets.verify(ticket);
        String key = grant.get("publicationId") + ":" + grant.get("sourceHash");
        CompletableFuture<Snapshot> work;
        boolean first;
        synchronized (snapshots) {
            Snapshot cached = snapshots.get(key);
            if (cached != null) return cached;
            first = !pending.containsKey(key);
            work = pending.computeIfAbsent(key, ignored -> new CompletableFuture<>());
        }
        if (!first) {
            try {
                return work.join();
            } catch (CompletionException error) {
                if (error.getCause() instanceof RuntimeException cause) throw cause;
                throw error;
            }
        }
        // 同一发布的三个首屏请求共享一次读取和索引。锁外解析，其他发布可以独立继续。
        try {
            var source = tickets.consumeSnapshot(ticket);
            if (!grant.get("publicationId").equals(source.get("publicationId")) || !grant.get("sourceHash").equals(source.get("sourceHash")))
                throw new ServiceException(401, "访问票据已失效");
            Snapshot result = new Snapshot(source);
            synchronized (snapshots) {
                if (result.characters() <= MAX_CACHED_CHARACTERS) {
                    snapshots.put(key, result);
                    cachedCharacters += result.characters();
                    while (snapshots.size() > MAX_CACHED_SNAPSHOTS || cachedCharacters > MAX_CACHED_CHARACTERS) {
                        cachedCharacters -= snapshots.remove(snapshots.keySet().iterator().next()).characters();
                    }
                }
            }
            work.complete(result);
            return result;
        } catch (RuntimeException | Error error) {
            work.completeExceptionally(error);
            throw error;
        } finally {
            synchronized (snapshots) {
                pending.remove(key, work);
            }
        }
    }

    private Index index(Map<String, Object> source) {
        try {
            JsonNode scene = json.readTree((String) source.get("sceneJson"));
            JsonNode three = json.readTree((String) source.get("threeDJson"));
            JsonNode two = json.readTree((String) source.get("twoDJson"));
            JsonNode dependencies = json.readTree((String) source.get("dependenciesJson"));
            Map<String, Item> byInstance = new HashMap<>();
            for (JsonNode nodes : List.of(three.path("objects"), three.path("components"), two.path("components"))) {
                for (JsonNode node : nodes) {
                    String id = node.path("instanceId").asText();
                    if (id.isEmpty() || byInstance.putIfAbsent(id, new Item(new LinkedHashSet<>(), new HashMap<>())) != null)
                        throw damaged();
                    for (JsonNode resource : node.path("resourceRefKeys")) {
                        if (!resource.isTextual() || resource.asText().isBlank()) throw damaged();
                        byInstance.get(id).resources().add(resource.asText());
                    }
                }
            }
            Map<String, JsonNode> resources = new HashMap<>();
            Map<String, String> serializedResources = new HashMap<>();
            for (JsonNode record : dependencies.path("resources")) {
                String key = record.path("resourceKey").asText();
                if (key.isEmpty() || resources.putIfAbsent(key, record) != null) throw damaged();
                serializedResources.put(key, record.toString());
                for (JsonNode owner : record.path("owners")) {
                    Item item = ownedItem(byInstance, owner);
                    if (item != null) item.resources().add(key);
                }
            }
            for (Item item : byInstance.values()) {
                List<String> references = new ArrayList<>(item.resources().size());
                for (String key : item.resources()) {
                    String value = serializedResources.get(key);
                    if (value == null) throw damaged();
                    references.add(value);
                }
                item.records().put("resources", references);
            }
            Set<String> dataBindings = new HashSet<>();
            for (JsonNode record : dependencies.path("dataBindings")) {
                String identity = SceneFourPackageRules.bindingIdentity(record);
                if (identity == null || dataBindings.add(identity)) append(byInstance, "dataBindings", record);
            }
            for (JsonNode record : scene.path("metadata").path("dataBindingOverflow")) {
                String identity = SceneFourPackageRules.bindingIdentity(record);
                if (identity != null && dataBindings.add(identity)) append(byInstance, "dataBindings", record);
            }
            for (String key : List.of("behaviors", "deviceBindings")) {
                for (JsonNode record : dependencies.path(key)) append(byInstance, key, record);
            }
            return new Index(byInstance, resources);
        } catch (IOException | ClassCastException error) {
            throw damaged();
        }
    }

    private static void append(Map<String, Item> byInstance, String key, JsonNode record) {
        Item item = ownedItem(byInstance, record.path("owner"));
        if (item != null) item.records().computeIfAbsent(key, ignored -> new ArrayList<>()).add(record.toString());
    }

    private static Item ownedItem(Map<String, Item> byInstance, JsonNode owner) {
        if (!"instance".equals(owner.path("ownerType").asText())) return null;
        Item item = byInstance.get(owner.path("instanceId").asText());
        if (item == null) throw damaged();
        return item;
    }

    private record Item(Set<String> resources, Map<String, List<String>> records) {}
    private record Index(Map<String, Item> byInstance, Map<String, JsonNode> resources) {}

    private static final class Snapshot {
        private final Map<String, Object> source;
        private final int characters;
        private volatile Index index;

        Snapshot(Map<String, Object> source) {
            this.source = source;
            int length = ((String) source.get("dependenciesJson")).length();
            for (String key : INITIAL_KEYS.values()) length += ((String) source.get(key)).length();
            characters = length;
        }

        Map<String, Object> source() { return source; }
        int characters() { return characters; }

        /** 首屏仅读取三包原文。实例发起首个批次后才解析和共享依赖索引。 */
        Index index(ScenePublicationRuntimeService runtime) {
            Index current = index;
            if (current != null) return current;
            synchronized (this) {
                if (index == null) index = runtime.index(source);
                return index;
            }
        }
    }

    private static ServiceException damaged() {
        return new ServiceException(409, "固定发布四包中的实例依赖不可用");
    }
}
