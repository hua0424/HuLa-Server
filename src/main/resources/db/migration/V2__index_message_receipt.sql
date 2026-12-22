ALTER TABLE client_send_receipt ADD INDEX idx_receipt_actor_message (actor_id, message_id);
