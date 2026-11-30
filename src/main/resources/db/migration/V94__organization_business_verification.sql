-- Module 21 P2 (Step 6.7) item 4: the manual business-verification toggle (platform admin, audited). Module 20 uses it
-- for trials ("no broadcast until verified or paid"); nothing reads it yet. NULL = not verified. Additive only.
ALTER TABLE organizations
    ADD COLUMN business_verified_at   DATETIME(6)  NULL,
    ADD COLUMN business_verified_by   BIGINT       NULL,
    ADD COLUMN business_verification_note VARCHAR(500) NULL;
