package com.leads.platform;

import java.util.Arrays;
import java.util.EnumSet;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Module 21: what a platform user may do (code-owned; stored comma-separated in {@code platform_users.roles}).
 * <ul>
 *   <li>PLATFORM_ADMIN: everything, including impersonation sessions that may make changes.</li>
 *   <li>SUPPORT: tenant metadata and read-only impersonation (with a reason).</li>
 *   <li>FINANCE: billing only (module 22).</li>
 * </ul>
 */
public enum PlatformRole {
    PLATFORM_ADMIN, SUPPORT, FINANCE;

    /** Spring authority, e.g. {@code PLATFORM_SUPPORT}. Distinct from every tenant authority. */
    public String authority() { return "PLATFORM_" + (this == PLATFORM_ADMIN ? "ADMIN" : name()); }

    /** Unknown names are ignored (a typo can never grant anything). */
    public static Set<PlatformRole> parse(String csv) {
        if (csv == null || csv.isBlank()) return EnumSet.noneOf(PlatformRole.class);
        Set<String> names = Arrays.stream(csv.split(",")).map(s -> s.trim().toUpperCase(Locale.ROOT)).collect(Collectors.toSet());
        EnumSet<PlatformRole> out = EnumSet.noneOf(PlatformRole.class);
        for (PlatformRole r : values()) if (names.contains(r.name())) out.add(r);
        return out;
    }

    public static String csv(Set<PlatformRole> roles) {
        return roles.stream().sorted().map(Enum::name).collect(Collectors.joining(","));
    }
}
