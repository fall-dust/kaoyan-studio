-- 双层菜单边界：SYSTEM 空间公共骨架菜单（uid 必须为空）/ USER 用户个人挂载层（uid 为归属人，仅本人可见可写）
-- 存量菜单全部保持公共空间骨架，不根据标题或目标视图猜测归属。
ALTER TABLE studio_menu_node
    ADD COLUMN scope_type VARCHAR(16) NOT NULL DEFAULT 'SYSTEM' AFTER subsystem_id,
    ADD COLUMN uid VARCHAR(32) NULL AFTER scope_type,
    ADD KEY idx_menu_scope_owner (scope_type, uid, subsystem_id, parent_id),
    ADD KEY idx_menu_uid_sub (uid, subsystem_id),
    ADD CONSTRAINT chk_menu_scope_uid CHECK (
        (scope_type = 'SYSTEM' AND uid IS NULL) OR
        (scope_type = 'USER' AND uid IS NOT NULL)
    );

UPDATE studio_menu_node SET scope_type = 'SYSTEM', uid = NULL WHERE scope_type <> 'SYSTEM' OR uid IS NOT NULL;
