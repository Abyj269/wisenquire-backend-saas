-- Module 11 P2 (Step 7.3b), one migration (V78-V79 stay free for 11 P3 and module 12; 00-INDEX block V75-V79).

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

-- Module 11 P2 (Step 7.3b): per-organization data keys for the WhatsApp, AI and Ads credentials. Turned on per org.
-- Default OFF = credentials are written with the shared key (v1 formats), as before. v2 values stay readable either way.
INSERT INTO feature_flags (flag_key, enabled_default, description, owner, expires_at) VALUES
('crypto.tenant_keys', 0, 'Module 11: credentials encrypted with the organization''s own data key (v2). Off: shared key (v1), as before; the re-encrypt job moves values to match.', 'module-11', '2028-06-30');

-- Module 11 P2 (Step 7.3b): the v2 credential format ("v2:{org}:{version}:{iv}:{ciphertext}") is a little longer than
-- v1. Widen the four encrypted Ads columns (expand only: existing values are unchanged).
ALTER TABLE ad_account_connections
    MODIFY access_token VARCHAR(1024) NULL,
    MODIFY google_developer_token VARCHAR(1024) NULL,
    MODIFY google_client_secret VARCHAR(1024) NULL,
    MODIFY google_refresh_token VARCHAR(1024) NULL;
