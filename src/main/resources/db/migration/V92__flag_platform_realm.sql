-- Module 21 P2 (Step 6.6): the platform realm switch, platform-wide (the global default; no per-org meaning).
-- Default OFF = today's behaviour: /platform/** answers 404 and impersonation tokens are refused. Step 6.7 also puts
-- the removal of the tenant-realm super-admin bypass behind this flag.
INSERT INTO feature_flags (flag_key, enabled_default, description, owner, expires_at) VALUES
('platform.realm', 0, 'Module 21: platform realm (/platform/** login with TOTP, impersonation). Off: /platform/** is 404, as before.', 'module-21', '2027-12-31');
