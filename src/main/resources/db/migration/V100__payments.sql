-- Module 22 P3 section 3.7 (Step 7.2 part B): payments against invoices.
-- payment_events: every gateway webhook, stored once (provider + event_id unique), so a replay does nothing. The tenant is
-- found from the invoice the gateway refers to, never from the body alone; an event that does not match is kept with an error.
-- invoice_payments: money received (a gateway event or a FINANCE user recording a bank transfer). An invoice is PAID once
-- the payments cover gross_total - credited_total.
CREATE TABLE payment_events (
    id              BIGINT AUTO_INCREMENT PRIMARY KEY,
    provider        VARCHAR(30)    NOT NULL,
    event_id        VARCHAR(100)   NOT NULL,
    event_type      VARCHAR(20)    NOT NULL,          -- PAYMENT_SUCCEEDED | PAYMENT_FAILED | OTHER
    invoice_ref     VARCHAR(40)    NULL,              -- the invoice number (or id) the gateway refers to
    invoice_id      BIGINT         NULL,
    organization_id BIGINT         NULL,
    amount          DECIMAL(14,2)  NULL,
    currency        CHAR(3)        NULL,
    payload         MEDIUMTEXT     NULL,
    received_at     DATETIME(6)    NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    processed_at    DATETIME(6)    NULL,
    error           VARCHAR(255)   NULL,
    UNIQUE KEY uk_payment_event (provider, event_id),
    KEY idx_payment_events_org (organization_id, received_at)
) ENGINE=InnoDB;

CREATE TABLE invoice_payments (
    id              BIGINT AUTO_INCREMENT PRIMARY KEY,
    invoice_id      BIGINT         NOT NULL,
    organization_id BIGINT         NOT NULL,
    provider        VARCHAR(30)    NOT NULL,          -- manual | a gateway
    reference       VARCHAR(100)   NOT NULL,          -- bank reference / gateway payment id
    amount          DECIMAL(14,2)  NOT NULL,
    currency        CHAR(3)        NOT NULL,
    paid_on         DATE           NOT NULL,
    payment_event_id BIGINT        NULL,
    recorded_by     BIGINT         NULL,              -- platform user (manual)
    note            VARCHAR(255)   NULL,
    created_at      DATETIME(6)    NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    UNIQUE KEY uk_invoice_payment_ref (provider, reference),
    KEY idx_invoice_payments_invoice (invoice_id),
    CONSTRAINT fk_invoice_payment_invoice FOREIGN KEY (invoice_id) REFERENCES invoices (id)
) ENGINE=InnoDB;

ALTER TABLE invoices ADD COLUMN paid_total DECIMAL(14,2) NOT NULL DEFAULT 0 AFTER credited_total;
