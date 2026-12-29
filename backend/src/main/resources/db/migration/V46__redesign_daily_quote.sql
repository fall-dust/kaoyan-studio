-- 每日一句重设计：全局共享句库 + 按账号隔离的今日句/换一句记录
-- 旧表 studio_daily_quote_day 与 kv:daily-custom-prompt 已在迁移前备份至 backups/daily-redesign-20261229_094944/

-- 1. 分类表收敛：清掉迁移遗留的 work/kind/comment_enabled/comment（comment 先并入 descr），引入「允许 AI 补句」开关
ALTER TABLE studio_daily_category
    ADD COLUMN allow_gen TINYINT(1) NOT NULL DEFAULT 1 AFTER enabled,
    ADD COLUMN descr_clean TEXT NULL AFTER allow_gen;

UPDATE studio_daily_category
SET descr_clean = COALESCE(NULLIF(TRIM(descr), ''), NULLIF(TRIM(comment), ''), '');

UPDATE studio_daily_category
SET descr_clean = '有作者、作品与年代可核对的真实语句（AI 不生成，仅人工/精选入库）',
    allow_gen = 0
WHERE code = 'real';

UPDATE studio_daily_category
SET descr_clean = '英雄原台词，标角色与皮肤/语音出处', allow_gen = 1
WHERE code = 'wangzhe' AND descr_clean = '';

UPDATE studio_daily_category
SET descr_clean = '角色原台词，标角色与语音出处', allow_gen = 1
WHERE code = 'yuanshen' AND descr_clean = '';

ALTER TABLE studio_daily_category
    DROP COLUMN work,
    DROP COLUMN kind,
    DROP COLUMN comment_enabled,
    DROP COLUMN comment,
    DROP COLUMN descr;

ALTER TABLE studio_daily_category
    CHANGE COLUMN descr_clean descr TEXT NULL,
    ADD UNIQUE KEY uk_daily_cat_code (code);

-- 2. 句子表补齐来源、核验、原文/外文原句、标签与去重哈希
ALTER TABLE studio_daily_line
    ADD COLUMN original_text TEXT NULL AFTER note,
    ADD COLUMN tags VARCHAR(255) NOT NULL DEFAULT '' AFTER original_text,
    ADD COLUMN origin VARCHAR(16) NOT NULL DEFAULT 'library' AFTER tags,
    ADD COLUMN verified TINYINT(1) NOT NULL DEFAULT 1 AFTER origin,
    ADD COLUMN check_note VARCHAR(255) NOT NULL DEFAULT '' AFTER verified,
    ADD COLUMN text_hash CHAR(64) NULL AFTER check_note,
    ADD COLUMN created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) AFTER text_hash,
    ADD UNIQUE KEY uk_daily_line_hash (text_hash),
    ADD KEY idx_daily_line_cat_ver (category_id, verified);

UPDATE studio_daily_line
SET text_hash = SHA2(REGEXP_REPLACE(text, '[[:space:]「」『』“”"‘’'']', ''), 256)
WHERE text_hash IS NULL;

-- 3. 按用户隔离的抽取偏好与计数器（draw_tick 单调递增，gen_cursor 用于 AI 补句分类轮转）
CREATE TABLE studio_daily_user_pref (
    uid VARCHAR(40) NOT NULL PRIMARY KEY,
    gen_every INT NOT NULL DEFAULT 4,
    comment_enabled TINYINT(1) NOT NULL DEFAULT 1,
    auto_check_daily INT NOT NULL DEFAULT 2,
    draw_tick BIGINT NOT NULL DEFAULT 0,
    gen_cursor INT NOT NULL DEFAULT 0,
    last_auto_check_date DATE NULL,
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 4. 按用户隔离的今日主句/换一句记录（seq 为当日第几次出句，comment 缓存当次短评，不依赖旧排期表）
CREATE TABLE studio_daily_draw (
    id BIGINT NOT NULL AUTO_INCREMENT,
    uid VARCHAR(40) NOT NULL,
    draw_date DATE NOT NULL,
    seq INT NOT NULL,
    tick BIGINT NOT NULL,
    line_id BIGINT NOT NULL,
    from_source VARCHAR(16) NOT NULL DEFAULT 'library',
    comment VARCHAR(255) NOT NULL DEFAULT '',
    comment_tried TINYINT(1) NOT NULL DEFAULT 0,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_draw_uid_date_seq (uid, draw_date, seq),
    KEY idx_draw_uid_date (uid, draw_date),
    KEY idx_draw_uid_line (uid, line_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 5. 清理旧「按日排期」表与废弃的通用 KV 自定义提示词（均已备份）
DROP TABLE IF EXISTS studio_daily_quote_day;
DELETE FROM state_entry WHERE state_key = 'kv:daily-custom-prompt';
