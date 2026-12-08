-- Module 21 P3 (owner request 2026-12-08, doc section 11): operating policies a PLATFORM_ADMIN can change in the console
-- without a restart (sign-up limits, MX check, password-reset captcha, product name in emails). Keys are code-owned
-- (PlatformSetting enum); a key without a row uses the server's environment value, exactly as before. Secrets and
-- security switches are never stored here. Additive only.

CREATE TABLE platform_settings (
    setting_key  VARCHAR(64)   NOT NULL PRIMARY KEY,   -- PlatformSetting.key, e.g. signup.limit_per_ip_per_day
    value        VARCHAR(255)  NOT NULL,               -- canonical text form (validated by the enum on write and on read)
    updated_by   BIGINT        NULL,                   -- platform_users.id
    reason       VARCHAR(255)  NULL,
    updated_at   DATETIME(6)   NOT NULL DEFAULT CURRENT_TIMESTAMP(6)
) ENGINE=InnoDB;

-- D13: OFF = the console values are ignored and only the server values apply (the old behaviour).
INSERT INTO feature_flags (flag_key, enabled_default, description, owner, expires_at) VALUES
('platform.settings_db', 0, 'Module 21 P3: platform settings changed in the console (sign-up limits, MX check, password-reset captcha, product name in emails) take effect. Off: only the server environment values apply.', 'module-21', '2028-06-30');
