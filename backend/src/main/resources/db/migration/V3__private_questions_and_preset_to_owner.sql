-- Phase 2A：取消公共预设试卷/公共题库 + 支持用户私有题目
-- 1. studio_question 增加归属列：存量 1015 题保持 SYSTEM（全局题对象，归由所在可读题库决定学习者能否读取），新录私有题为 USER + uid
-- 2. 现有全部 SYSTEM 试卷（含 2027 年 0 题占位卷）、同名 PAPER 题库、绑试卷视图与公共题库分组统一转为 owner 个人私有资产

ALTER TABLE studio_question
    ADD COLUMN scope_type VARCHAR(16) NOT NULL DEFAULT 'SYSTEM' AFTER source_note,
    ADD COLUMN uid VARCHAR(32) NULL AFTER scope_type,
    ADD INDEX idx_studio_question_scope_uid (scope_type, uid);

SET @owner_uid := (
    SELECT id FROM (
        SELECT id FROM studio_sys_user WHERE username = 'owner' AND status = 'ACTIVE' LIMIT 1
    ) t1
);
SET @owner_uid := COALESCE(@owner_uid, (
    SELECT u.id FROM studio_sys_user u
    JOIN studio_sys_user_role ur ON ur.user_id = u.id
    JOIN studio_sys_role r ON r.id = ur.role_id
    WHERE r.code = 'OWNER' AND u.status = 'ACTIVE'
    ORDER BY u.id LIMIT 1
));

UPDATE studio_paper
SET scope_type = 'USER', uid = @owner_uid
WHERE scope_type = 'SYSTEM' AND @owner_uid IS NOT NULL;

UPDATE studio_bank
SET scope_type = 'USER', uid = @owner_uid
WHERE scope_type = 'SYSTEM' AND @owner_uid IS NOT NULL;

UPDATE studio_bank_group
SET scope_type = 'USER', uid = @owner_uid
WHERE scope_type = 'SYSTEM' AND @owner_uid IS NOT NULL;

UPDATE studio_view_def
SET scope_type = 'USER', uid = @owner_uid
WHERE scope_type = 'SYSTEM' AND paper_id IS NOT NULL AND @owner_uid IS NOT NULL;
