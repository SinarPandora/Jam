-- 退役孤立跑团故事模块（#43）：先删依赖表，再删 story
drop table if exists story_save_inherit;
drop table if exists story_save_file;
drop table if exists story_instance;
drop table if exists story;
