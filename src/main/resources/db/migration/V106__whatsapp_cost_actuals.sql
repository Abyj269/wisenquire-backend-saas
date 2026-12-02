-- Module 23 P3 (Step 7.5): actual WhatsApp costs from Meta's pricing analytics API (GET /{waba}?fields=pricing_analytics),
-- read with the tenant's own token by the daily job while wa.cost_actuals_sync is on. Half-hour buckets, so company days
-- in the year-1 timezones (whole or half hours from UTC) add up exactly (D15). Display only.
CREATE TABLE whatsapp_cost_actuals (
    id                BIGINT AUTO_INCREMENT PRIMARY KEY,
    organization_id   BIGINT        NOT NULL,
    -- The number's company and branch when the phone matched one of the organization's numbers; NULL otherwise.
    company_id        BIGINT        NULL,
    branch_id         BIGINT        NULL,
    phone_number_id   VARCHAR(100)  NULL,
    waba_id           VARCHAR(100)  NOT NULL,
    -- Digits of the phone number as Meta returns it ('' when Meta gives none).
    phone_number      VARCHAR(32)   NOT NULL DEFAULT '',
    -- Server time (Asia/Dubai) of the bucket start.
    bucket_start      DATETIME      NOT NULL,
    category          VARCHAR(40)   NOT NULL,
    pricing_type      VARCHAR(40)   NOT NULL DEFAULT '',
    country           VARCHAR(8)    NOT NULL DEFAULT '',
    volume            BIGINT        NOT NULL DEFAULT 0,
    cost              DECIMAL(14,6) NOT NULL DEFAULT 0,
    -- The WhatsApp account's currency at Meta; NULL when Meta did not say.
    currency          CHAR(3)       NULL,
    synced_at         DATETIME(6)   NOT NULL,
    UNIQUE KEY uq_wa_actuals_point (waba_id, phone_number, bucket_start, category, pricing_type, country),
    KEY idx_wa_actuals_org_time (organization_id, bucket_start),
    KEY idx_wa_actuals_company_time (company_id, bucket_start)
);
