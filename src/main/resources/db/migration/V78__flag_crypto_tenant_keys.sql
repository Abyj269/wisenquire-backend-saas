-- Module 11 P2 (Step 7.3b): per-organization data keys for the WhatsApp, AI and Ads credentials. Turned on per org.
-- Default OFF = credentials are written with the shared key (v1 formats), as before. v2 values stay readable either way.
INSERT INTO feature_flags (flag_key, enabled_default, description, owner, expires_at) VALUES
('crypto.tenant_keys', 0, 'Module 11: credentials encrypted with the organization''s own data key (v2). Off: shared key (v1), as before; the re-encrypt job moves values to match.', 'module-11', '2028-06-30');
