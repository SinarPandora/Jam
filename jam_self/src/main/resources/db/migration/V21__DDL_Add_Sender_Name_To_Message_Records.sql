-- 闲聊上下文用展示名（群名片 / QQ 昵称），旧行默认空串，prompt 侧回退到 QQ 号
ALTER TABLE message_records
  ADD COLUMN IF NOT EXISTS sender_name varchar NOT NULL DEFAULT ''::character varying;
