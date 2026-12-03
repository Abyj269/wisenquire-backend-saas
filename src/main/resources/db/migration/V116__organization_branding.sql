-- Module 24 P4 (Step 8.2): per-tenant display branding, shown before login on /t/{slug}/login and in the app while flag
-- branding.runtime is on for the organization (V52, default OFF). NULL = the default brand. Colours #rrggbb; the login
-- message is plain text.
ALTER TABLE organizations
    ADD COLUMN display_name  VARCHAR(100) NULL,
    ADD COLUMN primary_color VARCHAR(7)   NULL,
    ADD COLUMN accent_color  VARCHAR(7)   NULL,
    ADD COLUMN login_message VARCHAR(300) NULL;
