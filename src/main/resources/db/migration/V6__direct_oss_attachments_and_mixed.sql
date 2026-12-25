-- 1. 解除单条消息仅绑定 1 个附件的唯一约束，改为普通索引以支持多附件图文混排（<= 5）
-- 2. 彻底移除文件 sha256 列（TLS + Presigned PUT Content-Length + 服务端 statObject 已充分保证完整性，无内容去重需求）
-- 3. uploaded_at / expires_at 改为可空（PENDING 态为 NULL，转存持久区并绑定 BOUND 时落定）
-- 4. 新增 upload_by 列用于 POST /messages 实时校验预签过期（不新增 PENDING 扫表索引）
ALTER TABLE `attachment`
  DROP INDEX `uk_attachment_message`,
  ADD INDEX `idx_attachment_message` (`message_id`),
  DROP COLUMN `sha256`,
  MODIFY COLUMN `uploaded_at` DATETIME(3) NULL,
  MODIFY COLUMN `expires_at` DATETIME(3) NULL,
  ADD COLUMN `upload_by` DATETIME(3) NULL COMMENT '预签直传截止时间（PENDING 态实时校验，默认 +15m）' AFTER `state`;
