-- V42: 标签按用户隔离（我的标签）+ 删除冗余的个人分类模块 + 去掉外露的判分规则配置 + 共享包携带并同步标签

-- ========== 1. 标签分类按 uid 隔离 ==========
ALTER TABLE studio_tag_category ADD COLUMN uid VARCHAR(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL AFTER id;
ALTER TABLE studio_tag_category DROP INDEX uk_tc_name;
-- 原全局标签先归基准账号 owner，随后为每个其它用户克隆一套独立分类与标签
UPDATE studio_tag_category SET uid='u_mxwy9wt3' WHERE uid IS NULL;

INSERT INTO studio_tag_category(uid, name, color, sort_order)
SELECT u.id, c.name, c.color, c.sort_order
FROM studio_sys_user u
CROSS JOIN studio_tag_category c
WHERE c.uid='u_mxwy9wt3' AND u.id <> 'u_mxwy9wt3';

ALTER TABLE studio_tag_category MODIFY COLUMN uid VARCHAR(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL;
ALTER TABLE studio_tag_category ADD UNIQUE KEY uk_tc_uid_name (uid, name);

-- ========== 2. 标签按 uid 隔离 ==========
ALTER TABLE studio_tag ADD COLUMN uid VARCHAR(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL AFTER id;
UPDATE studio_tag t JOIN studio_tag_category c ON c.id=t.category_id SET t.uid=c.uid WHERE t.uid IS NULL;

-- 为每个非基准用户克隆标签（category_id 指向该用户自己的分类）
INSERT INTO studio_tag(uid, category_id, name, sort_order)
SELECT u.id, nc.id, t.name, t.sort_order
FROM studio_sys_user u
CROSS JOIN studio_tag t
JOIN studio_tag_category oc ON oc.id=t.category_id AND oc.uid='u_mxwy9wt3'
JOIN studio_tag_category nc ON nc.uid=u.id AND nc.name=oc.name
WHERE u.id <> 'u_mxwy9wt3';

ALTER TABLE studio_tag MODIFY COLUMN uid VARCHAR(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL;
-- 保留原有 uk_tag_cat_name(category_id, name)：category_id 已归属单一用户，天然满足同类下不重名
ALTER TABLE studio_tag ADD KEY idx_tag_uid (uid, category_id);

-- 旧标签 id 到各用户本地标签 id 的映射
DROP TEMPORARY TABLE IF EXISTS tmp_v42_tag_map;
CREATE TEMPORARY TABLE tmp_v42_tag_map (
  old_tag_id BIGINT NOT NULL,
  uid VARCHAR(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
  new_tag_id BIGINT NOT NULL,
  PRIMARY KEY(old_tag_id, uid)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

INSERT INTO tmp_v42_tag_map(old_tag_id, uid, new_tag_id)
SELECT ot.id, nt.uid, nt.id
FROM studio_tag ot
JOIN studio_tag_category oc ON oc.id=ot.category_id AND oc.uid='u_mxwy9wt3'
JOIN studio_tag_category nc ON nc.name=oc.name AND nc.uid <> 'u_mxwy9wt3'
JOIN studio_tag nt ON nt.category_id=nc.id AND nt.name=ot.name
UNION ALL
SELECT id, uid, id FROM studio_tag WHERE uid='u_mxwy9wt3';

-- ========== 3. 题目标签关联改为 (uid, question_id, tag_id) 用户级映射 ==========
ALTER TABLE studio_question_tag ADD COLUMN uid VARCHAR(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NULL AFTER question_id;
UPDATE studio_question_tag SET uid='u_mxwy9wt3' WHERE uid IS NULL;

INSERT INTO studio_question_tag(uid, question_id, tag_id)
SELECT m.uid, qt.question_id, m.new_tag_id
FROM studio_question_tag qt
JOIN tmp_v42_tag_map m ON m.old_tag_id = qt.tag_id AND m.uid <> 'u_mxwy9wt3'
WHERE qt.uid = 'u_mxwy9wt3';

ALTER TABLE studio_question_tag DROP FOREIGN KEY fk_qt_q;
ALTER TABLE studio_question_tag DROP FOREIGN KEY fk_qt_t;
ALTER TABLE studio_question_tag DROP PRIMARY KEY;
ALTER TABLE studio_question_tag MODIFY COLUMN uid VARCHAR(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL;
ALTER TABLE studio_question_tag ADD PRIMARY KEY (uid, question_id, tag_id);
ALTER TABLE studio_question_tag ADD KEY idx_qt_question_id (question_id);
ALTER TABLE studio_question_tag ADD CONSTRAINT fk_qt_q FOREIGN KEY (question_id) REFERENCES studio_question(id) ON DELETE CASCADE;
ALTER TABLE studio_question_tag ADD CONSTRAINT fk_qt_t FOREIGN KEY (tag_id) REFERENCES studio_tag(id) ON DELETE CASCADE;
DROP TEMPORARY TABLE tmp_v42_tag_map;

-- ========== 4. 删除个人分类模块两张表 ==========
DROP TABLE IF EXISTS studio_question_personal_category;
DROP TABLE IF EXISTS studio_personal_category;

-- ========== 5. 移除外露的判分规则字段（英语判分改由科目代码/名称自动识别） ==========
ALTER TABLE studio_user_subject DROP COLUMN grading_profile;

-- ========== 6. 共享包条目：记录题目标签快照（不含本地 id），科目不再存判分规则 ==========
ALTER TABLE studio_share_pack_item DROP COLUMN subject_profile;
ALTER TABLE studio_share_pack_item ADD COLUMN tags_json JSON NULL COMMENT '题目标签快照 [{name, categoryName, categoryColor}]，不含作者本地标签id' AFTER body_json;



