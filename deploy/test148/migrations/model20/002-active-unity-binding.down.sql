-- 仅在停写且完整历史绑定仍符合原唯一键时执行。存在重复历史绑定时语句整体失败，保留现有索引与数据。
ALTER TABLE `wx_3d_resource`
  DROP INDEX `uk_dim3d_resource_unity_binding`,
  ADD UNIQUE KEY `uk_dim3d_resource_unity_binding` (`resource_scope`,`tenant_id`,`unity_project_key`,`unity_resource_id`),
  DROP COLUMN `unity_active_resource_id`;
