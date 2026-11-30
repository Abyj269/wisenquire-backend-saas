-- Module 21 P2 (Step 6.6) item 1: the platform realm. Platform staff are NOT rows in users: they have their own table,
-- their own login (password + TOTP), their own token key and no tenant data access except through an audited
-- impersonation session (V91). Additive only.
CREATE TABLE platform_users (
    id                BIGINT        NOT NULL AUTO_INCREMENT PRIMARY KEY,
    email             VARCHAR(150)  NOT NULL,
    password_hash     VARCHAR(255)  NOT NULL,
    full_name         VARCHAR(160)  NULL,
    -- AES-GCM encrypted TOTP secret; NULL = MFA not set up yet (set up at the first login).
    mfa_secret        VARCHAR(255)  NULL,
    -- The last TOTP time step accepted, so a code cannot be used twice.
    mfa_last_step     BIGINT        NULL,
    -- Comma-separated: PLATFORM_ADMIN, SUPPORT, FINANCE (code-owned enum PlatformRole).
    roles             VARCHAR(100)  NOT NULL,
    is_active         BIT(1)        NOT NULL DEFAULT b'1',
    session_version   BIGINT        NOT NULL DEFAULT 0,
    migrated_user_id  BIGINT        NULL,
    last_login_at     DATETIME(6)   NULL,
    created_at        DATETIME(6)   NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    UNIQUE KEY uk_platform_users_email (email)
) ENGINE=InnoDB;

-- Single-use recovery codes (SHA-256 of the code only).
CREATE TABLE platform_recovery_codes (
    id                BIGINT        NOT NULL AUTO_INCREMENT PRIMARY KEY,
    platform_user_id  BIGINT        NOT NULL,
    code_hash         CHAR(64)      NOT NULL,
    used_at           DATETIME(6)   NULL,
    created_at        DATETIME(6)   NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    UNIQUE KEY uk_platform_recovery_code (code_hash),
    KEY idx_platform_recovery_user (platform_user_id),
    CONSTRAINT fk_platform_recovery_user FOREIGN KEY (platform_user_id) REFERENCES platform_users (id)
) ENGINE=InnoDB;

-- Step 1 of the login (password checked) waiting for step 2 (TOTP or recovery code). 5 minutes, 5 attempts.
CREATE TABLE platform_login_challenges (
    id                BIGINT        NOT NULL AUTO_INCREMENT PRIMARY KEY,
    challenge_hash    CHAR(64)      NOT NULL,
    platform_user_id  BIGINT        NOT NULL,
    -- Encrypted secret offered at the first login; becomes platform_users.mfa_secret once a code from it is confirmed.
    pending_secret    VARCHAR(255)  NULL,
    attempts          INT           NOT NULL DEFAULT 0,
    expires_at        DATETIME(6)   NOT NULL,
    used_at           DATETIME(6)   NULL,
    created_at        DATETIME(6)   NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    UNIQUE KEY uk_platform_challenge (challenge_hash),
    KEY idx_platform_challenge_user (platform_user_id),
    CONSTRAINT fk_platform_challenge_user FOREIGN KEY (platform_user_id) REFERENCES platform_users (id)
) ENGINE=InnoDB;

-- The existing tenant-realm super-admins become platform admins (same email and password hash; MFA is set up at
-- their first platform login). Their users rows and the isSuper bypass stay until Step 6.7.
INSERT INTO platform_users (email, password_hash, full_name, roles, is_active, migrated_user_id)
SELECT u.email, u.password, TRIM(CONCAT(COALESCE(u.first_name, ''), ' ', COALESCE(u.last_name, ''))), 'PLATFORM_ADMIN', u.is_active, u.id
FROM users u
WHERE u.is_super_admin = b'1'
  AND NOT EXISTS (SELECT 1 FROM platform_users p WHERE p.email = u.email);
