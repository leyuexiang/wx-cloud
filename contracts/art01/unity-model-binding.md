# Unity 工作台模型绑定与发布接口

接口根路径为 /admin-api/dim3d/，认证与已有单资源事务相同。登录令牌与租户头由现有认证体系校验。

## 单模型申请及恢复

提交到 POST resource-operations/unity。创建正文含 operationId、operationType 为 CREATE、metadata（resourceName、resourceType 为 MODEL、assetName）、unityProjectKey、unityResourceId 和 unityPrefabGuid。替换正文含 operationId、operationType 为 REPLACE、resourceId、expectedRevision 及相同三个绑定字段。操作编号是小写 UUID。项目键长 1～64，仅接受英文字母、数字、点、下划线和连接符。Unity 本地编号是包含零的规范十进制字符串；服务器资源编号为正十进制字符串；两者使用不同字段。预制体资产标识为 32 位十六进制文本。

创建与替换分别检查 dim3d:model:add、dim3d:model:edit 及原有资源维护权限。认证运营端使用 GLOBAL_SYSTEM 和所有者 0；认证租户端使用 TENANT_SHARED 和登录租户编号。相同范围和项目的获授权账号共用绑定，操作编号持有历史调用人的审计身份，只有原操作者能重放。普通资源操作响应保持原字段集合，Unity 操作响应补充 resourceScope。

后续沿用原操作查询、上传签发及提交子接口。新入口在资源行上保存来源与绑定，数据库唯一键裁决并发同号。已绑定返回 2030001022，预制体不符返回 2030001023，目标没有可维护目录返回 2030001024。修订竞争返回 2030001003。替换在申请和提交两处复核归属、目标、版本与权限。冻结后复用已读取的受控资源目录，将唯一模型入口的模型键、legacyId、项目键与预制体标识和操作记录逐项比对。

删除事务提交后释放本地编号，保留历史资源、目录和修订的原身份。沿用原本地编号新建时分配新的服务器资源编号；尚未完成的上传仍占用有效绑定。恢复已删除资源时使用原绑定，若已有有效资源占用该编号，则返回 2030001025 并保留原删除状态。

## 共享物理包与多模型引用（MODEL-20）

新版 Unity 创建和替换正文必须附带 `sharedPackageId`、`sharedPackagePath` 与 `modelData`（`modelName`、`category`、`assetName`）。旧版逐模型包操作正文不再接受；现有 Unity 模型由工作台重新上传，并按已有绑定逐项替换到共享包格式。现有模型数据不自动回填共享包关系。

工作台先调用 `POST resource-packages/unity`，正文为 `operationType`、`unityProjectKey`、`packageSha256`、`packageSize`、`platform` 和 `appCompatibility`。后端从当前登录会话确定资源归属，以归属、Unity 项目、平台、兼容标识及包摘要查找唯一包记录。首次登记返回 `packageId`、限时 `uploadUrl` 和 `uploadRequired=true`；同内容且已就绪的记录返回同一 `packageId`、`status=READY` 及 `uploadRequired=false`。首次 PUT 后调用 `POST resource-packages/{packageId}/complete`，服务端回读大小和摘要并冻结包对象。

同包多个模型的资源修订分别引用同一个 `wx_3d_resource_package` 记录和对象路径。每个模型仍持有独立资源编号、操作、入口清单、目录信息、封面及修订。共享包编号使用规范通用唯一标识符（UUID）。单体预制体入口包含模型及其普通依赖，烘焙场景上传和加载另行设计。`POST resource-operations/{operationId}/upload-targets` 正文包含原有 `files` 与逻辑 `sharedPackagePath`；对应共享包文件目标返回 `{path, reused: true}`，不返回 PUT 地址。其他清单和目录文件按单资源操作签发上传地址，提交时包文件从该资源操作冻结文件中排除。

提交仍逐模型调用原单资源 `commit` 接口。替换时 `modelData` 的名称与分类、提交封面及当前修订在同一事务中更新；对象包摘要相同只复用已存包文件。一个共享包路径可被多个模型资源引用，但后端没有多资源批量发布或跨模型原子回滚接口。普通读取和场景发布的固定修订下载都按资源快照中的逻辑包路径解析到共享对象路径。

超时仍保留申请号和文件计划。GET resource-operations/{operationId} 返回 EXPIRED 时，原操作者重放先前的完整 POST resource-operations/unity 正文。服务端原位续期；已提交操作只返回原回执。VERIFYING 时继续查询，已有提交载荷可在原校验租约结束后重新接管。需要再传文件时重新获取上传签名。替换发生 CONFLICT 时重新匹配并分配新操作号。CREATE 的文件一旦 COMMITTED，使用原资源编号及同一模型表单补登 POST model/add。原目录登记在资源行锁下识别同一文件与同一表单，重复请求沿用原目录。

## 替换发布封面

新版工作台创建替换操作时固定第三步的预览图，复用原图片上传接口取得编号并落盘。向原 `POST resource-operations/{operationId}/commit` 提交时，在文件清单摘要等既有字段之外附上 `coverImageId`（正十进制字符串）。服务端仅在通过绑定校验的 Unity 模型替换中接收该字段，并在同一事务内按原目录归属校验和绑定图片、更新封面、推进文件修订及写入回执。重复提交使用同一正文，旧操作省略该字段时保留目录原封面。新版工作台需连接支持该字段的后端，无需迁移数据库。

## 批量查找

提交到 POST resources/unity-bindings/match。正文为 { unityProjectKey, items: [{ unityResourceId, unityPrefabGuid }] }，每批 1～500 项。调用者须具备 dim3d:model:edit 及其归属的资源维护权限。结果的 data.items 保持输入顺序，每项包含 unityResourceId、unityPrefabGuid、status。MATCHED 还包含 resourceId 及 currentRevision，两者均为字符串。MISSING 表示该归属与项目没有有效绑定，含资源已删除的情况；BINDING_CONFLICT 表示本地号已归属于其他预制体；UNAVAILABLE 表示有效绑定尚无可维护的就绪目录。后三种不返回资源编号或修订。

## 网页读取及历史结构

模型分页、详情、文件详情与文件访问沿用原权限，按已授权文件关联补充 uploadSource、contentFormat 和当前 revision。模型目录编号、服务器文件编号和 Unity 本地编号仍是独立字段。网页来源公开为 WEB，数据库沿用既有 WEB_UPLOAD 值。Unity 来源公开为 UNITY_EDITOR。未分类历史来源按缺省处理。受管格式沿用 unity.assetbundle.v1、model.gltf.v1、model.glb.v1，当前资源描述和固定修订签发合同不变。原生资源允许既有目录资料维护，文件替换从 Unity 工作台进行并保留原文件和目录关联。

[数据库增量及审计](../../deploy/test148/migrations/model19/README.md)

删除后重新上传需要在停写窗口先应用[有效绑定增量](../../deploy/test148/migrations/model20/002-active-unity-binding.up.sql)，再启动新版三维服务。增量只调整索引及其生成列，原绑定字段与历史数据保持原值。产生同号历史记录后，旧唯一键无法重建，应保留新结构并向前修复。
