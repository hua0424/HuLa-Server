ALTER TABLE `chat_message`
  ADD COLUMN `client_message_id` VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL COMMENT '客户端幂等消息ID（仅真人消息持久化）' AFTER `source_run_id`;
