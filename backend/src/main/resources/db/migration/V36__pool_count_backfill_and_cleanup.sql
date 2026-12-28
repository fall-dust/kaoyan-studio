-- V36 错题池数据一致性修复（2026-12-28）：
-- 1) 清理已删除测试账号在业务表中的孤儿残留（审计日志保留不改）
-- 2) 清理 user1 账号 2026-12-26 验收测试留下、无任何作答历史的“手动移出”错题池残留
-- 3) V28 迁移未回填的累计错次/最近错误：按首刷错题记录 + 复现错题档案回填（不重复计首刷）
-- 4) 按在池成员补齐各用户 WRONG 错题库的 studio_bank_item 镜像

-- ---------- 1. 清理已删除用户的孤儿业务数据（保留 studio_audit_log 审计轨迹） ----------
DELETE FROM studio_drill_round
WHERE NOT EXISTS (SELECT 1 FROM studio_sys_user u WHERE u.id COLLATE utf8mb4_unicode_ci = studio_drill_round.uid COLLATE utf8mb4_unicode_ci);

DELETE ssi FROM studio_study_session_item ssi
JOIN studio_study_session ss ON ss.id = ssi.session_id
WHERE NOT EXISTS (SELECT 1 FROM studio_sys_user u WHERE u.id COLLATE utf8mb4_unicode_ci = ss.uid COLLATE utf8mb4_unicode_ci);

DELETE t FROM studio_study_session t
WHERE NOT EXISTS (SELECT 1 FROM studio_sys_user u WHERE u.id COLLATE utf8mb4_unicode_ci = t.uid COLLATE utf8mb4_unicode_ci);
DELETE t FROM studio_wrong_pool_item t
WHERE NOT EXISTS (SELECT 1 FROM studio_sys_user u WHERE u.id COLLATE utf8mb4_unicode_ci = t.uid COLLATE utf8mb4_unicode_ci);
DELETE t FROM studio_question_user_meta t
WHERE NOT EXISTS (SELECT 1 FROM studio_sys_user u WHERE u.id COLLATE utf8mb4_unicode_ci = t.uid COLLATE utf8mb4_unicode_ci);
DELETE t FROM studio_drill_state t
WHERE NOT EXISTS (SELECT 1 FROM studio_sys_user u WHERE u.id COLLATE utf8mb4_unicode_ci = t.uid COLLATE utf8mb4_unicode_ci);
DELETE t FROM studio_drill_state_log t
WHERE NOT EXISTS (SELECT 1 FROM studio_sys_user u WHERE u.id COLLATE utf8mb4_unicode_ci = t.uid COLLATE utf8mb4_unicode_ci);
DELETE t FROM studio_practice_attempt t
WHERE NOT EXISTS (SELECT 1 FROM studio_sys_user u WHERE u.id COLLATE utf8mb4_unicode_ci = t.uid COLLATE utf8mb4_unicode_ci);
DELETE t FROM studio_answer_record t
WHERE NOT EXISTS (SELECT 1 FROM studio_sys_user u WHERE u.id COLLATE utf8mb4_unicode_ci = t.uid COLLATE utf8mb4_unicode_ci);
DELETE t FROM studio_study_time_log t
WHERE NOT EXISTS (SELECT 1 FROM studio_sys_user u WHERE u.id COLLATE utf8mb4_unicode_ci = t.uid COLLATE utf8mb4_unicode_ci);
DELETE t FROM studio_report_file t
WHERE NOT EXISTS (SELECT 1 FROM studio_sys_user u WHERE u.id COLLATE utf8mb4_unicode_ci = t.uid COLLATE utf8mb4_unicode_ci);
DELETE t FROM studio_sys_file t
WHERE NOT EXISTS (SELECT 1 FROM studio_sys_user u WHERE u.id COLLATE utf8mb4_unicode_ci = t.uid COLLATE utf8mb4_unicode_ci);
DELETE t FROM studio_undo_batch t
WHERE t.uid IS NOT NULL AND NOT EXISTS (SELECT 1 FROM studio_sys_user u WHERE u.id COLLATE utf8mb4_unicode_ci = t.uid COLLATE utf8mb4_unicode_ci);

-- ---------- 2. 清理 user1（u_mxzx3q0dxs）验收残留 ----------
-- 仅当该题：手动移出、从未答错、无任何练习档案、无任何首刷记录时才清理
DELETE p FROM studio_wrong_pool_item p
WHERE p.uid = 'u_mxzx3q0dxs' AND p.question_id = 1 AND p.status = 'OUT' AND p.wrong_count = 0 AND p.last_attempt_id IS NULL
  AND NOT EXISTS (SELECT 1 FROM studio_practice_attempt pa WHERE pa.uid = p.uid AND pa.question_id = p.question_id)
  AND NOT EXISTS (SELECT 1 FROM studio_answer_record ar WHERE ar.uid = p.uid AND ar.question_id = p.question_id);
DELETE m FROM studio_question_user_meta m
WHERE m.uid = 'u_mxzx3q0dxs' AND m.question_id IN (1, 6)
  AND m.starred = 0 AND m.personal_note IS NULL AND COALESCE(m.chapter_override, '') = ''
  AND NOT EXISTS (SELECT 1 FROM studio_wrong_pool_item p WHERE p.uid = m.uid AND p.question_id = m.question_id);

-- ---------- 3. 回填错题池累计错次 / 最近错误 ----------
-- 口径：首刷错题记录（studio_answer_record.is_ok=0，每题一条）
--     + 复现错题档案（studio_practice_attempt, scene='DRILL', verdict='WRONG'）
--     + 旧首刷错题档案（scene='FIRST_LEGACY'）仅在首刷记录不是错时补计，避免同一题首刷重复计数。
-- 只增不减（GREATEST），保护迁移后新产生的计数。
DROP TEMPORARY TABLE IF EXISTS tmp_pool_calc;
CREATE TEMPORARY TABLE tmp_pool_calc AS
SELECT p.uid, p.question_id,
       (SELECT COUNT(*) FROM studio_answer_record ar
         WHERE ar.uid = p.uid AND ar.question_id = p.question_id AND ar.is_ok = 0)
       + (SELECT COUNT(*) FROM studio_practice_attempt pa
           WHERE pa.uid = p.uid AND pa.question_id = p.question_id AND pa.verdict = 'WRONG' AND pa.scene = 'DRILL')
       + (SELECT COUNT(*) FROM studio_practice_attempt pa
           WHERE pa.uid = p.uid AND pa.question_id = p.question_id AND pa.verdict = 'WRONG' AND pa.scene = 'FIRST_LEGACY'
             AND NOT EXISTS (SELECT 1 FROM studio_answer_record ar
                              WHERE ar.uid = p.uid AND ar.question_id = p.question_id AND ar.is_ok = 0)) AS calc_wrong_count,
       GREATEST(
         COALESCE((SELECT MAX(ar.judged_at) FROM studio_answer_record ar
                    WHERE ar.uid = p.uid AND ar.question_id = p.question_id AND ar.is_ok = 0), '1970-01-01 00:00:00'),
         COALESCE((SELECT MAX(pa.created_at) FROM studio_practice_attempt pa
                    WHERE pa.uid = p.uid AND pa.question_id = p.question_id AND pa.verdict = 'WRONG'), '1970-01-01 00:00:00')
       ) AS calc_last_wrong_at
FROM studio_wrong_pool_item p;

UPDATE studio_wrong_pool_item p
JOIN tmp_pool_calc c ON c.uid = p.uid AND c.question_id = p.question_id
SET p.wrong_count = GREATEST(p.wrong_count, c.calc_wrong_count),
    p.last_wrong_at = CASE
        WHEN c.calc_last_wrong_at > '1970-01-01 00:00:00'
             AND (p.last_wrong_at IS NULL OR p.last_wrong_at < c.calc_last_wrong_at)
        THEN c.calc_last_wrong_at
        ELSE p.last_wrong_at
    END
WHERE p.wrong_count < c.calc_wrong_count
   OR (c.calc_last_wrong_at > '1970-01-01 00:00:00'
       AND (p.last_wrong_at IS NULL OR p.last_wrong_at < c.calc_last_wrong_at));
DROP TEMPORARY TABLE tmp_pool_calc;

-- ---------- 4. 补齐 WRONG 错题库成员镜像（studio_bank_item） ----------
INSERT INTO studio_bank_item(bank_id, question_id, sort_order, created_by)
SELECT b.id, p.question_id,
       COALESCE(mx.max_order, 0) + ROW_NUMBER() OVER (PARTITION BY b.id ORDER BY p.added_at, p.question_id) * 10,
       p.uid
FROM studio_wrong_pool_item p
JOIN studio_bank b ON b.kind = 'WRONG' AND b.uid = p.uid
LEFT JOIN (
    SELECT bank_id, MAX(sort_order) AS max_order FROM studio_bank_item GROUP BY bank_id
) mx ON mx.bank_id = b.id
LEFT JOIN studio_bank_item bi ON bi.bank_id = b.id AND bi.question_id = p.question_id
WHERE p.status = 'IN' AND bi.id IS NULL;