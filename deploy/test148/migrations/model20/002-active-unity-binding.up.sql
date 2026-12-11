-- 只有未删除的资源占用项目内本地编号。生成列保留原绑定数据，已删除行在索引中使用 NULL。
-- 在停写窗口备份并演练后执行；同一条结构变更替换索引，避免并发写入失去唯一约束。
ALTER TABLE `wx_3d_resource`
  ADD COLUMN `unity_active_resource_id` bigint unsigned
    GENERATED ALWAYS AS (CASE WHEN `del_flag` = '0' THEN `unity_resource_id` ELSE NULL END) VIRTUAL
    COMMENT '仅有效资源占用的 Unity 本地编号',
  DROP INDEX `uk_dim3d_resource_unity_binding`,
  ADD UNIQUE KEY `uk_dim3d_resource_unity_binding` (`resource_scope`,`tenant_id`,`unity_project_key`,`unity_active_resource_id`);
