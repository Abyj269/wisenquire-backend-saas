-- Module 23 P3 (Step 7.5).
-- 1. Platform rate card: Meta's published list rate per market, category and currency. Entered by the platform team
--    (platform console); empty at first. A row applies from valid_from (a UTC date) until the next row's valid_from.
CREATE TABLE wa_rate_card (
    id           BIGINT AUTO_INCREMENT PRIMARY KEY,
    market       VARCHAR(32)   NOT NULL,
    category     VARCHAR(40)   NOT NULL,
    currency     CHAR(3)       NOT NULL,
    unit_cost    DECIMAL(14,6) NOT NULL,
    valid_from   DATE          NOT NULL,
    valid_to     DATE          NULL,
    source_note  VARCHAR(255)  NULL,
    created_by   BIGINT        NULL,
    created_at   DATETIME(6)   NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    UNIQUE KEY uq_wa_rate_card (market, category, currency, valid_from)
);

-- 2. Per-company settings: an optional alert threshold (month-to-date estimate) and an optional send limit, set by the
--    tenant. Both off until set; the send limit is also gated by the flag wa.tenant_send_limit.
CREATE TABLE whatsapp_cost_settings (
    id                               BIGINT AUTO_INCREMENT PRIMARY KEY,
    organization_id                  BIGINT        NOT NULL,
    company_id                       BIGINT        NOT NULL,
    alert_threshold                  DECIMAL(14,2) NULL,
    alert_currency                   CHAR(3)       NULL,
    -- Company month (yyyy-MM) the alert was last sent for: one alert per month.
    alerted_month                    CHAR(7)       NULL,
    send_limit_enabled               TINYINT(1)    NOT NULL DEFAULT 0,
    monthly_business_initiated_limit INT           NULL,
    updated_by                       BIGINT        NULL,
    updated_at                       DATETIME(6)   NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    UNIQUE KEY uq_wa_cost_settings_company (company_id),
    KEY idx_wa_cost_settings_org (organization_id)
);

-- 3. Flag for the actuals sync (wa.cost_display and wa.tenant_send_limit exist since V52). Default OFF.
INSERT INTO feature_flags (flag_key, enabled_default, description, owner, expires_at) VALUES
('wa.cost_actuals_sync', 0, 'Module 23 P3: daily sync of actual WhatsApp costs from Meta pricing analytics with each tenant''s own token. Off: estimates only.', 'module-23', '2028-06-30');
