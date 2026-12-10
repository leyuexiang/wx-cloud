package cn.iocoder.wx.module.dimensions.service;

import cn.iocoder.wx.framework.security.core.LoginUser;
import cn.iocoder.wx.framework.security.core.util.SecurityFrameworkUtils;
import cn.iocoder.wx.framework.tenant.core.context.TenantContextHolder;
import cn.iocoder.wx.framework.common.exception.ServiceException;
import cn.iocoder.wx.module.system.api.permission.PermissionApi;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import jakarta.annotation.Resource;
import java.util.Objects;
import static cn.iocoder.wx.module.dimensions.exception.ArtResourceErrorCode.*;

/** 只使用已认证身份；全局资源所有者0与平台登录租户严格分开。 */
@Component
public class ArtResourceAccess {
    @Resource private PermissionApi permissions;
    @Value("${dim3d.resource.platform-tenant-id:0}") private long platformTenant;
    public record Actor(long user, long tenant) {}
    public Actor actor() {
        LoginUser user = SecurityFrameworkUtils.getLoginUser();
        if (user == null || user.getId() == null || user.getTenantId() == null || user.getTenantId() <= 0)
            throw new ServiceException(401, "请先登录");
        if (!Objects.equals(user.getTenantId(), TenantContextHolder.getTenantId()))
            throw ServiceException.of(INVALID_TENANT);
        return new Actor(user.getId(), user.getTenantId());
    }
    public void maintain(Actor actor, String scope, String owner) {
        // 复用既有运营身份修复，平台管理员在当前登录租户同样可维护个人模型。
        boolean platformAdministrator = isPlatformAdministrator(actor);
        boolean allowed = "GLOBAL_SYSTEM".equals(scope) && "0".equals(owner) && platformAdministrator;
        if (!allowed && "TENANT_SHARED".equals(scope) && Long.toString(actor.tenant()).equals(owner))
            allowed = platformAdministrator || Boolean.TRUE.equals(permissions.hasAnyRoles(actor.user(), "tenant_admin").getCheckedData());
        if (!allowed) throw ServiceException.of(ADMIN_REQUIRED);
    }

    /** 新版 Unity 发布入口按认证端固定归属，平台身份与公共所有者分开。 */
    String unityModelScope(Actor actor) {
        return isPlatformTenant(actor.tenant()) ? "GLOBAL_SYSTEM" : "TENANT_SHARED";
    }

    /** 跨租户目录及授权复用平台租户与超级管理员角色的双重检查。 */
    public boolean isPlatformAdministrator(Actor actor) {
        return isPlatformTenant(actor.tenant())
                && Boolean.TRUE.equals(permissions.hasAnyRoles(actor.user(), "super_admin").getCheckedData());
    }

    boolean isPlatformTenant(long tenant) { return platformTenant > 0 && tenant == platformTenant; }

    /** 租户登录即具备模板摘要查询权限，运营账号继续使用原管理权限。 */
    public boolean canReadTenantTemplateCatalog() {
        return !isPlatformTenant(actor().tenant());
    }

    /** 目录所有者由服务配置提供，缺少运营租户时拒绝查询，避免误读全局资源租户或调用方数据。 */
    long templateCatalogOwner() {
        if (platformTenant <= 0) throw new ServiceException(503, "运营模板目录暂不可用");
        return platformTenant;
    }

    /** 路由只声明要访问的端；权限由令牌一致的登录租户判定，公共资源租户 0 不参与登录。 */
    public void requireDim3dPlatform(String platform) {
        String authenticatedPlatform = isPlatformTenant(actor().tenant()) ? "operation" : "tenant";
        if (!authenticatedPlatform.equals(platform)) {
            throw new ServiceException(403, "当前登录身份无权访问该三维平台入口");
        }
    }
}
