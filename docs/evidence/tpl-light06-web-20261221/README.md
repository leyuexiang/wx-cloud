# 主站网页探针预检 TPL-LIGHT-06-WEB

2026-12-21 复用[今早部署](../tpl-light06-20261221/README.md)的 06156155a692af76e3ad1aa0a948ab05f6f10af1，实际程序安全散列算法 256 位摘要（SHA-256）为 59fcd866580a41e47ac75c5c8513a89ffe210831067e7eafccc7255aa94acbd4。主库 wx_editor 无迁移，未换播放器。

148 主三维实例 wx-editor-dimensions 在北京时间 15:12:29 重启。仅在 /opt/wx/editor-test148/releases/scene04-main-20261204/dimensions.yaml 的 dim3d 下新增 lighting 和网页配置。回退时移除这两行，对照 before.sha256 后重启主实例，复验仅公告基础颜色。容器与宿主摘要一致。

    dim3d.lighting.web-verified=baked-color+light-probes@local,baked-color+reflection-probes@local,baked-color+light-probes+reflection-probes@local

- 实际包离线验证网页四种组合，桌面拒绝三种探针组合。主网关 12522 和工作台默认入口 https://192.168.10.247:8443 均由一种变为四种，跨平台交集仍只有基础颜色，无地理方向。匿名业务码 401，登录、查询、注销均为 200。单平台、内联清单开启，上限 67108864 字节。三套服务健康。
- 数据盘清理本批解包与验证类共 198266880 字节及脚本、证书，保留 /home/wx-editor-web148/releases/tpl-light06-web-20261221-1505 的摘要和脱敏回执。系统盘可用 12066725888 → 12052004864 字节（84%），数据盘 555853234176 → 555851366400（39%）。清理后复验正式入口、配置摘要和主服务健康。
- 未操作用户工作台或写入共享模型。正式提交和画面待验。
