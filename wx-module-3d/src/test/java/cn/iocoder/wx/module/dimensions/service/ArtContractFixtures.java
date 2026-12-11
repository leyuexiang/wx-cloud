package cn.iocoder.wx.module.dimensions.service;

import java.nio.file.Files;
import java.nio.file.Path;

/** 从测试工作目录向上定位版本化合同，兼容模块级构建和仓库根目录启动。 */
final class ArtContractFixtures {
    private ArtContractFixtures() {}

    static Path repositoryFile(String relativePath) {
        for (Path dir = Path.of("").toAbsolutePath(); dir != null; dir = dir.getParent()) {
            Path candidate = dir.resolve(relativePath);
            if (Files.exists(candidate)) return candidate;
        }
        throw new IllegalStateException("缺少版本化测试夹具：" + relativePath);
    }
}
