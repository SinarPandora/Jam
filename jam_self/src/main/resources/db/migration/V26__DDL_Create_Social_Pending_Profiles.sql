-- B 区社交记忆补充：被口头介绍但暂未匹配到 QQ 号的待认领人物草稿
CREATE TABLE IF NOT EXISTS social_pending_profiles
(
    id             bigserial PRIMARY KEY,
    chat_type      varchar(16)  NOT NULL,
    chat_id        bigint       NOT NULL,
    name           varchar(80)  NOT NULL,
    aliases        text         DEFAULT ''                NOT NULL,
    facts          text         DEFAULT ''                NOT NULL,
    introducer_qq  bigint       DEFAULT 0                 NOT NULL,
    relation_hint  varchar(200) DEFAULT ''                NOT NULL,
    status         varchar(16)  DEFAULT 'pending'         NOT NULL,
    claimed_qq     bigint,
    created_at     timestamp    DEFAULT CURRENT_TIMESTAMP NOT NULL,
    updated_at     timestamp    DEFAULT CURRENT_TIMESTAMP NOT NULL
);

CREATE INDEX IF NOT EXISTS social_pending_profiles_chat_status_idx
    ON social_pending_profiles (chat_type, chat_id, status);

CREATE INDEX IF NOT EXISTS social_pending_profiles_status_updated_idx
    ON social_pending_profiles (status, updated_at);
