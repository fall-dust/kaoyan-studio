-- ============================================================
-- V23: 收藏模块与笔记模块（与题库分组 studio_bank_group 统一）
-- 1. 题目加星独立时间 starred_at（不被笔记/章节更新覆盖）
-- 2. 收藏夹 studio_fav_folder（group_id 单归属题库分组）+ 成员 studio_fav_item（题目多对多）
-- 3. 笔记本 studio_note_folder（group_id 单归属题库分组）+ 独立笔记扩展（folder_id/scope）
-- 4. 笔记标签 studio_note_tag（复用 studio_tag）与笔记关联题目 studio_note_question
-- ============================================================

-- 1. starred_at
ALTER TABLE studio_question_user_meta
    ADD COLUMN starred_at DATETIME(3) NULL AFTER starred;

UPDATE studio_question_user_meta
SET starred_at = updated_at
WHERE starred = 1 AND starred_at IS NULL;

-- 2. 收藏夹与成员
CREATE TABLE studio_fav_folder (
    id BIGINT NOT NULL AUTO_INCREMENT,
    uid VARCHAR(32) NOT NULL,
    group_id BIGINT NULL COMMENT '所属展示分类 studio_bank_group.id（NULL=未分类），单归属',
    name VARCHAR(80) NOT NULL,
    color VARCHAR(16) DEFAULT '#224D48',
    sort_order INT NOT NULL DEFAULT 0,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    KEY idx_ff_uid_group (uid, group_id),
    KEY idx_ff_sort (uid, sort_order)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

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

-- 3. 笔记本与独立笔记升级
CREATE TABLE studio_note_folder (
    id BIGINT NOT NULL AUTO_INCREMENT,
    uid VARCHAR(32) NOT NULL,
    group_id BIGINT NULL COMMENT '所属展示分类 studio_bank_group.id（NULL=未分类），单归属',
    name VARCHAR(80) NOT NULL,
    color VARCHAR(16) DEFAULT '#224D48',
    sort_order INT NOT NULL DEFAULT 0,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    KEY idx_nf_uid_group (uid, group_id),
    KEY idx_nf_sort (uid, sort_order)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

ALTER TABLE studio_kb_doc
    ADD COLUMN folder_id BIGINT NULL AFTER category,
    ADD COLUMN scope VARCHAR(32) NOT NULL DEFAULT 'all' AFTER space_key,
    ADD KEY idx_kb_folder (folder_id);

-- 迁移独立笔记来源范围（原 space_key 硬编码改由显式 scope 承载，不改动原 space_key 列以保持兼容）
UPDATE studio_kb_doc
SET scope = CASE
    WHEN space_key = '408' THEN '408'
    WHEN space_key = 'math' THEN 'math'
    WHEN space_key = 'eng' THEN 'eng'
    ELSE 'all'
END;

-- 存量个人知识库文档按 (uid, category) 归入同名笔记本（挂在未分类 group_id=NULL 下，由用户自行拖入分组）
CREATE TABLE studio_tmp_note_folder_map (
    uid VARCHAR(32) NOT NULL,
    cat_name VARCHAR(60) NOT NULL,
    folder_id BIGINT NULL,
    PRIMARY KEY (uid, cat_name)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

INSERT INTO studio_tmp_note_folder_map (uid, cat_name)
SELECT DISTINCT uid, COALESCE(NULLIF(TRIM(category), ''), '我的笔记')
FROM studio_kb_doc
WHERE uid IS NOT NULL;

INSERT INTO studio_note_folder (uid, group_id, name, color, sort_order, created_at, updated_at)
SELECT m.uid, NULL, m.cat_name, '#224D48',
       ROW_NUMBER() OVER (PARTITION BY m.uid ORDER BY m.cat_name) * 10,
       NOW(3), NOW(3)
FROM studio_tmp_note_folder_map m;

UPDATE studio_tmp_note_folder_map m
JOIN studio_note_folder f ON f.uid = m.uid AND f.name = m.cat_name AND f.group_id IS NULL
SET m.folder_id = f.id;

UPDATE studio_kb_doc d
JOIN studio_tmp_note_folder_map m
  ON m.uid = d.uid AND m.cat_name = COALESCE(NULLIF(TRIM(d.category), ''), '我的笔记')
SET d.folder_id = m.folder_id;

DROP TABLE studio_tmp_note_folder_map;

-- 4. 独立笔记标签与关联题目
CREATE TABLE studio_note_tag (
    note_id BIGINT NOT NULL,
    tag_id BIGINT NOT NULL,
    PRIMARY KEY (note_id, tag_id),
    KEY idx_nt_tag (tag_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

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
