-- Module 22 P3 section 3.6 (Step 7.2 part B): the India e-invoicing port (IRN). Used only with flag billing.einvoice on
-- for the organization AND issuing_entities.einvoice_enabled = 1. The default provider is a no-op (status SKIPPED); the
-- IRP / GSP integration is built only if the owner confirms e-invoicing applies (Q7). One row per invoice.
CREATE TABLE einvoice_records (
    id            BIGINT AUTO_INCREMENT PRIMARY KEY,
    invoice_id    BIGINT        NOT NULL,
    provider      VARCHAR(30)   NOT NULL,
    status        VARCHAR(12)   NOT NULL,          -- REGISTERED | SKIPPED | FAILED | CANCELLED
    irn           VARCHAR(64)   NULL,
    ack_no        VARCHAR(30)   NULL,
    ack_date      DATETIME(6)   NULL,
    signed_qr     TEXT          NULL,
    error         VARCHAR(500)  NULL,
    attempts      INT           NOT NULL DEFAULT 0,
    created_at    DATETIME(6)   NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at    DATETIME(6)   NULL,
    UNIQUE KEY uk_einvoice_invoice (invoice_id),
    CONSTRAINT fk_einvoice_invoice FOREIGN KEY (invoice_id) REFERENCES invoices (id)
) ENGINE=InnoDB;
