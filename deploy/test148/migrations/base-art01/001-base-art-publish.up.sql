-- BAR-03 新环境／增量共用结构。执行前停写并备份；本脚本不迁移旧来源或删除历史对象。
-- 新建表不使用 IF NOT EXISTS，结构冲突必须先审计，不能静默沿用未知结构。
CREATE TABLE wx_3d_art_namespace (
 domain_id CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 source_namespace VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 resource_scope VARCHAR(20) NOT NULL,
 tenant_id VARCHAR(20) NOT NULL,
 policy_key VARCHAR(128) NOT NULL,
 PRIMARY KEY(domain_id, source_namespace)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE wx_3d_art_source (
 domain_id CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 source_namespace VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 source_key VARCHAR(512) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 resource_id BIGINT NOT NULL,
 directory_id BIGINT NOT NULL,
 mapping_state VARCHAR(16) NOT NULL,
 reserved_operation_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin,
 resource_kind VARCHAR(20) NOT NULL,
 artifact_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin,
 pack_id VARCHAR(512),
 asset_name VARCHAR(512),
 PRIMARY KEY(domain_id, source_namespace, source_key),
 UNIQUE KEY uk_art_source_resource(resource_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE wx_3d_art_operation (
 id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY,
 domain_id CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 source_namespace VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 resource_scope VARCHAR(20) NOT NULL,
 tenant_id VARCHAR(20) NOT NULL,
 operator_id BIGINT NOT NULL,
 plan_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 artifact_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 request_json LONGTEXT NOT NULL,
 file_plan_json LONGTEXT NOT NULL,
 status VARCHAR(16) NOT NULL,
 expires_at BIGINT NOT NULL,
 created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
 KEY idx_art_operation_domain(domain_id, source_namespace)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE wx_3d_art_group (
 operation_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 group_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 status VARCHAR(16) NOT NULL,
 attempt_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin,
 lease_until BIGINT,
 error_code VARCHAR(64),
 receipt_json LONGTEXT NOT NULL,
 PRIMARY KEY(operation_id, group_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE wx_3d_art_object (
 domain_id CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 sha256 CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 object_size BIGINT NOT NULL,
 storage_prefix VARCHAR(512) NOT NULL,
 relative_path VARCHAR(512) NOT NULL,
 created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
 PRIMARY KEY(domain_id, sha256, object_size)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE wx_3d_art_binding (
 resource_id BIGINT NOT NULL,
 revision BIGINT NOT NULL,
 domain_id CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 artifact_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 source_namespace VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 source_key VARCHAR(512) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 pack_id VARCHAR(512) NOT NULL,
 asset_name VARCHAR(512) NOT NULL,
 manifest_prefix VARCHAR(512) NOT NULL,
 manifest_path VARCHAR(512) NOT NULL,
 manifest_sha256 CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 content_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 PRIMARY KEY(resource_id, revision),
 KEY idx_art_binding_artifact(domain_id, artifact_hash)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 同域的历史原生包 ID 不允许指向不同字节，旧实例仍可能持有早期修订。
CREATE TABLE wx_3d_art_pack_identity (
 domain_id CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 pack_id VARCHAR(512) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 sha256 CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 PRIMARY KEY(domain_id, pack_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 保留原值，只扩大已在跨端合同明确的文本长度。
ALTER TABLE wx_3d_resource MODIFY asset_name VARCHAR(512) NOT NULL COMMENT '资源文件名称';
ALTER TABLE wx_3d_model MODIFY model_name VARCHAR(150) NOT NULL COMMENT '模型名称';
ALTER TABLE wx_3d_model MODIFY category VARCHAR(128) NOT NULL COMMENT '模型分类字典值';

-- 原 READY 约束只接受 WebGL。新增格式可明确发布 Windows 原生产物，旧格式仍保持原平台门禁。
ALTER TABLE wx_3d_resource DROP CHECK ck_dim3d_resource_ready;
ALTER TABLE wx_3d_resource ADD CONSTRAINT ck_dim3d_resource_ready CHECK (
 content_state <> 'READY' OR (
  resource_scope IS NOT NULL AND current_revision > 0 AND current_operation_id IS NOT NULL
  AND storage_prefix IS NOT NULL AND CHAR_LENGTH(storage_prefix) > 0
  AND manifest_path IS NOT NULL AND CHAR_LENGTH(manifest_path) > 0
  AND manifest_sha256 IS NOT NULL AND content_hash IS NOT NULL
  AND content_format IS NOT NULL AND CHAR_LENGTH(content_format) > 0
  AND platform IS NOT NULL AND (
   CAST(platform AS BINARY) = CAST('WebGL' AS BINARY) OR (
    CAST(content_format AS BINARY) = CAST('unity.assetbundle-set.v1' AS BINARY)
    AND CAST(platform AS BINARY) = CAST('StandaloneWindows64' AS BINARY)
   )
  ) AND app_compatibility IS NOT NULL AND CHAR_LENGTH(app_compatibility) > 0
 )
);

ALTER TABLE wx_3d_art_source ADD CONSTRAINT fk_art_source_resource FOREIGN KEY(resource_id) REFERENCES wx_3d_resource(id);
ALTER TABLE wx_3d_art_source ADD CONSTRAINT fk_art_source_namespace FOREIGN KEY(domain_id,source_namespace) REFERENCES wx_3d_art_namespace(domain_id,source_namespace);
ALTER TABLE wx_3d_art_source ADD CONSTRAINT fk_art_source_operation FOREIGN KEY(reserved_operation_id) REFERENCES wx_3d_art_operation(id);
ALTER TABLE wx_3d_art_group ADD CONSTRAINT fk_art_group_operation FOREIGN KEY(operation_id) REFERENCES wx_3d_art_operation(id);
ALTER TABLE wx_3d_art_binding ADD CONSTRAINT fk_art_binding_resource FOREIGN KEY(resource_id) REFERENCES wx_3d_resource(id);
ALTER TABLE wx_3d_art_binding ADD CONSTRAINT fk_art_binding_namespace FOREIGN KEY(domain_id,source_namespace) REFERENCES wx_3d_art_namespace(domain_id,source_namespace);
