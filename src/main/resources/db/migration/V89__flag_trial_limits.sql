-- Module 20 P2 (Step 6.9a): the confirmed trial limits (3 users, 1 WhatsApp number, 50 business-initiated messages a
-- day, no broadcast until the business is verified) for TRIAL organizations that have this flag on. Default OFF =
-- today's behaviour; sign-up provisioning switches it on for each new tenant (org override). Module 22 replaces the
-- defaults with real plan data.
INSERT INTO feature_flags (flag_key, enabled_default, description, owner, expires_at) VALUES
('entitlements.trial_limits', 0, 'Module 20: trial limits (3 users, 1 WhatsApp number, 50 business-initiated messages a day, no broadcast until verified) for TRIAL orgs. On per org for self-signups.', 'module-20', '2028-06-30');
