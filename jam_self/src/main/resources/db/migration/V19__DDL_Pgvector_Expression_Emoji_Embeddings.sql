-- B1：表达 / 表情向量召回（pgvector）；需目标库可 CREATE EXTENSION vector
CREATE EXTENSION IF NOT EXISTS vector;

ALTER TABLE chat_expressions
  ADD COLUMN IF NOT EXISTS embedding vector;

ALTER TABLE emoji_semantics
  ADD COLUMN IF NOT EXISTS embedding vector;
