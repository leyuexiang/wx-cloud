# 基础美术资源多入口产物集合同（BAR-01）

日期：2026-12-09。版本：`wx.artifact-set.v1`。状态：产物描述合同及双端校验已本地实现；不代表批量接口、存储去重或数据库发布已经上线。机器结构见 [JSON 模式](artifact-set.schema.json)，规范摘要夹具见 [模型](artifact-set-fixtures/models/artifact-set.json)和[原生场景](artifact-set-fixtures/scene/artifact-set.json)。

## 职责与身份

一个产物集保存同一次美术构建的完整物理文件、原生根清单、包图、资源目录和可选的源场景技术节点文件。多个资源入口共享这份文件计划，不按模型复制整套文件。它不是业务项目、业务实例、权限对象或整个资源库的发布版本。

`sourceNamespace + entries[].sourceKey` 用于后续来源映射；服务端再与可信归属联合确定映射范围，不能把客户端命名空间当作租户授权。资源 ID、显示名、分类、预期修订及发布组放在后续资源绑定请求，不进入产物集文件身份。更换分类不会要求重新打包。

## 字段与摘要

根对象只允许以下字段，全部必填：

| 字段 | 规则 |
| --- | --- |
| `schemaVersion` | 固定 `wx.artifact-set.v1` |
| `sourceNamespace` | 1～128 个 ASCII 字母、数字、点、下划线、短横线或斜杠，规范分段 |
| `contentFormat` | 固定 `unity.assetbundle.v1` |
| `platform` | `WebGL` 或 `StandaloneWindows64`，表示真实构建平台；存储支持不等于现有上传端点或 Player 已支持 |
| `unityVersion` / `appCompatibility` | 非空字符串，最多 128 字符；精确技术兼容信息 |
| `releaseManifestPath` | 原始生产发布清单路径，原始字节保留 |
| `catalogPath` / `packManifestPath` / `nativeManifestPath` | 原始资源目录、包图及完整原生根清单路径 |
| `entries` | 1～4096 项，以 `sourceKey` 序号排序；每项只有 `sourceKey,kind,packId,assetName`，场景项另有 `sceneNodesPath` |
| `files` | 1～4096 项，以 ASCII 路径排序；每项只有 `path,size,sha256`。大小是正十进制字符串，摘要为 64 位小写 SHA-256 |
| `contentHash` | 对根对象移除此字段后按规范序列化计算 SHA-256 |

所有对象属性按序号排列，数组按上述规则排列，紧凑 UTF-8、无字节顺序标记（BOM）。`entries` 中首版支持源目录类型 `Model/Scene/Sprite/Texture/Material/LightingManifest`，对应 `MODEL/SCENE/SPRITE/TEXTURE/MATERIAL/LIGHTING`。物理产物记录候选入口，不自动为每个依赖资产新建资源目录条目。

产物清单固定叫 `artifact-set.json`，不把自身列入 `files`，也不能把该名称当作目录。原始发布清单、资源目录、包图、原生根清单、全部物理包及场景节点文件构成精确文件集。文件声明不能存在重复、大小写碰撞、文件／目录冲突、路径越界或无关文件。生成器拒绝源和输出路径中的目录联接或符号链接，快照只写 D 盘构建根下的全新独立目录。

单个 Web AB 不超过项目 64 MiB 门槛，Windows AB 不超过 2 GiB；总文件字节不超过 4 GiB；JSON 及原生根清单不超过 4 MiB。不同平台不会通过改写字段相互冒充。

## 关联与完整性检查

1. 原始发布清单中的平台、Unity 版本、兼容、目录／包图／原生根路径及其大小、摘要必须与产物描述一致；禁止夹带代码发布清单。
2. 原始包图、资源目录平台与技术来源一致。包文件路径唯一，文件大小、SHA-256 与产物文件声明一致。包图无重复依赖、悬空或循环，并包含完整原生传递闭包，不能以直接依赖代替 `GetAllDependencies` 的结果。双端沿拓扑顺序合并位集，避免按每个模型重复遍历图。
3. 每个目录资源精确映射到包内完整资产路径，依赖集合与所属包一致；源键及包内入口定位唯一。产物入口集合与源目录资源集合一致，不能偷偷增删或替换模型入口。
4. 场景项使用单独入口包且指向 `Assets/` 下的 `.unity` 资产，场景路径最多 150 字符，节点文件中的 `scenePath` 与其一致；同包不能混入普通资产。节点只是源资产技术定位，不包含消费者业务实例数据。现有 `scene-nodes.json` 的稳定 ID／层级规则沿用。
5. 生成器流式校验并且只复制每个唯一文件一次。校验器验证实际元数据原文摘要，文件字节完整性与原生加载由相应存储／Player 边界进一步验证，不能把结构校验当成画面验收。

## 后续接入边界

旧 `wx.art-resource.v1` 不新增字段、不放松唯一入口校验，不能把 `artifact-set.json` 直接交给旧单资源提交端点。[来源绑定与发布计划合同](publish-plan-contract.md)已描述可信归属、来源映射、独立资源 ID、目录并发及组请求／回执。后续批次必须校验可信归属、上传缺失文件，再将资源绑定到不可变产物摘要和明确入口；组提交、必要目录、修订冲突、保留引用及下载授权另有实现退出条件。

模型附属灯光的资源绑定、多个场景同时装配和任意资产的产品可编辑性不由本描述自动开放；这里保存完整源产物，消费能力由后续专用绑定校验与加载适配器决定。

纯结构夹具只保存元数据，不包含可加载 AB。真实生产产物的快照生成、三语言摘要互验和已执行的检查见 [BAR-01 续验证据](../../../../Unity/jtyf-dts-webgpu/docs/evidence/base-art-contract-20261209/README.md#多入口产物集合同与实现续验)。
