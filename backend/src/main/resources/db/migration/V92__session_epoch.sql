-- V92（切片 18）：会话纪元（跨实例即时踢下线）
-- studio_sys_user.session_epoch 在登录时写入 HttpSession；每个已认证请求由 SessionEpochFilter 与库里当前值比对。
-- 改密、管理员踢下线、禁用/删除角色等调用 kickUser 时 session_epoch + 1，所有实例上的旧会话在下一次请求立即 401，
-- 不再依赖单机内存 Session / SessionRegistry 才能失效（多节点共享同一 MySQL，因此跨实例即生效）。

ALTER TABLE `studio_sys_user`
    ADD COLUMN `session_epoch` INT NOT NULL DEFAULT 0 COMMENT '会话纪元：踢下线/改密等+1，旧会话下一次请求即失效（跨实例）' AFTER `last_login_at`;
