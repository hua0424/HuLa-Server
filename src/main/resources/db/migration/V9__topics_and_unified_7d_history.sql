SET NAMES utf8mb4;
SET time_zone = '+00:00';

-- 1. room: topic sub-room parent pointer and creator (strict 1-level flat hierarchy under GROUP/DIRECT)
ALTER TABLE `room`
  ADD COLUMN `parent_room_id` VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL COMMENT '话题所属父房ID（仅 room_type=TOPIC 非空，直属 GROUP/DIRECT）' AFTER `room_type`,
  ADD COLUMN `creator_id`     VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL COMMENT '话题创建人账号ID（仅 room_type=TOPIC 非空）' AFTER `owner_id`,
  ADD KEY `idx_room_parent` (`parent_room_id`, `dissolved_at`, `updated_at`);

-- 2. room_member: topic @mention high-water mark (hasUnreadMention = last_mention_seq > read_seq)
ALTER TABLE `room_member`
  ADD COLUMN `last_mention_seq` BIGINT UNSIGNED NOT NULL DEFAULT 0 COMMENT '群话题最近一次被@的消息seq（排除发送者自身，打开推进read_seq即自动消除）' AFTER `read_seq`;

-- 3. chat_message: upgrade time index to covering index for unified 7-day window MIN(seq) lookup
ALTER TABLE `chat_message`
  ADD KEY `idx_msg_room_time_seq` (`room_id`, `committed_at`, `seq`),
  DROP KEY `idx_msg_room_time`;

-- 4. topic_bot_workspace: per-topic custom cwd for owner's bot
CREATE TABLE `topic_bot_workspace` (
  `topic_room_id`        VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '话题房间ID (room.id)',
  `bot_id`               VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '目标Bot账号ID (bot.bot_id)',
  `custom_cwd`           VARCHAR(1024) NULL     COMMENT '主人自定义宿主机绝对路径（NULL表示恢复默认自动隔离目录）',
  `workspace_generation` BIGINT UNSIGNED NOT NULL DEFAULT 1 COMMENT 'custom_cwd有效变更递增，与bot.context_generation合成触发OAR重置上下文',
  `updated_by`           VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '最近修改人账号ID（仅bot.owner_id）',
  `updated_at`           DATETIME(3)   NOT NULL,
  PRIMARY KEY (`topic_room_id`, `bot_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='话题级Bot自定义工作目录与会话重置代次表';
