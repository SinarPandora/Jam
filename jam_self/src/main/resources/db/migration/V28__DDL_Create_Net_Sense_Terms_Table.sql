-- D 区网感词条（CoM 第 4 期最小实现）：独立新表，不升级旧 jargon_terms
CREATE EXTENSION IF NOT EXISTS vector;

CREATE TABLE IF NOT EXISTS net_sense_terms
(
    id             bigserial PRIMARY KEY,
    chat_type      varchar      DEFAULT ''                NOT NULL,
    chat_id        bigint       DEFAULT -1                 NOT NULL,
    term           varchar(80)  DEFAULT ''                 NOT NULL,
    aliases        text         DEFAULT ''                 NOT NULL,
    meaning        varchar(200) DEFAULT ''                 NOT NULL,
    source         varchar(32)  DEFAULT 'manual'           NOT NULL,
    confidence     int          DEFAULT 3                  NOT NULL,
    embedding      vector,
    hit_count      int          DEFAULT 0                  NOT NULL,
    suppress_until timestamp,
    created_at     timestamp    DEFAULT CURRENT_TIMESTAMP  NOT NULL,
    updated_at     timestamp    DEFAULT CURRENT_TIMESTAMP  NOT NULL
);

CREATE UNIQUE INDEX IF NOT EXISTS net_sense_terms_scope_term_uid
    ON net_sense_terms (chat_type, chat_id, lower(term));

CREATE INDEX IF NOT EXISTS net_sense_terms_scope_idx
    ON net_sense_terms (chat_type, chat_id, updated_at DESC);

-- 有用旧行迁入：同源同词（忽略大小写）只留 weight 最高、id 最新的一行，避免撞唯一索引
INSERT INTO net_sense_terms (chat_type, chat_id, term, aliases, meaning, source, confidence, hit_count, created_at, updated_at)
SELECT j.chat_type,
       j.chat_id,
       j.term,
       '',
       j.meaning,
       'legacy',
       3,
       GREATEST(0, j.weight),
       CURRENT_TIMESTAMP,
       CURRENT_TIMESTAMP
FROM (
    SELECT DISTINCT ON (chat_type, chat_id, lower(term))
           chat_type, chat_id, term, meaning, weight
    FROM jargon_terms
    WHERE trim(term) <> ''
      AND trim(meaning) <> ''
    ORDER BY chat_type, chat_id, lower(term), weight DESC, id DESC
) j
WHERE NOT EXISTS (
    SELECT 1
    FROM net_sense_terms n
    WHERE n.chat_type = j.chat_type
      AND n.chat_id = j.chat_id
      AND lower(n.term) = lower(j.term)
);
