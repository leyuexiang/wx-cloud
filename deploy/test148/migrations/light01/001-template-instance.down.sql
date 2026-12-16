-- 仅空表可撤销。存在回执时保留表兼容旧服务，避免回退后丢失请求记录。
ALTER TABLE wx_3d_template_instance ADD CONSTRAINT chk_instance_empty CHECK (scene_id IS NULL);
DROP TABLE wx_3d_template_instance;
