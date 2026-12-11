package cn.iocoder.wx.module.dimensions.service.impl;

import cn.iocoder.wx.framework.common.exception.ServiceException;
import cn.iocoder.wx.framework.common.pojo.CommonResult;
import cn.iocoder.wx.framework.common.pojo.PageResult;
import cn.iocoder.wx.module.dimensions.entity.Dim3dConvertedResource;
import cn.iocoder.wx.module.dimensions.entity.Dim3dIcon;
import cn.iocoder.wx.module.dimensions.entity.Dim3dModel;
import cn.iocoder.wx.module.dimensions.entity.Dim3dTemplate;
import cn.iocoder.wx.module.dimensions.exception.ErrorCodeConstants;
import cn.iocoder.wx.module.dimensions.mapper.Dim3dConvertedResourceMapper;
import cn.iocoder.wx.module.dimensions.service.ArtResourceAccess;
import cn.iocoder.wx.module.dimensions.service.Dim3dCatalogOrder;
import cn.iocoder.wx.module.dimensions.service.Dim3dFileTemplateService;
import cn.iocoder.wx.module.dimensions.service.Dim3dResourceCatalogService;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.Resource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.*;
import org.springframework.http.client.MultipartBodyBuilder;
import org.springframework.stereotype.Service;
import org.springframework.jdbc.core.BeanPropertyRowMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.util.StringUtils;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.multipart.MultipartFile;

import java.util.Objects;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** 新资源目录实现，查询只返回分页所需记录，避免加载大字段。 */
@Service
public class Dim3dResourceCatalogServiceImpl implements Dim3dResourceCatalogService {

    /** 系统模型从公共租户读取，个人模型同时匹配租户及账号，历史空归属回退创建人。 */
    private static final String MODEL_VISIBLE = "del_flag='0' AND ((resource_belong='SYSTEM' AND tenant_id='0'%s)"
            + " OR (resource_belong='MINE' AND tenant_id=? AND COALESCE(data_user_id,create_by)=?))";
    private static final String PLATFORM_MODEL_VISIBLE = MODEL_VISIBLE.formatted("");
    private static final String TENANT_MODEL_VISIBLE = MODEL_VISIBLE.formatted(" AND status='ONLINE'");
    private static final BeanPropertyRowMapper<Dim3dModel> MODEL_ROW = new BeanPropertyRowMapper<>(Dim3dModel.class);
    /** 文件字段使用独立别名，详情与分页均保留原目录筛选、排序和无关联历史行。 */
    private static final String MODEL_SELECT = """
            SELECT wx_3d_model.*, file.upload_source, file.content_format, file.current_revision AS revision
            FROM wx_3d_model LEFT JOIN (
                SELECT id AS file_id,tenant_id AS file_owner,upload_source,content_format,current_revision
                FROM wx_3d_resource WHERE resource_type='MODEL' AND del_flag='0'
            ) file ON file.file_id=COALESCE(wx_3d_model.resource_id,wx_3d_model.model_file_id)
                AND file.file_owner=wx_3d_model.tenant_id
            """;
    /** 请求值只映射为固定数据库列，不能把外部排序文本直接拼入查询。 */
    private static final Map<String, String> MODEL_SORT_COLUMNS = Map.of(
            "id", "id", "modelName", "model_name", "category", "category", "resourceBelong", "resource_belong",
            "status", "status", "isPaid", "is_paid", "price", "price", "priceYuan", "price",
            "createTime", "create_time", "updateTime", "update_time");
    @Resource private JdbcTemplate jdbc;
    @Resource private ArtResourceAccess access;
    /** 模型写入集中处理归属、文件关系、发布和删除，复用既有基础事务。 */
    @Resource private cn.iocoder.wx.module.dimensions.service.Dim3dModelWriteService models;

    @Resource private Dim3dFileTemplateService fileTemplates;
    @Resource private Dim3dConvertedResourceMapper convertedResourceMapper;
    @Resource private RestTemplate restTemplate;
    @Resource private ObjectMapper objectMapper;
    @Resource private cn.iocoder.wx.module.dimensions.service.ArtResourceService artResources;
    /** 普通图片通过独立业务服务完成目录与文件归属的共同提交。 */
    @Resource private cn.iocoder.wx.module.dimensions.service.Dim3dImageResourceService images;

    // 旧转换合同仍由部署显式配置；缺失时不能向历史测试主机转发文件和认证信息。
    @Value("${dim3d.resource-convert-url:}")
    private String convertUrl;

    @Override public Long createModel(Dim3dModel model) { return models.create(model); }
    @Override public void updateModel(Long id, Dim3dModel model) { models.update(id, model); }
    @Override public void replaceManagedModel(Long id, Dim3dModel model, String operationId) {
        models.replaceManaged(id, model, operationId);
    }
    /** 目录详情只读取授权元数据；文件资源详情按需提供模型相对路径。 */
    @Override public Dim3dModel getModel(Long id) {
        return findModel(id);
    }

    /**
     * 同一文件可出现在多个历史目录，授权命中当前可见目录后仅读取一份同归属模型文件元信息。
     * 对外仅保留相对路径，历史文件直接取库内路径，受管文件复用快照校验并跳过下载签名。
     */
    @Override public Map<String, Object> getModelResource(Long id) {
        var file = modelFile(id);
        String relativePath = file.managed() ? artResources.modelRelativePath(id.toString()) : legacyPath(file.row());
        Map<String, Object> result = new java.util.LinkedHashMap<>();
        result.put("id", id.toString());
        result.put("resourceName", file.row().get("resource_name"));
        result.put("resourceType", file.row().get("resource_type"));
        result.put("assetName", file.row().get("asset_name"));
        result.put("resourceRelativePath", relativePath);
        putModelFileMetadata(result, file.row());
        return result;
    }

    @Override public Map<String, Object> getModelFileAccess(Long id) {
        var file = modelFile(id);
        var result = new java.util.LinkedHashMap<String, Object>();
        result.put("id", id.toString());
        result.put("accessMode", file.managed() ? "MANAGED" : "LEGACY");
        if (!file.managed()) result.put("resourceRelativePath", legacyPath(file.row()));
        putModelFileMetadata(result, file.row());
        return result;
    }

    /** 只投影已授权文件行的可信来源、实际内容格式和字符串修订；旧直连数据可省略。 */
    private static void putModelFileMetadata(Map<String, Object> result, Map<String, Object> row) {
        String source = Dim3dModel.publicUploadSource(row.get("upload_source"));
        if (source != null) result.put("uploadSource", source);
        if (row.get("content_format") instanceof String format) result.put("contentFormat", format);
        if (row.get("current_revision") instanceof Number revision && revision.longValue() > 0) {
            result.put("revision", revision.toString());
        }
    }

    private record ModelFile(Map<String, Object> row, boolean managed) { }

    /** 共用目录授权及文件归属检查，访问方式不因对象存储或签名失败而降级。 */
    private ModelFile modelFile(Long id) {
        var actor = access.actor();
        var rows = jdbc.query("SELECT * FROM wx_3d_model WHERE (model_file_id=? OR resource_id=?) AND "
                        + modelVisibility(actor) + " ORDER BY id LIMIT 1", MODEL_ROW,
                id, id, Long.toString(actor.tenant()), actor.user());
        if (rows.isEmpty()) throw ServiceException.of(ErrorCodeConstants.DATA_NOT_EXIST);
        var model = rows.get(0);
        var resources = jdbc.queryForList("SELECT resource_name,resource_type,asset_name,resource_relative_path,"
                + "resource_scope,tenant_id,upload_source,content_format,current_revision FROM wx_3d_resource"
                + " WHERE id=? AND del_flag='0'", id);
        if (resources.size() != 1 || !"MODEL".equals(resources.get(0).get("resource_type"))
                || !Objects.equals(model.getTenantId(), resources.get(0).get("tenant_id"))) {
            throw ServiceException.of(ErrorCodeConstants.DATA_NOT_EXIST);
        }
        var resource = resources.get(0);
        return new ModelFile(resource, model.getResourceId() != null);
    }

    private static String legacyPath(Map<String, Object> resource) {
        String path = (String) resource.get("resource_relative_path");
        if (resource.get("resource_scope") != null || !StringUtils.hasText(path)) {
            throw new ServiceException(400, "模型关联资源缺少有效预览路径");
        }
        return path;
    }

    /** 详情与分页应用同一归属及上线规则，按编号读取也不能跨越可见范围。 */
    private Dim3dModel findModel(Long id) {
        var actor = access.actor();
        List<Dim3dModel> rows = jdbc.query(MODEL_SELECT + " WHERE id=? AND " + modelVisibility(actor),
                MODEL_ROW, id, Long.toString(actor.tenant()), actor.user());
        if (rows.isEmpty()) throw ServiceException.of(ErrorCodeConstants.DATA_NOT_EXIST);
        return rows.get(0);
    }

    /** 运营维护权限才可查全部系统状态，其他身份的上线条件只作用于系统分支。 */
    private String modelVisibility(ArtResourceAccess.Actor actor) {
        return access.isPlatformAdministrator(actor) ? PLATFORM_MODEL_VISIBLE : TENANT_MODEL_VISIBLE;
    }

    @Override public PageResult<Dim3dModel> getModelPage(String name, String belong, String status, String paid, String category, Integer num, Integer size) {
        return getModelPage(name, belong, status, paid, category, num, size, null, null);
    }

    /** 计数和分页复用相同范围，单页只执行两次数据库查询，不循环签发模型地址。 */
    @Override public PageResult<Dim3dModel> getModelPage(String name, String belong, String status, String paid, String category,
                                                      Integer num, Integer size, String orderByColumn, String isAsc) {
        String order = Dim3dCatalogOrder.sql(MODEL_SORT_COLUMNS, orderByColumn, isAsc, "模型排序字段或方向无效");
        var actor = access.actor();
        // 显式筛选已限定上线或个人目录时，归属条件已足够，无需再查运营角色或重复追加状态条件。
        String visibility = "ONLINE".equals(status) || "MINE".equals(belong)
                ? PLATFORM_MODEL_VISIBLE : modelVisibility(actor);
        StringBuilder where = new StringBuilder(" WHERE ").append(visibility);
        List<Object> args = new ArrayList<>();
        args.add(Long.toString(actor.tenant()));
        args.add(actor.user());
        if (StringUtils.hasText(name)) { where.append(" AND model_name LIKE ?"); args.add("%" + name + "%"); }
        if (StringUtils.hasText(belong)) { where.append(" AND resource_belong=?"); args.add(belong); }
        if (StringUtils.hasText(status)) { where.append(" AND status=?"); args.add(status); }
        if (StringUtils.hasText(paid)) { where.append(" AND is_paid=?"); args.add(paid); }
        if (StringUtils.hasText(category)) { where.append(" AND category=?"); args.add(category); }
        Long total = jdbc.queryForObject("SELECT COUNT(*) FROM wx_3d_model" + where, Long.class, args.toArray());
        args.add(pageSize(size));
        args.add(((long) pageNum(num) - 1) * pageSize(size));
        List<Dim3dModel> rows = jdbc.query(MODEL_SELECT + where + order + " LIMIT ? OFFSET ?", MODEL_ROW, args.toArray());
        return new PageResult<>(rows, total == null ? 0 : total);
    }

    @Override public Long createIcon(Dim3dIcon icon) { return images.create(icon); }
    @Override public void updateIcon(Long id, Dim3dIcon icon) { images.update(id, icon); }
    @Override public Dim3dIcon getIcon(Long id) { return images.get(id); }
    @Override public PageResult<Dim3dIcon> getIconPage(String name, String category, String secondary, String belong,
                                                      String status, Integer num, Integer size, String orderByColumn, String isAsc) {
        return images.page(name, category, secondary, belong, status, num, size, orderByColumn, isAsc);
    }

    @Override public Long createTemplate(Dim3dTemplate template) { return fileTemplates.create(template); }
    @Override public void updateTemplate(Long id, Dim3dTemplate template) { fileTemplates.update(id, template); }
    @Override public Dim3dTemplate getTemplate(Long id) { return fileTemplates.get(id); }
    @Override public PageResult<Dim3dTemplate> getTemplatePage(String name, String type, String category, String belong,
                                                               String status, Integer num, Integer size, String orderByColumn, String isAsc) {
        return fileTemplates.page(name, type, category, belong, status, num, size, orderByColumn, isAsc);
    }

    /** 统一处理历史及受管模型的状态写入，复用编辑权限、目录归属和短事务。 */
    @Override public void changeModelStatus(Long id, String status) { models.changeStatus(id, status); }
    @Override public void changeIconStatus(Long id, String status) { images.changeStatus(id, status); }
    @Override public void changeTemplateStatus(Long id, String status) { fileTemplates.changeStatus(id, status); }
    @Override public void deleteModel(Long id) { models.delete(id); }
    @Override public void deleteIcon(Long id) { images.delete(id); }
    @Override public void deleteTemplate(Long id) { fileTemplates.delete(id); }

    /** 将单个 ZIP 原样转发给转换服务，并仅在转换成功后落库。 */
    @Override public Dim3dConvertedResource convertAndSave(MultipartFile file, String authorization, String clientId) {
        String originalFilename = file == null ? null : file.getOriginalFilename();
        if (file == null || file.isEmpty() || !StringUtils.hasText(originalFilename)
                || !originalFilename.toLowerCase(Locale.ROOT).endsWith(".zip")) {
            throw ServiceException.of(ErrorCodeConstants.FILE_TYPE_ERROR_PLEASE_ZIP);
        }
        if (!StringUtils.hasText(convertUrl)) {
            throw new ServiceException(503, "旧资源转换服务未配置");
        }
        try {
            MultipartBodyBuilder body = new MultipartBodyBuilder();
            // 直接转发 MultipartFile 的资源句柄，避免 getBytes() 将大 ZIP 复制进 JVM 堆内存。
            body.part("file", file.getResource()).filename(originalFilename).contentType(MediaType.APPLICATION_OCTET_STREAM);
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.MULTIPART_FORM_DATA);
            if (StringUtils.hasText(authorization)) headers.set(HttpHeaders.AUTHORIZATION, authorization);
            if (StringUtils.hasText(clientId)) headers.set("ClientId", clientId);
            ResponseEntity<CommonResult<Dim3dConvertedResource>> response = restTemplate.exchange(convertUrl, HttpMethod.POST,
                    new HttpEntity<>(body.build(), headers), new ParameterizedTypeReference<>() {});
            CommonResult<Dim3dConvertedResource> result = response.getBody();
            if (result == null || !CommonResult.isSuccess(result.getCode()) || result.getData() == null) {
                throw new ServiceException(result == null ? 502 : result.getCode(), result == null ? "资源转换服务无响应" : result.getMsg());
            }
            Dim3dConvertedResource resource = result.getData();
            // 全局/受管资源即使被租户拦截隐藏，也不能由旧转换回执按同号覆盖。
            artResources.guardLegacyResource(resource.getId());
            // 转换服务返回的归属不能覆盖当前认证上下文，避免跨租户写入或误归到历史默认租户。
            var actor = access.actor();
            resource.setTenantId(Long.toString(actor.tenant()));
            // 旧转换服务同样不能指定可信上传账号，目录保存据此检查文件归属。
            resource.setDataUserId(actor.user());
            resource.setCreateBy(actor.user());
            resource.setUpdateBy(actor.user());
            if (convertedResourceMapper.selectById(resource.getId()) == null) convertedResourceMapper.insert(resource);
            else convertedResourceMapper.updateById(resource);
            return resource;
        } catch (ServiceException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new ServiceException(502, "资源转换服务调用失败");
        }
    }

    private static int pageNum(Integer value) { return value == null || value < 1 ? 1 : value; }
    private static int pageSize(Integer value) { return value == null || value < 1 ? 10 : Math.min(value, 200); }
}
