-- MODEL-19：仅增量添加 Unity 本地模型绑定。来源列沿用 MARKET-01。
-- 旧行三个新字段均为空，应用可先部署结构，再更新服务和客户端。
ALTER TABLE wx_3d_resource
  ADD COLUMN unity_project_key varchar(64) CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL COMMENT '随 Unity 工程持久保存的项目标识',
  ADD COLUMN unity_resource_id bigint unsigned DEFAULT NULL COMMENT '构建清单中的 Unity 本地编号',
  ADD COLUMN unity_prefab_guid char(32) CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL COMMENT '预制体资产唯一标识',
  ADD UNIQUE KEY uk_dim3d_resource_unity_binding (resource_scope,tenant_id,unity_project_key,unity_resource_id),
  ADD CONSTRAINT ck_dim3d_resource_unity_binding CHECK (
    (unity_project_key IS NULL AND unity_resource_id IS NULL AND unity_prefab_guid IS NULL)
    OR (unity_project_key IS NOT NULL AND unity_resource_id IS NOT NULL AND unity_prefab_guid IS NOT NULL
        AND resource_scope IS NOT NULL AND tenant_id IS NOT NULL
        AND resource_type IS NOT NULL AND resource_type='MODEL'
        AND upload_source IS NOT NULL AND upload_source='UNITY_EDITOR'
        AND REGEXP_LIKE(unity_project_key,'^[A-Za-z0-9._-]{1,64}$','c')
        AND unity_resource_id<=9223372036854775807
        AND REGEXP_LIKE(unity_prefab_guid,'^[0-9a-f]{32}$','c')));
