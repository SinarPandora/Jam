-- 角色详细设定向量库：!R 从「2. 详细设定.txt」重嵌入，回复时紧召回
CREATE EXTENSION IF NOT EXISTS vector;

CREATE TABLE IF NOT EXISTS persona_facts
(
    id         bigserial PRIMARY KEY,
    content    text                                   NOT NULL,
    embedding  vector,
    updated_at timestamp DEFAULT CURRENT_TIMESTAMP    NOT NULL
);

CREATE UNIQUE INDEX IF NOT EXISTS persona_facts_content_uidx
    ON persona_facts (content);
