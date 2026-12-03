-- B 区跨群边界列 + C 区个人喜好记忆（topic_card 第三期）
CREATE EXTENSION IF NOT EXISTS vector;

-- social_profile_facts：区分全局可共享与仅限来源会话
ALTER TABLE social_profile_facts
    ADD COLUMN IF NOT EXISTS scope varchar(16) DEFAULT 'global' NOT NULL;

ALTER TABLE social_profile_facts
    ADD COLUMN IF NOT EXISTS source_chat varchar(64) DEFAULT '' NOT NULL;

CREATE INDEX IF NOT EXISTS social_profile_facts_qq_scope_idx
    ON social_profile_facts (qq_id, status, scope, source_chat);

-- 存量保护：自动主观评价默认锁在本群，避免旧数据跨群泄漏
UPDATE social_profile_facts
SET scope = 'chat'
WHERE source = 'auto'
  AND kind = 'impression'
  AND (scope IS NULL OR scope = 'global');

-- social_relations：单群观察默认仅本群；多群印证或主人可升全局
ALTER TABLE social_relations
    ADD COLUMN IF NOT EXISTS scope varchar(16) DEFAULT 'chat' NOT NULL;

ALTER TABLE social_relations
    ADD COLUMN IF NOT EXISTS source_chat varchar(64) DEFAULT '' NOT NULL;

ALTER TABLE social_relations
    ADD COLUMN IF NOT EXISTS seen_chats text DEFAULT '' NOT NULL;

UPDATE social_relations
SET scope = 'global'
WHERE source = 'master';

UPDATE social_relations
SET scope = 'chat'
WHERE source <> 'master'
  AND (scope IS NULL OR scope = '');

-- C 区：Bot 个人喜好（跨群共享；先天底盘 / 主人锁定 / 后天养成）
CREATE TABLE IF NOT EXISTS bot_preferences
(
    id                 bigserial PRIMARY KEY,
    topic              varchar(80)  DEFAULT ''                NOT NULL,
    topic_key          varchar(80)  DEFAULT ''                NOT NULL,
    keywords           text         DEFAULT ''                NOT NULL,
    valence            int          DEFAULT 0                 NOT NULL,
    engagement         int          DEFAULT 0                 NOT NULL,
    reason             varchar(120) DEFAULT ''                NOT NULL,
    origin             varchar(16)  DEFAULT 'learned'         NOT NULL,
    status             varchar(16)  DEFAULT 'active'          NOT NULL,
    suppress_until     timestamp,
    mention_count      int          DEFAULT 0                 NOT NULL,
    embedding          vector,
    last_triggered_at  timestamp    DEFAULT CURRENT_TIMESTAMP NOT NULL,
    updated_at         timestamp    DEFAULT CURRENT_TIMESTAMP NOT NULL,
    CONSTRAINT bot_preferences_topic_key_uid UNIQUE (topic_key)
);

CREATE INDEX IF NOT EXISTS bot_preferences_status_origin_idx
    ON bot_preferences (status, origin, last_triggered_at DESC);
