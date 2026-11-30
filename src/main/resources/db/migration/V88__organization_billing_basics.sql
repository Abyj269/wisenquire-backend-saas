-- Module 20 P2 (Step 6.9a), v3.1: billing basics captured at sign-up (country, Indian state, optional GSTIN), for the
-- billing profile of module 22, which takes them over. They can be completed later, before the first paid invoice.
-- Additive only.
CREATE TABLE organization_billing_basics (
    organization_id  BIGINT       NOT NULL PRIMARY KEY,
    country          CHAR(2)      NOT NULL,
    state_code       VARCHAR(10)  NULL,
    gstin            VARCHAR(15)  NULL,
    updated_at       DATETIME(6)  NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    CONSTRAINT fk_billing_basics_org FOREIGN KEY (organization_id) REFERENCES organizations (id)
) ENGINE=InnoDB;
