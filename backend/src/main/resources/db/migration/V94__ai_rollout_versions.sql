-- V94（切片 21）：AI 全维度灰度版本表（模型 / Embedding / 检索策略 / 能力 Schema）
-- 提示词继续复用 studio_ai_prompt + studio_ai_prompt_version；激活指针与金丝雀配置存 studio_sys_setting。
CREATE TABLE IF NOT EXISTS `studio_ai_rollout_version` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `dimension` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL COMMENT 'MODEL / EMBEDDING / RETRIEVAL / CAPABILITY_SCHEMA',
  `version_key` varchar(80) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL COMMENT '维度内唯一版本 key',
  `title` varchar(120) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT '',
  `config_json` json DEFAULT NULL COMMENT '版本配置（模型名/providerName、embedding model、RRF 参数、Schema 严格度等）',
  `note` varchar(300) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT '',
  `created_by` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_ai_rollout_dim_key` (`dimension`,`version_key`),
  KEY `idx_ai_rollout_dimension` (`dimension`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='AI 灰度版本定义（独立版本、只切指针不删历史）';

INSERT IGNORE INTO `studio_ai_rollout_version`(`dimension`,`version_key`,`title`,`config_json`,`note`,`created_by`) VALUES
('MODEL','default','跟随用户当前激活模型',JSON_OBJECT(),'默认版本：使用用户自己的激活 provider 与模型','system'),
('MODEL','deepseek-flash','DeepSeek 官方 · deepseek-flash',JSON_OBJECT('providerName','DeepSeek 官方','model','deepseek-flash'),'需用户已配置同名提供商','system'),
('MODEL','doubao-seed-2-1-pro-260915','火山方舟（豆包 Doubao）',JSON_OBJECT('providerName','火山方舟（豆包 Doubao）','model','doubao-seed-2-1-pro-260915'),'需用户已配置同名提供商','system'),
('EMBEDDING','bge-m3','BGE-M3（1024 维语义向量）',JSON_OBJECT('model','bge-m3','provider','bge-m3','dim',1024),'生产默认语义向量模型','system'),
('EMBEDDING','local-hash-1024-v1','本地哈希 1024 维（同维灰度候选）',JSON_OBJECT('model','local-hash-1024-v1','provider','hash','dim',1024),'与 1024 维索引同维，可用于无外发灰度测试','system'),
('RETRIEVAL','hybrid-rrf-v1','混合检索 RRF v1（等权）',JSON_OBJECT('mode','hybrid','rrfK',60,'lexicalWeight',1.0,'semanticWeight',1.0,'candidateMultiplier',3),'默认策略','system'),
('RETRIEVAL','weighted-rrf-v2','加权 RRF v2（语义优先）',JSON_OBJECT('mode','hybrid','rrfK',40,'lexicalWeight',0.6,'semanticWeight',1.4,'candidateMultiplier',4),'候选放大 4 倍、语义权重更高','system'),
('CAPABILITY_SCHEMA','capability-schema-v2','能力 Schema v2（默认）',JSON_OBJECT('closedByDefault',FALSE,'rejectEmptyRequired',FALSE,'rejectDangerousKeys',FALSE,'maxDepth',32),'现有校验规则','system'),
('CAPABILITY_SCHEMA','capability-schema-v3','能力 Schema v3（严格）',JSON_OBJECT('closedByDefault',TRUE,'rejectEmptyRequired',TRUE,'rejectDangerousKeys',TRUE,'maxDepth',8),'默认禁止未声明字段，拒绝空必填/危险键/过深嵌套','system');
