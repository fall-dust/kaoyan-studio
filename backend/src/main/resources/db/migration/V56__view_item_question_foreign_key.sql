-- V56: 视图题单行引用题目数据库级兜底
-- 统一删除入口仍显式删除并保存撤回快照；外键负责拦截其他入口或直写 SQL 造成的悬挂引用。

-- 先清理历史孤儿引用，避免加外键失败；只删除主表已不存在的题目引用，不影响视图定义。
DELETE vi
FROM studio_view_item vi
LEFT JOIN studio_question q ON q.id = vi.question_id
WHERE q.id IS NULL;

ALTER TABLE studio_view_item
  ADD CONSTRAINT fk_vi_question
  FOREIGN KEY (question_id) REFERENCES studio_question(id) ON DELETE CASCADE;
