SET NAMES utf8mb4;
SET time_zone = '+00:00';

-- 1. room: plain-text announcement shared by GROUP main room and GROUP TOPIC sub-rooms (<= 500 code points)
ALTER TABLE `room`
  ADD COLUMN `announcement` VARCHAR(500) NULL COMMENT '群/群子话题纯文本公告（<=500字符）' AFTER `avatar_url`;

-- 2. topic_bot_workspace -> room_bot_config in-place evolution (PK (room_id, bot_id) preserved, existing rows intact)
RENAME TABLE `topic_bot_workspace` TO `room_bot_config`;

ALTER TABLE `room_bot_config`
  CHANGE COLUMN `topic_room_id` `room_id` VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '房间或话题ID (room.id)',
  ADD COLUMN `framework_id`      VARCHAR(64)  NULL AFTER `custom_cwd`,
  ADD COLUMN `model_id`          VARCHAR(128) NULL AFTER `framework_id`,
  ADD COLUMN `reasoning_effort`  VARCHAR(32)  NULL AFTER `model_id`,
  ADD COLUMN `config_generation` BIGINT UNSIGNED NOT NULL DEFAULT 1 AFTER `reasoning_effort`;

-- 3. notification: covering composite index for kind/status whitelisted filtering with n2. descending pagination (#643/#650)
ALTER TABLE `notification`
  ADD KEY `idx_notif_recipient_filter` (`recipient_id`, `kind`, `status`, `created_at`, `id`);
