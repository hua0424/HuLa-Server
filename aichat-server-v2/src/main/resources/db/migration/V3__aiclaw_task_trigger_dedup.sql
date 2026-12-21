ALTER TABLE aiclaw_task
  ADD COLUMN trigger_client_message_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
  ADD COLUMN trigger_request_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
  ADD COLUMN trigger_committed_at DATETIME(3) NULL,
  ADD INDEX idx_task_trigger_client (trigger_user_id, trigger_client_message_id),
  ADD UNIQUE KEY uk_task_trigger_client_target (trigger_user_id, trigger_client_message_id, target_aiclaw_id);
