-- Module 03 P4 (Step 8.1): logos in object storage instead of base64 LONGTEXT (expand step).
-- logo_key: the object key (org/{orgId}/branding/{kind}-{id}-{hash}.{png|jpg}); logo_hash: the first 16 hex characters
-- of the image's SHA-256 (cache buster in the served URL). logo_url keeps the data URI during the expand step (dual write,
-- so turning flag tenant.logo_storage off restores the old behaviour); it is dropped by a later contract step.
ALTER TABLE organizations ADD COLUMN logo_key VARCHAR(255) NULL, ADD COLUMN logo_hash VARCHAR(16) NULL;
ALTER TABLE companies     ADD COLUMN logo_key VARCHAR(255) NULL, ADD COLUMN logo_hash VARCHAR(16) NULL;
ALTER TABLE branches      ADD COLUMN logo_key VARCHAR(255) NULL, ADD COLUMN logo_hash VARCHAR(16) NULL;

INSERT INTO feature_flags (flag_key, enabled_default, description, owner, expires_at) VALUES
('tenant.logo_storage', 0, 'Module 03 P4: logos uploaded to object storage and served by URL; existing base64 logos copied by the tenant-logo-migration job. Off: base64 logos as before.', 'module-03', '2027-12-31');
