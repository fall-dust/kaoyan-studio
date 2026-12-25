-- MySQL dump 10.13  Distrib 8.0.46, for Win64 (x86_64)
--
-- Host: 127.0.0.1    Database: kaoyan
-- ------------------------------------------------------
-- Server version	8.0.46

/*!40101 SET @OLD_CHARACTER_SET_CLIENT=@@CHARACTER_SET_CLIENT */;
/*!40101 SET @OLD_CHARACTER_SET_RESULTS=@@CHARACTER_SET_RESULTS */;
/*!40101 SET @OLD_COLLATION_CONNECTION=@@COLLATION_CONNECTION */;
/*!50503 SET NAMES utf8mb4 */;
/*!40103 SET @OLD_TIME_ZONE=@@TIME_ZONE */;
/*!40103 SET TIME_ZONE='+00:00' */;
/*!40014 SET @OLD_UNIQUE_CHECKS=@@UNIQUE_CHECKS, UNIQUE_CHECKS=0 */;
/*!40014 SET @OLD_FOREIGN_KEY_CHECKS=@@FOREIGN_KEY_CHECKS, FOREIGN_KEY_CHECKS=0 */;
/*!40101 SET @OLD_SQL_MODE=@@SQL_MODE, SQL_MODE='NO_AUTO_VALUE_ON_ZERO' */;
/*!40111 SET @OLD_SQL_NOTES=@@SQL_NOTES, SQL_NOTES=0 */;

--
-- Current Database: `kaoyan`
--

CREATE DATABASE /*!32312 IF NOT EXISTS*/ `kaoyan` /*!40100 DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci */ /*!80016 DEFAULT ENCRYPTION='N' */;

USE `kaoyan`;

--
-- Table structure for table `agent_session`
--

DROP TABLE IF EXISTS `agent_session`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `agent_session` (
  `session_id` varchar(64) NOT NULL,
  `uid` varchar(40) DEFAULT NULL,
  `title` varchar(200) DEFAULT NULL,
  `messages` json DEFAULT NULL,
  `draft` mediumtext,
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`session_id`),
  KEY `idx_agent_session_uid` (`uid`,`updated_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='智能体会话（按账号）';
/*!40101 SET character_set_client = @saved_cs_client */;

--
-- Table structure for table `ai_answer`
--

DROP TABLE IF EXISTS `ai_answer`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `ai_answer` (
  `qid` varchar(80) NOT NULL,
  `active_version` varchar(64) DEFAULT NULL COMMENT '当前生效版本',
  `updated_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`qid`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='AI 解析主记录（活性指针）';
/*!40101 SET character_set_client = @saved_cs_client */;

--
-- Table structure for table `ai_answer_version`
--

DROP TABLE IF EXISTS `ai_answer_version`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `ai_answer_version` (
  `version_id` varchar(64) NOT NULL,
  `qid` varchar(80) NOT NULL,
  `label` varchar(64) DEFAULT NULL,
  `model` varchar(80) DEFAULT NULL,
  `scope` json DEFAULT NULL COMMENT '原 scope 数组，如 ["modules"]',
  `blocks` json DEFAULT NULL COMMENT '可自由编排的块序列（图文混排）',
  `created_by` varchar(40) DEFAULT NULL,
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`version_id`),
  KEY `idx_aiv_qid` (`qid`,`created_at`),
  CONSTRAINT `fk_aiv_answer` FOREIGN KEY (`qid`) REFERENCES `ai_answer` (`qid`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='AI 解析版本（可回滚）';
/*!40101 SET character_set_client = @saved_cs_client */;

--
-- Table structure for table `ai_prompt`
--

DROP TABLE IF EXISTS `ai_prompt`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `ai_prompt` (
  `slot_key` varchar(64) NOT NULL COMMENT 'rewrite_system / layout_system / daily_system ...',
  `content` mediumtext NOT NULL,
  `versions` json DEFAULT NULL COMMENT '历史版本数组，原 versions 字段（不丢历史）',
  `updated_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  `updated_by` varchar(40) DEFAULT NULL,
  PRIMARY KEY (`slot_key`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='AI 提示词槽位（可自定义）';
/*!40101 SET character_set_client = @saved_cs_client */;

--
-- Table structure for table `ai_task`
--

DROP TABLE IF EXISTS `ai_task`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `ai_task` (
  `task_id` varchar(64) NOT NULL,
  `qid` varchar(80) DEFAULT NULL,
  `subject` varchar(16) DEFAULT NULL,
  `paper_id` varchar(64) DEFAULT NULL,
  `state` varchar(24) NOT NULL COMMENT 'queued/running/done/failed',
  `engine` varchar(40) DEFAULT NULL,
  `model` varchar(80) DEFAULT NULL,
  `steps` int NOT NULL DEFAULT '0',
  `finished_steps` int NOT NULL DEFAULT '0',
  `detail` json DEFAULT NULL COMMENT 'facts/figsUsed/lastQrev 等过程数据',
  `created_by` varchar(40) DEFAULT NULL COMMENT '发起人：任务只对发起人与 ops:system 可见',
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `started_at` datetime(3) DEFAULT NULL,
  `finished_at` datetime(3) DEFAULT NULL,
  PRIMARY KEY (`task_id`),
  KEY `idx_task_owner` (`created_by`,`created_at`),
  KEY `idx_task_state` (`state`),
  KEY `idx_task_qid` (`qid`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='AI 题卡生成任务';
/*!40101 SET character_set_client = @saved_cs_client */;

--
-- Table structure for table `app_meta`
--

DROP TABLE IF EXISTS `app_meta`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `app_meta` (
  `meta_key` varchar(80) NOT NULL,
  `meta_value` json DEFAULT NULL,
  `updated_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`meta_key`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='全站杂项状态（drawTick/genCursor/recent 等）';
/*!40101 SET character_set_client = @saved_cs_client */;

--
-- Table structure for table `audit_logs`
--

DROP TABLE IF EXISTS `audit_logs`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `audit_logs` (
  `id` bigint unsigned NOT NULL AUTO_INCREMENT,
  `created_at` datetime(3) NOT NULL,
  `actor_id` varchar(32) DEFAULT NULL,
  `actor_name` varchar(64) DEFAULT NULL,
  `action` varchar(48) NOT NULL,
  `target` varchar(200) DEFAULT NULL,
  `result` varchar(16) NOT NULL,
  `ip` varchar(45) DEFAULT NULL,
  `ua` varchar(255) DEFAULT NULL,
  `detail` varchar(2000) DEFAULT NULL,
  PRIMARY KEY (`id`),
  KEY `idx_audit_actor` (`actor_id`,`created_at`),
  KEY `idx_audit_action` (`action`,`created_at`)
) ENGINE=InnoDB AUTO_INCREMENT=1097 DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
/*!40101 SET character_set_client = @saved_cs_client */;

--
-- Table structure for table `bank_op_log`
--

DROP TABLE IF EXISTS `bank_op_log`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `bank_op_log` (
  `op_id` varchar(64) NOT NULL COMMENT '操作 id',
  `uid` varchar(40) NOT NULL COMMENT '操作账号',
  `title` varchar(200) NOT NULL COMMENT '操作标题',
  `summary` varchar(500) NOT NULL DEFAULT '' COMMENT '影响摘要',
  `snapshot` mediumtext NOT NULL COMMENT '执行前引用/标签状态/视图 mount 快照 JSON（不含成绩字段）',
  `undone` tinyint(1) NOT NULL DEFAULT '0' COMMENT '1=已回撤（置灰防重复）',
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `seq` bigint NOT NULL AUTO_INCREMENT,
  PRIMARY KEY (`op_id`),
  UNIQUE KEY `seq` (`seq`),
  KEY `idx_bol_uid_time` (`uid`,`created_at`)
) ENGINE=InnoDB AUTO_INCREMENT=78 DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='题库/挂载危险操作回撤快照日志';
/*!40101 SET character_set_client = @saved_cs_client */;

--
-- Table structure for table `card_module`
--

DROP TABLE IF EXISTS `card_module`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `card_module` (
  `card_module_key` varchar(64) COLLATE utf8mb4_unicode_ci NOT NULL,
  `slot` varchar(40) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `category` varchar(40) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `title` varchar(120) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `descr` text COLLATE utf8mb4_unicode_ci,
  `tone` varchar(40) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `color` varchar(40) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `ai_mode` varchar(24) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `is_fixed` tinyint NOT NULL DEFAULT '0',
  `enabled_by_default` tinyint NOT NULL DEFAULT '0',
  `is_multiple` tinyint NOT NULL DEFAULT '0',
  `sort_order` int NOT NULL DEFAULT '0',
  `preset_html` mediumtext COLLATE utf8mb4_unicode_ci,
  PRIMARY KEY (`card_module_key`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
/*!40101 SET character_set_client = @saved_cs_client */;

--
-- Table structure for table `card_module_field`
--

DROP TABLE IF EXISTS `card_module_field`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `card_module_field` (
  `card_module_key` varchar(64) COLLATE utf8mb4_unicode_ci NOT NULL,
  `field_key` varchar(60) COLLATE utf8mb4_unicode_ci NOT NULL,
  `label` varchar(120) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `field_rows` int NOT NULL DEFAULT '4',
  `placeholder` varchar(500) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `hint` varchar(500) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `wide` tinyint NOT NULL DEFAULT '0',
  `mono` tinyint NOT NULL DEFAULT '0',
  `required` tinyint NOT NULL DEFAULT '0',
  `fallback` tinyint NOT NULL DEFAULT '0',
  `sort_order` int NOT NULL DEFAULT '0',
  PRIMARY KEY (`card_module_key`,`field_key`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
/*!40101 SET character_set_client = @saved_cs_client */;

--
-- Table structure for table `daily_category`
--

DROP TABLE IF EXISTS `daily_category`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `daily_category` (
  `cat_key` varchar(40) NOT NULL,
  `label` varchar(80) DEFAULT NULL,
  `work` varchar(80) DEFAULT NULL,
  `kind` varchar(24) DEFAULT NULL,
  `enabled` tinyint NOT NULL DEFAULT '1',
  `sort_order` int NOT NULL DEFAULT '0',
  `comment_enabled` tinyint NOT NULL DEFAULT '0' COMMENT '原 comment（布尔：是否要 AI 短评）',
  `comment` text,
  `descr` text,
  PRIMARY KEY (`cat_key`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='每日一句分类';
/*!40101 SET character_set_client = @saved_cs_client */;

--
-- Table structure for table `daily_line`
--

DROP TABLE IF EXISTS `daily_line`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `daily_line` (
  `line_id` varchar(40) NOT NULL,
  `cat_key` varchar(40) NOT NULL COMMENT '原 cat',
  `text` text NOT NULL,
  `character_name` varchar(80) DEFAULT NULL COMMENT '原 character（角色名）',
  `source` varchar(160) DEFAULT NULL,
  `note` text,
  `tags` json DEFAULT NULL,
  PRIMARY KEY (`line_id`),
  KEY `idx_daily_line_cat` (`cat_key`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='每日一句台词库';
/*!40101 SET character_set_client = @saved_cs_client */;

--
-- Table structure for table `daily_quote_day`
--

DROP TABLE IF EXISTS `daily_quote_day`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `daily_quote_day` (
  `day_date` date NOT NULL,
  `line_id` varchar(40) DEFAULT NULL,
  `cat_key` varchar(40) DEFAULT NULL,
  `text` text,
  `comment` text COMMENT '当日 AI 短评',
  `verified` tinyint NOT NULL DEFAULT '0',
  `payload` json DEFAULT NULL COMMENT '当日完整台词对象（角色/出处/校验备注等）',
  PRIMARY KEY (`day_date`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='每日一句抽取结果';
/*!40101 SET character_set_client = @saved_cs_client */;

--
-- Table structure for table `data_module`
--

DROP TABLE IF EXISTS `data_module`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `data_module` (
  `module_key` varchar(64) COLLATE utf8mb4_unicode_ci NOT NULL,
  `title` varchar(120) COLLATE utf8mb4_unicode_ci NOT NULL,
  `short` varchar(60) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `descr` text COLLATE utf8mb4_unicode_ci,
  `icon` varchar(500) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `subject` varchar(16) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `id_prefix` varchar(40) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `title_field` varchar(60) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `list_conf` json DEFAULT NULL,
  `sort_conf` json DEFAULT NULL,
  `record_seq` bigint NOT NULL DEFAULT '0',
  `deleted_at` datetime(3) DEFAULT NULL,
  `updated_at` datetime(3) DEFAULT NULL,
  PRIMARY KEY (`module_key`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
/*!40101 SET character_set_client = @saved_cs_client */;

--
-- Table structure for table `data_module_field`
--

DROP TABLE IF EXISTS `data_module_field`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `data_module_field` (
  `module_key` varchar(64) COLLATE utf8mb4_unicode_ci NOT NULL,
  `field_key` varchar(60) COLLATE utf8mb4_unicode_ci NOT NULL,
  `label` varchar(120) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `field_type` varchar(20) COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'text',
  `required` tinyint NOT NULL DEFAULT '0',
  `max_len` int NOT NULL DEFAULT '0',
  `min_val` int NOT NULL DEFAULT '0',
  `is_unique` tinyint NOT NULL DEFAULT '0',
  `default_json` json DEFAULT NULL,
  `group_label` varchar(60) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `hint` varchar(200) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `options` json DEFAULT NULL,
  `sort_order` int NOT NULL DEFAULT '0',
  PRIMARY KEY (`module_key`,`field_key`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
/*!40101 SET character_set_client = @saved_cs_client */;

--
-- Table structure for table `data_module_record`
--

DROP TABLE IF EXISTS `data_module_record`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `data_module_record` (
  `module_key` varchar(64) COLLATE utf8mb4_unicode_ci NOT NULL,
  `record_id` varchar(64) COLLATE utf8mb4_unicode_ci NOT NULL,
  `body` json NOT NULL,
  `sort_order` bigint NOT NULL DEFAULT '0',
  `created_at` datetime(3) DEFAULT NULL,
  `updated_at` datetime(3) DEFAULT NULL,
  PRIMARY KEY (`module_key`,`record_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
/*!40101 SET character_set_client = @saved_cs_client */;

--
-- Table structure for table `documents`
--

DROP TABLE IF EXISTS `documents`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `documents` (
  `doc_key` varchar(300) NOT NULL,
  `body` longtext NOT NULL,
  `updated_at` datetime(3) NOT NULL,
  PRIMARY KEY (`doc_key`),
  KEY `idx_doc_prefix` (`doc_key`(80))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci ROW_FORMAT=COMPRESSED KEY_BLOCK_SIZE=8;
/*!40101 SET character_set_client = @saved_cs_client */;

--
-- Table structure for table `flyway_schema_history`
--

DROP TABLE IF EXISTS `flyway_schema_history`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `flyway_schema_history` (
  `installed_rank` int NOT NULL,
  `version` varchar(50) DEFAULT NULL,
  `description` varchar(200) NOT NULL,
  `type` varchar(20) NOT NULL,
  `script` varchar(1000) NOT NULL,
  `checksum` int DEFAULT NULL,
  `installed_by` varchar(100) NOT NULL,
  `installed_on` timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `execution_time` int NOT NULL,
  `success` tinyint(1) NOT NULL,
  PRIMARY KEY (`installed_rank`),
  KEY `flyway_schema_history_s_idx` (`success`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
/*!40101 SET character_set_client = @saved_cs_client */;

--
-- Table structure for table `kb_doc`
--

DROP TABLE IF EXISTS `kb_doc`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `kb_doc` (
  `id` varchar(64) COLLATE utf8mb4_unicode_ci NOT NULL,
  `space_key` varchar(40) COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'kb',
  `owner_uid` varchar(64) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `title` varchar(160) COLLATE utf8mb4_unicode_ci NOT NULL,
  `category` varchar(60) COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT '默认',
  `content` mediumtext COLLATE utf8mb4_unicode_ci NOT NULL,
  `pinned` tinyint NOT NULL DEFAULT '0',
  `created_by` varchar(64) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  KEY `idx_kb_space_owner` (`space_key`,`owner_uid`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
/*!40101 SET character_set_client = @saved_cs_client */;

--
-- Table structure for table `menu_group`
--

DROP TABLE IF EXISTS `menu_group`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `menu_group` (
  `group_key` varchar(40) COLLATE utf8mb4_unicode_ci NOT NULL,
  `label` varchar(80) COLLATE utf8mb4_unicode_ci NOT NULL,
  `subject` varchar(16) COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'both',
  `subjects` json DEFAULT NULL,
  `icon` varchar(500) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `hidden` tinyint NOT NULL DEFAULT '0',
  `sort_order` int NOT NULL DEFAULT '0',
  PRIMARY KEY (`group_key`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
/*!40101 SET character_set_client = @saved_cs_client */;

--
-- Table structure for table `menu_item`
--

DROP TABLE IF EXISTS `menu_item`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `menu_item` (
  `group_key` varchar(40) COLLATE utf8mb4_unicode_ci NOT NULL,
  `item_key` varchar(60) COLLATE utf8mb4_unicode_ci NOT NULL,
  `parent_key` varchar(60) COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT '',
  `depth` int NOT NULL DEFAULT '1',
  `label` varchar(120) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `short_label` varchar(60) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `view_key` varchar(80) COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT '',
  `view_gone` tinyint NOT NULL DEFAULT '0',
  `p1` varchar(60) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `p2` varchar(60) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `subject` varchar(16) COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'both',
  `subjects` json DEFAULT NULL,
  `cross_from` varchar(16) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `icon` varchar(500) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `hint` varchar(200) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `hidden` tinyint NOT NULL DEFAULT '0',
  `collapsed` tinyint NOT NULL DEFAULT '0',
  `papers` tinyint NOT NULL DEFAULT '0',
  `folder` tinyint NOT NULL DEFAULT '0',
  `sort_order` int NOT NULL DEFAULT '0',
  PRIMARY KEY (`group_key`,`item_key`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
/*!40101 SET character_set_client = @saved_cs_client */;

--
-- Table structure for table `paper`
--

DROP TABLE IF EXISTS `paper`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `paper` (
  `paper_id` varchar(64) NOT NULL COMMENT '卷 id，如 408-2024 / math-2026',
  `subject` varchar(16) NOT NULL COMMENT '科目 key：408 / math',
  `year` int DEFAULT NULL COMMENT '年份（无派生年份口径，原样保留）',
  `title` varchar(200) DEFAULT NULL,
  `headline` varchar(200) DEFAULT NULL,
  `full` decimal(7,2) NOT NULL DEFAULT '0.00',
  `q_count` int NOT NULL DEFAULT '0' COMMENT '题目数',
  `choice_count` int NOT NULL DEFAULT '0' COMMENT '选择题数',
  `scores` json DEFAULT NULL COMMENT '分值表/汇总，原 scores 字段',
  `extra` json DEFAULT NULL,
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`paper_id`),
  KEY `idx_paper_subject_year` (`subject`,`year`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='试卷（共享内容面）';
/*!40101 SET character_set_client = @saved_cs_client */;

--
-- Table structure for table `paper_score`
--

DROP TABLE IF EXISTS `paper_score`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `paper_score` (
  `uid` varchar(40) NOT NULL,
  `paper_id` varchar(64) NOT NULL,
  `earned` decimal(7,2) NOT NULL DEFAULT '0.00' COMMENT '本人卷面得分',
  `graded_at` datetime(3) DEFAULT NULL COMMENT '最近判卷时间',
  `updated_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`uid`,`paper_id`),
  KEY `idx_paper_score_paper` (`paper_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='卷成绩（按账号）';
/*!40101 SET character_set_client = @saved_cs_client */;

--
-- Table structure for table `permissions`
--

DROP TABLE IF EXISTS `permissions`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `permissions` (
  `code` varchar(48) NOT NULL,
  `grp` varchar(24) NOT NULL,
  `descr` varchar(160) NOT NULL,
  PRIMARY KEY (`code`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
/*!40101 SET character_set_client = @saved_cs_client */;

--
-- Table structure for table `pool_bank`
--

DROP TABLE IF EXISTS `pool_bank`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `pool_bank` (
  `bank_id` varchar(64) NOT NULL,
  `kind` varchar(16) NOT NULL DEFAULT 'wrong' COMMENT 'wrong错题库 / custom自建子题库 / paper试卷同名题库',
  `subject` varchar(16) DEFAULT NULL,
  `paper_id` varchar(64) DEFAULT NULL COMMENT '试卷同名题库对应 question.paper_id',
  `name` varchar(80) DEFAULT NULL,
  `descr` text,
  `color` varchar(24) DEFAULT NULL,
  `builtin` tinyint NOT NULL DEFAULT '0',
  `sort_order` int NOT NULL DEFAULT '0',
  `created_at` datetime(3) DEFAULT NULL,
  `updated_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`bank_id`),
  KEY `idx_pool_bank_subject` (`subject`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='错题库';
/*!40101 SET character_set_client = @saved_cs_client */;

--
-- Table structure for table `pool_bank_group_map`
--

DROP TABLE IF EXISTS `pool_bank_group_map`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `pool_bank_group_map` (
  `uid` varchar(40) NOT NULL COMMENT '归属账号',
  `bank_id` varchar(64) NOT NULL COMMENT '题库 pool_bank.bank_id',
  `group_id` varchar(64) NOT NULL COMMENT '分组 pool_group.group_id',
  PRIMARY KEY (`uid`,`bank_id`),
  KEY `idx_pbgm_group` (`group_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='题库到展示分组的归类映射';
/*!40101 SET character_set_client = @saved_cs_client */;

--
-- Table structure for table `pool_bank_item`
--

DROP TABLE IF EXISTS `pool_bank_item`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `pool_bank_item` (
  `uid` varchar(40) NOT NULL COMMENT '归属账号',
  `bank_id` varchar(64) NOT NULL COMMENT '目标库 pool_bank.bank_id',
  `qid` varchar(80) NOT NULL COMMENT 'question.qid（严格主键，不用题号）',
  `sort_no` int NOT NULL DEFAULT '0' COMMENT '手动排序权重',
  `excluded` tinyint(1) NOT NULL DEFAULT '0' COMMENT '1=原生题被排除覆盖（不删原题）',
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '入库时间',
  PRIMARY KEY (`uid`,`bank_id`,`qid`),
  KEY `idx_pbi_qid` (`uid`,`qid`),
  KEY `idx_pbi_bank_sort` (`uid`,`bank_id`,`sort_no`,`created_at`),
  KEY `fk_pbi_bank` (`bank_id`),
  KEY `fk_pbi_question` (`qid`),
  CONSTRAINT `fk_pbi_bank` FOREIGN KEY (`bank_id`) REFERENCES `pool_bank` (`bank_id`) ON DELETE CASCADE,
  CONSTRAINT `fk_pbi_question` FOREIGN KEY (`qid`) REFERENCES `question` (`qid`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='题库成员关系（按账号隔离）';
/*!40101 SET character_set_client = @saved_cs_client */;

--
-- Table structure for table `pool_group`
--

DROP TABLE IF EXISTS `pool_group`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `pool_group` (
  `group_id` varchar(64) NOT NULL COMMENT '分组 id',
  `uid` varchar(40) NOT NULL COMMENT '归属账号（个人展示习惯按账号隔离）',
  `name` varchar(40) NOT NULL COMMENT '分组名',
  `collapsed` tinyint(1) NOT NULL DEFAULT '0' COMMENT '左栏折叠状态',
  `sort_order` int NOT NULL DEFAULT '0',
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`group_id`),
  KEY `idx_pg_uid_sort` (`uid`,`sort_order`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='题库展示分组（纯归类，不隔离题库）';
/*!40101 SET character_set_client = @saved_cs_client */;

--
-- Table structure for table `profile`
--

DROP TABLE IF EXISTS `profile`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `profile` (
  `profile_id` varchar(40) NOT NULL,
  `account_id` varchar(40) DEFAULT NULL,
  `name` varchar(80) DEFAULT NULL,
  `gender` varchar(16) DEFAULT NULL,
  `birthday` date DEFAULT NULL,
  `phone` varchar(40) DEFAULT NULL,
  `email` varchar(120) DEFAULT NULL,
  `city` varchar(60) DEFAULT NULL,
  `hometown` varchar(60) DEFAULT NULL,
  `school` varchar(120) DEFAULT NULL,
  `major` varchar(120) DEFAULT NULL,
  `degree` varchar(40) DEFAULT NULL,
  `grade` varchar(40) DEFAULT NULL,
  `target_school` varchar(120) DEFAULT NULL,
  `target_major` varchar(120) DEFAULT NULL,
  `target_region` varchar(60) DEFAULT NULL,
  `target_type` varchar(40) DEFAULT NULL,
  `target_code` varchar(40) DEFAULT NULL,
  `exam_name` varchar(120) DEFAULT NULL,
  `exam_date` date DEFAULT NULL COMMENT '倒计时时间源（每人可不同）',
  `prep_start` date DEFAULT NULL,
  `exam_room` varchar(120) DEFAULT NULL,
  `daily_goal_hours` decimal(4,1) DEFAULT NULL,
  `daily_goal_qs` int DEFAULT NULL,
  `subjects` json DEFAULT NULL COMMENT '本人备考科目数组',
  `extra` json DEFAULT NULL COMMENT 'avatar/motto/notes/strengths/weaknesses/source',
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`profile_id`),
  UNIQUE KEY `uk_profile_account` (`account_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='个人档案';
/*!40101 SET character_set_client = @saved_cs_client */;

--
-- Table structure for table `qtime_seg`
--

DROP TABLE IF EXISTS `qtime_seg`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `qtime_seg` (
  `uid` varchar(40) NOT NULL,
  `seg_id` varchar(48) NOT NULL,
  `seen_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`uid`,`seg_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='计时段去重（按账号）';
/*!40101 SET character_set_client = @saved_cs_client */;

--
-- Table structure for table `question`
--

DROP TABLE IF EXISTS `question`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `question` (
  `qid` varchar(80) NOT NULL COMMENT '题目 id，如 408:2025-47 / M-2010-解答11',
  `paper_id` varchar(64) DEFAULT NULL COMMENT '原卷出处元数据（可空，仅作参考，不作为题库归属依据）',
  `subject` varchar(16) NOT NULL,
  `year` int DEFAULT NULL,
  `q_no` varchar(32) DEFAULT NULL,
  `q_type` varchar(24) NOT NULL COMMENT 'choice / blank / answer / ...',
  `section` varchar(40) DEFAULT NULL,
  `part` varchar(32) DEFAULT NULL,
  `sub` varchar(32) DEFAULT NULL,
  `chapter_id` varchar(80) DEFAULT NULL COMMENT '原 kp 字段',
  `book` varchar(80) DEFAULT NULL,
  `max_score` decimal(6,2) NOT NULL DEFAULT '0.00' COMMENT '满分（单点得分不得超此值）',
  `stem` mediumtext COMMENT '题干原文（逐字复现原卷）',
  `stem_text` mediumtext COMMENT '纯文本题干，原 stemText',
  `opts` json DEFAULT NULL COMMENT '选项数组，原 opts',
  `answer` mediumtext COMMENT '官方答案锚点，禁止 AI 生成覆盖',
  `analysis` mediumtext COMMENT '解析',
  `extra` json DEFAULT NULL COMMENT '渲染态快照：rich/layout/svg/modules/anaHtml/refs/examfig/hasFig/...',
  `qrev` bigint NOT NULL DEFAULT '0' COMMENT '题面版本号，AI 回滚据此比对',
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`qid`),
  KEY `idx_question_paper` (`paper_id`,`q_no`),
  KEY `idx_question_subject_year` (`subject`,`year`),
  KEY `idx_question_chapter` (`chapter_id`),
  CONSTRAINT `fk_question_paper` FOREIGN KEY (`paper_id`) REFERENCES `paper` (`paper_id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='题目（共享题面）';
/*!40101 SET character_set_client = @saved_cs_client */;

--
-- Table structure for table `question_answer`
--

DROP TABLE IF EXISTS `question_answer`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `question_answer` (
  `uid` varchar(40) NOT NULL,
  `qid` varchar(80) NOT NULL,
  `got_score` decimal(6,2) DEFAULT NULL COMMENT '本题得分；NULL=未判',
  `is_ok` tinyint DEFAULT NULL COMMENT '1 对 / 0 错 / NULL 未判',
  `user_answer` mediumtext COMMENT '用户原作答（重做后仍需保留）',
  `user_ans_html` mediumtext,
  `review` json DEFAULT NULL COMMENT '复核结论（只留复现池历史，不回写首刷档案）',
  `note` mediumtext COMMENT '私人备注（原 qtags.note）',
  `mine` json DEFAULT NULL,
  `loss` json DEFAULT NULL,
  `fix` json DEFAULT NULL,
  `solution` mediumtext,
  `pool_state` varchar(16) DEFAULT NULL COMMENT '复现四态：未复现/对/错/跳过',
  `starred` tinyint NOT NULL DEFAULT '0',
  `pool_out` tinyint NOT NULL DEFAULT '0' COMMENT '移出错题池标记（原 qtags.state）',
  `chapter_override` varchar(80) DEFAULT NULL COMMENT '个人章节归类覆盖（原 qtags.chapterId，不改共享题面）',
  `tag_tags` json DEFAULT NULL,
  `tag_note` varchar(400) DEFAULT NULL,
  `tag_state` varchar(16) DEFAULT NULL,
  `legacy` json DEFAULT NULL COMMENT '未列化的原始个人字段（ans/solution/mine/loss/fix/review 原值），迁移期不丢信息',
  `updated_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`uid`,`qid`),
  KEY `idx_qa_qid` (`qid`),
  KEY `idx_qa_pool` (`uid`,`pool_state`),
  KEY `idx_qa_tagged` (`uid`,`tag_state`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='单题作答/判分/备注/池状态（按账号）';
/*!40101 SET character_set_client = @saved_cs_client */;

--
-- Table structure for table `question_time`
--

DROP TABLE IF EXISTS `question_time`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `question_time` (
  `uid` varchar(40) NOT NULL,
  `bucket_key` varchar(64) NOT NULL COMMENT '原 buckets 键：卷-题号，如 2009-1',
  `total_seconds` int NOT NULL DEFAULT '0' COMMENT '原 total',
  `hit_count` int NOT NULL DEFAULT '0' COMMENT '原 n',
  `last_at` datetime(3) DEFAULT NULL COMMENT '原 last',
  `hist` json DEFAULT NULL COMMENT '原 hist 数组：[{d,sec,src}] 逐次计时记录',
  `updated_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`uid`,`bucket_key`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='单题计时（按账号）';
/*!40101 SET character_set_client = @saved_cs_client */;

--
-- Table structure for table `reproduce_instance_progress`
--

DROP TABLE IF EXISTS `reproduce_instance_progress`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `reproduce_instance_progress` (
  `uid` varchar(40) NOT NULL,
  `view_key` varchar(80) NOT NULL COMMENT '挂载型复现视图 key（一个视图=一个复现实例）',
  `qid` varchar(80) NOT NULL,
  `state` varchar(16) NOT NULL DEFAULT '未复现' COMMENT '仅四态：未复现/对/错/跳过',
  `updated_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`uid`,`view_key`,`qid`),
  KEY `idx_rip_view_state` (`uid`,`view_key`,`state`),
  KEY `fk_rip_question` (`qid`),
  CONSTRAINT `fk_rip_question` FOREIGN KEY (`qid`) REFERENCES `question` (`qid`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='复现实例进度（四态，按实例隔离）';
/*!40101 SET character_set_client = @saved_cs_client */;

--
-- Table structure for table `role_permissions`
--

DROP TABLE IF EXISTS `role_permissions`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `role_permissions` (
  `role_code` varchar(32) NOT NULL,
  `perm_code` varchar(48) NOT NULL,
  PRIMARY KEY (`role_code`,`perm_code`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
/*!40101 SET character_set_client = @saved_cs_client */;

--
-- Table structure for table `roles`
--

DROP TABLE IF EXISTS `roles`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `roles` (
  `code` varchar(32) NOT NULL,
  `name` varchar(48) NOT NULL,
  `descr` varchar(160) DEFAULT NULL,
  `builtin` tinyint(1) NOT NULL DEFAULT '0',
  PRIMARY KEY (`code`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
/*!40101 SET character_set_client = @saved_cs_client */;

--
-- Table structure for table `state_entry`
--

DROP TABLE IF EXISTS `state_entry`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `state_entry` (
  `uid` varchar(40) NOT NULL,
  `state_key` varchar(120) NOT NULL COMMENT '原 data 的键，如 408-mynote-2014-45',
  `value_json` mediumtext NOT NULL COMMENT '该键的 JSON 值（任意形态）',
  `ts` bigint NOT NULL DEFAULT '0' COMMENT '原 keyTs 时间戳，用于最近写入判定',
  `updated_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`uid`,`state_key`),
  KEY `idx_state_ts` (`uid`,`ts`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='前端状态键值（按账号）';
/*!40101 SET character_set_client = @saved_cs_client */;

--
-- Table structure for table `subsystem`
--

DROP TABLE IF EXISTS `subsystem`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `subsystem` (
  `subsystem_key` varchar(40) NOT NULL,
  `label` varchar(80) DEFAULT NULL,
  `short` varchar(40) DEFAULT NULL,
  `mark` varchar(40) DEFAULT NULL,
  `color` varchar(24) DEFAULT NULL,
  `descr` text,
  `sort_order` int NOT NULL DEFAULT '0',
  `builtin` tinyint NOT NULL DEFAULT '0',
  `lifecycle` varchar(20) DEFAULT NULL,
  `settings` json DEFAULT NULL,
  PRIMARY KEY (`subsystem_key`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='子系统（与题目无关的通用隔离域）';
/*!40101 SET character_set_client = @saved_cs_client */;

--
-- Table structure for table `tag`
--

DROP TABLE IF EXISTS `tag`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `tag` (
  `category_id` varchar(40) NOT NULL,
  `tag_id` varchar(40) NOT NULL,
  `name` varchar(80) NOT NULL,
  `match_json` json DEFAULT NULL COMMENT '原 match 数组（匹配关键词）',
  `sort_order` int NOT NULL DEFAULT '0',
  PRIMARY KEY (`category_id`,`tag_id`),
  CONSTRAINT `fk_tag_category` FOREIGN KEY (`category_id`) REFERENCES `tag_category` (`category_id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='标签';
/*!40101 SET character_set_client = @saved_cs_client */;

--
-- Table structure for table `tag_category`
--

DROP TABLE IF EXISTS `tag_category`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `tag_category` (
  `category_id` varchar(40) NOT NULL,
  `subject` varchar(16) DEFAULT NULL,
  `name` varchar(80) DEFAULT NULL,
  `role` varchar(24) DEFAULT NULL,
  `color` varchar(24) DEFAULT NULL,
  `sort_order` int NOT NULL DEFAULT '0',
  PRIMARY KEY (`category_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='标签分类';
/*!40101 SET character_set_client = @saved_cs_client */;

--
-- Table structure for table `tenant_claim`
--

DROP TABLE IF EXISTS `tenant_claim`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `tenant_claim` (
  `doc_key` varchar(160) NOT NULL COMMENT '被认领的文档键',
  `uid` varchar(40) NOT NULL,
  `claimed_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`doc_key`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='历史单值数据的归属认领';
/*!40101 SET character_set_client = @saved_cs_client */;

--
-- Table structure for table `user_credentials`
--

DROP TABLE IF EXISTS `user_credentials`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `user_credentials` (
  `user_id` varchar(32) NOT NULL,
  `algo` varchar(16) NOT NULL,
  `password_hash` varchar(255) NOT NULL,
  `password_updated_at` datetime(3) NOT NULL,
  `must_change` tinyint(1) NOT NULL DEFAULT '0',
  PRIMARY KEY (`user_id`),
  CONSTRAINT `fk_cred_user` FOREIGN KEY (`user_id`) REFERENCES `users` (`id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
/*!40101 SET character_set_client = @saved_cs_client */;

--
-- Table structure for table `user_roles`
--

DROP TABLE IF EXISTS `user_roles`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `user_roles` (
  `user_id` varchar(32) NOT NULL,
  `role_code` varchar(32) NOT NULL,
  PRIMARY KEY (`user_id`,`role_code`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
/*!40101 SET character_set_client = @saved_cs_client */;

--
-- Table structure for table `users`
--

DROP TABLE IF EXISTS `users`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `users` (
  `id` varchar(32) NOT NULL,
  `username` varchar(48) NOT NULL,
  `display_name` varchar(64) NOT NULL,
  `email` varchar(160) DEFAULT NULL,
  `status` varchar(16) NOT NULL DEFAULT 'active',
  `failed_count` int NOT NULL DEFAULT '0',
  `locked_until` datetime(3) DEFAULT NULL,
  `storage_bytes` bigint NOT NULL DEFAULT '0',
  `last_login_at` datetime(3) DEFAULT NULL,
  `created_at` datetime(3) NOT NULL,
  `updated_at` datetime(3) NOT NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_users_username` (`username`),
  UNIQUE KEY `uk_users_email` (`email`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
/*!40101 SET character_set_client = @saved_cs_client */;

--
-- Table structure for table `view`
--

DROP TABLE IF EXISTS `view`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `view` (
  `view_key` varchar(80) NOT NULL,
  `label` varchar(120) DEFAULT NULL,
  `short` varchar(60) DEFAULT NULL,
  `icon` varchar(500) DEFAULT NULL COMMENT '图标（内联 SVG path，可能很长）',
  `kind` varchar(24) NOT NULL COMMENT 'workspace / mount',
  `subject` varchar(16) DEFAULT NULL,
  `class_key` varchar(80) DEFAULT NULL,
  `class_name` varchar(80) DEFAULT NULL COMMENT '原 class（字符串，如 workspace）',
  `paper_id` varchar(40) DEFAULT NULL COMMENT '挂载试卷（mount 视图的 paperId）',
  `category` varchar(40) DEFAULT NULL COMMENT '原 category（exam / ...）',
  `mount` json DEFAULT NULL COMMENT '题单快照：{papers,tags,qids,keyword,tagMode,limit,poolBank}',
  `render` json DEFAULT NULL COMMENT '渲染配置：{groupBy,sort,showAnswer,...}',
  `rev` int NOT NULL DEFAULT '0',
  `status` varchar(24) DEFAULT NULL,
  `purpose` varchar(40) DEFAULT NULL,
  `origin` varchar(40) DEFAULT NULL,
  `ai_source` json DEFAULT NULL COMMENT '原 aiSource：{model,intent,componentCount,lastTurnActions,generationVersion}',
  `descr` text,
  `blocks` json DEFAULT NULL COMMENT '块序列：[{id,kind,span,title,text}]',
  `layout` json DEFAULT NULL,
  `selector` json DEFAULT NULL,
  `history` json DEFAULT NULL,
  `is_protected` tinyint NOT NULL DEFAULT '0',
  `review_state` varchar(24) DEFAULT NULL,
  `class_version` int NOT NULL DEFAULT '0',
  `created_by` varchar(40) DEFAULT NULL,
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`view_key`),
  KEY `idx_view_kind` (`kind`),
  KEY `idx_view_subject` (`subject`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='视图（挂在菜单上的可复用页面）';
/*!40101 SET character_set_client = @saved_cs_client */;

--
-- Table structure for table `view_bank_mount`
--

DROP TABLE IF EXISTS `view_bank_mount`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `view_bank_mount` (
  `view_key` varchar(80) NOT NULL COMMENT '视图 view.view_key',
  `bank_ids` json NOT NULL COMMENT '整库挂载来源 [bankId]',
  `direct_qids` json NOT NULL COMMENT '直接单题挂载来源 [qid]',
  `updated_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`view_key`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='视图题库挂载来源（重算后同步写回 view.mount）';
/*!40101 SET character_set_client = @saved_cs_client */;

--
-- Table structure for table `view_class`
--

DROP TABLE IF EXISTS `view_class`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `view_class` (
  `class_key` varchar(40) NOT NULL,
  `name` varchar(60) NOT NULL,
  `short_name` varchar(40) NOT NULL DEFAULT '',
  `icon` varchar(500) NOT NULL DEFAULT '',
  `descr` varchar(300) NOT NULL DEFAULT '',
  `renderer` varchar(60) NOT NULL DEFAULT '',
  `default_key` varchar(60) NOT NULL DEFAULT '',
  `class_version` int NOT NULL DEFAULT '1',
  `creatable` tinyint NOT NULL DEFAULT '0',
  `instance_mode` varchar(10) NOT NULL DEFAULT 'single',
  `default_purpose` varchar(40) NOT NULL DEFAULT 'unspecified',
  `purposes` json DEFAULT NULL,
  `renderer_natives` json DEFAULT NULL,
  `slots` json DEFAULT NULL,
  `regions` json DEFAULT NULL,
  `capabilities` json DEFAULT NULL,
  `checks` json DEFAULT NULL,
  `state_json` json DEFAULT NULL,
  `nav_json` json DEFAULT NULL,
  `sort_order` int NOT NULL DEFAULT '0',
  `updated_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`class_key`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
/*!40101 SET character_set_client = @saved_cs_client */;

--
-- Table structure for table `view_tombstone`
--

DROP TABLE IF EXISTS `view_tombstone`;
/*!40101 SET @saved_cs_client     = @@character_set_client */;
/*!50503 SET character_set_client = utf8mb4 */;
CREATE TABLE `view_tombstone` (
  `view_key` varchar(80) NOT NULL,
  `deleted_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`view_key`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='已删除视图墓碑（防复活）';
/*!40101 SET character_set_client = @saved_cs_client */;
/*!40103 SET TIME_ZONE=@OLD_TIME_ZONE */;

/*!40101 SET SQL_MODE=@OLD_SQL_MODE */;
/*!40014 SET FOREIGN_KEY_CHECKS=@OLD_FOREIGN_KEY_CHECKS */;
/*!40014 SET UNIQUE_CHECKS=@OLD_UNIQUE_CHECKS */;
/*!40101 SET CHARACTER_SET_CLIENT=@OLD_CHARACTER_SET_CLIENT */;
/*!40101 SET CHARACTER_SET_RESULTS=@OLD_CHARACTER_SET_RESULTS */;
/*!40101 SET COLLATION_CONNECTION=@OLD_COLLATION_CONNECTION */;
/*!40111 SET SQL_NOTES=@OLD_SQL_NOTES */;

-- Dump completed on 2026-12-25 17:06:20
