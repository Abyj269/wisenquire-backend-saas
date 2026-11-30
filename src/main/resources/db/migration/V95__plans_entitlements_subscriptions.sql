-- Module 22 P3 (Step 7.1) section 3.1: plans, prices (INR, AED), entitlements, subscriptions, per-org overrides and
-- usage counters. Additive only. The real EntitlementService resolves override -> plan -> deny; with flag
-- billing.enforce OFF (default) a would-be block is only logged (shadow mode), except the confirmed trial limits for
-- orgs with entitlements.trial_limits (module 20), which stay enforced as before.
-- Owner decision 2026-11-30: STARTER / GROWTH / BUSINESS are DRAFT (is_draft = 1); names, prices and limits can be
-- changed in the platform console (FINANCE) or here before launch. Prices exclude GST / VAT. NULL limit = unlimited.
CREATE TABLE plans (
    id           BIGINT        NOT NULL AUTO_INCREMENT PRIMARY KEY,
    code         VARCHAR(40)   NOT NULL,
    name         VARCHAR(100)  NOT NULL,
    is_public    BIT(1)        NOT NULL DEFAULT b'1',
    is_draft     BIT(1)        NOT NULL DEFAULT b'0',
    trial_days   INT           NULL,
    sort_order   INT           NOT NULL DEFAULT 0,
    created_at   DATETIME(6)   NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    UNIQUE KEY uk_plans_code (code)
) ENGINE=InnoDB;

CREATE TABLE plan_prices (
    id             BIGINT         NOT NULL AUTO_INCREMENT PRIMARY KEY,
    plan_id        BIGINT         NOT NULL,
    currency       ENUM('INR','AED') NOT NULL,
    price_monthly  DECIMAL(12,2)  NOT NULL,
    price_yearly   DECIMAL(12,2)  NOT NULL,
    valid_from     DATETIME(6)    NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    UNIQUE KEY uk_plan_price (plan_id, currency, valid_from),
    CONSTRAINT fk_plan_price_plan FOREIGN KEY (plan_id) REFERENCES plans (id)
) ENGINE=InnoDB;

-- kind FEATURE: enabled decides; kind LIMIT: limit_value (NULL = unlimited). A key missing from a plan = denied.
CREATE TABLE plan_entitlements (
    plan_id          BIGINT        NOT NULL,
    entitlement_key  VARCHAR(60)   NOT NULL,
    kind             ENUM('FEATURE','LIMIT') NOT NULL,
    enabled          BIT(1)        NOT NULL DEFAULT b'1',
    limit_value      BIGINT        NULL,
    PRIMARY KEY (plan_id, entitlement_key),
    CONSTRAINT fk_plan_ent_plan FOREIGN KEY (plan_id) REFERENCES plans (id)
) ENGINE=InnoDB;

-- One current subscription per organization (history is in audit_log).
CREATE TABLE subscriptions (
    id               BIGINT        NOT NULL AUTO_INCREMENT PRIMARY KEY,
    organization_id  BIGINT        NOT NULL,
    plan_id          BIGINT        NOT NULL,
    currency         ENUM('INR','AED') NULL,
    status           ENUM('TRIALING','ACTIVE','PAST_DUE','CANCELLED') NOT NULL,
    period_start     DATETIME(6)   NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    period_end       DATETIME(6)   NULL,
    cancel_at        DATETIME(6)   NULL,
    gateway          VARCHAR(30)   NULL,
    gateway_ref      VARCHAR(100)  NULL,
    created_at       DATETIME(6)   NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at       DATETIME(6)   NULL,
    UNIQUE KEY uk_subscription_org (organization_id),
    CONSTRAINT fk_subscription_org FOREIGN KEY (organization_id) REFERENCES organizations (id),
    CONSTRAINT fk_subscription_plan FOREIGN KEY (plan_id) REFERENCES plans (id)
) ENGINE=InnoDB;

-- A platform decision for one organization; beats the plan. NULL enabled / limit_value = not overridden.
CREATE TABLE organization_entitlement_overrides (
    organization_id  BIGINT        NOT NULL,
    entitlement_key  VARCHAR(60)   NOT NULL,
    enabled          BIT(1)        NULL,
    limit_value      BIGINT        NULL,
    unlimited        BIT(1)        NOT NULL DEFAULT b'0',
    reason           VARCHAR(255)  NULL,
    set_by           VARCHAR(60)   NULL,
    set_at           DATETIME(6)   NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (organization_id, entitlement_key),
    CONSTRAINT fk_ent_override_org FOREIGN KEY (organization_id) REFERENCES organizations (id)
) ENGINE=InnoDB;

-- Metered use per period ('YYYY-MM' monthly, 'YYYY-MM-DD' daily, 'ALL'), in the organization's company timezone.
CREATE TABLE usage_counters (
    organization_id  BIGINT        NOT NULL,
    metric           VARCHAR(60)   NOT NULL,
    period           VARCHAR(10)   NOT NULL,
    used             BIGINT        NOT NULL DEFAULT 0,
    updated_at       DATETIME(6)   NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    PRIMARY KEY (organization_id, metric, period),
    CONSTRAINT fk_usage_counter_org FOREIGN KEY (organization_id) REFERENCES organizations (id)
) ENGINE=InnoDB;

-- Shadow mode (billing.enforce off): what WOULD have been blocked, for sizing the plans before enforcement.
CREATE TABLE entitlement_shadow_events (
    id               BIGINT        NOT NULL AUTO_INCREMENT PRIMARY KEY,
    organization_id  BIGINT        NOT NULL,
    entitlement_key  VARCHAR(60)   NOT NULL,
    limit_value      BIGINT        NULL,
    current_value    BIGINT        NULL,
    requested        BIGINT        NULL,
    at               DATETIME(6)   NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    KEY idx_shadow_org_at (organization_id, at),
    KEY idx_shadow_key_at (entitlement_key, at),
    CONSTRAINT fk_shadow_org FOREIGN KEY (organization_id) REFERENCES organizations (id)
) ENGINE=InnoDB;

INSERT INTO plans (code, name, is_public, is_draft, trial_days, sort_order) VALUES
('TRIAL', 'Trial', 1, 0, 14, 0),
('LEGACY', 'Legacy (existing clients)', 0, 0, NULL, 9),
('STARTER', 'Starter', 1, 1, NULL, 1),
('GROWTH', 'Growth', 1, 1, NULL, 2),
('BUSINESS', 'Business', 1, 1, NULL, 3);

INSERT INTO plan_prices (plan_id, currency, price_monthly, price_yearly)
SELECT id, 'INR', 1499.00, 14990.00 FROM plans WHERE code = 'STARTER'
UNION ALL SELECT id, 'AED', 99.00, 990.00 FROM plans WHERE code = 'STARTER'
UNION ALL SELECT id, 'INR', 3999.00, 39990.00 FROM plans WHERE code = 'GROWTH'
UNION ALL SELECT id, 'AED', 249.00, 2490.00 FROM plans WHERE code = 'GROWTH'
UNION ALL SELECT id, 'INR', 9999.00, 99990.00 FROM plans WHERE code = 'BUSINESS'
UNION ALL SELECT id, 'AED', 599.00, 5990.00 FROM plans WHERE code = 'BUSINESS';

INSERT INTO plan_entitlements (plan_id, entitlement_key, kind, enabled, limit_value)
SELECT id, 'DELIVERIES', 'FEATURE', 1, NULL FROM plans WHERE code = 'TRIAL'
UNION ALL SELECT id, 'QUOTATIONS', 'FEATURE', 1, NULL FROM plans WHERE code = 'TRIAL'
UNION ALL SELECT id, 'ADS', 'FEATURE', 1, NULL FROM plans WHERE code = 'TRIAL'
UNION ALL SELECT id, 'AI', 'FEATURE', 1, NULL FROM plans WHERE code = 'TRIAL'
UNION ALL SELECT id, 'AUTOMATION', 'FEATURE', 1, NULL FROM plans WHERE code = 'TRIAL'
UNION ALL SELECT id, 'BROADCAST', 'FEATURE', 0, NULL FROM plans WHERE code = 'TRIAL'
UNION ALL SELECT id, 'ADVANCED_REPORTS', 'FEATURE', 1, NULL FROM plans WHERE code = 'TRIAL'
UNION ALL SELECT id, 'users', 'LIMIT', 1, 3 FROM plans WHERE code = 'TRIAL'
UNION ALL SELECT id, 'companies', 'LIMIT', 1, NULL FROM plans WHERE code = 'TRIAL'
UNION ALL SELECT id, 'branches', 'LIMIT', 1, NULL FROM plans WHERE code = 'TRIAL'
UNION ALL SELECT id, 'whatsapp_numbers', 'LIMIT', 1, 1 FROM plans WHERE code = 'TRIAL'
UNION ALL SELECT id, 'automations', 'LIMIT', 1, NULL FROM plans WHERE code = 'TRIAL'
UNION ALL SELECT id, 'broadcasts_per_month', 'LIMIT', 1, NULL FROM plans WHERE code = 'TRIAL'
UNION ALL SELECT id, 'storage_mb', 'LIMIT', 1, NULL FROM plans WHERE code = 'TRIAL'
UNION ALL SELECT id, 'wa_business_initiated_per_day', 'LIMIT', 1, 50 FROM plans WHERE code = 'TRIAL'
UNION ALL SELECT id, 'broadcast_recipients_month', 'LIMIT', 1, NULL FROM plans WHERE code = 'TRIAL'
UNION ALL SELECT id, 'broadcast_active_per_org', 'LIMIT', 1, NULL FROM plans WHERE code = 'TRIAL'
UNION ALL SELECT id, 'ai_tokens_month', 'LIMIT', 1, NULL FROM plans WHERE code = 'TRIAL'
UNION ALL SELECT id, 'ad_connections', 'LIMIT', 1, NULL FROM plans WHERE code = 'TRIAL'
UNION ALL SELECT id, 'DELIVERIES', 'FEATURE', 1, NULL FROM plans WHERE code = 'LEGACY'
UNION ALL SELECT id, 'QUOTATIONS', 'FEATURE', 1, NULL FROM plans WHERE code = 'LEGACY'
UNION ALL SELECT id, 'ADS', 'FEATURE', 1, NULL FROM plans WHERE code = 'LEGACY'
UNION ALL SELECT id, 'AI', 'FEATURE', 1, NULL FROM plans WHERE code = 'LEGACY'
UNION ALL SELECT id, 'AUTOMATION', 'FEATURE', 1, NULL FROM plans WHERE code = 'LEGACY'
UNION ALL SELECT id, 'BROADCAST', 'FEATURE', 1, NULL FROM plans WHERE code = 'LEGACY'
UNION ALL SELECT id, 'ADVANCED_REPORTS', 'FEATURE', 1, NULL FROM plans WHERE code = 'LEGACY'
UNION ALL SELECT id, 'users', 'LIMIT', 1, NULL FROM plans WHERE code = 'LEGACY'
UNION ALL SELECT id, 'companies', 'LIMIT', 1, NULL FROM plans WHERE code = 'LEGACY'
UNION ALL SELECT id, 'branches', 'LIMIT', 1, NULL FROM plans WHERE code = 'LEGACY'
UNION ALL SELECT id, 'whatsapp_numbers', 'LIMIT', 1, NULL FROM plans WHERE code = 'LEGACY'
UNION ALL SELECT id, 'automations', 'LIMIT', 1, NULL FROM plans WHERE code = 'LEGACY'
UNION ALL SELECT id, 'broadcasts_per_month', 'LIMIT', 1, NULL FROM plans WHERE code = 'LEGACY'
UNION ALL SELECT id, 'storage_mb', 'LIMIT', 1, NULL FROM plans WHERE code = 'LEGACY'
UNION ALL SELECT id, 'wa_business_initiated_per_day', 'LIMIT', 1, NULL FROM plans WHERE code = 'LEGACY'
UNION ALL SELECT id, 'broadcast_recipients_month', 'LIMIT', 1, NULL FROM plans WHERE code = 'LEGACY'
UNION ALL SELECT id, 'broadcast_active_per_org', 'LIMIT', 1, NULL FROM plans WHERE code = 'LEGACY'
UNION ALL SELECT id, 'ai_tokens_month', 'LIMIT', 1, NULL FROM plans WHERE code = 'LEGACY'
UNION ALL SELECT id, 'ad_connections', 'LIMIT', 1, NULL FROM plans WHERE code = 'LEGACY'
UNION ALL SELECT id, 'DELIVERIES', 'FEATURE', 0, NULL FROM plans WHERE code = 'STARTER'
UNION ALL SELECT id, 'QUOTATIONS', 'FEATURE', 1, NULL FROM plans WHERE code = 'STARTER'
UNION ALL SELECT id, 'ADS', 'FEATURE', 1, NULL FROM plans WHERE code = 'STARTER'
UNION ALL SELECT id, 'AI', 'FEATURE', 1, NULL FROM plans WHERE code = 'STARTER'
UNION ALL SELECT id, 'AUTOMATION', 'FEATURE', 1, NULL FROM plans WHERE code = 'STARTER'
UNION ALL SELECT id, 'BROADCAST', 'FEATURE', 1, NULL FROM plans WHERE code = 'STARTER'
UNION ALL SELECT id, 'ADVANCED_REPORTS', 'FEATURE', 0, NULL FROM plans WHERE code = 'STARTER'
UNION ALL SELECT id, 'users', 'LIMIT', 1, 5 FROM plans WHERE code = 'STARTER'
UNION ALL SELECT id, 'companies', 'LIMIT', 1, 1 FROM plans WHERE code = 'STARTER'
UNION ALL SELECT id, 'branches', 'LIMIT', 1, 2 FROM plans WHERE code = 'STARTER'
UNION ALL SELECT id, 'whatsapp_numbers', 'LIMIT', 1, 1 FROM plans WHERE code = 'STARTER'
UNION ALL SELECT id, 'automations', 'LIMIT', 1, 5 FROM plans WHERE code = 'STARTER'
UNION ALL SELECT id, 'broadcasts_per_month', 'LIMIT', 1, NULL FROM plans WHERE code = 'STARTER'
UNION ALL SELECT id, 'storage_mb', 'LIMIT', 1, 5120 FROM plans WHERE code = 'STARTER'
UNION ALL SELECT id, 'wa_business_initiated_per_day', 'LIMIT', 1, NULL FROM plans WHERE code = 'STARTER'
UNION ALL SELECT id, 'broadcast_recipients_month', 'LIMIT', 1, 2000 FROM plans WHERE code = 'STARTER'
UNION ALL SELECT id, 'broadcast_active_per_org', 'LIMIT', 1, 2 FROM plans WHERE code = 'STARTER'
UNION ALL SELECT id, 'ai_tokens_month', 'LIMIT', 1, 200000 FROM plans WHERE code = 'STARTER'
UNION ALL SELECT id, 'ad_connections', 'LIMIT', 1, 1 FROM plans WHERE code = 'STARTER'
UNION ALL SELECT id, 'DELIVERIES', 'FEATURE', 1, NULL FROM plans WHERE code = 'GROWTH'
UNION ALL SELECT id, 'QUOTATIONS', 'FEATURE', 1, NULL FROM plans WHERE code = 'GROWTH'
UNION ALL SELECT id, 'ADS', 'FEATURE', 1, NULL FROM plans WHERE code = 'GROWTH'
UNION ALL SELECT id, 'AI', 'FEATURE', 1, NULL FROM plans WHERE code = 'GROWTH'
UNION ALL SELECT id, 'AUTOMATION', 'FEATURE', 1, NULL FROM plans WHERE code = 'GROWTH'
UNION ALL SELECT id, 'BROADCAST', 'FEATURE', 1, NULL FROM plans WHERE code = 'GROWTH'
UNION ALL SELECT id, 'ADVANCED_REPORTS', 'FEATURE', 1, NULL FROM plans WHERE code = 'GROWTH'
UNION ALL SELECT id, 'users', 'LIMIT', 1, 15 FROM plans WHERE code = 'GROWTH'
UNION ALL SELECT id, 'companies', 'LIMIT', 1, 2 FROM plans WHERE code = 'GROWTH'
UNION ALL SELECT id, 'branches', 'LIMIT', 1, 5 FROM plans WHERE code = 'GROWTH'
UNION ALL SELECT id, 'whatsapp_numbers', 'LIMIT', 1, 3 FROM plans WHERE code = 'GROWTH'
UNION ALL SELECT id, 'automations', 'LIMIT', 1, 25 FROM plans WHERE code = 'GROWTH'
UNION ALL SELECT id, 'broadcasts_per_month', 'LIMIT', 1, NULL FROM plans WHERE code = 'GROWTH'
UNION ALL SELECT id, 'storage_mb', 'LIMIT', 1, 20480 FROM plans WHERE code = 'GROWTH'
UNION ALL SELECT id, 'wa_business_initiated_per_day', 'LIMIT', 1, NULL FROM plans WHERE code = 'GROWTH'
UNION ALL SELECT id, 'broadcast_recipients_month', 'LIMIT', 1, 15000 FROM plans WHERE code = 'GROWTH'
UNION ALL SELECT id, 'broadcast_active_per_org', 'LIMIT', 1, 5 FROM plans WHERE code = 'GROWTH'
UNION ALL SELECT id, 'ai_tokens_month', 'LIMIT', 1, 1000000 FROM plans WHERE code = 'GROWTH'
UNION ALL SELECT id, 'ad_connections', 'LIMIT', 1, 3 FROM plans WHERE code = 'GROWTH'
UNION ALL SELECT id, 'DELIVERIES', 'FEATURE', 1, NULL FROM plans WHERE code = 'BUSINESS'
UNION ALL SELECT id, 'QUOTATIONS', 'FEATURE', 1, NULL FROM plans WHERE code = 'BUSINESS'
UNION ALL SELECT id, 'ADS', 'FEATURE', 1, NULL FROM plans WHERE code = 'BUSINESS'
UNION ALL SELECT id, 'AI', 'FEATURE', 1, NULL FROM plans WHERE code = 'BUSINESS'
UNION ALL SELECT id, 'AUTOMATION', 'FEATURE', 1, NULL FROM plans WHERE code = 'BUSINESS'
UNION ALL SELECT id, 'BROADCAST', 'FEATURE', 1, NULL FROM plans WHERE code = 'BUSINESS'
UNION ALL SELECT id, 'ADVANCED_REPORTS', 'FEATURE', 1, NULL FROM plans WHERE code = 'BUSINESS'
UNION ALL SELECT id, 'users', 'LIMIT', 1, 50 FROM plans WHERE code = 'BUSINESS'
UNION ALL SELECT id, 'companies', 'LIMIT', 1, 5 FROM plans WHERE code = 'BUSINESS'
UNION ALL SELECT id, 'branches', 'LIMIT', 1, 20 FROM plans WHERE code = 'BUSINESS'
UNION ALL SELECT id, 'whatsapp_numbers', 'LIMIT', 1, 10 FROM plans WHERE code = 'BUSINESS'
UNION ALL SELECT id, 'automations', 'LIMIT', 1, 100 FROM plans WHERE code = 'BUSINESS'
UNION ALL SELECT id, 'broadcasts_per_month', 'LIMIT', 1, NULL FROM plans WHERE code = 'BUSINESS'
UNION ALL SELECT id, 'storage_mb', 'LIMIT', 1, 102400 FROM plans WHERE code = 'BUSINESS'
UNION ALL SELECT id, 'wa_business_initiated_per_day', 'LIMIT', 1, NULL FROM plans WHERE code = 'BUSINESS'
UNION ALL SELECT id, 'broadcast_recipients_month', 'LIMIT', 1, 100000 FROM plans WHERE code = 'BUSINESS'
UNION ALL SELECT id, 'broadcast_active_per_org', 'LIMIT', 1, 20 FROM plans WHERE code = 'BUSINESS'
UNION ALL SELECT id, 'ai_tokens_month', 'LIMIT', 1, 5000000 FROM plans WHERE code = 'BUSINESS'
UNION ALL SELECT id, 'ad_connections', 'LIMIT', 1, 10 FROM plans WHERE code = 'BUSINESS';

-- Every existing organization: TRIAL orgs (self-signups) get the TRIAL plan, everyone else LEGACY (no new limits).
INSERT INTO subscriptions (organization_id, plan_id, status, period_start, period_end)
SELECT o.id, p.id, IF(o.status = 'TRIAL', 'TRIALING', 'ACTIVE'), COALESCE(o.created_at, CURRENT_TIMESTAMP(6)), IF(o.status = 'TRIAL', o.trial_ends_at, NULL)
FROM organizations o JOIN plans p ON p.code = IF(o.status = 'TRIAL', 'TRIAL', 'LEGACY');
