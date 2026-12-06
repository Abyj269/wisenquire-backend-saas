package com.leads.config;

import com.leads.model.entity.Role;
import com.leads.model.entity.User;
import com.leads.model.enums.RoleLevel;
import com.leads.repository.RoleRepository;
import com.leads.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.CommandLineRunner;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

// Seeds only the platform's first login — a Super Admin, with no
// Organization/Company/Branch of their own (organization=null, matching the
// "org-less, god-mode" Super Admin design already used throughout the RBAC
// model). Everything else — the first Organization, its Companies, and
// Branches — is created afterward through the running app: log in as this
// Super Admin and use Settings > Tenant Admin to create them, which exercises
// the same POST /tenant/organizations|companies|branches endpoints a real
// customer onboarding would use, rather than being pre-seeded as demo data.
//
// Deliberately runs in every profile, including prod — unlike the old demo
// seed this replaced, it creates no organization/company/leads/WhatsApp data,
// only the one account needed to log in at all, and is idempotent (skips
// once any user exists) so it's a no-op after the very first boot.
@Component
@RequiredArgsConstructor
@Slf4j
public class DataInitializer implements CommandLineRunner {

    private final RoleRepository roleRepo;
    private final UserRepository userRepo;
    private final PasswordEncoder passwordEncoder;
    private final com.leads.flags.FeatureFlags flags;
    private final org.springframework.jdbc.core.JdbcTemplate jdbc;

    @Value("${app.security.super-admin.email:}")
    private String superAdminEmail;

    @Value("${app.security.super-admin.password:}")
    private String superAdminPassword;

    @Override
    @Transactional
    public void run(String... args) {
        // Safety (2026-12-06): no built-in account any more. Without SUPER_ADMIN_EMAIL / SUPER_ADMIN_PASSWORD (prod
        // env, or the windows-dev defaults) nothing is seeded; an empty database then has no first login.
        if (superAdminEmail == null || superAdminEmail.isBlank() || superAdminPassword == null || superAdminPassword.isBlank()) {
            log.warn("No first-login account configured (app.security.super-admin.email / password are empty): seeding skipped.");
            return;
        }
        // Module 21 (Step 6.7): with platform.realm ON the first login is a PLATFORM admin (platform_users; MFA is set
        // up at its first platform login), never a tenant-realm super-admin.
        if (flags.isOn(com.leads.flags.FeatureFlag.PLATFORM_REALM, null)) {
            Integer platformUsers = jdbc.queryForObject("SELECT COUNT(*) FROM platform_users", Integer.class);
            if (platformUsers != null && platformUsers == 0) {
                jdbc.update("INSERT INTO platform_users (email, password_hash, full_name, roles) VALUES (?, ?, 'Platform Administrator', 'PLATFORM_ADMIN')",
                        superAdminEmail, passwordEncoder.encode(superAdminPassword));
                log.info("Seeded the first platform admin ({}). Sign in at the platform console and set up MFA.", superAdminEmail);
            }
            return;
        }
        if (userRepo.count() > 0) {
            log.info("Database already has users. Skipping Super Admin seeding.");
            return;
        }

        log.info("Seeding the platform's first login: Super Admin ({})...", superAdminEmail);

        Role superAdminRole = roleRepo.save(Role.builder()
                .organization(null)
                .roleName("Super Technical Administrator")
                .roleLevel(RoleLevel.SUPER_ADMIN)
                .description("System owner god mode with global control")
                .isSystemRole(true)
                .build());

        userRepo.save(User.builder()
                .organization(null)
                .role(superAdminRole)
                .email(superAdminEmail)
                .password(passwordEncoder.encode(superAdminPassword))
                .firstName("Super")
                .lastName("Administrator")
                .isSuperAdmin(true)
                .isActive(true)
                // Logs in from anywhere via the email OTP challenge rather than
                // a branch IP allowlist (which wouldn't apply to a platform-wide
                // role with no branch of its own anyway).
                .isTrustedUser(true)
                .build());

        log.info("Super Admin seeded. Log in as '{}' and use Settings > Tenant Admin to create your first Organization, Company, and Branch.", superAdminEmail);
    }
}
