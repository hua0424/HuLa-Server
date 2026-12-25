-- 1. 群全员禁言开关与群软解散时间（严禁物理 DELETE FROM room）
ALTER TABLE `room`
  ADD COLUMN `all_muted`    TINYINT(1)  NOT NULL DEFAULT 0 COMMENT '全员禁言开关（默认0）' AFTER `membership_version`,
  ADD COLUMN `dissolved_at` DATETIME(3) NULL     COMMENT '群软解散时间（UTC，非空即已解散）' AFTER `all_muted`;

-- 2. 单人禁言截止时间（严禁复用 room_member.muted；永久禁言用 UTC 哨兵 9999-12-31T00:00:00Z）
ALTER TABLE `room_member`
  ADD COLUMN `speak_muted_until` DATETIME(3) NULL COMMENT '单人禁言截止时间（UTC，9999-12-31T00:00:00Z表示永久）' AFTER `muted`;

-- 3. 支撑软解散群全量过期与离群过期查询
ALTER TABLE `room_invite`
  ADD KEY `idx_room_invite_room_status` (`room_id`, `status`);
