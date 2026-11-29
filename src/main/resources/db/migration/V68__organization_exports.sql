-- Module 03 P2 (Step 6.4) item 4: asynchronous tenant exports. The tenant-export job writes a ZIP (one CSV per
-- table) to the file store under org/{id}/exports/ and the org admin downloads it with a signed link valid 24 h.
-- Status: PENDING -> RUNNING -> READY | FAILED; READY rows past expires_at have their file deleted (EXPIRED).
-- Additive only.
CREATE TABLE organization_exports (
    id                    BIGINT        NOT NULL AUTO_INCREMENT PRIMARY KEY,
    organization_id       BIGINT        NOT NULL,
    requested_by_user_id  BIGINT        NULL,
    status                VARCHAR(20)   NOT NULL DEFAULT 'PENDING',
    storage_key           VARCHAR(300)  NULL,
    size_bytes            BIGINT        NULL,
    table_count           INT           NULL,
    row_count             BIGINT        NULL,
    error                 VARCHAR(500)  NULL,
    claimed_at            DATETIME(6)   NULL,
    completed_at          DATETIME(6)   NULL,
    expires_at            DATETIME(6)   NULL,
    created_at            DATETIME(6)   NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    KEY idx_org_exports_status (status, created_at),
    KEY idx_org_exports_org (organization_id, created_at),
    CONSTRAINT fk_org_exports_org FOREIGN KEY (organization_id) REFERENCES organizations (id),
    CONSTRAINT fk_org_exports_user FOREIGN KEY (requested_by_user_id) REFERENCES users (id)
);
