-- 以唯一事实表 studio_wrong_pool_item 为准，一次性对齐存量 meta 镜像列（in_pool, pool_manual_out）
-- 注意：只同步镜像布尔列，不删除任何 meta 行（保留 starred / chapter_override 等个人元数据）。
INSERT INTO studio_question_user_meta (uid, question_id, in_pool, pool_manual_out)
SELECT p.uid, p.question_id,
       CASE WHEN p.status = 'IN' THEN 1 ELSE 0 END,
       CASE WHEN p.status = 'OUT' THEN 1 ELSE 0 END
FROM studio_wrong_pool_item p
ON DUPLICATE KEY UPDATE
    in_pool = VALUES(in_pool),
    pool_manual_out = VALUES(pool_manual_out);

-- 清理池表已不存在 IN 记录、但旧 meta 仍残留 in_pool=1 的脏镜像
UPDATE studio_question_user_meta m
LEFT JOIN studio_wrong_pool_item p
  ON p.uid = m.uid AND p.question_id = m.question_id AND p.status = 'IN'
SET m.in_pool = 0, m.updated_at = NOW(3)
WHERE m.in_pool = 1 AND p.question_id IS NULL;
