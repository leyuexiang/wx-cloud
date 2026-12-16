-- 在系统字典库的独立连接执行，暂停该类型维护，遇错即回滚并关闭连接。
-- 临时表排序规则与正式字典一致，回退时仍按正式列比较编码和标签。
CREATE TEMPORARY TABLE light_category_seed (sort INT, label VARCHAR(64), code VARCHAR(64) PRIMARY KEY)
    DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
INSERT INTO light_category_seed (sort, label, code) VALUES
    (10, '室外日景', 'OUTDOOR_DAY'),
    (20, '室外晨昏', 'OUTDOOR_TWILIGHT'),
    (30, '室外夜景', 'OUTDOOR_NIGHT'),
    (40, '室内自然光', 'INDOOR_NATURAL'),
    (50, '室内人工光', 'INDOOR_ARTIFICIAL');
-- 仅在确认没有模板引用以下编码后回退。保留自定义、已改名、已排序或停用的分类。
START TRANSACTION;
UPDATE wx_system_dict_data d
SET deleted=1,updater='TPL-LIGHT-03'
WHERE d.dict_type='dim3d_template_lighting' AND d.deleted=0 AND d.status=0
  AND d.creator='TPL-LIGHT-03' AND d.updater='TPL-LIGHT-03' AND d.create_time=d.update_time
  AND d.remark='光照模板初始分类'
  AND EXISTS (SELECT 1 FROM light_category_seed s WHERE d.`value`=s.code AND d.label=s.label AND d.sort=s.sort);
COMMIT;
DROP TEMPORARY TABLE light_category_seed;
