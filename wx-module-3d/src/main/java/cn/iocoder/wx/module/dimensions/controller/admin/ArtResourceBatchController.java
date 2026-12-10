package cn.iocoder.wx.module.dimensions.controller.admin;

import cn.iocoder.wx.framework.common.pojo.CommonResult;
import cn.iocoder.wx.framework.common.exception.ServiceException;
import cn.iocoder.wx.module.dimensions.service.ArtResourceBatchService;
import cn.iocoder.wx.module.dimensions.service.ArtResourceManifestVerifier;
import jakarta.annotation.Resource;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.*;
import java.io.IOException;

/** 批次管理仍走真实认证及资源范围；有界读取避免 MVC 在校验前分配无界请求体。 */
@RestController
@RequestMapping("/dim3d/resource-batches")
public class ArtResourceBatchController {
    @Resource private ArtResourceBatchService batches;
    @Resource private ArtResourceManifestVerifier json;
    @PostMapping
    public CommonResult<?> prepare(HttpServletRequest request) { return CommonResult.success(batches.prepare(body(request, ArtResourceBatchService.MAX_REQUEST_BYTES))); }
    @GetMapping("/sources")
    public CommonResult<?> sources(@RequestParam String resourceScope, @RequestParam String sourceNamespace, @RequestParam(defaultValue="") String after) {
        return CommonResult.success(batches.sources(resourceScope, sourceNamespace, after));
    }
    @GetMapping("/capabilities")
    public CommonResult<?> capabilities() { return CommonResult.success(batches.capabilities()); }
    @GetMapping("/{operationId}")
    public CommonResult<?> query(@PathVariable String operationId) { return CommonResult.success(batches.query(operationId)); }
    @PostMapping("/{operationId}/upload-targets")
    public CommonResult<?> targets(@PathVariable String operationId, HttpServletRequest request) {
        return CommonResult.success(batches.uploadTargets(operationId, json.parse(body(request, 64 * 1024))));
    }
    @PostMapping("/{operationId}/groups/{groupId}/commit")
    public CommonResult<?> commit(@PathVariable String operationId, @PathVariable String groupId, HttpServletRequest request) {
        return CommonResult.success(batches.commit(operationId, groupId, json.parse(body(request, 1024))));
    }
    @PostMapping("/{operationId}/cancel")
    public CommonResult<?> cancel(@PathVariable String operationId) { return CommonResult.success(batches.cancel(operationId)); }
    private static byte[] body(HttpServletRequest request, int maximum) {
        try {
            byte[] bytes = request.getInputStream().readNBytes(maximum + 1);
            if (bytes.length == 0 || bytes.length > maximum) throw new ServiceException(400, "资源请求为空或超过本步骤限制");
            return bytes;
        } catch (IOException error) { throw new ServiceException(400, "资源请求读取失败"); }
    }
}
