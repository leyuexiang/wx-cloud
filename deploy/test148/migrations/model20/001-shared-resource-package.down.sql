-- 仅在全部模型当前指针及历史操作快照不再引用共享包，且确认没有固定发布依赖后执行。
-- 本回退脚本不会删除对象存储中的包文件。
ALTER TABLE `wx_3d_resource`
  DROP FOREIGN KEY `fk_3d_resource_shared_package`,
  DROP CHECK `ck_3d_resource_shared_package_pair`,
  DROP INDEX `idx_3d_resource_shared_package`,
  DROP COLUMN `shared_package_path`,
  DROP COLUMN `shared_package_id`;
DROP TABLE `wx_3d_resource_package`;
