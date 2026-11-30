-- Module 21 P2 (Step 6.7) item 4: platform announcements shown as a banner in the tenant app.
-- Audience: ALL organizations, one PLAN (matched on organizations.subscription_plan until module 22 adds plans), or
-- one ORG. Shown between starts_at and ends_at (server time). The body is Markdown with any HTML removed on save; the
-- frontend renders it with Angular's sanitiser. Additive only.
CREATE TABLE announcements (
    id                       BIGINT        NOT NULL AUTO_INCREMENT PRIMARY KEY,
    audience                 ENUM('ALL','PLAN','ORG') NOT NULL,
    plan_code                VARCHAR(50)   NULL,
    organization_id          BIGINT        NULL,
    severity                 ENUM('INFO','WARN','CRITICAL') NOT NULL DEFAULT 'INFO',
    title                    VARCHAR(150)  NOT NULL,
    body_markdown_sanitised  TEXT          NOT NULL,
    starts_at                DATETIME(6)   NOT NULL,
    ends_at                  DATETIME(6)   NULL,
    dismissible              BIT(1)        NOT NULL DEFAULT b'1',
    created_by               BIGINT        NOT NULL,
    created_at               DATETIME(6)   NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at               DATETIME(6)   NULL,
    KEY idx_announcements_window (starts_at, ends_at),
    CONSTRAINT fk_announcements_org FOREIGN KEY (organization_id) REFERENCES organizations (id),
    CONSTRAINT fk_announcements_creator FOREIGN KEY (created_by) REFERENCES platform_users (id)
) ENGINE=InnoDB;
