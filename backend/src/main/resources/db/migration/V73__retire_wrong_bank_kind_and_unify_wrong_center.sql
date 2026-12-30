-- V73：错题层与普通题库容器彻底分层——「错题」不是题库的一种 kind，而是用户×题目的学习状态池。
-- 契约背景（2026-12-30 定稿）：
--   1. 普通题库（studio_bank.kind = CUSTOM / 历史 PAPER）只是题目的多对多容器（歌单），一题可挂多个普通库；
--      studio_bank_item 只存普通题库的真实挂载，不再承载错题池镜像。
--   2. 错题唯一事实来源 = studio_wrong_pool_item（IN/OUT、wrong_count、last_wrong_at），入池/移出池绝不写 bank_item。
--      删库/移出普通库不影响错题池；错题也可通过「未分库」之外的任何来源继续复现。
--   3. 错题入口统一为「错题」一级页（错题复现 Tab + 错题池管理 Tab），题库管理左侧不再混入错题库。
-- 数据安全性：本迁移只删 kind='WRONG' 的题库壳行及其 bank_item / view_source 关联行，绝不删除任何 studio_question 题目本体、
--             普通题库行、错题池行或笔记。生产执行前已备份（backups/错题与题库分层-20261230/）。

DELETE bi FROM studio_bank_item bi JOIN studio_bank b ON b.id = bi.bank_id WHERE b.kind = 'WRONG';

DELETE vs FROM studio_view_source vs JOIN studio_bank b ON b.id = vs.bank_id WHERE b.kind = 'WRONG';

DELETE FROM studio_bank WHERE kind = 'WRONG';

ALTER TABLE studio_bank
  MODIFY COLUMN `kind` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL COMMENT 'CUSTOM普通题库（容器，一题可挂多库） / PAPER试卷同名库（历史值，同普通容器）';

UPDATE studio_menu_node
SET title = '错题',
    short_label = CASE
        WHEN short_label IS NULL OR short_label = '' OR short_label IN ('复现', '错题复现') THEN '错题'
        ELSE short_label
    END
WHERE view_key = 'drill' AND scope_type = 'SYSTEM' AND title IN ('复现', '错题复现');
