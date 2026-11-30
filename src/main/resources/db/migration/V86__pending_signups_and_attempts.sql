-- Module 20 P2 (Step 6.9a) items 1 and 3: a sign-up waits here until its email is verified (24 h, single use; only a
-- SHA-256 of the token is stored; the password is already a BCrypt hash), and every sign-up attempt is counted for the
-- DB-backed limits (per IP, per /24, per email domain, per day; works across instances). Additive only.
CREATE TABLE pending_signups (
    id                      BIGINT        NOT NULL AUTO_INCREMENT PRIMARY KEY,
    token_hash              CHAR(64)      NOT NULL,
    email                   VARCHAR(150)  NOT NULL,
    details_json            TEXT          NOT NULL,
    expires_at              DATETIME(6)   NOT NULL,
    consumed_at             DATETIME(6)   NULL,
    provisioned_org_id      BIGINT        NULL,
    provisioned_user_id     BIGINT        NULL,
    created_at              DATETIME(6)   NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    UNIQUE KEY uk_pending_signup_token (token_hash),
    KEY idx_pending_signup_email (email)
) ENGINE=InnoDB;

CREATE TABLE signup_attempts (
    id            BIGINT        NOT NULL AUTO_INCREMENT PRIMARY KEY,
    ip            VARCHAR(64)   NOT NULL,
    ip_prefix     VARCHAR(64)   NOT NULL,
    email_domain  VARCHAR(150)  NOT NULL,
    outcome       VARCHAR(30)   NOT NULL,
    at            DATETIME(6)   NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    KEY idx_signup_attempt_ip (ip, at),
    KEY idx_signup_attempt_prefix (ip_prefix, at),
    KEY idx_signup_attempt_domain (email_domain, at)
) ENGINE=InnoDB;
