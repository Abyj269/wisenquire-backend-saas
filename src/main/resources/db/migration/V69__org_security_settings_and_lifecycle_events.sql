-- Module 03 P2 (Step 6.4) items 2 and 3. Additive only.

-- Item 2: per-organization security options, as JSON. NULL = today's behaviour:
--   {"branchIpRestriction": true, "otpForAllUsers": false}
ALTER TABLE organizations ADD COLUMN security_settings JSON NULL;

-- Item 3: what the tenant-lifecycle job already did for an organization, so every email and status change happens
-- once (period_key, e.g. the trial end date, lets the same event happen again in a later period).
CREATE TABLE organization_lifecycle_events (
    id               BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
    organization_id  BIGINT       NOT NULL,
    event            VARCHAR(40)  NOT NULL,
    period_key       VARCHAR(40)  NOT NULL,
    created_at       DATETIME(6)  NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    UNIQUE KEY uk_org_lifecycle_event (organization_id, event, period_key),
    CONSTRAINT fk_org_lifecycle_org FOREIGN KEY (organization_id) REFERENCES organizations (id)
);
