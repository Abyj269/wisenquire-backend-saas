-- Module 23 P3 (Step 7.5): WhatsApp cost display. One row per message Meta reports a price for (status webhook
-- "pricing" object), captured while wa.cost_display is on for the organization. The tenant pays Meta directly: these
-- rows are for display only (estimate), never invoiced.
-- Tenant columns come from the receiving number's configuration (phone_number_id), never from the payload.
CREATE TABLE whatsapp_message_charges (
    id                BIGINT AUTO_INCREMENT PRIMARY KEY,
    organization_id   BIGINT        NOT NULL,
    company_id        BIGINT        NOT NULL,
    branch_id         BIGINT        NOT NULL,
    phone_number_id   VARCHAR(100)  NOT NULL,
    wamid             VARCHAR(255)  NOT NULL,
    conversation_id   VARCHAR(100)  NULL,
    -- Meta's pricing.category, upper case with '-' as '_' (e.g. MARKETING, AUTHENTICATION_INTERNATIONAL).
    category          VARCHAR(40)   NOT NULL,
    -- Meta's pricing.type (REGULAR, FREE_CUSTOMER_SERVICE, FREE_ENTRY_POINT, ...); NULL on old payloads.
    pricing_type      VARCHAR(40)   NULL,
    pricing_model     VARCHAR(16)   NULL,
    billable          TINYINT(1)    NULL,
    -- 1 when Meta charges for it (type REGULAR; billable when no type).
    chargeable        TINYINT(1)    NOT NULL,
    -- Meta pricing market from the recipient's calling code (IN, AE, ..., REST_OF_MIDDLE_EAST, OTHER); NULL = unknown.
    recipient_market  VARCHAR(32)   NULL,
    -- Snapshot at capture time; NULL = no rate for the market, category and currency yet.
    estimated_cost    DECIMAL(14,6) NULL,
    currency          CHAR(3)       NULL,
    rate_card_id      BIGINT        NULL,
    -- Server time (Asia/Dubai), like the other tables; views convert with CompanyClock.
    occurred_at       DATETIME(6)   NOT NULL,
    created_at        DATETIME(6)   NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    UNIQUE KEY uq_wa_charges_wamid (wamid),
    KEY idx_wa_charges_org_time (organization_id, occurred_at),
    KEY idx_wa_charges_company_time (company_id, occurred_at),
    KEY idx_wa_charges_branch_time (branch_id, occurred_at),
    KEY idx_wa_charges_unpriced (rate_card_id, recipient_market, category)
);
