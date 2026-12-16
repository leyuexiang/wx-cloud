package cn.iocoder.wx.module.dimensions.controller.admin;

import cn.iocoder.wx.framework.common.pojo.CommonResult;
import cn.iocoder.wx.module.dimensions.service.ArtResourceService;
import jakarta.annotation.Resource;
import org.springframework.web.bind.annotation.*;

/** 资源读取及单资源事务接口；所有授权和摘要校验均在服务端执行。 */
@RestController
@RequestMapping("/dim3d")
public class ArtResourceController {
    @Resource private ArtResourceService service;
    @Resource private cn.iocoder.wx.module.dimensions.service.ArtResourceManifestVerifier parser;
    @Resource private cn.iocoder.wx.module.dimensions.service.ArtResourceTransactionService transaction;
    @Resource private cn.iocoder.wx.module.dimensions.service.ArtResourcePackageService packages;
    @GetMapping("/resources")
    public CommonResult<?> page(@RequestParam(defaultValue="1") int pageNum,@RequestParam(defaultValue="20") int pageSize) {
        return CommonResult.success(service.page(pageNum,pageSize));
    }
    @GetMapping("/resources/{resourceId}/current")
    public CommonResult<?> current(@PathVariable String resourceId, @RequestParam(required=false) String acceptedFormats){
        return CommonResult.success(service.current(resourceId, acceptedFormats));
    }
    @GetMapping("/resources/{resourceId}/file")
    public CommonResult<?> file(@PathVariable String resourceId,@RequestParam String revision,@RequestParam String contentHash,@RequestParam String path){
        return CommonResult.success(service.file(resourceId,revision,contentHash,path));
    }
    @PostMapping("/resource-operations")
    public CommonResult<?> create(@RequestBody byte[] body){return CommonResult.success(service.create(parser.parse(body)));}
    /** 新版 Unity 编辑器按可信登录端首次创建，或以已匹配的稳定绑定申请替换。 */
    @PostMapping("/resource-operations/unity")
    public CommonResult<?> createUnity(@RequestBody byte[] body) {
        return CommonResult.success(service.createUnity(parser.parse(body)));
    }

    /** 批量解析本地模型的当前修订，沿用模型编辑权限及资源范围维护权限。 */
    @PostMapping("/resources/unity-bindings/match")
    public CommonResult<?> matchUnity(@RequestBody byte[] body,@RequestParam(defaultValue="false") boolean includeLightingSource) {
        return CommonResult.success(service.matchUnity(parser.parse(body),includeLightingSource));
    }

    /** 按归属、项目、兼容身份和包摘要登记一次物理包；摘要命中时复用现有对象路径。 */
    @PostMapping("/resource-packages/unity")
    public CommonResult<?> ensureUnityPackage(@RequestBody byte[] body) {
        return CommonResult.success(packages.ensureUnity(parser.parse(body)));
    }

    /** 回读并冻结登记包的二进制对象；模型资源各自通过原单资源事务引用此包。 */
    @PostMapping("/resource-packages/{packageId}/complete")
    public CommonResult<?> completeUnityPackage(@PathVariable String packageId, @RequestBody byte[] body) {
        return CommonResult.success(packages.completeUnity(packageId, parser.parse(body)));
    }

    @GetMapping("/resource-operations/{operationId}")
    public CommonResult<?> operation(@PathVariable String operationId){return CommonResult.success(service.operation(operationId));}
    @PostMapping("/resource-operations/{operationId}/cancel")
    public CommonResult<?> cancel(@PathVariable String operationId){return CommonResult.success(service.cancel(operationId));}
    @PostMapping("/resource-operations/{operationId}/upload-targets")
    public CommonResult<?> upload(@PathVariable String operationId,@RequestBody byte[] body){return CommonResult.success(transaction.uploadTargets(operationId,parser.parse(body)));}
    @PostMapping("/resource-operations/{operationId}/commit")
    public CommonResult<?> commit(@PathVariable String operationId,@RequestBody byte[] body){return CommonResult.success(transaction.commit(operationId,parser.parse(body)));}
}
