-- V74：题目彻底私有化（取消公共 SYSTEM 题）+ 一题一库（一道题全局只能属于一个普通题库）
-- 背景：题目不再有公共题，所有题目一律归属某个用户（scope_type='USER', uid=归属用户）；并增加数据库级唯一约束防止一题挂多库。

-- 1) 原 SYSTEM 公共题：按所在 USER 私有题库的归属人转为该用户私有题（生产 1697 道题全部命中其所在库 owner）
UPDATE studio_question q
JOIN studio_bank_item bi ON bi.question_id = q.id
JOIN studio_bank b ON b.id = bi.bank_id
SET q.scope_type = 'USER',
    q.uid = b.uid,
    q.updated_at = NOW(3)
WHERE q.scope_type = 'SYSTEM' AND b.scope_type = 'USER' AND b.uid IS NOT NULL;

-- 2) 兜底：若仍有 SYSTEM 题（不在任何 USER 私有题库中），归给站内 owner；没有 owner 账号时取最早创建的账号
UPDATE studio_question q
SET q.uid = COALESCE(
        (SELECT u.id FROM studio_sys_user u WHERE u.username = 'owner' AND u.status = 'ACTIVE' LIMIT 1),
        (SELECT u.id FROM studio_sys_user u ORDER BY u.created_at, u.id LIMIT 1)
    ),
    q.scope_type = 'USER',
    q.updated_at = NOW(3)
WHERE q.scope_type = 'SYSTEM';

-- 3) 公共 SYSTEM 题库不再承载题目：解除其历史成员关系（生产为 0 行，仅作存量兜底）
DELETE bi FROM studio_bank_item bi
JOIN studio_bank b ON b.id = bi.bank_id
WHERE b.scope_type = 'SYSTEM';

-- 4) 一题一库去重：同一道题若历史误挂多库，只保留最早一条成员记录（生产为 0 行，仅作存量兜底）
DELETE bi FROM studio_bank_item bi
JOIN (SELECT question_id, MIN(id) AS min_id FROM studio_bank_item GROUP BY question_id) k
  ON k.question_id = bi.question_id AND bi.id > k.min_id;

-- 5) 题目彻底私有化后，新题默认即为 USER 私有题（不再默认 SYSTEM 公共题）
ALTER TABLE studio_question
    MODIFY COLUMN scope_type varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'USER';

-- 6) 数据库级一题一库：一道题全局最多只能有一条题库成员记录
ALTER TABLE studio_bank_item
    ADD UNIQUE KEY uk_bank_item_question (question_id);
