-- 机器人日程/待办（JAM-59）：到期向会话发消息
create table bot_schedules
(
    id         bigserial                             not null
        constraint bot_schedules_pkey primary key,
    chat_type  varchar default ''::character varying not null,
    chat_id    bigint  default '-1'::integer         not null,
    due_at     timestamp                             not null,
    message    varchar default ''::character varying not null,
    status     varchar default 'pending'::character varying not null,
    created_at timestamp                             not null
);

create index bot_schedules_due_status_index
    on bot_schedules (status, due_at);
