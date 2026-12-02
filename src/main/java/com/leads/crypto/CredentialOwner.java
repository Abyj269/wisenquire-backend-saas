package com.leads.crypto;

/**
 * Module 11 P2: an entity with encrypted credential columns. {@link TenantCredentialEvents} reads the owning company
 * just before the entity is inserted or updated, so the converters can encrypt with that organization's data key.
 * Not a getter on purpose (Jackson ignores it).
 */
public interface CredentialOwner {
    Long credentialCompanyId();
}
