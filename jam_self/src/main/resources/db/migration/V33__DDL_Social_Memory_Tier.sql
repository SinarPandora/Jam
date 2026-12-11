-- 社交事实冷热分层：hot 进日常座位图，cold 长期保留、按需唤醒
ALTER TABLE social_profile_facts
    ADD COLUMN IF NOT EXISTS memory_tier varchar(16) DEFAULT 'hot' NOT NULL;

ALTER TABLE social_profile_facts
    ADD COLUMN IF NOT EXISTS confirm_count int DEFAULT 1 NOT NULL;

CREATE INDEX IF NOT EXISTS social_profile_facts_qq_tier_idx
    ON social_profile_facts (qq_id, status, memory_tier);
