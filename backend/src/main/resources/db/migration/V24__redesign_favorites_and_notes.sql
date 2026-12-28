-- ============================================================
-- V24: 收藏与笔记模块从零重设（不属于任何空间，统一绑定题目）
-- 收藏：题目星标（studio_question_user_meta.starred / starred_at）+ 个人收藏夹（只装题目，可多对多）
-- 笔记：studio_note（标题 + 正文）↔ studio_note_question（一篇笔记至少关联一道题，可关联多题）
-- 清理 V23 中与空间 / 题库分组耦合的结构；只保留题目星标与题内笔记，题内笔记迁为新笔记表
-- ============================================================

-- 1. 清理 V23 遗留结构（收藏夹/笔记本/笔记标签/笔记题目关联，以及 kb_doc 上追加的列）
DROP TABLE IF EXISTS studio_fav_item;
DROP TABLE IF EXISTS studio_fav_folder;
DROP TABLE IF EXISTS studio_note_tag;
DROP TABLE IF EXISTS studio_note_question;
DROP TABLE IF EXISTS studio_note_folder;
ALTER TABLE studio_kb_doc DROP INDEX idx_kb_folder, DROP COLUMN folder_id, DROP COLUMN scope;

-- 2. 收藏/笔记不再挂到任何空间菜单（全局入口由前端外壳统一提供）
DELETE FROM studio_menu_node WHERE view_key IN ('favorites', 'notes') AND subsystem_id IS NOT NULL;

-- 3. 收藏夹：个人级容器，只含本人收藏夹，不归属空间，不挂题库分组
CREATE TABLE studio_fav_folder (
    id BIGINT NOT NULL AUTO_INCREMENT,
    uid VARCHAR(32) NOT NULL,
    name VARCHAR(80) NOT NULL,
    color VARCHAR(16) NOT NULL DEFAULT '#224D48',
    sort_order INT NOT NULL DEFAULT 0,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    KEY idx_ff_uid_sort (uid, sort_order)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 收藏夹成员：一道题可进多个收藏夹，收藏夹里只放题目
CREATE TABLE studio_fav_item (
    id BIGINT NOT NULL AUTO_INCREMENT,
    folder_id BIGINT NOT NULL,
    question_id BIGINT NOT NULL,
    sort_order INT NOT NULL DEFAULT 0,
    added_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_fi_folder_q (folder_id, question_id),
    KEY idx_fi_q (question_id),
    KEY idx_fi_folder_sort (folder_id, sort_order)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 4. 笔记：个人笔记本体（一篇笔记可关联多道题，不提供不挂题的独立笔记）
CREATE TABLE studio_note (
    id BIGINT NOT NULL AUTO_INCREMENT,
    uid VARCHAR(32) NOT NULL,
    title VARCHAR(200) NOT NULL,
    content_md MEDIUMTEXT NOT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    KEY idx_note_uid (uid, updated_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 笔记 ↔ 题目 关联（题库中每道题可挂多篇笔记，一篇笔记至少挂 1 道题，由服务层强校验）
CREATE TABLE studio_note_question (
    id BIGINT NOT NULL AUTO_INCREMENT,
    note_id BIGINT NOT NULL,
    question_id BIGINT NOT NULL,
    sort_order INT NOT NULL DEFAULT 0,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_nq_note_q (note_id, question_id),
    KEY idx_nq_q (question_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 5. 历史加星的时间兜底
UPDATE studio_question_user_meta
SET starred_at = updated_at
WHERE starred = 1 AND starred_at IS NULL;

-- 6. 历史题内笔记 personal_note → studio_note + studio_note_question（仅迁题目上的题内笔记）
-- 注：studio_question_user_meta.personal_note 列原样保留作历史备份，应用不再读写该列
DROP TABLE IF EXISTS studio_tmp_note_migrate;
CREATE TABLE studio_tmp_note_migrate (
    new_id BIGINT NOT NULL AUTO_INCREMENT,
    uid VARCHAR(32) NOT NULL,
    question_id BIGINT NOT NULL,
    qid VARCHAR(60) DEFAULT '',
    content_md MEDIUMTEXT NOT NULL,
    note_time DATETIME(3) NOT NULL,
    PRIMARY KEY (new_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

INSERT INTO studio_tmp_note_migrate (uid, question_id, qid, content_md, note_time)
SELECT m.uid, m.question_id, COALESCE(q.qid, ''), m.personal_note, COALESCE(m.updated_at, CURRENT_TIMESTAMP(3))
FROM studio_question_user_meta m
JOIN studio_question q ON q.id = m.question_id
WHERE m.personal_note IS NOT NULL AND TRIM(m.personal_note) <> ''
ORDER BY m.uid, m.question_id;

INSERT INTO studio_note (id, uid, title, content_md, created_at, updated_at)
SELECT new_id, uid,
       CONCAT(LEFT(COALESCE(NULLIF(qid, ''), CONCAT('题目#', question_id)), 170), ' · 题内笔记'),
       content_md, note_time, note_time
FROM studio_tmp_note_migrate;

INSERT INTO studio_note_question (note_id, question_id, sort_order, created_at)
SELECT new_id, question_id, 10, note_time
FROM studio_tmp_note_migrate;

DROP TABLE IF EXISTS studio_tmp_note_migrate;