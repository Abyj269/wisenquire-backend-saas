-- Module 16 P3 (Step 7.7): why a broadcast FAILED, when it was refused before sending (plan limit after a downgrade,
-- the plan lacks broadcasts, the tenant's monthly WhatsApp limit, the trial cap). D12 code + a short message; shown
-- in the broadcast list. NULL for every other broadcast.
ALTER TABLE broadcasts
    ADD COLUMN failure_code VARCHAR(40) NULL,
    ADD COLUMN failure_message VARCHAR(255) NULL;
