-- AI 密钥全私有收口：取消公共秘钥（uid IS NULL），每个用户只能使用自己的密钥

-- 1. 历史公共提供商归属给 OWNER 账号（保留原 API Key 密文不丢失，转为该用户的私有配置）；
--    若极端情况下无 OWNER，则归属给最早创建的用户。
UPDATE studio_ai_provider
SET uid = COALESCE(
    (SELECT u.id FROM studio_sys_user u
      JOIN studio_sys_user_role ur ON ur.user_id = u.id
      JOIN studio_sys_role r ON r.id = ur.role_id
      WHERE r.code = 'OWNER'
      ORDER BY u.created_at ASC, u.id ASC LIMIT 1),
    (SELECT u2.id FROM studio_sys_user u2 ORDER BY u2.created_at ASC, u2.id ASC LIMIT 1)
)
WHERE uid IS NULL OR uid = '';

-- 2. 清理激活标记：已停用的一律不激活；同一用户下多条激活的按 sort_order、id 升序仅保留第一条
UPDATE studio_ai_provider SET is_active = 0 WHERE enabled = 0 AND is_active = 1;

UPDATE studio_ai_provider p1
JOIN studio_ai_provider p2
  ON p2.uid = p1.uid
 AND p2.is_active = 1
SET p1.is_active = 0
WHERE p1.is_active = 1
  AND (p2.sort_order < p1.sort_order OR (p2.sort_order = p1.sort_order AND p2.id < p1.id));

-- 3. uid 设为必填并加索引，杜绝公共（NULL）记录再次产生
ALTER TABLE studio_ai_provider
    MODIFY COLUMN uid VARCHAR(32) NOT NULL COMMENT '归属用户 uid（严格私有，不提供公共密钥）';

CREATE INDEX idx_ai_provider_uid ON studio_ai_provider(uid);
