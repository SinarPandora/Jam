CREATE INDEX IF NOT EXISTS message_records_group_ts_idx
  ON message_records (message_type, group_id, timestamp);
