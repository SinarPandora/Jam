-- 群话题卡：单表滚动写入，按向量 / 时间段召回（topic_card 记忆引擎）
CREATE EXTENSION IF NOT EXISTS vector;

CREATE TABLE IF NOT EXISTS chat_topic_cards
(
    id             bigserial PRIMARY KEY,
    chat_type      varchar                                   NOT NULL,
    chat_id        bigint                                    NOT NULL,
    title          varchar(120)                              NOT NULL,
    summary        text                                      NOT NULL,
    participants   text         DEFAULT ''                   NOT NULL,
    message_count  int          DEFAULT 1                    NOT NULL,
    first_msg_id   bigint       DEFAULT 0                    NOT NULL,
    last_msg_id    bigint       DEFAULT 0                    NOT NULL,
    embedding      vector,
    started_at     timestamp    DEFAULT CURRENT_TIMESTAMP    NOT NULL,
    last_active_at timestamp    DEFAULT CURRENT_TIMESTAMP    NOT NULL,
    updated_at     timestamp    DEFAULT CURRENT_TIMESTAMP    NOT NULL
);

CREATE INDEX IF NOT EXISTS chat_topic_cards_chat_active_idx
    ON chat_topic_cards (chat_type, chat_id, last_active_at DESC);
