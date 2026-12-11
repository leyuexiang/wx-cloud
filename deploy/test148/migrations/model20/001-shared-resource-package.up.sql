-- MODEL-20：Unity 物理包按内容身份登记一次，模型资源当前修订可共同引用同一包对象。
-- 仅作为后续获授权数据库迁移的增量脚本；执行前须备份、演练并确认两库结构一致。
CREATE TABLE `wx_3d_resource_package` (
  `id` char(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '服务端分配的共享包编号',
  `resource_scope` varchar(20) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT 'GLOBAL_SYSTEM/TENANT_SHARED',
  `tenant_id` varchar(20) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '共享范围所有者；全局资源固定为0',
  `unity_project_key` varchar(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT 'Unity工程稳定标识',
  `platform` varchar(20) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '播放器目标平台',
  `app_compatibility` varchar(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_as_cs NOT NULL COMMENT '应用及运行环境兼容标识',
  `package_sha256` char(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '服务端核对后的物理包摘要',
  `package_size` bigint unsigned NOT NULL COMMENT '物理包字节数',
  `storage_prefix` varchar(512) NOT NULL COMMENT '服务端分配的共享对象前缀',
  `object_path` varchar(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '共享包对象键',
  `upload_state` varchar(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'UPLOADING' COMMENT 'UPLOADING/READY',
  `operator_id` bigint NOT NULL COMMENT '首次登记的认证操作人，仅作审计',
  `create_time` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '包记录创建时间',
  `ready_time` datetime(3) DEFAULT NULL COMMENT '包摘要核验并冻结时间',
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_3d_package_identity` (`resource_scope`,`tenant_id`,`unity_project_key`,`platform`,`app_compatibility`,`package_sha256`),
  KEY `idx_3d_package_state_time` (`upload_state`,`create_time`),
  CONSTRAINT `ck_3d_package_scope` CHECK (`resource_scope` IN ('GLOBAL_SYSTEM','TENANT_SHARED')),
  CONSTRAINT `ck_3d_package_owner` CHECK (
    (`resource_scope`='GLOBAL_SYSTEM' AND BINARY `tenant_id`=BINARY '0') OR
    (`resource_scope`='TENANT_SHARED' AND REGEXP_LIKE(`tenant_id`,'^[1-9][0-9]{0,18}$','c') AND CAST(`tenant_id` AS UNSIGNED)<=9223372036854775807)),
  CONSTRAINT `ck_3d_package_target` CHECK (`platform`='WebGL' AND CHAR_LENGTH(`app_compatibility`)>0),
  CONSTRAINT `ck_3d_package_payload` CHECK (`package_size`>0 AND `package_size`<=2147483648 AND REGEXP_LIKE(`package_sha256`,'^[0-9a-f]{64}$','c')),
  CONSTRAINT `ck_3d_package_state` CHECK (`upload_state` IN ('UPLOADING','READY')),
  CONSTRAINT `ck_3d_package_ready` CHECK (`upload_state`<>'READY' OR `ready_time` IS NOT NULL)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_as_cs COMMENT='一次存储的Unity物理包，可由多个模型资源修订引用';

-- 现有 Unity 模型由工作台重新上传并替换后自然写入共享包编号；迁移不回填旧包身份，也不承诺旧单模型包兼容。
ALTER TABLE `wx_3d_resource`
  ADD COLUMN `shared_package_id` char(36) CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL COMMENT '当前资源修订引用的共享Unity物理包',
  ADD COLUMN `shared_package_path` varchar(512) DEFAULT NULL COMMENT '清单中的逻辑包路径；多个资源可映射到同一物理对象',
  ADD KEY `idx_3d_resource_shared_package` (`shared_package_id`),
  ADD CONSTRAINT `fk_3d_resource_shared_package` FOREIGN KEY (`shared_package_id`)
    REFERENCES `wx_3d_resource_package` (`id`) ON DELETE RESTRICT,
  ADD CONSTRAINT `ck_3d_resource_shared_package_pair` CHECK (
    (`shared_package_id` IS NULL AND `shared_package_path` IS NULL) OR
    (`shared_package_id` IS NOT NULL AND `shared_package_path` IS NOT NULL AND CHAR_LENGTH(`shared_package_path`)>0));
