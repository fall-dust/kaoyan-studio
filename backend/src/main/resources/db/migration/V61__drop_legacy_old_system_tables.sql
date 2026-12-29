-- V61: 旧版“考研真题系统”已于 2026-12-29 退役删除，清除其遗留在 kaoyan 库中的全部 33 张无前缀旧表，
-- 以及 V8 归档、运行代码与撤回快照均不再引用的 4 张 z_archive_* 表。
-- 执行前已全量备份：数据备份/专项留档/遗留表清理-20261229/kaoyan-2026-12-29-213145.sql（95,360,663 字节）。
--
-- 保留（仍有现行消费者，不得误删）：
--   z_archive_studio_view_bank / z_archive_studio_view_question —— studio_undo_batch 的 VIEW_DELETE 快照与删除路径仍在使用；
--   studio_flyway_schema_history —— 现行 Flyway 迁移历史（旧 flyway_schema_history 一并删除，当前不再使用）。

SET FOREIGN_KEY_CHECKS = 0;

-- 1) 旧版考研真题系统 33 张旧表（含旧库默认 Flyway 历史表）
DROP TABLE IF EXISTS
    `agent_session`,
    `app_meta`,
    `audit_logs`,
    `bank_op_log`,
    `documents`,
    `flyway_schema_history`,
    `menu_group`,
    `menu_item`,
    `paper`,
    `paper_score`,
    `permissions`,
    `pool_bank`,
    `pool_bank_group_map`,
    `pool_bank_item`,
    `pool_group`,
    `profile`,
    `qtime_seg`,
    `question`,
    `question_answer`,
    `question_time`,
    `reproduce_instance_progress`,
    `role_permissions`,
    `roles`,
    `state_entry`,
    `subsystem`,
    `tenant_claim`,
    `user_credentials`,
    `user_roles`,
    `users`,
    `view`,
    `view_bank_mount`,
    `view_class`,
    `view_tombstone`;

-- 2) V8 归档的旧结构表：仅删除零引用者；保留两张 view 归档表（被撤回快照引用）
DROP TABLE IF EXISTS
    `z_archive_studio_paper`,
    `z_archive_studio_paper_score`,
    `z_archive_studio_redo_item`,
    `z_archive_studio_redo_round`;

SET FOREIGN_KEY_CHECKS = 1;