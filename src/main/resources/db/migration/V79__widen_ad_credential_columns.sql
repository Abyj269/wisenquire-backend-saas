-- Module 11 P2 (Step 7.3b): the v2 credential format ("v2:{org}:{version}:{iv}:{ciphertext}") is a little longer than
-- v1. Widen the four encrypted Ads columns (expand only: existing values are unchanged).
ALTER TABLE ad_account_connections
    MODIFY access_token VARCHAR(1024) NULL,
    MODIFY google_developer_token VARCHAR(1024) NULL,
    MODIFY google_client_secret VARCHAR(1024) NULL,
    MODIFY google_refresh_token VARCHAR(1024) NULL;
