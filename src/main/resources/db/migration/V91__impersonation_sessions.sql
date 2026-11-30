-- Module 21 P2 (Step 6.6) item 2: support impersonation. A platform user opens a time-boxed session (at most 60
-- minutes, reason required, read-only unless a PLATFORM_ADMIN chose otherwise) and gets a tenant token for one user
-- of that organization. Every request made with it is written to audit_log (impersonated_by + the session id), and
-- the tenant's org admin sees the sessions. Additive only.
CREATE TABLE impersonation_sessions (
    id                BIGINT        NOT NULL AUTO_INCREMENT PRIMARY KEY,
    platform_user_id  BIGINT        NOT NULL,
    organization_id   BIGINT        NOT NULL,
    target_user_id    BIGINT        NOT NULL,
    reason            VARCHAR(500)  NOT NULL,
    ticket_ref        VARCHAR(100)  NULL,
    read_only         BIT(1)        NOT NULL DEFAULT b'1',
    started_at        DATETIME(6)   NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    expires_at        DATETIME(6)   NOT NULL,
    ended_at          DATETIME(6)   NULL,
    ended_reason      VARCHAR(40)   NULL,
    KEY idx_impersonation_org_time (organization_id, started_at),
    KEY idx_impersonation_platform_user (platform_user_id, started_at),
    CONSTRAINT fk_impersonation_platform_user FOREIGN KEY (platform_user_id) REFERENCES platform_users (id),
    CONSTRAINT fk_impersonation_org FOREIGN KEY (organization_id) REFERENCES organizations (id),
    CONSTRAINT fk_impersonation_target FOREIGN KEY (target_user_id) REFERENCES users (id)
) ENGINE=InnoDB;
