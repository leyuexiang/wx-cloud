-- 停写窗口内先完成跨表预检。失败只影响当前连接的临时表，不污染原表约束。
CREATE TEMPORARY TABLE light_rollback_guard (blocked INT NOT NULL CHECK(blocked=0));
INSERT INTO light_rollback_guard SELECT 1 WHERE EXISTS(SELECT 1 FROM wx_3d_scene_publication_resource WHERE platform<>'WebGL') OR EXISTS(SELECT 1 FROM wx_3d_scene_publication_ticket WHERE platform<>'WebGL');
DROP TEMPORARY TABLE light_rollback_guard;
-- 只允许全部为网页引用和网页票据时撤销平台列。
ALTER TABLE wx_3d_scene_publication_resource DROP CHECK chk_publication_platform,
 DROP INDEX uk_publication_platform_key, ADD UNIQUE KEY uk_publication_resource_key(publication_id,resource_key), DROP COLUMN platform;
ALTER TABLE wx_3d_scene_publication_ticket DROP CHECK chk_ticket_platform, DROP COLUMN platform;
