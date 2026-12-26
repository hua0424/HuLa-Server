SET NAMES utf8mb4;
SET time_zone = '+00:00';

-- 复用 system_config（零新表、attachment 零 DDL）：新增 bot_reply 参数组与 bot.reply.inline_max_bytes
INSERT INTO `system_config` (`config_key`, `config_group`, `config_value`, `description`, `updated_at`)
VALUES (
  'bot.reply.inline_max_bytes',
  'bot_reply',
  '65536',
  'Bot 终态回复 inline 最大 UTF-8 字节数（合法范围 256..262144，非法/越界回退 65536，超限自动转 OSS .md 全文附件）',
  UTC_TIMESTAMP(3)
);
