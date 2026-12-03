-- Module 22 P3 section 3.2 (Step 7.2): who issues invoices (issuing entities) and to whom (billing profiles).
-- Owner decision 2026-12-03: build with PLACEHOLDER entities (placeholder = 1). Invoices from a placeholder entity are
-- watermarked "not a valid tax invoice"; nothing can be issued unless flag billing.invoicing is on (V98). Replace the
-- placeholder details (Q6, Q7) in the platform console before real invoicing.
CREATE TABLE issuing_entities (
    id                         BIGINT AUTO_INCREMENT PRIMARY KEY,
    code                       VARCHAR(20)   NOT NULL,
    country                    CHAR(2)       NOT NULL,           -- IN | AE
    legal_name                 VARCHAR(200)  NOT NULL,
    address_lines              VARCHAR(500)  NOT NULL,
    city                       VARCHAR(100)  NULL,
    postal_code                VARCHAR(20)   NULL,
    tax_id_type                VARCHAR(10)   NOT NULL,           -- GSTIN | TRN
    tax_id                     VARCHAR(20)   NOT NULL,
    state_code                 VARCHAR(2)    NULL,               -- India: 2-digit GST state code
    default_currency           CHAR(3)       NOT NULL,           -- INR | AED
    timezone                   VARCHAR(40)   NOT NULL,           -- the entity's own clock for dates and the financial year
    invoice_series_prefix      VARCHAR(10)   NOT NULL,           -- e.g. INV/  (India: number <= 16 characters)
    credit_note_series_prefix  VARCHAR(10)   NOT NULL,           -- e.g. CN/
    numbering_period           VARCHAR(20)   NOT NULL,           -- FINANCIAL_YEAR | CALENDAR_YEAR | CONTINUOUS
    number_digits              INT           NOT NULL DEFAULT 6,
    lut_reference              VARCHAR(50)   NULL,               -- India: Letter of Undertaking for zero-rated exports
    lut_valid_from             DATE          NULL,
    lut_valid_to               DATE          NULL,
    einvoice_enabled           TINYINT(1)    NOT NULL DEFAULT 0,
    placeholder                TINYINT(1)    NOT NULL DEFAULT 0,
    active                     TINYINT(1)    NOT NULL DEFAULT 1,
    created_at                 DATETIME(6)   NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at                 DATETIME(6)   NULL,
    UNIQUE KEY uk_issuing_entity_code (code)
) ENGINE=InnoDB;

INSERT INTO issuing_entities (code, country, legal_name, address_lines, city, postal_code, tax_id_type, tax_id, state_code, default_currency,
                              timezone, invoice_series_prefix, credit_note_series_prefix, numbering_period, placeholder)
VALUES
('IN-MAIN', 'IN', 'PLACEHOLDER India entity (replace before invoicing)', 'PLACEHOLDER address', 'Bengaluru', '560001', 'GSTIN', '29AAAAA0000A1ZY',
 '29', 'INR', 'Asia/Kolkata', 'INV/', 'CN/', 'FINANCIAL_YEAR', 1),
('AE-MAIN', 'AE', 'PLACEHOLDER UAE entity (replace before invoicing)', 'PLACEHOLDER address', 'Dubai', NULL, 'TRN', '100000000000003',
 NULL, 'AED', 'Asia/Dubai', 'INV-', 'CN-', 'CALENDAR_YEAR', 1);

-- One billing profile per organization, mapped to exactly one issuing entity. Which entity bills which customers is open
-- (Q6): until then a FINANCE user can change it; the default is the India entity for country IN, the UAE entity otherwise.
CREATE TABLE billing_profiles (
    organization_id    BIGINT        NOT NULL PRIMARY KEY,
    issuing_entity_id  BIGINT        NOT NULL,
    legal_name         VARCHAR(200)  NOT NULL,
    address            VARCHAR(500)  NULL,
    city               VARCHAR(100)  NULL,
    postal_code        VARCHAR(20)   NULL,
    country            CHAR(2)       NOT NULL,
    state_code         VARCHAR(2)    NULL,                       -- India: place of supply
    gstin              VARCHAR(15)   NULL,
    trn                VARCHAR(15)   NULL,
    email              VARCHAR(150)  NULL,
    updated_at         DATETIME(6)   NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    CONSTRAINT fk_billing_profile_org FOREIGN KEY (organization_id) REFERENCES organizations (id),
    CONSTRAINT fk_billing_profile_entity FOREIGN KEY (issuing_entity_id) REFERENCES issuing_entities (id)
) ENGINE=InnoDB;

-- Every existing organization gets a profile from its sign-up data (module 20); without it, India (owner 2026-12-03).
INSERT INTO billing_profiles (organization_id, issuing_entity_id, legal_name, country, state_code, gstin)
SELECT o.id,
       (SELECT e.id FROM issuing_entities e WHERE e.code = IF(COALESCE(b.country, 'IN') = 'IN', 'IN-MAIN', 'AE-MAIN')),
       LEFT(o.name, 200), COALESCE(b.country, 'IN'), b.state_code, b.gstin
FROM organizations o LEFT JOIN organization_billing_basics b ON b.organization_id = o.id;
