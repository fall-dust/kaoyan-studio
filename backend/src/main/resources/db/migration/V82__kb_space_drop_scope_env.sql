-- ============================================================================
-- V82__kb_space_drop_scope_env.sql
-- 知识库空间不区分 scope（文档自身有 USER/SYSTEM 归属），清掉 env.scope，
-- 避免菜单 URL 被注入无意义的 ?scope=all 导致高亮判定与地址栏噪音。
-- ============================================================================

UPDATE `studio_subsystem`
   SET `settings_json` = '{}'
 WHERE `code` = 'kb';
