-- 1. 全用户公开简介（真人与 Bot 同构；bot.persona 仅主人可见并继续经 OAR appendSystemPrompt/systemPrompt 注入）
ALTER TABLE `account`
  ADD COLUMN `description` VARCHAR(256) NULL COMMENT '公开简介（真人与Bot统一）' AFTER `avatar_url`;

-- 2. 单 Bot 三档分享策略（新建默认 PRIVATE；存量已有 Bot 迁移为 APPROVAL）
ALTER TABLE `bot`
  ADD COLUMN `share_policy` VARCHAR(16) NOT NULL DEFAULT 'PRIVATE' COMMENT 'PRIVATE / APPROVAL / PUBLIC' AFTER `enabled`;

UPDATE `bot` SET `share_policy` = 'APPROVAL';

-- 3. 通知按 (kind, subject_id) 定位实际 recipient_id（覆盖 recipient_id = bot.owner_id 的 Bot 审批通知）
ALTER TABLE `notification`
  ADD KEY `idx_notif_kind_subject` (`kind`, `subject_id`);
