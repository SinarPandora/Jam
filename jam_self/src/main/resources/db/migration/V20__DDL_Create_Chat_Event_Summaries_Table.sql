-- 会话事件摘要（JAM-91 第二刀）：按会话存短摘要，供 LLM 闲聊注入；向量召回后期再加
create table chat_event_summaries
(
    id         bigserial                             not null
        constraint chat_event_summaries_pkey primary key,
    chat_type  varchar default ''::character varying not null,
    chat_id    bigint  default 0                     not null,
    summary    varchar default ''::character varying not null,
    created_at timestamp                             not null
);

create index chat_event_summaries_chat_created_index
    on chat_event_summaries (chat_type, chat_id, created_at desc);
