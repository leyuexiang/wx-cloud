-- 仅软删除本次登记且未被维护的空类型，原有字典、已配置分类及历史记录均保留。
-- 执行前先在三维业务库确认不存在已分类的光照模板，并停止分类维护。
START TRANSACTION;
UPDATE wx_system_dict_type t
SET t.deleted=1,t.deleted_time=CURRENT_TIMESTAMP,t.updater='TPL-LIGHT-02'
WHERE t.type='dim3d_template_lighting' AND t.deleted=0 AND t.status=0
  AND t.creator='TPL-LIGHT-02' AND t.updater='TPL-LIGHT-02' AND t.update_time=t.create_time
  AND t.name='光照模板分类' AND t.remark='光照模板独立分类类型'
  AND NOT EXISTS (SELECT 1 FROM wx_system_dict_data d WHERE d.dict_type=t.type AND d.deleted=0);
COMMIT;
