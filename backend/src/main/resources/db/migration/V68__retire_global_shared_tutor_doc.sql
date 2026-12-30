-- AI 精讲收敛为单一私有作用域：题目本身只对作者可见，「全站共享精讲」没有任何真实消费者，
-- 因此发布/撤回/共享脱敏与作者署名整条链路全部下线（TutorService / TutorController 已移除）。
--
-- 存量数据取舍：历史 scope='SYSTEM' 的版本行一律停用（is_active=0），但不物理删除、不改 scope、不改 version_no，
-- 以便回溯与日后按需手工收回为个人版本；所有读取路径已改为 scope='USER' AND uid=当前用户，
-- 停用后不会再出现在版本列表、也不会再点亮「本题有 AI 精讲」角标。
UPDATE studio_tutor_doc SET is_active = 0 WHERE scope = 'SYSTEM' AND is_active = 1;
