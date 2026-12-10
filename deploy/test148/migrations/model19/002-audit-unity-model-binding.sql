-- 只读盘点。任何非空绑定或来源都须保留；未知历史记录交管理员核对证据。
SELECT r.id AS resource_id, r.resource_scope, r.tenant_id, r.current_revision, r.content_format,
       CASE WHEN EXISTS (
         SELECT 1 FROM wx_3d_resource_import i
         JOIN wx_3d_resource_operation o ON o.id=i.operation_id AND o.resource_id=i.resource_id
         WHERE i.resource_id=r.id AND i.status='COMMITTED' AND o.status='COMMITTED'
           AND o.operation_type='CREATE'
       ) THEN 'WEB_CREATE_RECEIPT'
       WHEN r.upload_source='UNITY_EDITOR' THEN 'UNITY_BINDING_EVIDENCE_REQUIRED'
       WHEN r.content_format='unity.assetbundle.v1' THEN 'UNITY_ORIGIN_AND_BINDING_EVIDENCE_REQUIRED'
       ELSE 'SOURCE_EVIDENCE_REQUIRED' END AS audit_result
FROM wx_3d_resource r
WHERE r.resource_type='MODEL' AND r.del_flag='0'
  AND (r.upload_source IS NULL OR (r.upload_source='UNITY_EDITOR' AND r.unity_project_key IS NULL))
ORDER BY r.id;

-- 正常结果为空。在审阅证据前不用资源名、文件名或跨系统的同值编号合并记录。
SELECT resource_scope, tenant_id, unity_project_key, unity_resource_id, COUNT(*) AS duplicates
FROM wx_3d_resource WHERE unity_project_key IS NOT NULL
GROUP BY resource_scope, tenant_id, unity_project_key, unity_resource_id HAVING COUNT(*)>1;
