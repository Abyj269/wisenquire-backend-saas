-- Module 22 P3 section 3.7 (Step 7.2 part B): the monthly invoice job and dunning.
-- subscriptions: the billing cycle and the next date (issuing entity's timezone) an invoice is due to be made.
-- invoices: the subscription period an invoice covers; unique, so a period is never invoiced twice (the job may run twice).
-- billing_reminders: each reminder step (D-3, D0, D+3, D+7) and the overdue step (OVERDUE: PAST_DUE) happens once per invoice.
ALTER TABLE subscriptions
    ADD COLUMN billing_cycle   VARCHAR(10) NOT NULL DEFAULT 'MONTHLY',
    ADD COLUMN next_invoice_on DATE        NULL;

ALTER TABLE invoices
    ADD COLUMN subscription_id      BIGINT NULL,
    ADD COLUMN billing_period_start DATE   NULL,
    ADD COLUMN billing_period_end   DATE   NULL,
    ADD UNIQUE KEY uk_invoice_subscription_period (subscription_id, billing_period_start);

CREATE TABLE billing_reminders (
    id          BIGINT AUTO_INCREMENT PRIMARY KEY,
    invoice_id  BIGINT       NOT NULL,
    step        VARCHAR(10)  NOT NULL,                -- D-3 | D0 | D+3 | D+7 | OVERDUE
    sent_at     DATETIME(6)  NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    recipients  INT          NOT NULL DEFAULT 0,
    UNIQUE KEY uk_billing_reminder (invoice_id, step),
    CONSTRAINT fk_billing_reminder_invoice FOREIGN KEY (invoice_id) REFERENCES invoices (id)
) ENGINE=InnoDB;

INSERT INTO feature_flags (flag_key, enabled_default, description, owner, expires_at) VALUES
('billing.dunning', 0, 'Module 22 P3: unpaid invoices and failed payments move the organization to PAST_DUE. Off: reminders only, no status change.', 'module-22', '2028-06-30');
