-- 预检在临时表上完成，缺失、未知平台及与已提交快照不一致的历史引用在改表前即报错。
CREATE TEMPORARY TABLE light_verified (
 id BIGINT PRIMARY KEY, platform VARCHAR(32) NOT NULL,
 CHECK (BINARY platform IN ('WebGL','StandaloneWindows64'))
);
INSERT INTO light_verified(id,platform)
 SELECT b.id,CASE WHEN BINARY b.snapshot_json=BINARY o.after_snapshot
 THEN JSON_UNQUOTE(JSON_EXTRACT(b.snapshot_json,'$.resource.platform')) END
 FROM wx_3d_scene_publication_resource b LEFT JOIN wx_3d_resource_operation o
 ON o.id=b.operation_id AND o.resource_id=b.resource_id AND o.committed_revision=b.resource_revision
 AND o.status='COMMITTED' AND o.resource_scope=b.resource_scope AND o.tenant_id=b.resource_tenant_id;
ALTER TABLE wx_3d_scene_publication_resource ADD COLUMN platform VARCHAR(32) NULL;
UPDATE wx_3d_scene_publication_resource b JOIN light_verified v ON b.id=v.id SET b.platform=v.platform;
ALTER TABLE wx_3d_scene_publication_resource MODIFY COLUMN platform VARCHAR(32) NOT NULL,
 DROP INDEX uk_publication_resource_key, ADD UNIQUE KEY uk_publication_platform_key(publication_id,platform,resource_key),
 ADD CONSTRAINT chk_publication_platform CHECK(BINARY platform IN ('WebGL','StandaloneWindows64'));
DROP TEMPORARY TABLE light_verified;
ALTER TABLE wx_3d_scene_publication_ticket ADD COLUMN platform VARCHAR(32) NOT NULL DEFAULT 'WebGL',
 ADD CONSTRAINT chk_ticket_platform CHECK(BINARY platform IN ('WebGL','StandaloneWindows64'));
