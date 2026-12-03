-- B 区社交记忆：跨群共享人物卡 / 印象条目 / 群友两两关系（topic_card 第二期）
CREATE TABLE IF NOT EXISTS social_profiles
(
    qq_id              bigint PRIMARY KEY,
    preferred_name     varchar(80)  DEFAULT ''                NOT NULL,
    aliases            text         DEFAULT ''                NOT NULL,
    familiarity        int          DEFAULT 10                NOT NULL,
    affinity           int          DEFAULT 0                 NOT NULL,
    stance             varchar(160) DEFAULT ''                NOT NULL,
    stance_source      varchar(16)  DEFAULT 'auto'            NOT NULL,
    interaction_count  int          DEFAULT 0                 NOT NULL,
    last_seen_at       timestamp    DEFAULT CURRENT_TIMESTAMP NOT NULL,
    updated_at         timestamp    DEFAULT CURRENT_TIMESTAMP NOT NULL
);

CREATE TABLE IF NOT EXISTS social_profile_facts
(
    id                 bigserial PRIMARY KEY,
    qq_id              bigint                                 NOT NULL,
    kind               varchar(16)  DEFAULT 'preference'      NOT NULL,
    content            text         DEFAULT ''                NOT NULL,
    source             varchar(16)  DEFAULT 'auto'            NOT NULL,
    status             varchar(16)  DEFAULT 'active'          NOT NULL,
    suppress_until     timestamp,
    last_confirmed_at  timestamp                              NOT NULL,
    updated_at         timestamp                              NOT NULL
);

CREATE INDEX IF NOT EXISTS social_profile_facts_qq_status_idx
    ON social_profile_facts (qq_id, status);

CREATE TABLE IF NOT EXISTS social_relations
(
    id               bigserial PRIMARY KEY,
    user_a           bigint                                   NOT NULL,
    user_b           bigint                                   NOT NULL,
    relation         varchar(200) DEFAULT ''                  NOT NULL,
    evidence_count   int          DEFAULT 1                   NOT NULL,
    source           varchar(16)  DEFAULT 'auto'              NOT NULL,
    last_seen_at     timestamp    DEFAULT CURRENT_TIMESTAMP   NOT NULL,
    updated_at       timestamp    DEFAULT CURRENT_TIMESTAMP   NOT NULL,
    CONSTRAINT social_relations_pair_uid UNIQUE (user_a, user_b)
);

CREATE INDEX IF NOT EXISTS social_relations_user_a_idx ON social_relations (user_a);
CREATE INDEX IF NOT EXISTS social_relations_user_b_idx ON social_relations (user_b);
