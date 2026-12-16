-- 同一条原子变更切换约束，校验失败时保留原约束。
ALTER TABLE wx_3d_resource DROP CHECK ck_dim3d_resource_ready, ADD CONSTRAINT ck_light_resource_ready CHECK (
 content_state <> 'READY' OR (
  resource_scope IS NOT NULL AND current_revision > 0 AND current_operation_id IS NOT NULL
  AND storage_prefix IS NOT NULL AND CHAR_LENGTH(storage_prefix) > 0
  AND manifest_path IS NOT NULL AND CHAR_LENGTH(manifest_path) > 0
  AND manifest_sha256 IS NOT NULL AND content_hash IS NOT NULL
  AND content_format IS NOT NULL AND CHAR_LENGTH(content_format) > 0
  AND (CAST(content_format AS BINARY) <> CAST('unity.baked-scene-prefab.v1' AS BINARY)
       OR resource_type = 'SCENE')
  AND (CAST(content_format AS BINARY) <> CAST('unity.lighting-manifest.v1' AS BINARY) OR resource_type='LIGHTING')
  AND platform IS NOT NULL AND (
   CAST(platform AS BINARY) = CAST('WebGL' AS BINARY) OR (
    (CAST(content_format AS BINARY) = CAST('unity.assetbundle-set.v1' AS BINARY)
     OR CAST(content_format AS BINARY) = CAST('unity.lighting-manifest.v1' AS BINARY)
     OR CAST(content_format AS BINARY) = CAST('unity.baked-scene-prefab.v1' AS BINARY))
    AND CAST(platform AS BINARY) = CAST('StandaloneWindows64' AS BINARY)
   )
  ) AND app_compatibility IS NOT NULL AND CHAR_LENGTH(app_compatibility) > 0
 )
);
