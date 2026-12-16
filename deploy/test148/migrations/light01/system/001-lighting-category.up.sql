-- 只在系统服务的字典库执行。暂停此类型维护，在独立连接中遇错即停止并回滚。
-- 不覆盖已有类型，不复活删除记录，不预设产品尚未确认的分类项。
CREATE TEMPORARY TABLE light_type_check (valid TINYINT NOT NULL CHECK(valid=1));
START TRANSACTION;
INSERT INTO light_type_check(valid)
SELECT CASE WHEN COUNT(*)=0 OR (COUNT(*)=1 AND MAX(status)=0) THEN 1 ELSE 0 END
FROM wx_system_dict_type WHERE type='dim3d_template_lighting' AND deleted=0;

INSERT INTO wx_system_dict_type (name,type,status,remark,creator,updater)
SELECT '光照模板分类','dim3d_template_lighting',0,'光照模板独立分类类型','TPL-LIGHT-02','TPL-LIGHT-02'
WHERE NOT EXISTS (
    SELECT 1 FROM wx_system_dict_type WHERE type='dim3d_template_lighting' AND deleted=0
);
COMMIT;
DROP TEMPORARY TABLE light_type_check;
