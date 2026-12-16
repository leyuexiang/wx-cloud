-- 既有业务来源不允许丢失原场景。美术来源由稳定制作键标识，版本只引用本次提交操作。
ALTER TABLE wx_3d_scene_template MODIFY COLUMN source_scene_id BIGINT NULL;
ALTER TABLE wx_3d_scene_template ADD COLUMN source_type VARCHAR(16) NOT NULL DEFAULT 'BUSINESS_SCENE';
ALTER TABLE wx_3d_scene_template ADD COLUMN source_key VARCHAR(160) NULL;
ALTER TABLE wx_3d_scene_template ADD CONSTRAINT uk_lighting_source UNIQUE(tenant_id,source_key);
ALTER TABLE wx_3d_scene_template ADD CONSTRAINT chk_template_source CHECK (
 (source_type='BUSINESS_SCENE' AND source_scene_id IS NOT NULL AND source_key IS NULL AND template_type<>'LIGHTING')
 OR (source_type='ART_BAKED' AND source_scene_id IS NULL AND source_key IS NOT NULL AND CHAR_LENGTH(source_key)>0 AND template_type='LIGHTING')
);
ALTER TABLE wx_3d_scene_template_version ADD COLUMN operation_id CHAR(36) NULL;
CREATE TABLE wx_3d_lighting_operation (
 operation_id CHAR(36) PRIMARY KEY, tenant_id BIGINT NOT NULL, operator_id BIGINT NOT NULL,
 request_hash CHAR(64) NOT NULL, desktop_operation CHAR(36) NOT NULL, web_operation CHAR(36) NOT NULL,
 receipt_json LONGTEXT NOT NULL, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
 UNIQUE(tenant_id,desktop_operation,web_operation)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
-- 模板和派生场景统一以实际场景修订登记不可变引用，发布引用仍由原发布表管理。
CREATE TABLE wx_3d_scene_revision_resource (
 tenant_id BIGINT NOT NULL, scene_id BIGINT NOT NULL, revision_no INT NOT NULL,
 platform VARCHAR(32) NOT NULL, resource_key VARCHAR(160) COLLATE utf8mb4_bin NOT NULL,
 resource_id BIGINT NOT NULL, resource_revision BIGINT NOT NULL, operation_id CHAR(36) NOT NULL,
 PRIMARY KEY(tenant_id,scene_id,revision_no,platform,resource_key),
 KEY idx_light_pin (resource_id,resource_revision)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
