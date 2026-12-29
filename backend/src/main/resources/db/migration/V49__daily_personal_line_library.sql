-- 每日一句个人私有句库：studio_daily_line.uid = '' 表示全站公共句库，非空表示归属用户的私有句
-- 个人偏好新增：抽句来源（mix/mine/public）与个人启用分类（空串表示跟随全站默认启用分类）

ALTER TABLE studio_daily_line
    ADD COLUMN uid VARCHAR(40) NOT NULL DEFAULT '' AFTER id,
    ADD COLUMN recommend_status VARCHAR(16) NOT NULL DEFAULT 'none' AFTER check_note,
    ADD COLUMN recommended_at DATETIME(3) NULL AFTER recommend_status,
    DROP INDEX uk_daily_line_hash,
    ADD UNIQUE KEY uk_daily_line_uid_hash (uid, text_hash),
    ADD KEY idx_daily_line_recommend (recommend_status, uid);

ALTER TABLE studio_daily_user_pref
    ADD COLUMN draw_scope VARCHAR(16) NOT NULL DEFAULT 'mix' AFTER auto_check_daily,
    ADD COLUMN enabled_cat_ids VARCHAR(500) NOT NULL DEFAULT '' AFTER draw_scope;
