-- Module 22 P3 section 3.4 (Step 7.2): invoices, credit notes and their gap-free numbering per issuing entity, series and
-- period (India: financial year April-March, e.g. INV/26-27/000123, at most 16 characters). A number is taken only when a
-- document is ISSUED, in the same transaction (row lock on billing_sequences). Issued documents are never edited or
-- deleted: corrections are credit notes; VOID keeps the number.
CREATE TABLE invoices (
    id                     BIGINT AUTO_INCREMENT PRIMARY KEY,
    organization_id        BIGINT         NOT NULL,
    issuing_entity_id      BIGINT         NOT NULL,
    status                 VARCHAR(10)    NOT NULL,       -- DRAFT | ISSUED | PAID | VOID
    series                 VARCHAR(10)    NULL,
    period_key             VARCHAR(10)    NULL,
    seq_no                 INT            NULL,
    number                 VARCHAR(20)    NULL,
    issue_date             DATE           NULL,
    supply_date            DATE           NULL,
    due_date               DATE           NULL,
    due_days               INT            NOT NULL DEFAULT 7, -- days from issue to due (ASSUMPTION: 7)
    currency               CHAR(3)        NOT NULL,
    -- Snapshot of both parties and the tax decision at issue.
    customer_name          VARCHAR(200)   NULL,
    customer_address       VARCHAR(500)   NULL,
    customer_country       CHAR(2)        NULL,
    customer_kind          VARCHAR(5)     NULL,           -- B2B | B2C
    supplier_tax_id        VARCHAR(20)    NULL,
    recipient_tax_id       VARCHAR(20)    NULL,
    place_of_supply_state  VARCHAR(2)     NULL,
    supply_type            VARCHAR(20)    NULL,
    tax_rule_id            BIGINT         NULL,
    reverse_charge         TINYINT(1)     NOT NULL DEFAULT 0,
    lut_reference          VARCHAR(50)    NULL,
    invoice_note           VARCHAR(255)   NULL,
    net_total              DECIMAL(14,2)  NOT NULL DEFAULT 0,
    tax_total              DECIMAL(14,2)  NOT NULL DEFAULT 0,
    gross_total            DECIMAL(14,2)  NOT NULL DEFAULT 0,
    credited_total         DECIMAL(14,2)  NOT NULL DEFAULT 0,
    void_reason            VARCHAR(255)   NULL,
    voided_at              DATETIME(6)    NULL,
    paid_at                DATETIME(6)    NULL,
    created_by             BIGINT         NULL,           -- platform user
    created_at             DATETIME(6)    NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at             DATETIME(6)    NULL,
    UNIQUE KEY uk_invoice_number (issuing_entity_id, number),
    KEY idx_invoices_org (organization_id, issue_date),
    CONSTRAINT fk_invoice_org FOREIGN KEY (organization_id) REFERENCES organizations (id),
    CONSTRAINT fk_invoice_entity FOREIGN KEY (issuing_entity_id) REFERENCES issuing_entities (id)
) ENGINE=InnoDB;

CREATE TABLE invoice_lines (
    id              BIGINT AUTO_INCREMENT PRIMARY KEY,
    invoice_id      BIGINT         NOT NULL,
    line_no         INT            NOT NULL,
    description     VARCHAR(300)   NOT NULL,
    sac_code        VARCHAR(10)    NULL,
    quantity        DECIMAL(12,3)  NOT NULL,
    unit_price      DECIMAL(14,2)  NOT NULL,
    net             DECIMAL(14,2)  NOT NULL,
    tax_components  VARCHAR(1000)  NULL,                  -- [{"name":"CGST","rate":9,"amount":90.00}, ...]
    tax_amount      DECIMAL(14,2)  NOT NULL DEFAULT 0,
    gross           DECIMAL(14,2)  NOT NULL DEFAULT 0,
    credited_net    DECIMAL(14,2)  NOT NULL DEFAULT 0,
    source          VARCHAR(20)    NOT NULL DEFAULT 'OTHER', -- SUBSCRIPTION | AI_USAGE | OTHER
    CONSTRAINT fk_invoice_line_invoice FOREIGN KEY (invoice_id) REFERENCES invoices (id),
    KEY idx_invoice_lines_invoice (invoice_id, line_no)
) ENGINE=InnoDB;

CREATE TABLE credit_notes (
    id                  BIGINT AUTO_INCREMENT PRIMARY KEY,
    organization_id     BIGINT         NOT NULL,
    issuing_entity_id   BIGINT         NOT NULL,
    original_invoice_id BIGINT         NOT NULL,
    status              VARCHAR(10)    NOT NULL,          -- ISSUED
    series              VARCHAR(10)    NOT NULL,
    period_key          VARCHAR(10)    NOT NULL,
    seq_no              INT            NOT NULL,
    number              VARCHAR(20)    NOT NULL,
    issue_date          DATE           NOT NULL,
    currency            CHAR(3)        NOT NULL,
    reason              VARCHAR(255)   NOT NULL,
    net_total           DECIMAL(14,2)  NOT NULL,
    tax_total           DECIMAL(14,2)  NOT NULL,
    gross_total         DECIMAL(14,2)  NOT NULL,
    created_by          BIGINT         NULL,
    created_at          DATETIME(6)    NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    UNIQUE KEY uk_credit_note_number (issuing_entity_id, number),
    KEY idx_credit_notes_org (organization_id, issue_date),
    CONSTRAINT fk_credit_note_org FOREIGN KEY (organization_id) REFERENCES organizations (id),
    CONSTRAINT fk_credit_note_invoice FOREIGN KEY (original_invoice_id) REFERENCES invoices (id)
) ENGINE=InnoDB;

CREATE TABLE credit_note_lines (
    id               BIGINT AUTO_INCREMENT PRIMARY KEY,
    credit_note_id   BIGINT         NOT NULL,
    invoice_line_id  BIGINT         NOT NULL,
    description      VARCHAR(300)   NOT NULL,
    sac_code         VARCHAR(10)    NULL,
    net              DECIMAL(14,2)  NOT NULL,
    tax_components   VARCHAR(1000)  NULL,
    tax_amount       DECIMAL(14,2)  NOT NULL,
    gross            DECIMAL(14,2)  NOT NULL,
    CONSTRAINT fk_cn_line_cn FOREIGN KEY (credit_note_id) REFERENCES credit_notes (id),
    CONSTRAINT fk_cn_line_invoice_line FOREIGN KEY (invoice_line_id) REFERENCES invoice_lines (id)
) ENGINE=InnoDB;

CREATE TABLE billing_sequences (
    issuing_entity_id  BIGINT       NOT NULL,
    series             VARCHAR(10)  NOT NULL,
    period_key         VARCHAR(10)  NOT NULL,
    next_value         INT          NOT NULL,
    PRIMARY KEY (issuing_entity_id, series, period_key)
) ENGINE=InnoDB;

-- Flag: issuing invoices and credit notes. Default OFF: nothing can be issued (drafts only) until the owner has replaced
-- the placeholder entities and the CA has signed off the tax rules and PDFs.
INSERT INTO feature_flags (flag_key, enabled_default, description, owner, expires_at) VALUES
('billing.invoicing', 0, 'Module 22 P3: issuing invoices and credit notes (numbering, tax, PDFs). Off: drafts only, nothing is issued.', 'module-22', '2028-06-30');
