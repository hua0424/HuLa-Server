SET NAMES utf8mb4;
SET time_zone = '+00:00';

-- 1. bot_task 新增 4 列 + 2 索引（单轮同目标唯一防重 + 30 分钟滑动窗覆盖索引，MySQL 5.7.41 兼容，零新表、零存量回填）
ALTER TABLE `bot_task`
  ADD COLUMN `chain_id` VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL COMMENT '协作链ID（真人首跳=delivery_id，Bot触发继承）' AFTER `trigger_user_id`,
  ADD COLUMN `root_trigger_user_id` VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL COMMENT '协作链根触发真人ID' AFTER `chain_id`,
  ADD COLUMN `source_run_id` VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL COMMENT '触发本任务的来源Bot run_id（真人触发为NULL）' AFTER `root_trigger_user_id`,
  ADD COLUMN `hop_count` INT UNSIGNED NOT NULL DEFAULT 0 COMMENT '相对协作链起点的累计跳数（真人触发=0）' AFTER `source_run_id`,
  ADD UNIQUE KEY `uk_task_source_run_target` (`source_run_id`, `target_bot_id`),
  ADD KEY `idx_task_chain_created` (`chain_id`, `created_at`, `source_run_id`, `hop_count`);

-- 2. system_config 新增 bot_chain 参数组 3 项种子（复用 SystemConfigStore 5 分钟 Redis 组缓存 aichat:v2:config:group:bot_chain）
INSERT INTO `system_config` (`config_key`, `config_group`, `config_value`, `description`, `updated_at`)
VALUES
  ('bot.chain.max_hops',       'bot_chain', '5',    'Bot-to-Bot 30分钟滑动窗最大跳数（合法范围 1..50，越界回退 5）',        UTC_TIMESTAMP(3)),
  ('bot.chain.max_tasks',      'bot_chain', '10',   'Bot-to-Bot 30分钟滑动窗最大Bot任务总数（合法范围 1..200，越界回退 10）', UTC_TIMESTAMP(3)),
  ('bot.chain.window_seconds', 'bot_chain', '1800', 'Bot-to-Bot 滑动防环时间窗秒数（合法范围 60..86400，越界回退 1800）',     UTC_TIMESTAMP(3));
