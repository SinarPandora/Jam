-- 轻量人物笔记（JAM-59 M3）：按 QQ 号存短记忆，供 LLM 闲聊注入
create table person_notes
(
    id         bigserial                             not null
        constraint person_notes_pkey primary key,
    sender_id  bigint  default 0                     not null,
    note       varchar default ''::character varying not null,
    updated_at timestamp                             not null
);

create unique index person_notes_sender_id_uindex
    on person_notes (sender_id);
