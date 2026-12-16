-- 独立保留请求与首次回执。主键按可信租户和用户隔离，相同请求的并发事务只允许一个落库。
CREATE TABLE wx_3d_template_instance (
 tenant_id BIGINT NOT NULL,
 operator_id BIGINT NOT NULL,
 request_id VARCHAR(110) NOT NULL,
 request_hash CHAR(64) NOT NULL,
 template_scene_id BIGINT NOT NULL,
 version_no INT NOT NULL,
 scene_id BIGINT NOT NULL,
 revision_id BIGINT NOT NULL,
 PRIMARY KEY (tenant_id,operator_id,request_id),
 UNIQUE KEY uk_instance_scene (scene_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
