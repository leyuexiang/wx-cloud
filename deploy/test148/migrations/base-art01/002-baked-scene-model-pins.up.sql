-- 固定烘焙场景引用的模型修订。发布事务同时写入场景绑定和依赖，两个方向均保留旧修订。
CREATE TABLE wx_3d_art_scene_model_pin (
 scene_resource_id BIGINT NOT NULL,
 scene_revision BIGINT NOT NULL,
 model_guid CHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 model_resource_id BIGINT NOT NULL,
 model_revision BIGINT NOT NULL,
 PRIMARY KEY(scene_resource_id, scene_revision, model_guid),
 KEY idx_art_scene_model_revision(model_resource_id, model_revision),
 CONSTRAINT fk_art_pin_scene FOREIGN KEY(scene_resource_id, scene_revision) REFERENCES wx_3d_art_binding(resource_id, revision),
 CONSTRAINT fk_art_pin_model FOREIGN KEY(model_resource_id, model_revision) REFERENCES wx_3d_art_binding(resource_id, revision)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 沿用现有 READY 门禁，仅增加新场景格式的 Windows 平台，并限制该格式的业务类型。
ALTER TABLE wx_3d_resource DROP CHECK ck_dim3d_resource_ready;
ALTER TABLE wx_3d_resource ADD CONSTRAINT ck_dim3d_resource_ready CHECK (
 content_state <> 'READY' OR (
  resource_scope IS NOT NULL AND current_revision > 0 AND current_operation_id IS NOT NULL
  AND storage_prefix IS NOT NULL AND CHAR_LENGTH(storage_prefix) > 0
  AND manifest_path IS NOT NULL AND CHAR_LENGTH(manifest_path) > 0
  AND manifest_sha256 IS NOT NULL AND content_hash IS NOT NULL
  AND content_format IS NOT NULL AND CHAR_LENGTH(content_format) > 0
  AND (CAST(content_format AS BINARY) <> CAST('unity.baked-scene-prefab.v1' AS BINARY)
       OR resource_type = 'SCENE')
  AND platform IS NOT NULL AND (
   CAST(platform AS BINARY) = CAST('WebGL' AS BINARY) OR (
    (CAST(content_format AS BINARY) = CAST('unity.assetbundle-set.v1' AS BINARY)
     OR CAST(content_format AS BINARY) = CAST('unity.baked-scene-prefab.v1' AS BINARY))
    AND CAST(platform AS BINARY) = CAST('StandaloneWindows64' AS BINARY)
   )
  ) AND app_compatibility IS NOT NULL AND CHAR_LENGTH(app_compatibility) > 0
 )
);
