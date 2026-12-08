-- Module 22 P3 (owner decision 2026-12-07): manual checkout. A tenant org admin chooses a published plan (monthly or
-- yearly) on Plan & Billing; an invoice is issued at once and shown with the payment details of the issuing entity
-- (bank transfer / UPI). The plan switches when a FINANCE user records the payment and the invoice is fully paid.
-- A payment gateway replaces the manual step later. Additive only.

-- One row per plan choice. At most one REQUESTED row per organization (enforced by the service, which locks the
-- organization's rows); choosing again SUPERSEDES the open one and voids its unpaid invoice.
CREATE TABLE plan_requests (
    id                 BIGINT        NOT NULL AUTO_INCREMENT PRIMARY KEY,
    organization_id    BIGINT        NOT NULL,
    plan_id            BIGINT        NOT NULL,
    billing_cycle      VARCHAR(10)   NOT NULL,                 -- MONTHLY | YEARLY
    currency           CHAR(3)       NOT NULL,                 -- INR | AED (the issuing entity's)
    invoice_id         BIGINT        NULL,
    status             VARCHAR(12)   NOT NULL,                 -- REQUESTED | PAID | CANCELLED | SUPERSEDED
    requested_by       BIGINT        NULL,                     -- users.id of the org admin
    payment_reference  VARCHAR(100)  NULL,                     -- UTR / bank reference the tenant typed (a hint for FINANCE, not proof)
    reference_at       DATETIME(6)   NULL,
    period_start       DATE          NULL,                     -- set when paid (the issuing entity's day)
    period_end         DATE          NULL,
    created_at         DATETIME(6)   NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    completed_at       DATETIME(6)   NULL,
    KEY idx_plan_request_org_status (organization_id, status),
    KEY idx_plan_request_status (status, created_at),
    UNIQUE KEY uk_plan_request_invoice (invoice_id),
    CONSTRAINT fk_plan_request_org FOREIGN KEY (organization_id) REFERENCES organizations (id),
    CONSTRAINT fk_plan_request_plan FOREIGN KEY (plan_id) REFERENCES plans (id),
    CONSTRAINT fk_plan_request_invoice FOREIGN KEY (invoice_id) REFERENCES invoices (id)
) ENGINE=InnoDB;

-- Where tenants pay: shown on Plan & Billing and printed on unpaid invoices. Set by FINANCE in the platform console.
ALTER TABLE issuing_entities
    ADD COLUMN bank_account_name   VARCHAR(200) NULL,
    ADD COLUMN bank_name           VARCHAR(200) NULL,
    ADD COLUMN bank_account_number VARCHAR(40)  NULL,
    ADD COLUMN bank_ifsc           VARCHAR(11)  NULL,          -- India
    ADD COLUMN bank_iban           VARCHAR(34)  NULL,          -- UAE
    ADD COLUMN bank_swift          VARCHAR(11)  NULL,
    ADD COLUMN upi_id              VARCHAR(100) NULL,          -- India
    ADD COLUMN payment_note        VARCHAR(500) NULL;

INSERT INTO feature_flags (flag_key, enabled_default, description, owner, expires_at) VALUES
('billing.manual_checkout', 0, 'Module 22 P3: tenant org admins choose a plan on Plan & Billing and pay the invoice by bank transfer / UPI; the plan switches when FINANCE records the payment. Off: plans are changed by the platform only.', 'module-22', '2028-06-30');
