SET NAMES utf8mb4;
SET time_zone = '+00:00';

-- ============================================================================
-- 1. 身份、会话与 bot 实例（account / login_session / bot）
-- ============================================================================

CREATE TABLE `account` (
  `id`              VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin  NOT NULL COMMENT '账号ID，u_xxx 或 bot_xxx',
  `username`        VARCHAR(64)  NOT NULL COMMENT '规范化登录名（小写唯一）',
  `display_name`    VARCHAR(100) NOT NULL COMMENT '展示昵称',
  `avatar_url`      VARCHAR(512) NULL     COMMENT '持久头像资源URL',
  `account_type`    VARCHAR(16)  NOT NULL COMMENT 'HUMAN / BOT',
  `password_hash`   VARCHAR(255) CHARACTER SET ascii COLLATE ascii_bin NULL     COMMENT 'BCrypt/Argon2哈希，BOT为NULL',
  `status`          VARCHAR(16)  NOT NULL DEFAULT 'ACTIVE' COMMENT 'ACTIVE / DISABLED',
  `created_at`      DATETIME(3)  NOT NULL,
  `updated_at`      DATETIME(3)  NOT NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_account_username` (`username`),
  KEY `idx_account_type_status` (`account_type`, `status`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='统一账号表（人类与bot）';

CREATE TABLE `login_session` (
  `id`              VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin  NOT NULL COMMENT '会话ID',
  `account_id`      VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin  NOT NULL,
  `token_hash`      CHAR(64) CHARACTER SET ascii COLLATE ascii_bin     NOT NULL COMMENT 'accessToken或Cookie会话凭据的SHA-256',
  `client_type`     VARCHAR(16)  NOT NULL COMMENT 'WINDOWS / ANDROID / H5 / HOST',
  `device_label`    VARCHAR(128) NULL     COMMENT '设备标识',
  `expires_at`      DATETIME(3)  NOT NULL,
  `revoked_at`      DATETIME(3)  NULL,
  `created_at`      DATETIME(3)  NOT NULL,
  `last_seen_at`    DATETIME(3)  NOT NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_session_token_hash` (`token_hash`),
  KEY `idx_session_account_revoked` (`account_id`, `revoked_at`),
  KEY `idx_session_expires` (`expires_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='登录与插件短期会话表';

CREATE TABLE `bot_host` (
  `host_id`                  VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '宿主ID，h_xxx（不入account表）',
  `owner_id`                 VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '所属真人账号ID',
  `display_name`             VARCHAR(100) NOT NULL COMMENT 'Host展示名称',
  `secret_hash`              VARCHAR(255) NOT NULL COMMENT 'Host密钥哈希（轮换覆盖）',
  `secret_version`           INT UNSIGNED NOT NULL DEFAULT 1 COMMENT '密钥版本号',
  `active_connection_epoch`  VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL COMMENT '最新已认证/ws/host连接代次',
  `route_version`            BIGINT UNSIGNED NOT NULL DEFAULT 0 COMMENT '接管/注销/吊销递增',
  `os_platform`              VARCHAR(32)  NULL COMMENT '最近上报OS，如 win32 / darwin / linux',
  `os_arch`                  VARCHAR(32)  NULL COMMENT '最近上报架构，如 x64 / arm64',
  `frameworks_json`          MEDIUMTEXT   NULL COMMENT '最近扫描框架列表快照JSON（含安装态/版本/登录态）',
  `models_cache_json`        MEDIUMTEXT   NULL COMMENT '按frameworkId索引的模型与思考强度缓存JSON',
  `catalog_version`          BIGINT UNSIGNED NOT NULL DEFAULT 0 COMMENT '框架快照上报递增',
  `enabled`                  TINYINT(1)   NOT NULL DEFAULT 1 COMMENT '1=启用 0=停用',
  `last_seen_at`             DATETIME(3)  NULL COMMENT '最近在线/心跳时间',
  `deleted_at`               DATETIME(3)  NULL,
  `created_at`               DATETIME(3)  NOT NULL,
  `updated_at`               DATETIME(3)  NOT NULL,
  PRIMARY KEY (`host_id`),
  KEY `idx_host_owner` (`owner_id`, `deleted_at`, `host_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='用户宿主进程表（1 Host -> N Bots）';

CREATE TABLE `bot` (
  `bot_id`              VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '等同于 account.id (bot_xxx)',
  `host_id`             VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '所属 bot_host.host_id',
  `owner_id`            VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '冗余所属真人账号ID，须与bot_host.owner_id一致',
  `display_name`        VARCHAR(100) NOT NULL COMMENT '展示昵称（与account.display_name同步）',
  `avatar_url`          VARCHAR(512) NULL COMMENT '持久头像URL（与account.avatar_url同步）',
  `persona`             TEXT         NULL COMMENT 'Bot人设 System Prompt',
  `framework_id`        VARCHAR(64)  NULL COMMENT '当前所选Agent框架ID，如 claude / codex / opencode',
  `model_id`            VARCHAR(128) NULL COMMENT '当前所选默认模型ID，NULL表示使用框架默认',
  `reasoning_effort`    VARCHAR(32)  NULL COMMENT '思考强度，如 low / medium / high / xhigh，NULL表示默认',
  `config_version`      BIGINT UNSIGNED NOT NULL DEFAULT 1 COMMENT '任意资料/模型/思考强度/人设/框架变更递增',
  `context_generation`  BIGINT UNSIGNED NOT NULL DEFAULT 1 COMMENT '仅framework_id变更时递增，驱动插件清空上下文重开',
  `enabled`             TINYINT(1)   NOT NULL DEFAULT 1 COMMENT '1=启用 0=停用（同步account.status）',
  `deleted_at`          DATETIME(3)  NULL,
  `created_at`          DATETIME(3)  NOT NULL,
  `updated_at`          DATETIME(3)  NOT NULL,
  PRIMARY KEY (`bot_id`),
  CONSTRAINT fk_bot_host FOREIGN KEY (host_id) REFERENCES bot_host(host_id),
  KEY `idx_bot_host` (`host_id`, `deleted_at`, `bot_id`),
  KEY `idx_bot_owner` (`owner_id`, `deleted_at`, `bot_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='Host下创建的Bot聊天账号与模型配置表';


-- ============================================================================
-- 2. 联系人与屏蔽（contact_request / friendship / user_block）
-- ============================================================================

CREATE TABLE `contact_request` (
  `id`              VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin  NOT NULL,
  `requester_id`    VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin  NOT NULL,
  `target_id`       VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin  NOT NULL,
  `pair_low_id`     VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin  NOT NULL,
  `pair_high_id`    VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin  NOT NULL,
  `active_key`      VARCHAR(140) CHARACTER SET ascii COLLATE ascii_bin NULL COMMENT '仅PENDING时为 low:high，终态置NULL',
  `greeting`        VARCHAR(256) NULL,
  `status`          VARCHAR(16)  NOT NULL COMMENT 'PENDING / ACCEPTED / DECLINED / CANCELLED',
  `decided_at`      DATETIME(3)  NULL,
  `created_at`      DATETIME(3)  NOT NULL,
  `updated_at`      DATETIME(3)  NOT NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_contact_req_active` (`active_key`),
  KEY `idx_contact_req_target` (`target_id`, `status`, `created_at`),
  KEY `idx_contact_req_cleanup` (`status`, `decided_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='好友申请表';

CREATE TABLE `friendship` (
  `pair_low_id`     VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin  NOT NULL,
  `pair_high_id`    VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin  NOT NULL,
  `low_remark`      VARCHAR(64)  NULL COMMENT 'pair_low_id 对 pair_high_id 的单向好友备注',
  `high_remark`     VARCHAR(64)  NULL COMMENT 'pair_high_id 对 pair_low_id 的单向好友备注',
  `created_by`      VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin  NOT NULL,
  `created_at`      DATETIME(3)  NOT NULL,
  `updated_at`      DATETIME(3)  NOT NULL,
  PRIMARY KEY (`pair_low_id`, `pair_high_id`),
  KEY `idx_friendship_high` (`pair_high_id`, `pair_low_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='双向好友关系与单向备注表（删好友物理删除该行）';

CREATE TABLE `user_block` (
  `blocker_id`      VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin  NOT NULL,
  `blocked_id`      VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin  NOT NULL,
  `created_at`      DATETIME(3)  NOT NULL,
  PRIMARY KEY (`blocker_id`, `blocked_id`),
  KEY `idx_block_blocked` (`blocked_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='用户屏蔽关系表';

-- ============================================================================
-- 3. 房间、成员偏好与邀请（room / room_member / room_invite）
-- ============================================================================

CREATE TABLE `room` (
  `id`                  VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin  NOT NULL,
  `room_type`           VARCHAR(16)     NOT NULL COMMENT 'DIRECT / GROUP',
  `direct_pair_key`     VARCHAR(140) CHARACTER SET ascii COLLATE ascii_bin NULL COMMENT '私聊唯一键 lowUid:highUid，群聊为NULL',
  `name`                VARCHAR(100)    NULL COMMENT '群名称，私聊为NULL',
  `avatar_url`          VARCHAR(512)    NULL COMMENT '持久群头像资源URL，私聊为NULL',
  `owner_id`            VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin  NULL COMMENT '群主ID，私聊为NULL',
  `last_seq`            BIGINT UNSIGNED NOT NULL DEFAULT 0 COMMENT '当前最新消息序号',
  `membership_version`  BIGINT UNSIGNED NOT NULL DEFAULT 1 COMMENT '成员或群资料变更单调版本',
  `created_at`          DATETIME(3)     NOT NULL,
  `updated_at`          DATETIME(3)     NOT NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_room_direct_pair` (`direct_pair_key`),
  KEY `idx_room_updated` (`updated_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='聊天室主表及房间序号';

CREATE TABLE `room_member` (
  `room_id`           VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin  NOT NULL,
  `user_id`           VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin  NOT NULL,
  `role`              VARCHAR(16)     NOT NULL COMMENT 'OWNER / MEMBER / BOT',
  `active`            TINYINT(1)      NOT NULL DEFAULT 1 COMMENT '1=当前活跃成员 0=已退出或被踢',
  `member_epoch`      BIGINT UNSIGNED NOT NULL DEFAULT 1 COMMENT '每次入群/重入递增',
  `join_after_seq`    BIGINT UNSIGNED NOT NULL DEFAULT 0 COMMENT '本次入群时的room.last_seq，仅可见seq>join_after_seq',
  `read_seq`          BIGINT UNSIGNED NOT NULL DEFAULT 0 COMMENT '当前代次单调已读序号',
  `pinned`            TINYINT(1)      NOT NULL DEFAULT 0 COMMENT '会话置顶（默认0）',
  `muted`             TINYINT(1)      NOT NULL DEFAULT 0 COMMENT '消息免打扰（默认0）',
  `nickname_in_room`  VARCHAR(64)     NULL COMMENT '我的群昵称',
  `joined_at`         DATETIME(3)     NOT NULL,
  `left_at`           DATETIME(3)     NULL,
  `updated_at`        DATETIME(3)     NOT NULL,
  PRIMARY KEY (`room_id`, `user_id`),
  KEY `idx_member_user_active` (`user_id`, `active`, `pinned`, `room_id`),
  KEY `idx_member_room_active` (`room_id`, `active`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='房间成员、代次权限与个人会话偏好表';

CREATE TABLE `room_invite` (
  `id`              VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin  NOT NULL,
  `room_id`         VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin  NOT NULL,
  `inviter_id`      VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin  NOT NULL,
  `invitee_id`      VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin  NOT NULL,
  `active_key`      VARCHAR(140) CHARACTER SET ascii COLLATE ascii_bin NULL COMMENT '仅PENDING时为 roomId:inviteeId，终态置NULL',
  `status`          VARCHAR(16)  NOT NULL COMMENT 'PENDING / ACCEPTED / DECLINED / EXPIRED',
  `decided_at`      DATETIME(3)  NULL,
  `created_at`      DATETIME(3)  NOT NULL,
  `updated_at`      DATETIME(3)  NOT NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_room_invite_active` (`active_key`),
  KEY `idx_room_invite_invitee` (`invitee_id`, `status`, `created_at`),
  KEY `idx_room_invite_cleanup` (`status`, `decided_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='群邀请表（仅真人需确认，合法bot直接入群）';

-- ============================================================================
-- 4. 聊天消息、幂等回执与单一 Outbox（chat_message / client_send_receipt / outbox_event）
-- ============================================================================

CREATE TABLE `chat_message` (
  `id`              VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin  NOT NULL COMMENT 'messageId',
  `room_id`         VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin  NOT NULL,
  `seq`             BIGINT UNSIGNED NOT NULL,
  `sender_id`       VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin  NOT NULL,
  `sender_type`     VARCHAR(16)     NOT NULL COMMENT 'HUMAN / BOT',
  `kind`            VARCHAR(16)     NOT NULL COMMENT 'TEXT / IMAGE / FILE',
  `body_json`       MEDIUMTEXT      NOT NULL COMMENT 'TEXT正文(真人<=32768字符/agent<=256KiB)或IMAGE/FILE附件元数据',
  `mentions_json`   TEXT            NULL COMMENT 'JSON字符串数组，如 ["bot_1","u_2"]',
  `in_reply_to`     VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin  NULL COMMENT '被回复的messageId',
  `source_run_id`   VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin  NULL COMMENT 'bot任务最终回复绑定唯一runId防并发双写',
  `committed_at`    DATETIME(3)     NOT NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_msg_room_seq` (`room_id`, `seq`),
  UNIQUE KEY `uk_msg_source_run` (`source_run_id`),
  KEY `idx_msg_room_time` (`room_id`, `committed_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='聊天消息表（异步裁剪软保留每房间最近约10条）';

CREATE TABLE `client_send_receipt` (
  `actor_id`          VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin  NOT NULL,
  `client_message_id` VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin  NOT NULL COMMENT '客户端生成的UUID字符串',
  `room_id`           VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin  NOT NULL,
  `member_epoch`      BIGINT UNSIGNED NOT NULL,
  `message_id`        VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin  NOT NULL,
  `seq`               BIGINT UNSIGNED NOT NULL,
  `request_digest`    CHAR(64) CHARACTER SET ascii COLLATE ascii_bin     NOT NULL COMMENT '请求摘要SHA-256（同键异载荷报409）',
  `committed_at`      DATETIME(3)     NOT NULL,
  `expires_at`        DATETIME(3)     NOT NULL COMMENT '默认 committed_at + 24h',
  PRIMARY KEY (`actor_id`, `client_message_id`),
  KEY idx_receipt_actor_message (actor_id, message_id),
  KEY `idx_receipt_expires` (`expires_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='24小时发送幂等回执表';

CREATE TABLE `outbox_event` (
  `id`              BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  `event_id`        VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin  NOT NULL,
  `topic`           VARCHAR(64)     NOT NULL COMMENT 'RocketMQ Topic',
  `tag`             VARCHAR(64)     NOT NULL COMMENT 'chat.message.committed / run.status.changed / rooms.changed',
  `sharding_key`    VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin  NOT NULL,
  `payload_json`    MEDIUMTEXT      NULL COMMENT '自包含事件JSON；PUBLISHED/DEAD后置NULL释放空间',
  `status`          VARCHAR(16)     NOT NULL DEFAULT 'PENDING' COMMENT 'PENDING / CLAIMED / PUBLISHED / DEAD',
  `claim_token`     VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin  NULL COMMENT '领取租约标识',
  `lease_until`     DATETIME(3)     NULL COMMENT '租约到期时间（默认+30s）',
  `deliver_until`   DATETIME(3)     NOT NULL COMMENT '有效投递截止时间',
  `retry_count`     INT UNSIGNED    NOT NULL DEFAULT 0,
  `next_retry_at`   DATETIME(3)     NOT NULL,
  `error_code`      VARCHAR(64)     NULL,
  `created_at`      DATETIME(3)     NOT NULL,
  `finished_at`     DATETIME(3)     NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_outbox_event_id` (`event_id`),
  KEY `idx_outbox_poll` (`status`, `next_retry_at`, `id`),
  KEY `idx_outbox_lease` (`status`, `lease_until`, `id`),
  KEY `idx_outbox_cleanup` (`status`, `finished_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='单一路径可靠发件箱（本地信号唤醒+1s跨Pod兜底）';

-- ============================================================================
-- 5. 统一 bot 投递与长任务表（bot_task，合并原 delivery + task_run）
-- ============================================================================

CREATE TABLE `bot_task` (
  `delivery_id`                VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin  NOT NULL COMMENT '首次投递ID（主键）',
  `run_id`                     VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin  NULL COMMENT '首次有效ACK后生成的唯一任务ID',
  `room_id`                    VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin  NOT NULL,
  `message_id`                 VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin  NOT NULL COMMENT '触发消息ID',
  `message_seq`                BIGINT UNSIGNED NOT NULL,
  `trigger_user_id`            VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin  NOT NULL,
  `trigger_member_epoch`       BIGINT UNSIGNED NOT NULL,
  host_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '受理时绑定的所属Host ID',
  trigger_client_message_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
  trigger_request_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
  trigger_committed_at DATETIME(3) NULL,
  `target_bot_id`           VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin  NOT NULL,
  `target_member_epoch`        BIGINT UNSIGNED NOT NULL,
  `expected_connection_epoch`  VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin  NULL COMMENT '发送时锁定的插件连接代次',
  `handover_deadline`          DATETIME(3)     NULL COMMENT '首次在线交接截止（+60s）',
  `state`                      VARCHAR(32)     NOT NULL COMMENT '交接态: OFFLINE/ROUTE_UNCERTAIN/PENDING_HANDOVER/DELIVERY_EXPIRED；运行态: QUEUED/RUNNING/UNKNOWN_AFTER_RESTART；终态: COMPLETED/NO_REPLY/FAILED/CANCELLED/REJECTED_PERMISSION',
  `state_version`              INT UNSIGNED    NOT NULL DEFAULT 1,
  `reply_message_id`           VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin  NULL COMMENT 'COMPLETED时写入的最终消息ID',
  `reply_seq`                  BIGINT UNSIGNED NULL,
  `result_digest`              CHAR(64) CHARACTER SET ascii COLLATE ascii_bin     NULL COMMENT 'SHA256(state + LF + text)',
  `failure_code`               VARCHAR(64)     NULL,
  `failure_summary`            VARCHAR(256)    NULL,
  `accepted_at`                DATETIME(3)     NULL COMMENT '首次有效ACK时间',
  `last_heartbeat_at`          DATETIME(3)     NULL,
  `finished_at`                DATETIME(3)     NULL,
  `created_at`                 DATETIME(3)     NOT NULL,
  `updated_at`                 DATETIME(3)     NOT NULL,
  PRIMARY KEY (`delivery_id`),
  KEY idx_task_trigger_client (trigger_user_id, trigger_client_message_id),
  UNIQUE KEY uk_task_trigger_client_target (trigger_user_id, trigger_client_message_id, target_bot_id),
  UNIQUE KEY `uk_task_msg_target` (`message_id`, `target_bot_id`),
  UNIQUE KEY `uk_task_run_id` (`run_id`),
  KEY `idx_task_room_state` (`room_id`, `state`),
  KEY `idx_task_room_trigger` (`room_id`, `trigger_user_id`, `message_id`),
  KEY `idx_task_bot_state` (`target_bot_id`, `state`),
  KEY `idx_task_handover_expire` (`state`, `handover_deadline`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='bot首次交接与长任务统一账本表（不存原文与框架输出）';

-- ============================================================================
-- 6. 附件与系统通知（attachment / notification）
-- ============================================================================

CREATE TABLE `attachment` (
  `id`                     VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin  NOT NULL COMMENT 'attachmentId',
  `object_key`             VARCHAR(255) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '对象存储相对Key（attachments/...）',
  `room_id`                VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin  NOT NULL,
  `uploader_id`            VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin  NOT NULL,
  `uploader_member_epoch`  BIGINT UNSIGNED NOT NULL,
  `file_name`              VARCHAR(255)    NOT NULL,
  `content_type`           VARCHAR(128)    NOT NULL,
  `byte_size`              BIGINT UNSIGNED NOT NULL,
  `sha256`                 CHAR(64) CHARACTER SET ascii COLLATE ascii_bin     NOT NULL,
  `state`                  VARCHAR(16)     NOT NULL COMMENT 'UPLOADED / BOUND / DELETED',
  `uploaded_at`            DATETIME(3)     NOT NULL,
  `expires_at`             DATETIME(3)     NOT NULL COMMENT 'uploaded_at + 72h',
  `message_id`             VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin  NULL COMMENT '绑定后唯一填入',
  `message_seq`            BIGINT UNSIGNED NULL COMMENT '用于消息裁剪后独立校验joinAfterSeq',
  `created_at`             DATETIME(3)     NOT NULL,
  `updated_at`             DATETIME(3)     NOT NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_attachment_object_key` (`object_key`),
  UNIQUE KEY `uk_attachment_message` (`message_id`),
  KEY `idx_attachment_expire` (`state`, `expires_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='单步直传附件元数据与72小时生命周期表';

CREATE TABLE `notification` (
  `id`              VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin  NOT NULL,
  `recipient_id`    VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin  NOT NULL,
  `kind`            VARCHAR(32)     NOT NULL COMMENT 'CONTACT_REQUEST / ROOM_INVITE',
  `subject_id`      VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin  NOT NULL,
  `actor_id`        VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin  NOT NULL,
  `room_id`         VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin  NULL,
  `payload_json`    TEXT            NULL,
  `status`          VARCHAR(16)     NOT NULL COMMENT 'PENDING / ACCEPTED / DECLINED / EXPIRED',
  `seen_at`         DATETIME(3)     NULL,
  `version`         INT UNSIGNED    NOT NULL DEFAULT 1,
  `created_at`      DATETIME(3)     NOT NULL,
  `updated_at`      DATETIME(3)     NOT NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_notif_recipient_subject` (`recipient_id`, `kind`, `subject_id`),
  KEY `idx_notif_list` (`recipient_id`, `created_at`, `id`),
  KEY `idx_notif_cleanup` (`status`, `updated_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='系统通知表（与聊天气泡独立）';
