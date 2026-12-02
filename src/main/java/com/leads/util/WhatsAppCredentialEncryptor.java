package com.leads.util;

import jakarta.persistence.AttributeConverter;
import jakarta.persistence.Converter;

/** Version marker allows a controlled migration of existing plaintext rows. */
@Converter
public class WhatsAppCredentialEncryptor implements AttributeConverter<String, String> {
    public static final String PREFIX = "wa:v1:";
    private final AdCredentialEncryptor encryption = new AdCredentialEncryptor();

    /** Module 11 P2: v2 (the org's own data key) while crypto.tenant_keys is on for the owning org; otherwise v1 as before. */
    @Override public String convertToDatabaseColumn(String value) {
        if (value == null) return null;
        Long org = com.leads.crypto.TenantSecrets.writingFor();
        return org != null ? com.leads.crypto.TenantSecrets.seal(org, value) : PREFIX + encryption.convertToDatabaseColumn(value);
    }

    @Override public String convertToEntityAttribute(String stored) {
        if (stored == null) return null;
        if (com.leads.crypto.TenantSecrets.isV2(stored)) return com.leads.crypto.TenantSecrets.open(stored);
        return stored.startsWith(PREFIX) ? encryption.convertToEntityAttribute(stored.substring(PREFIX.length())) : stored;
    }
}
