# 光照模板增量迁移

本批增量分为三维业务库和系统服务字典库两组。现场按运行数据源确定实际库名，两个服务可以连接不同的库。每个目标库分别记录版本、字符集、脚本摘要、执行位置、结构和行数，先在隔离副本演练。禁止把子目录脚本递归拼接后一并执行。

## 三维业务库

1. 核实已有场景、模板、版本、共享、票据、发布引用及美术批次结构，检查旧烘焙模型固定引用迁移 `002-baked-scene-model-pins.up.sql` 以及资源约束 `ck_dim3d_resource_ready`。旧整景开关不因安装光照模板而改变。
2. 暂停涉及新旧引用的写入，保存受影响表的受控一致性备份和恢复校验记录。按本目录的 001、002、003、004 正序执行。结构语句会隐式提交，发生失败先复核已完成的语句，再接续缺失部分。
3. 003 必须在独立连接中遇错即停。预检先校验历史发布快照与提交操作和平台，缺失或冲突时保持原表不动。回查保留的网页引用、旧票据、新的双平台唯一键和资源格式约束。切换到与结构匹配的三维服务再恢复写入。
4. 无新数据时按 004、003、002、001 倒序执行回退。已有美术资源、桌面引用或票据、版本、实例回执时，先保留结构和数据，回退兼容程序。禁止强删或忽略阻断继续执行。

## 系统服务字典库

迁移需暂停该类型的维护，并以单连接、遇错回滚的方式执行。先核实两张系统字典表、现有类型主键、状态及有效分类项。重复有效类型、停用类型须查明情况，正向脚本将拒绝覆盖。执行 [系统分类登记](system/001-lighting-category.up.sql) 后，类型 `dim3d_template_lighting` 应仅有一条有效且启用的记录，已有主键与元数据保留。再单独执行[五项光照分类](system/002-lighting-items.up.sql)，复核室外日景、室外晨昏、室外夜景、室内自然光、室内人工光的启用状态。原有未分类模板保留。脚本不改变行业和展厅字典。

如需回退，先在三维业务库确认无已分类的光照模板，再在字典库执行[五项分类回退](system/002-lighting-items.down.sql)，需要撤销类型时再执行 [系统分类回退](system/001-lighting-category.down.sql)。回退仅软删除本批登记、未经维护且没有有效分类项的类型。已有自定义类型或已开始使用的类型应保留。按系统服务已有字典缓存机制重新读取并验证分类查询。

以下两条查询在系统服务字典库分别执行。

```sql
SELECT id,name,type,status,creator,updater FROM wx_system_dict_type
WHERE type='dim3d_template_lighting' AND deleted=0;
SELECT id,label,value,status FROM wx_system_dict_data
WHERE dict_type='dim3d_template_lighting' AND deleted=0 ORDER BY sort,id;
```

以下查询在三维业务库执行，回退前结果须为零。

```sql
SELECT COUNT(*) FROM wx_3d_scene_template
WHERE template_type='LIGHTING' AND TRIM(category)<>'';
```
