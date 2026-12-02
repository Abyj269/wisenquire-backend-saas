-- Module 11 P2 (Step 7.3b): one data key (DEK) per organization and key version, stored only wrapped (AES-256-GCM)
-- by the master key (KEK) named in kek_ref. The current key of an org is its highest key_version; older versions stay
-- for reading until the re-encrypt job has moved every value off them (then retired_at is set). Never exported.
CREATE TABLE tenant_data_keys (
    id BIGINT NOT NULL AUTO_INCREMENT,
    organization_id BIGINT NOT NULL,
    key_version INT NOT NULL,
    wrapped_dek VARCHAR(255) NOT NULL,
    kek_ref VARCHAR(64) NOT NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    retired_at DATETIME(6) NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uq_tenant_data_keys_org_version (organization_id, key_version),
    KEY idx_tenant_data_keys_kek_ref (kek_ref),
    CONSTRAINT fk_tenant_data_keys_org FOREIGN KEY (organization_id) REFERENCES organizations (id)
);
