-- Module 03 P2 (Step 6.4) item 1: user invitations. An org admin invites an email address with a role and its
-- company/branch scope; the invitee sets their own password through a single-use emailed link (only a SHA-256 hash
-- of the token is stored). Additive only.
CREATE TABLE invitations (
    id                  BIGINT        NOT NULL AUTO_INCREMENT PRIMARY KEY,
    organization_id     BIGINT        NOT NULL,
    email               VARCHAR(255)  NOT NULL,
    first_name          VARCHAR(100)  NULL,
    last_name           VARCHAR(100)  NULL,
    role_id             BIGINT        NOT NULL,
    company_ids         VARCHAR(1000) NULL,
    branch_ids          VARCHAR(1000) NULL,
    is_trusted_user     BIT(1)        NOT NULL DEFAULT b'0',
    token_hash          CHAR(64)      NOT NULL,
    invited_by_user_id  BIGINT        NULL,
    expires_at          DATETIME(6)   NOT NULL,
    accepted_at         DATETIME(6)   NULL,
    accepted_user_id    BIGINT        NULL,
    revoked_at          DATETIME(6)   NULL,
    created_at          DATETIME(6)   NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    UNIQUE KEY uk_invitations_token (token_hash),
    KEY idx_invitations_org_email (organization_id, email),
    CONSTRAINT fk_invitations_org FOREIGN KEY (organization_id) REFERENCES organizations (id),
    CONSTRAINT fk_invitations_role FOREIGN KEY (role_id) REFERENCES roles (id),
    CONSTRAINT fk_invitations_inviter FOREIGN KEY (invited_by_user_id) REFERENCES users (id),
    CONSTRAINT fk_invitations_accepted_user FOREIGN KEY (accepted_user_id) REFERENCES users (id)
);

-- Default OFF = today's behaviour (an admin may still type a password in POST /tenant/users).
-- ON for an org: new users of that org can only be invited; typed passwords are refused (super admin excepted,
-- for platform migrations).
INSERT INTO feature_flags (flag_key, enabled_default, description, owner, expires_at) VALUES
('tenant.invites_only', 0, 'Module 03 P2: users join only by invitation; POST /tenant/users refuses an admin-typed password (super admin excepted). Off: typed passwords allowed, as before.', 'module-03', '2027-12-31');
