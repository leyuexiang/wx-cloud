-- 在系统字典库的独立连接执行，暂停该类型维护，遇错即回滚并关闭连接。
-- 临时表显式沿用正式字典列的排序规则，库默认值不同也能按原字典规则识别冲突。
CREATE TEMPORARY TABLE light_category_seed (sort INT, label VARCHAR(64), code VARCHAR(64) PRIMARY KEY)
    DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
INSERT INTO light_category_seed (sort, label, code) VALUES
    (10, '室外日景', 'OUTDOOR_DAY'),
    (20, '室外晨昏', 'OUTDOOR_TWILIGHT'),
    (30, '室外夜景', 'OUTDOOR_NIGHT'),
    (40, '室内自然光', 'INDOOR_NATURAL'),
    (50, '室内人工光', 'INDOOR_ARTIFICIAL');
CREATE TEMPORARY TABLE light_category_check (valid TINYINT NOT NULL CHECK (valid=1));
START TRANSACTION;
INSERT INTO light_category_check
SELECT CASE WHEN COUNT(*)=1 AND MAX(status)=0 THEN 1 ELSE 0 END
FROM wx_system_dict_type WHERE type='dim3d_template_lighting' AND deleted=0;

-- 保留已经启用的相同配置。编码、标签冲突或停用时中止，避免覆盖管理员维护的内容。
INSERT INTO light_category_check
SELECT CASE WHEN COUNT(*)=0 OR (COUNT(*)=1 AND MAX(d.status)=0
    AND MAX(d.label)=s.label AND MAX(d.`value`)=s.code) THEN 1 ELSE 0 END
FROM light_category_seed s JOIN wx_system_dict_data d
    ON d.dict_type='dim3d_template_lighting' AND d.deleted=0 AND (d.label=s.label OR d.`value`=s.code)
GROUP BY s.label,s.code;

INSERT INTO wx_system_dict_data (sort,label,`value`,dict_type,status,remark,creator,updater)
SELECT s.sort,s.label,s.code,'dim3d_template_lighting',0,'光照模板初始分类','TPL-LIGHT-03','TPL-LIGHT-03'
FROM light_category_seed s
WHERE NOT EXISTS (SELECT 1 FROM wx_system_dict_data d
    WHERE d.dict_type='dim3d_template_lighting' AND d.deleted=0 AND d.`value`=s.code);
COMMIT;
DROP TEMPORARY TABLE light_category_check;
DROP TEMPORARY TABLE light_category_seed;
