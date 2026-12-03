-- Module 22 P3 section 3.3 (Step 7.2): data-driven tax rules for India GST and UAE VAT. Every row is DRAFT (draft = 1)
-- until the CA / UAE accountant signs it off (Q7): the GST rate (18%), the export rules with and without an LUT and the
-- UAE international treatment are assumptions. A rule applies from valid_from (a date in the issuing entity's timezone)
-- until valid_to; a change is a new row, so issued invoices keep the rule they were issued with (snapshotted per line).
CREATE TABLE tax_rules (
    id                BIGINT AUTO_INCREMENT PRIMARY KEY,
    entity_country    CHAR(2)       NOT NULL,             -- IN | AE
    customer_country  VARCHAR(5)    NOT NULL,             -- IN | AE | OTHER
    supply_type       VARCHAR(20)   NOT NULL,             -- INTRA_STATE | INTER_STATE | EXPORT | DOMESTIC | INTERNATIONAL
    customer_kind     VARCHAR(5)    NOT NULL DEFAULT 'ANY', -- B2B | B2C | ANY
    requires_lut      TINYINT(1)    NOT NULL DEFAULT 0,   -- applies only with a valid LUT on the issue date
    components_json   VARCHAR(500)  NOT NULL,             -- [{"name":"CGST","rate":9}, ...]; [] = zero-rated
    reverse_charge    TINYINT(1)    NOT NULL DEFAULT 0,
    invoice_note      VARCHAR(255)  NULL,
    valid_from        DATE          NOT NULL,
    valid_to          DATE          NULL,
    draft             TINYINT(1)    NOT NULL DEFAULT 1,
    created_by        BIGINT        NULL,
    created_at        DATETIME(6)   NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    KEY idx_tax_rules_pick (entity_country, customer_country, supply_type, valid_from)
) ENGINE=InnoDB;

INSERT INTO tax_rules (entity_country, customer_country, supply_type, customer_kind, requires_lut, components_json, reverse_charge, invoice_note, valid_from) VALUES
('IN', 'IN',    'INTRA_STATE',   'ANY', 0, '[{"name":"CGST","rate":9},{"name":"SGST","rate":9}]', 0, NULL, '2017-07-01'),
('IN', 'IN',    'INTER_STATE',   'ANY', 0, '[{"name":"IGST","rate":18}]', 0, NULL, '2017-07-01'),
('IN', 'OTHER', 'EXPORT',        'ANY', 1, '[]', 0, 'Supply meant for export under LUT without payment of IGST', '2017-07-01'),
('IN', 'OTHER', 'EXPORT',        'ANY', 0, '[{"name":"IGST","rate":18}]', 0, NULL, '2017-07-01'),
('AE', 'AE',    'DOMESTIC',      'ANY', 0, '[{"name":"VAT","rate":5}]', 0, NULL, '2018-01-01'),
('AE', 'OTHER', 'INTERNATIONAL', 'B2B', 0, '[]', 0, 'Zero-rated supply of services to a non-resident business (to be confirmed by the accountant)', '2018-01-01'),
('AE', 'OTHER', 'INTERNATIONAL', 'B2C', 0, '[{"name":"VAT","rate":5}]', 0, NULL, '2018-01-01');
