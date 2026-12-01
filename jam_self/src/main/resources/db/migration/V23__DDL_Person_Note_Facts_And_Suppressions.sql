-- 人物笔记结构化条目 + 抑制墓碑（记忆退役）
create table person_note_facts
(
    id                 bigserial                             not null
        constraint person_note_facts_pkey primary key,
    sender_id          bigint  default 0                     not null,
    content            varchar default ''::character varying not null,
    kind               varchar default 'preference'::character varying not null,
    source             varchar default 'auto'::character varying not null,
    last_confirmed_at  timestamp                             not null,
    created_at         timestamp                             not null,
    updated_at         timestamp                             not null
);

create index person_note_facts_sender_index
    on person_note_facts (sender_id);

create index person_note_facts_sender_kind_index
    on person_note_facts (sender_id, kind);

create table person_note_suppressions
(
    id         bigserial                             not null
        constraint person_note_suppressions_pkey primary key,
    sender_id  bigint  default 0                     not null,
    needle     varchar default ''::character varying not null,
    created_at timestamp                             not null,
    expires_at timestamp                             not null
);

create index person_note_suppressions_sender_expires_index
    on person_note_suppressions (sender_id, expires_at);
