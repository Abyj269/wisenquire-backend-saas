-- Module 20 P2 (Step 6.9a) item 3: the platform's own decisions on email domains, on top of the bundled disposable-domain
-- list (signup/disposable-domains.txt). blocked = 1 adds a domain to the block list; blocked = 0 allows a domain the
-- bundled list would block. Additive only.
CREATE TABLE disposable_email_domains (
    domain      VARCHAR(150)  NOT NULL PRIMARY KEY,
    blocked     BIT(1)        NOT NULL,
    note        VARCHAR(255)  NULL,
    created_at  DATETIME(6)   NOT NULL DEFAULT CURRENT_TIMESTAMP(6)
) ENGINE=InnoDB;
