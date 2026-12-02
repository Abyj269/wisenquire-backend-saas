-- Module 11 P3 (Step 7.4): BYO hardening and token health. One migration (V79 stays free for module 12).

-- 1. Unique verify tokens. Meta only checks the verify token when the Callback URL or token is set or edited in the
--    Meta app, so changing a duplicate does not stop webhooks that are already subscribed. The first config of each
--    duplicate group keeps its token; the others get "-<id>-<random>" appended (fits VARCHAR(100)).
UPDATE whatsapp_configurations w
JOIN (SELECT verify_token, MIN(id) AS keep_id FROM whatsapp_configurations GROUP BY verify_token HAVING COUNT(*) > 1) d
  ON d.verify_token = w.verify_token
SET w.verify_token = CONCAT(LEFT(w.verify_token, 60), '-', w.id, '-', LEFT(REPLACE(UUID(), '-', ''), 12))
WHERE w.id <> d.keep_id;

ALTER TABLE whatsapp_configurations
    ADD UNIQUE KEY uq_whatsapp_configurations_verify_token (verify_token),
    -- 2. Token health (written only by the token-health code, never by the config save).
    ADD COLUMN token_status VARCHAR(16) NOT NULL DEFAULT 'UNKNOWN',
    ADD COLUMN token_checked_at DATETIME(6) NULL,
    ADD COLUMN token_expires_at DATETIME(6) NULL,
    ADD COLUMN token_meta_code INT NULL,
    ADD COLUMN token_alerted_at DATETIME(6) NULL;

-- 3. Flags, default OFF = today's behaviour.
INSERT INTO feature_flags (flag_key, enabled_default, description, owner, expires_at) VALUES
('wa.byo_setup', 0, 'Module 11 P3: server-generated verify token, Meta check on save, built-in default verify token refused. Off: as before.', 'module-11', '2028-06-30'),
('wa.token_health', 0, 'Module 11 P3: daily WhatsApp token health check, status badge and admin emails for expired or revoked tokens. Off: no checks, no emails.', 'module-11', '2028-06-30');
