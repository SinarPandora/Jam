-- D 区网感词条扩充：放宽释义长度并新增用法/例句与关联触发词
ALTER TABLE net_sense_terms
    ALTER COLUMN meaning TYPE text,
    ADD COLUMN IF NOT EXISTS usage_hint    text DEFAULT '' NOT NULL,
    ADD COLUMN IF NOT EXISTS related_terms text DEFAULT '' NOT NULL;
