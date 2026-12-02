package com.leads.crypto;

import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.Set;

/**
 * Module 11 P2, start-up checks for the credential keys:
 * <ul>
 *   <li>{@code ADS_CREDENTIALS_ENCRYPTION_KEY} (the shared v1 key): the built-in development key is only accepted in
 *       the development profiles ({@code windows-dev}, the default, and {@code it}); any other profile refuses to start
 *       without a real key. In the development profiles a missing key is logged as an error.</li>
 *   <li>{@code TENANT_DATA_KEK}: required as soon as {@code crypto.tenant_keys} is on anywhere (default or one org);
 *       otherwise a warning.</li>
 * </ul>
 */
@Component
@Slf4j
public class CredentialKeyGuard implements ApplicationRunner {

    static final Set<String> DEV_PROFILES = Set.of("windows-dev", "it");

    private final Environment env;
    private final JdbcTemplate jdbc;
    private final TenantKeyRing ring;

    public CredentialKeyGuard(Environment env, JdbcTemplate jdbc, TenantKeyRing ring) {
        this.env = env;
        this.jdbc = jdbc;
        this.ring = ring;
    }

    @Override
    public void run(ApplicationArguments args) {
        checkSharedKey(System.getenv("ADS_CREDENTIALS_ENCRYPTION_KEY"), env.getActiveProfiles());
        if (!ring.configured()) {
            Integer on = jdbc.queryForObject("SELECT (SELECT COUNT(*) FROM feature_flags WHERE flag_key = 'crypto.tenant_keys' AND enabled_default = 1)"
                    + " + (SELECT COUNT(*) FROM feature_flag_overrides WHERE flag_key = 'crypto.tenant_keys' AND enabled = 1)", Integer.class);
            if (on != null && on > 0) {
                throw new IllegalStateException("crypto.tenant_keys is on, but TENANT_DATA_KEK is not set: per-tenant credentials could not be read. "
                        + "Set TENANT_DATA_KEK (see docs/runbooks/tenant-data-keys.md).");
            }
            log.warn("TENANT_DATA_KEK is not set: per-tenant credential keys (crypto.tenant_keys) cannot be turned on until it is.");
        }
    }

    static void checkSharedKey(String key, String[] activeProfiles) {
        if (key != null && !key.isBlank()) return;
        boolean dev = activeProfiles.length > 0 && Arrays.stream(activeProfiles).allMatch(DEV_PROFILES::contains);
        if (!dev) {
            throw new IllegalStateException("ADS_CREDENTIALS_ENCRYPTION_KEY is not set. The built-in development key is only allowed in the "
                    + DEV_PROFILES + " profiles; active profiles: " + Arrays.toString(activeProfiles) + ".");
        }
        log.error("ADS_CREDENTIALS_ENCRYPTION_KEY is not set: credentials are encrypted with the built-in DEVELOPMENT key. "
                + "Never run a real deployment like this (see docs/runbooks/tenant-data-keys.md).");
    }
}
