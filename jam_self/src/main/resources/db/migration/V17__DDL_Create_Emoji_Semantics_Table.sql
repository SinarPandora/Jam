-- 表情语义标签（JAM-59）：关键词命中后附带 CQ/URL 表情
create table emoji_semantics
(
    id       bigserial                             not null
        constraint emoji_semantics_pkey primary key,
    keyword  varchar default ''::character varying not null,
    payload  varchar default ''::character varying not null,
    weight   integer default 1                     not null
);

create index emoji_semantics_keyword_index
    on emoji_semantics (keyword);
