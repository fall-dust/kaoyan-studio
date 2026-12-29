-- 每日一句分类改为「我的分类」个人命名空间（对齐「我的科目 / 我的标签」uid 个人字典 + code 字符串关联 + 快照同步范式）：
-- 1) studio_daily_category 每行归属本人 uid，(uid, code) 与 (uid, label) 各自唯一；uid='' 的三行保留为系统默认分类模板供首次播种复制。
-- 2) studio_daily_line 改用 category_code 字符串关联（同 subject_code），并冗余 category_label 快照，彻底去除跨用户分类行外键依赖。
-- 3) 「我抽这一类」直接存本人分类行的 enabled，废弃 prefs.enabled_cat_ids；cat_seeded 标记保证默认模板只播一次、用户删后不复活。

ALTER TABLE studio_daily_category
    ADD COLUMN uid VARCHAR(40) NOT NULL DEFAULT '' AFTER id,
    ADD COLUMN color VARCHAR(16) NOT NULL DEFAULT '#224D48' AFTER descr,
    DROP INDEX uk_daily_cat_code,
    ADD UNIQUE KEY uk_daily_cat_uid_code (uid, code),
    ADD UNIQUE KEY uk_daily_cat_uid_label (uid, label);

ALTER TABLE studio_daily_line
    ADD COLUMN category_code VARCHAR(64) NOT NULL DEFAULT '' AFTER uid,
    ADD COLUMN category_label VARCHAR(80) NOT NULL DEFAULT '' AFTER category_code;

UPDATE studio_daily_line l
JOIN studio_daily_category c ON c.id = l.category_id
SET l.category_code = c.code, l.category_label = c.label;

ALTER TABLE studio_daily_line
    DROP FOREIGN KEY fk_dl_cat,
    DROP INDEX fk_dl_cat,
    DROP INDEX idx_daily_line_cat_ver,
    DROP COLUMN category_id,
    ADD KEY idx_daily_line_code_uid (category_code, uid, verified);

ALTER TABLE studio_daily_user_pref
    ADD COLUMN cat_seeded TINYINT(1) NOT NULL DEFAULT 0 AFTER enabled_cat_ids;

-- 为全部存量账号初始化一套默认分类（real / wangzhe / yuanshen），行 id 各自独立、归属本人 uid
INSERT INTO studio_daily_category(uid, code, label, enabled, allow_gen, descr, color, sort_order)
SELECT u.id, t.code, t.label, t.enabled, t.allow_gen, t.descr, t.color, t.sort_order
FROM studio_sys_user u
CROSS JOIN studio_daily_category t
WHERE t.uid = ''
  AND NOT EXISTS (SELECT 1 FROM studio_daily_category x WHERE x.uid = u.id AND x.code = t.code);

INSERT INTO studio_daily_user_pref(uid, cat_seeded)
SELECT id, 1 FROM studio_sys_user
ON DUPLICATE KEY UPDATE cat_seeded = 1;

ALTER TABLE studio_daily_user_pref
    DROP COLUMN enabled_cat_ids;
