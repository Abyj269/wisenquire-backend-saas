package com.leads.util;

import com.leads.crypto.TenantSecrets;
import jakarta.persistence.AttributeConverter;
import jakarta.persistence.Converter;

/**
 * Module 11 P2: the Ads credential columns. Reads v2 (the org's own data key) and v1 ({@link AdCredentialEncryptor},
 * the shared key). Writes v2 while {@code crypto.tenant_keys} is on for the owning org, otherwise v1 as before.
 * {@link AdCredentialEncryptor} itself stays shared-key only (the platform login secret uses it too).
 */
@Converter
public class AdTenantCredentialEncryptor implements AttributeConverter<String, String> {

    private final AdCredentialEncryptor v1 = new AdCredentialEncryptor();

    @Override
    public String convertToDatabaseColumn(String value) {
        if (value == null) return null;
        Long org = TenantSecrets.writingFor();
        return org != null ? TenantSecrets.seal(org, value) : v1.convertToDatabaseColumn(value);
    }

    @Override
    public String convertToEntityAttribute(String stored) {
        if (stored == null) return null;
        return TenantSecrets.isV2(stored) ? TenantSecrets.open(stored) : v1.convertToEntityAttribute(stored);
    }
}
