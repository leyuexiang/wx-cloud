-- 仅回填写入来源为 NULL 且存在双重提交回执的网页首次导入行。
-- 先执行 002 并由管理员审阅和备份；本脚本可在事务内执行并复核，再显式提交。
UPDATE wx_3d_resource r
SET r.upload_source='WEB_UPLOAD'
WHERE r.resource_type='MODEL' AND r.del_flag='0' AND r.upload_source IS NULL
  AND EXISTS (
    SELECT 1 FROM wx_3d_resource_import i
    JOIN wx_3d_resource_operation o ON o.id=i.operation_id AND o.resource_id=i.resource_id
    WHERE i.resource_id=r.id AND i.status='COMMITTED' AND o.status='COMMITTED'
      AND o.operation_type='CREATE'
  );
