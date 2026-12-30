-- 清理 5 张「已无任何运行期消费者」的僵尸表（2026-12-30 用户要求「删除多余的表」）。
--
-- 判定依据（全部经代码与数据双向核对）：
--   1) studio_drill_round / studio_drill_round_item：旧版「按轮次的错题复现」，V28 起由 studio_drill_state（一题一份四态）
--      + studio_answer_record 承接。Java 侧无任何 SELECT/INSERT，无 @TableName 实体，仅 UndoService 的「删除题目」关联清理
--      清单与 SnapshotStore 白名单提到；数据最后写入 2026-12-28 13:45，此后无新增。共 7 轮 / 404 项（含 197 份历史讲评快照）。
--   2) studio_drill_progress：表注释自注「已废弃：V28 起由 studio_drill_round / item 取代」，0 行；仅被「删除视图」时清理。
--   3) z_archive_studio_view_bank / z_archive_studio_view_question：旧版 studio_view_bank / studio_view_question 的归档副本，
--      现役挂载关系在 studio_view_source / studio_view_item；36 行归档数据只被「删除视图」时清理、无读取方。
--
-- 删除前全量备份：运行数据/kaoyan-studio/backups/表清理-20261230/legacy-tables-5-20261230.sql（392,043 字节，含 Dump completed）。
-- 代码同步：UndoService 去掉 drill_progress / 两张归档表 / drill_round_item 的清理与快照、SnapshotStore 白名单移除对应表、
--          MybatisPlusConfig 租户表清单移除已删的 drill_progress 与 paper_score。
DROP TABLE IF EXISTS studio_drill_round_item;
DROP TABLE IF EXISTS studio_drill_round;
DROP TABLE IF EXISTS studio_drill_progress;
DROP TABLE IF EXISTS z_archive_studio_view_question;
DROP TABLE IF EXISTS z_archive_studio_view_bank;
