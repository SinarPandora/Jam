-- 退役已无代码引用的旧表：人物笔记、会话事件摘要、BWY
-- 先删带外键的子表。这些表里的数据会一并删除。
drop table if exists bwy_group_member;
drop table if exists bwy_group_project;
drop table if exists bwy_notification;
drop table if exists bwy_session_history;
drop table if exists bwy_group;
drop table if exists bwy_project;
drop table if exists person_note_facts;
drop table if exists person_note_suppressions;
drop table if exists person_notes;
drop table if exists chat_event_summaries;
