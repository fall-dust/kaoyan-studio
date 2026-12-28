-- V43：非 owner 账号不预置继承原公共标签库。
-- V42 迁移时把原全局 4 个标签分类 / 68 个标签复制给了全部 5 个既有账号，但普通用户（如 user1、gate）
-- 初始「我的标签」应为空，由本人后续自行新建或从共享包引入。仅 owner（原全局标签维护者）保留该套标签。

DELETE qt FROM studio_question_tag qt
INNER JOIN studio_sys_user u ON u.id = qt.uid
WHERE u.username <> 'owner';

DELETE t FROM studio_tag t
INNER JOIN studio_sys_user u ON u.id = t.uid
WHERE u.username <> 'owner';

DELETE c FROM studio_tag_category c
INNER JOIN studio_sys_user u ON u.id = c.uid
WHERE u.username <> 'owner';
