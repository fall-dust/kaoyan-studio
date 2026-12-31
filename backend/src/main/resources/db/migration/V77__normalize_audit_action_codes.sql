-- 审计动作码命名统一为「模块.动作」的点分小写（如 auth.login、share-pack.publish）。
-- 早期版本有三处混用了下划线或全大写风格，界面会把这些原始码直接暴露给管理员；
-- 这里把历史数据一并改写成新名字，之后代码只产生新码，前端映射表也只保留新码。

UPDATE `studio_audit_log` SET `action` = 'user.reset-password'          WHERE `action` = 'user.reset_password';
UPDATE `studio_audit_log` SET `action` = 'setting.account-cancel.update' WHERE `action` = 'setting.account_cancel.update';
UPDATE `studio_audit_log` SET `action` = 'ai.key-reveal'                 WHERE `action` = 'AI_PROVIDER_KEY_REVEAL';
