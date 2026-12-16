-- 停写窗口内先完成跨表预检。失败只影响当前连接的临时表，不污染原表约束。
CREATE TEMPORARY TABLE light_rollback_guard (blocked INT NOT NULL CHECK(blocked=0));
INSERT INTO light_rollback_guard SELECT 1 WHERE EXISTS(SELECT 1 FROM wx_3d_scene_template WHERE source_scene_id IS NULL) OR EXISTS(SELECT 1 FROM wx_3d_scene_revision_resource) OR EXISTS(SELECT 1 FROM wx_3d_lighting_operation) OR EXISTS(SELECT 1 FROM wx_3d_scene_template_version WHERE operation_id IS NOT NULL);
DROP TEMPORARY TABLE light_rollback_guard;
-- 仅在尚未产生光照数据时回退，禁止静默丢弃已生效版本及冻结引用。
ALTER TABLE wx_3d_scene_template MODIFY COLUMN source_scene_id BIGINT NOT NULL;
DROP TABLE wx_3d_scene_revision_resource, wx_3d_lighting_operation;
ALTER TABLE wx_3d_scene_template_version DROP COLUMN operation_id;
ALTER TABLE wx_3d_scene_template DROP CHECK chk_template_source, DROP INDEX uk_lighting_source, DROP COLUMN source_key, DROP COLUMN source_type;
