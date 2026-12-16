package cn.iocoder.wx.module.dimensions.controller.admin;

import cn.iocoder.wx.framework.common.pojo.CommonResult;
import cn.iocoder.wx.framework.common.pojo.PageResult;
import cn.iocoder.wx.module.dimensions.service.Dim3dSceneService;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.annotation.Resource;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

import static cn.iocoder.wx.module.dimensions.config.Dim3dPlatformConfiguration.PLATFORM_SEGMENT;

/** 快照模板业务统一使用带端别的路由，由平台拦截器核验可信登录身份。 */
@RestController
@RequestMapping("/dim3d" + PLATFORM_SEGMENT + "/scene")
public class Dim3dSceneTemplateController {
    @Resource private Dim3dSceneService service;

    /** 运营超级管理员还须通过服务端全局资源维护权限，租户路由不开放此操作。 */
    @PostMapping("/template/lighting/commit") @PreAuthorize("@ss.hasAnyRoles('super_admin')")
    public CommonResult<Map<String,Object>> commitLighting(@PathVariable String dim3dPlatform,@RequestBody JsonNode body) {
        if (!"operation".equals(dim3dPlatform)) throw new cn.iocoder.wx.framework.common.exception.ServiceException(403,"仅运营美术入口可用");
        return CommonResult.success(service.commitLighting(body));
    }

    /** 从同一次采集的四包快照创建独立模板场景，仅运营超级管理员可提交。 */
    @PostMapping("/saveAsTemplateFromSnapshot") @PreAuthorize("@ss.hasAnyRoles('super_admin')")
    public CommonResult<Map<String, Object>> saveAsTemplateFromSnapshot(@RequestBody JsonNode body) {
        return CommonResult.success(service.saveAsTemplateFromSnapshot(body));
    }

    /** 从快照模板创建新的独立场景；模板正文只读，实例场景拥有自己的编号和首版修订。 */
    @PostMapping("/fromTemplate") @PreAuthorize("@ss.hasAnyRoles('super_admin','tenant_admin')")
    public CommonResult<Map<String, Object>> createFromTemplate(@RequestBody JsonNode body) {
        return CommonResult.success(service.createFromTemplate(body));
    }

    /** 快照目录只返回摘要，租户无需管理角色即可读取运营端已上线的记录。 */
    @GetMapping("/template/page")
    @PreAuthorize("isAuthenticated() and (@artResourceAccess.canReadTenantTemplateCatalog() or @ss.hasAnyRoles('super_admin','tenant_admin'))")
    public CommonResult<PageResult<Map<String, Object>>> templatePage(String templateName, String templateType, String category,
                                                                        String status, Integer pageNum, Integer pageSize) {
        return CommonResult.success(service.templatePage(templateName, templateType, category, status, pageNum, pageSize));
    }

    /** 编辑器确认应用后按运营模板目录编号读取可用发布版本，独立于普通场景和模板管理详情。 */
    @GetMapping(value="/template/application/{id}",params="!templateVersionNo")
    @PreAuthorize("isAuthenticated() and (@artResourceAccess.canReadTenantTemplateCatalog() or @ss.hasAnyRoles('super_admin','tenant_admin'))")
    public CommonResult<Map<String, Object>> templateApplication(@PathVariable String id) {
        return CommonResult.success(service.templateApplication(id));
    }

    /** 显式版本与缺省版本共用相同的权限边界和服务。 */
    @GetMapping(value="/template/application/{id}",params="templateVersionNo")
    @PreAuthorize("isAuthenticated() and (@artResourceAccess.canReadTenantTemplateCatalog() or @ss.hasAnyRoles('super_admin','tenant_admin'))")
    public CommonResult<Map<String,Object>> versionApplication(@PathVariable String id,@RequestParam Integer templateVersionNo) {
        return CommonResult.success(service.templateApplication(id,templateVersionNo));
    }

    @GetMapping(value="/template/info/{id}",params="templateVersionNo") @PreAuthorize("@ss.hasAnyRoles('super_admin','tenant_admin')")
    public CommonResult<Map<String,Object>> versionInfo(@PathVariable String id,@RequestParam Integer templateVersionNo,
                                                        @RequestParam(defaultValue="true") boolean includeRevision) {
        return CommonResult.success(service.templateInfo(id,includeRevision,templateVersionNo));
    }

    @GetMapping(value="/template/info/{id}",params="!templateVersionNo") @PreAuthorize("@ss.hasAnyRoles('super_admin','tenant_admin')")
    public CommonResult<Map<String, Object>> templateInfo(@PathVariable String id,
                                                         @RequestParam(defaultValue = "true") boolean includeRevision) {
        return CommonResult.success(includeRevision ? service.templateInfo(id) : service.templateInfo(id, false));
    }

    /** 编辑页按模板目录编号保存基础信息，复用现有模板管理角色和端别校验。 */
    @PutMapping("/template/edit/{id}") @PreAuthorize("@ss.hasAnyRoles('super_admin','tenant_admin')")
    public CommonResult<Void> editTemplate(@PathVariable String id, @RequestBody JsonNode body) {
        service.editTemplate(id, body);
        return CommonResult.success(null);
    }

    @PutMapping("/template/{status}/{id}") @PreAuthorize("@ss.hasAnyRoles('super_admin','tenant_admin')")
    public CommonResult<Boolean> templateStatus(@PathVariable String status, @PathVariable String id, @RequestParam(required = false) String reason) {
        service.changeTemplateStatus(id, status, reason); return CommonResult.success(true);
    }

    @PostMapping("/template/publish/{id}") @PreAuthorize("@ss.hasAnyRoles('super_admin','tenant_admin')")
    public CommonResult<Boolean> publishTemplate(@PathVariable String id, @RequestParam int versionNo, @RequestParam(required = false) String reason) {
        service.publishTemplate(id, versionNo, reason); return CommonResult.success(true);
    }

    @PostMapping("/template/rollback/{id}") @PreAuthorize("@ss.hasAnyRoles('super_admin','tenant_admin')")
    public CommonResult<Boolean> rollbackTemplate(@PathVariable String id, @RequestParam int versionNo, @RequestParam(required = false) String reason) {
        service.rollbackTemplate(id, versionNo, reason); return CommonResult.success(true);
    }

    @PostMapping("/template/share/{id}") @PreAuthorize("@ss.hasAnyRoles('super_admin','tenant_admin')")
    public CommonResult<Boolean> shareTemplate(@PathVariable String id, @RequestParam int versionNo, @RequestParam long targetTenantId,
                                               @RequestParam(required = false) String reason) {
        service.shareTemplate(id, versionNo, targetTenantId, reason); return CommonResult.success(true);
    }

    @DeleteMapping("/template/share/{id}") @PreAuthorize("@ss.hasAnyRoles('super_admin','tenant_admin')")
    public CommonResult<Boolean> revokeTemplateShare(@PathVariable String id, @RequestParam int versionNo, @RequestParam long targetTenantId,
                                                     @RequestParam(required = false) String reason) {
        service.revokeTemplateShare(id, versionNo, targetTenantId, reason); return CommonResult.success(true);
    }

    @DeleteMapping("/template/remove/{id}") @PreAuthorize("@ss.hasAnyRoles('super_admin','tenant_admin')")
    public CommonResult<Boolean> removeTemplate(@PathVariable String id, @RequestParam(required = false) String reason) {
        service.removeTemplate(id, reason); return CommonResult.success(true);
    }
}
