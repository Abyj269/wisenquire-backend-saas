-- Module 20 P2 (Step 6.9a) item 2: versioned Terms / Privacy / DPA and who accepted which version. Additive only.
-- Owner decision 2026-11-30: start with clearly marked DRAFT placeholder texts (version draft-1) until the lawyer's
-- texts are loaded (runbook signup-onboarding.md). requires_reacceptance = 0, so nobody is asked to accept anything
-- until a real version that requires it is published; signup.public stays OFF in production meanwhile.
CREATE TABLE legal_documents (
    id                    BIGINT        NOT NULL AUTO_INCREMENT PRIMARY KEY,
    type                  ENUM('TERMS','PRIVACY','DPA') NOT NULL,
    version               VARCHAR(40)   NOT NULL,
    url                   VARCHAR(500)  NULL,
    content_markdown      MEDIUMTEXT    NULL,
    content_hash          CHAR(64)      NOT NULL,
    published_at          DATETIME(6)   NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    requires_reacceptance BIT(1)        NOT NULL DEFAULT b'0',
    UNIQUE KEY uk_legal_type_version (type, version),
    KEY idx_legal_type_published (type, published_at)
) ENGINE=InnoDB;

CREATE TABLE legal_acceptances (
    id               BIGINT        NOT NULL AUTO_INCREMENT PRIMARY KEY,
    user_id          BIGINT        NOT NULL,
    organization_id  BIGINT        NULL,
    document_id      BIGINT        NOT NULL,
    accepted_at      DATETIME(6)   NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    ip               VARCHAR(64)   NULL,
    user_agent       VARCHAR(255)  NULL,
    UNIQUE KEY uk_legal_acceptance (user_id, document_id),
    KEY idx_legal_acceptance_org (organization_id),
    CONSTRAINT fk_legal_acceptance_user FOREIGN KEY (user_id) REFERENCES users (id),
    CONSTRAINT fk_legal_acceptance_org FOREIGN KEY (organization_id) REFERENCES organizations (id),
    CONSTRAINT fk_legal_acceptance_doc FOREIGN KEY (document_id) REFERENCES legal_documents (id)
) ENGINE=InnoDB;

INSERT INTO legal_documents (type, version, content_markdown, content_hash) VALUES
('TERMS', 'draft-1', '# Terms of Service (DRAFT)\n\n**This is a placeholder, not the final text.** The final Terms of Service will be published here before public sign-up opens.',
 SHA2('# Terms of Service (DRAFT)\n\n**This is a placeholder, not the final text.** The final Terms of Service will be published here before public sign-up opens.', 256)),
('PRIVACY', 'draft-1', '# Privacy Policy (DRAFT)\n\n**This is a placeholder, not the final text.** The final Privacy Policy will be published here before public sign-up opens.',
 SHA2('# Privacy Policy (DRAFT)\n\n**This is a placeholder, not the final text.** The final Privacy Policy will be published here before public sign-up opens.', 256)),
('DPA', 'draft-1', '# Data Processing Agreement (DRAFT)\n\n**This is a placeholder, not the final text.** The final Data Processing Agreement will be published here before public sign-up opens.',
 SHA2('# Data Processing Agreement (DRAFT)\n\n**This is a placeholder, not the final text.** The final Data Processing Agreement will be published here before public sign-up opens.', 256));
