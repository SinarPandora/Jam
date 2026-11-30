-- 表达习惯与黑话（JAM-59）：按会话范围存储，供 LLM 闲聊采样注入
create table chat_expressions
(
    id         bigserial                             not null
        constraint chat_expressions_pkey primary key,
    chat_type  varchar default ''::character varying not null,
    chat_id    bigint  default '-1'::integer         not null,
    situation  varchar default ''::character varying not null,
    style      varchar default ''::character varying not null,
    weight     integer default 1                     not null
);

create index chat_expressions_scope_index
    on chat_expressions (chat_type, chat_id);

create table jargon_terms
(
    id         bigserial                             not null
        constraint jargon_terms_pkey primary key,
    chat_type  varchar default ''::character varying not null,
    chat_id    bigint  default '-1'::integer         not null,
    term       varchar default ''::character varying not null,
    meaning    varchar default ''::character varying not null,
    weight     integer default 1                     not null
);

create index jargon_terms_scope_index
    on jargon_terms (chat_type, chat_id);
