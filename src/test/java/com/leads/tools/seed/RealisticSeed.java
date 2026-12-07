package com.leads.tools.seed;

import com.leads.LeadsSystemApplication;
import com.leads.billing.BillingService;
import com.leads.billing.payment.PaymentService;
import com.leads.model.entity.*;
import com.leads.model.enums.RoleLevel;
import com.leads.model.enums.StageType;
import com.leads.platform.PlatformRole;
import com.leads.platform.PlatformTokens;
import com.leads.service.LeadSettingsService;
import com.leads.tools.seed.RealisticCatalog.*;
import com.leads.util.PhoneNumberUtil;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.orm.jpa.SharedEntityManagerCreator;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Realistic review data for the LOCAL XAMPP database {@code wisenquire_saas_database} (deploy/local/seed-local.sh,
 * deploy/local/RUNBOOK-local-xampp.md): 20 fictional businesses (see {@link RealisticCatalog}) with about 59.5k leads
 * and 238k WhatsApp messages, their history, and the platform side (platform users, subscriptions, invoices,
 * lifecycle states, impersonation history, announcements).
 * <p>
 * Everything is realistic except phone numbers, which are deliberately fake ({@link #fakePhone}); customer emails use
 * example.com, staff emails *.test, and every WhatsApp connection has fake credentials, so nothing can reach a person.
 * <p>
 * TEST SCOPE: never part of the WAR or the container JAR. Guards: SEED_TARGET=local, the exact database
 * {@code 127.0.0.1:3306/wisenquire_saas_database}, an empty organizations table, Asia/Dubai JVM timezone.
 * The schema is created by the app's own Flyway migrations when the context starts.
 */
public final class RealisticSeed {

    static final String DB = "wisenquire_saas_database";
    private static final ZoneId SERVER_ZONE = ZoneId.of("Asia/Dubai"); // storage clock: LocalDateTime columns are Dubai wall-clock
    private static final int BATCH = 2000;
    private static final String[] MODULES = {"LEADS", "CUSTOMERS", "QUOTATIONS", "DELIVERIES", "REPORTS_ANALYTICS",
            "WHATSAPP_LIVE_CHAT", "WHATSAPP_TEMPLATES", "WHATSAPP_AUTOMATIONS", "BROADCASTS", "LEAD_SETTINGS",
            "PRODUCT_CATALOG", "AI_ASSISTANT", "AI_SETTINGS", "COMPANY_BRANCH_SETTINGS", "USER_MANAGEMENT",
            "ROLE_PERMISSION_MANAGEMENT"};
    private static final Set<String> AGENT_MODULES = Set.of("LEADS", "CUSTOMERS", "QUOTATIONS", "DELIVERIES", "WHATSAPP_LIVE_CHAT", "AI_ASSISTANT");
    /** Flags switched on platform-wide in this review database (the code defaults stay off). */
    static final String[] GLOBAL_FLAGS = {"platform.realm", "billing.invoicing", "wa.cost_display", "branding.runtime", "entitlements.trial_limits"};
    private static final String MARK = "local-seed";

    // ---- runtime references
    record StatusRef(long id, String name, StageType stage) { }
    record SourceRef(long id, String name, int weight, boolean ads) { }
    record ProductRef(long id, String name, BigDecimal price, BigDecimal tax) { }
    record Staff(long id, String first, String last) { String full() { return first + " " + last; } }
    record BranchRef(long id, BranchSpec spec, String pnid, boolean wa, Staff mgr, List<Staff> agents, int index) { }
    record CompanyRef(long id, CompanySpec spec, Region region, String currency, List<BranchRef> branches, Map<StageType, StatusRef> stages,
                      List<SourceRef> sources, List<Long> lostReasons, List<String> lostReasonText, List<ProductRef> products,
                      List<Long> deliveryFailures, Staff manager, String bizName) { }

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final EntityManager em;
    private final LeadSettingsService leadSettings;
    private final BillingService billing;
    private final PaymentService payments;
    private final String passwordHash;
    private final LocalDateTime now = LocalDateTime.now(SERVER_ZONE).withNano(0);
    private final List<String> personas = new ArrayList<>();
    private final List<String> logins = new ArrayList<>();
    private final Map<String, Integer> phoneCounters = new HashMap<>();
    private final Map<String, long[]> rateCard = new HashMap<>(); // market|category -> {id, micro-USD}
    private final Map<String, Long> platformUsers = new LinkedHashMap<>();
    private final Set<String> emails = new HashSet<>();
    private final Set<String> codes = new HashSet<>();
    private final Random wamidRnd = new Random(7);
    private long ownerOfLast;
    /** Invoices are issued at the end, all tenants together in date order, so the numbers run chronologically like real ones. */
    record InvoiceJob(long org, String tenant, Long sub, LocalDate issue, LocalDate periodStart, LocalDate periodEnd, List<BillingService.LineRequest> lines,
                      String currency, LocalDate paidOn, String reference, String note, String creditReason) { }
    private final List<InvoiceJob> invoiceJobs = new ArrayList<>();
    /** Organization and subscription states, applied after billing (a payment may change them). */
    private final List<Runnable> finalStates = new ArrayList<>();

    private RealisticSeed(ConfigurableApplicationContext ctx, String userPassword) {
        this.jdbc = ctx.getBean(JdbcTemplate.class);
        this.tx = new TransactionTemplate(ctx.getBean(PlatformTransactionManager.class));
        this.em = SharedEntityManagerCreator.createSharedEntityManager(ctx.getBean(EntityManagerFactory.class));
        this.leadSettings = ctx.getBean(LeadSettingsService.class);
        this.billing = ctx.getBean(BillingService.class);
        this.payments = ctx.getBean(PaymentService.class);
        this.passwordHash = ctx.getBean(PasswordEncoder.class).encode(userPassword);
    }

    public static void main(String[] args) throws Exception {
        Map<String, String> env = System.getenv();
        guard(env);
        long started = System.currentTimeMillis();
        int exit = 0;
        String[] cli = springProperties(env).entrySet().stream().map(e -> "--" + e.getKey() + "=" + e.getValue()).toArray(String[]::new);
        try (ConfigurableApplicationContext ctx = new SpringApplicationBuilder(LeadsSystemApplication.class).web(WebApplicationType.SERVLET).run(cli)) {
            RealisticSeed seed = new RealisticSeed(ctx, env.get("SEED_USER_PASSWORD"));
            seed.verifyTarget(ctx);
            Long orgs = seed.jdbc.queryForObject("SELECT COUNT(*) FROM organizations", Long.class);
            if (orgs != null && orgs > 0) throw new IllegalStateException("organizations is not empty (" + orgs + " rows). Seed only a fresh database (seed-local.sh --reset).");
            seed.platformBase();
            for (TenantSpec t : RealisticCatalog.TENANTS) seed.tenant(t);
            seed.issueInvoices();
            seed.finalStates.forEach(Runnable::run);
            seed.platformHistory();
            seed.writeFiles(Path.of(arg(args, "--out", "deploy/local")));
            new RealisticExtras(ctx).runAll();
            System.out.printf("Seed done: %d tenants, %s in %ds%n", RealisticCatalog.TENANTS.size(), seed.counts(), (System.currentTimeMillis() - started) / 1000);
        } catch (RuntimeException e) {
            System.err.println("SEED FAILED: " + e.getMessage());
            e.printStackTrace();
            exit = 1;
        }
        System.exit(exit);
    }

    // =========================================================================================== guards and context

    static void guard(Map<String, String> env) {
        if (!"local".equals(env.get("SEED_TARGET"))) throw new IllegalStateException("Set SEED_TARGET=local (refusing to seed anything else).");
        if (!DB.equals(env.get("DB_NAME"))) throw new IllegalStateException("DB_NAME must be exactly " + DB + ", got '" + env.get("DB_NAME") + "'.");
        String host = env.getOrDefault("DB_HOST", "127.0.0.1");
        if (!host.equals("127.0.0.1") && !host.equals("localhost")) throw new IllegalStateException("DB_HOST must be this PC (127.0.0.1), got " + host);
        if (!"3306".equals(env.getOrDefault("DB_PORT", "3306"))) throw new IllegalStateException("DB_PORT must be 3306 (XAMPP).");
        if (isBlank(env.get("ADS_CREDENTIALS_ENCRYPTION_KEY"))) throw new IllegalStateException("ADS_CREDENTIALS_ENCRYPTION_KEY must be set (deploy/local/.env.local).");
        if (isBlank(env.get("SEED_USER_PASSWORD")) || env.get("SEED_USER_PASSWORD").length() < 12) throw new IllegalStateException("Set SEED_USER_PASSWORD (12+ chars).");
        if (!"Asia/Dubai".equals(TimeZone.getDefault().getID())) throw new IllegalStateException("Run with -Duser.timezone=Asia/Dubai, got " + TimeZone.getDefault().getID());
    }

    static Map<String, Object> springProperties(Map<String, String> env) {
        String url = "jdbc:mysql://127.0.0.1:3306/" + DB + "?useSSL=false&allowPublicKeyRetrieval=true&characterEncoding=UTF-8&useUnicode=true"
                + "&rewriteBatchedStatements=true";
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("spring.profiles.active", "local-seed");
        p.put("spring.main.banner-mode", "off");
        p.put("server.port", "0");
        p.put("server.address", "127.0.0.1");
        p.put("management.server.port", "-1");
        p.put("spring.datasource.url", url);
        p.put("spring.datasource.username", env.getOrDefault("DB_USERNAME", "root"));
        p.put("spring.datasource.password", env.getOrDefault("DB_PASSWORD", ""));
        p.put("spring.datasource.driver-class-name", "com.mysql.cj.jdbc.Driver");
        // The storage clock (Asia/Dubai, +04:00) for the session and the driver, like the staging and live servers.
        p.put("spring.datasource.hikari.data-source-properties.connectionTimeZone", "+04:00");
        p.put("spring.datasource.hikari.data-source-properties.forceConnectionTimeZoneToSession", "true");
        p.put("spring.jpa.database-platform", "org.hibernate.dialect.MariaDBDialect");
        p.put("spring.jpa.hibernate.ddl-auto", "validate");
        // The app's own migrations build the schema (V1..latest) on the empty database.
        p.put("spring.flyway.enabled", "true");
        p.put("spring.flyway.out-of-order", "true");
        p.put("app.security.jwt.secret", hex(48));
        p.put("spring.mail.host", "127.0.0.1");
        p.put("spring.mail.port", "1025");
        // No job may run while the seed writes.
        for (String cron : List.of("ads.sync.cron", "whatsapp.token-health.cron", "whatsapp.cost-alerts.cron", "whatsapp.cost-actuals.cron",
                "tenant.logo-migration.cron", "tenant.lifecycle.cron", "billing.reminders.cron", "billing.monthly.cron")) p.put(cron, "-");
        for (String delay : List.of("broadcast.scheduler.check-ms", "broadcast.recovery.check-ms", "whatsapp.receipts.reconcile-ms",
                "whatsapp.receipts.cleanup-ms", "email.outbox.check-ms", "tenant.export.check-ms", "crypto.reencrypt.check-ms")) p.put(delay, "86400000");
        p.put("email.outbox.initial-delay-ms", "86400000");
        p.put("tenant.lifecycle.enabled", "false");
        p.put("logging.level.root", "WARN");
        p.put("logging.level.org.flywaydb", "INFO");
        return p;
    }

    private void verifyTarget(ConfigurableApplicationContext ctx) {
        String actual = jdbc.queryForObject("SELECT DATABASE()", String.class);
        String url = ctx.getEnvironment().getProperty("spring.datasource.url", "");
        if (!DB.equals(actual) || !url.startsWith("jdbc:mysql://127.0.0.1:3306/" + DB + "?")) {
            throw new IllegalStateException("Connected to the wrong database (" + actual + ", " + url + "); refusing to write.");
        }
        List<String> profiles = Arrays.asList(ctx.getEnvironment().getActiveProfiles());
        if (profiles.contains("prod") || profiles.contains("windows-dev")) throw new IllegalStateException("Unexpected profile " + profiles + "; refusing to write.");
        System.out.println("Target verified: " + actual + " (MariaDB " + jdbc.queryForObject("SELECT VERSION()", String.class) + ")");
    }

    // =========================================================================================== platform reference

    private void platformBase() {
        // Flags first: FeatureFlags caches what it reads, and the billing service checks billing.invoicing.
        for (String f : GLOBAL_FLAGS) jdbc.update("UPDATE feature_flags SET enabled_default = b'1' WHERE flag_key = ?", f);

        // Issuing entities: fictional legal details (the owner replaces them before real invoicing).
        jdbc.update("UPDATE issuing_entities SET legal_name = 'WiseNquire Software Pvt Ltd', address_lines = '4th Floor, Prestige Tech Park, Outer Ring Road', "
                + "city = 'Bengaluru', postal_code = '560103', tax_id = ?, placeholder = 0, updated_at = ? WHERE code = 'IN-MAIN'", gstin("29", "AAICW", 4417), now);
        jdbc.update("UPDATE issuing_entities SET legal_name = 'WiseNquire Software FZ-LLC', address_lines = 'Office 1204, Building 7, Dubai Internet City', "
                + "city = 'Dubai', tax_id = '100437261900003', placeholder = 0, updated_at = ? WHERE code = 'AE-MAIN'", now);

        // WhatsApp rate card (USD, illustrative values for review; not Meta's published rates).
        Object[][] rates = {{"IN", 0.0107, 0.0014, 0.0014}, {"AE", 0.0384, 0.0157, 0.0178}, {"SA", 0.0455, 0.0107, 0.0091},
                {"KW", 0.0347, 0.0115, 0.0122}, {"OM", 0.0478, 0.0153, 0.0160}, {"QA", 0.0410, 0.0137, 0.0140}, {"REST_OF_MIDDLE_EAST", 0.0341, 0.0091, 0.0083}};
        LocalDate validFrom = now.toLocalDate().minusMonths(24).withDayOfMonth(1);
        for (Object[] r : rates) {
            String[] cats = {"MARKETING", "UTILITY", "AUTHENTICATION"};
            for (int i = 0; i < 3; i++) {
                double cost = (double) r[i + 1];
                long id = insert("INSERT INTO wa_rate_card (market, category, currency, unit_cost, valid_from, source_note, created_at) VALUES (?,?,?,?,?,?,?)",
                        r[0], cats[i], "USD", BigDecimal.valueOf(cost).setScale(6, RoundingMode.HALF_UP), validFrom,
                        "Illustrative rate for local review (not Meta's published price list)", now.minusMonths(20));
                rateCard.put(r[0] + "|" + cats[i], new long[]{id, Math.round(cost * 1_000_000)});
            }
        }
        jdbc.update("INSERT INTO platform_ai_model_rates (provider, model_name, input_per_million, output_per_million, updated_at) VALUES "
                + "('OPENAI', 'gpt-4o-mini', 0.15, 0.60, ?), ('OPENAI', 'gpt-4o', 2.50, 10.00, ?), ('OPENAI', 'whisper-1', 0, 0, ?)", now, now, now);

        // Platform users (password = SEED_USER_PASSWORD; password-only login, owner decision 2026-11-30).
        Object[][] people = {{"arjun.varma@wisenquire.test", "Arjun Varma", "PLATFORM_ADMIN"}, {"neha.kapoor@wisenquire.test", "Neha Kapoor", "SUPPORT"},
                {"faisal.rahman@wisenquire.test", "Faisal Rahman", "FINANCE"}};
        for (Object[] p : people) {
            long id = insert("INSERT INTO platform_users (email, password_hash, full_name, roles, is_active, session_version, last_login_at, created_at) "
                    + "VALUES (?,?,?,?, b'1', 0, ?, ?)", p[0], passwordHash, p[1], p[2], now.minusHours(3 + platformUsers.size() * 7L), now.minusMonths(24));
            platformUsers.put((String) p[2], id);
            logins.add("| Platform console | " + p[2] + " | " + p[1] + " | " + p[0] + " |");
        }
        // The legacy tenant-realm super admin (break-glass only while platform.realm is ON).
        tx.executeWithoutResult(s -> {
            Role role = persist(Role.builder().organization(null).roleName("Super Technical Administrator").roleLevel(RoleLevel.SUPER_ADMIN)
                    .description("System owner god mode with global control").isSystemRole(true).build());
            persist(User.builder().organization(null).role(role).email("superadmin@wisenquire.test").password(passwordHash).firstName("Super")
                    .lastName("Administrator").isSuperAdmin(true).isActive(true).isTrustedUser(true).build());
        });
        logins.add("| Legacy super admin | break-glass only | Super Administrator | superadmin@wisenquire.test |");
        System.out.println("Platform reference done (flags, issuing entities, rate card, 3 platform users, legacy super admin)");
    }

    // =========================================================================================== one tenant

    private void tenant(TenantSpec t) {
        long t0 = System.currentTimeMillis();
        Random rnd = new Random(1_000_003L * t.code().hashCode());
        Industry ind = RealisticCatalog.INDUSTRIES.get(t.industry());
        LocalDateTime orgStart = orgStart(t);
        long[] orgId = new long[1];
        List<CompanyRef> companies = tx.execute(s -> reference(t, ind, orgStart, rnd, orgId));
        Bulk bulk = new Bulk(t, ind, orgId[0], companies, orgStart, rnd);
        bulk.run();
        settings(t, ind, companies, orgStart, rnd);
        platformForTenant(t, orgId[0], companies, orgStart, rnd, bulk);
        System.out.printf("  %s %-28s %-9s companies=%d branches=%d leads=%d messages=%d (%ds)%n", t.code(), t.displayName(), t.state(),
                companies.size(), companies.stream().mapToInt(c -> c.branches().size()).sum(), bulk.leadCount, bulk.messageCount,
                (System.currentTimeMillis() - t0) / 1000);
    }

    private LocalDateTime orgStart(TenantSpec t) {
        return switch (t.state()) {
            case "TRIAL_NEW" -> now.minusDays(2).withHour(11).withMinute(20).withSecond(0);
            case "TRIAL_ENDING" -> now.minusDays(11).withHour(15).withMinute(5).withSecond(0);
            case "TRIAL_ENDED" -> now.minusDays(19).withHour(10).withMinute(40).withSecond(0);
            default -> now.minusMonths(t.monthsOld()).withHour(10).withMinute(0).withSecond(0);
        };
    }

    private List<CompanyRef> reference(TenantSpec t, Industry ind, LocalDateTime orgStart, Random rnd, long[] orgIdOut) {
        String slug = t.domain().replace(".test", "");
        String orgCode = uniqueCode(slug.toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9]", ""), 20);
        Organization org = persist(Organization.builder().name(t.orgName()).code(orgCode).build());
        em.flush();
        long orgId = org.getId();
        orgIdOut[0] = orgId;
        jdbc.update("UPDATE organizations SET slug = ?, created_at = ?, updated_at = ? WHERE id = ?", slug, orgStart, now, orgId);
        boolean legacy = "LEGACY".equals(t.state());
        Region home = RealisticCatalog.REGIONS.get(t.companies().get(0).region());

        Role orgAdmin = role(org, "Org Admin", RoleLevel.ORGANIZATION, m -> true, false);
        Role companyMgr = role(org, "Company Manager", RoleLevel.COMPANY, m -> true, false);
        Role branchMgr = role(org, "Branch Manager", RoleLevel.BRANCH, m -> !m.startsWith("ROLE_") && !m.equals("USER_MANAGEMENT"), false);
        // New self-signup tenants: the Agent template is BRANCH + OWN with own_scope.enforced ON. An existing (LEGACY)
        // client keeps LEVEL: OWN is opt-in per existing client (owner decision).
        Role agent = role(org, "Agent", RoleLevel.BRANCH, AGENT_MODULES::contains, !legacy);
        em.flush();
        if (!legacy) jdbc.update("INSERT INTO feature_flag_overrides (flag_key, organization_id, enabled, set_by, reason, set_at) VALUES (?, ?, b'1', ?, ?, ?)",
                "own_scope.enforced", orgId, MARK, "New tenants: agents see only their own leads and chats", orgStart);

        Staff owner = staff(org, orgAdmin, home, t, List.of(), List.of(), true, "ORG_ADMIN", "", "", orgStart);
        ownerOfLast = owner.id();
        jdbc.update("UPDATE organizations SET owner_user_id = ? WHERE id = ?", owner.id(), orgId);

        List<CompanyRef> refs = new ArrayList<>();
        Set<String> branchCodes = new HashSet<>();
        for (CompanySpec cs : t.companies()) {
            Region region = RealisticCatalog.REGIONS.get(cs.region());
            String companyCode = uniqueCode(cs.shortCode(), 12);
            Company company = persist(Company.builder().organization(org).name(cs.name()).code(companyCode).timezone(region.zone())
                    .currency(region.currency()).build());
            em.flush();
            String taxNo = "IN".equals(region.country()) ? gstin(cs.branches().get(0).stateCode(), pan(cs.name(), rnd), rnd.nextInt(9000) + 1000)
                    : "1003" + String.format("%08d", rnd.nextInt(100_000_000)) + "003";
            jdbc.update("UPDATE companies SET tax_number = ?, created_at = ?, updated_at = ? WHERE id = ?", taxNo, orgStart.plusMinutes(5), now, company.getId());
            leadSettings.seedDefaultPipeline(company);
            leadSettings.seedDefaultSources(company);
            leadSettings.seedDefaultLostReasons(company);
            em.flush();
            int sort = 20;
            for (String src : ind.sources()) {
                if (jdbc.queryForObject("SELECT COUNT(*) FROM lead_sources WHERE company_id = ? AND source_name = ?", Integer.class, company.getId(), src) > 0) continue;
                jdbc.update("INSERT INTO lead_sources (company_id, source_name, source_code, color_code, icon, sort_order, is_active, is_system_defined, created_at) "
                        + "VALUES (?,?,?,?,?,?, b'1', b'0', ?)", company.getId(), src, src.toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9]+", "_"),
                        pickColor(rnd), "tag", sort++, orgStart);
            }
            int lr = 10;
            for (String reason : ind.lostReasons()) jdbc.update("INSERT INTO lead_lost_reasons (company_id, reason_text, sort_order, is_active, created_at) VALUES (?,?,?, b'1', ?)",
                    company.getId(), reason, lr++, orgStart);
            List<ProductRef> products = new ArrayList<>();
            int pn = 1;
            for (Product p : ind.products()) {
                BigDecimal price = convert(p.priceInr(), region.currency());
                BigDecimal tax = BigDecimal.valueOf(gulfVat(region, p.taxPercent()));
                long pid = insert("INSERT INTO product_masters (company_id, product_code, sku, product_name, category, description, unit_price, currency, tax_percentage, "
                                + "is_active, created_at, updated_at) VALUES (?,?,?,?,?,?,?,?,?, b'1', ?, ?)", company.getId(), companyCode + "-P" + String.format("%03d", pn),
                        companyCode + "-" + String.format("%04d", 1000 + pn), p.name(), p.category(), p.name() + " — " + ind.label().toLowerCase(Locale.ROOT),
                        price, region.currency(), tax, orgStart, orgStart);
                products.add(new ProductRef(pid, p.name(), price, tax));
                pn++;
            }
            List<Long> failures = new ArrayList<>();
            if (ind.deliveries()) {
                jdbc.update("INSERT INTO company_delivery_settings (company_id, delivery_module_enabled, require_approval_for_postpone, require_approval_for_close, "
                        + "max_delivery_attempts, created_at, updated_at) VALUES (?, 1, 1, 0, 3, ?, ?)", company.getId(), orgStart, orgStart);
                int fs = 1;
                for (String f : ind.deliveryFailures()) failures.add(insert("INSERT INTO delivery_failure_reasons (company_id, reason_text, sort_order, is_active, created_at) "
                        + "VALUES (?,?,?,1,?)", company.getId(), f, fs++, orgStart));
            }

            Staff manager = t.trial() ? owner : staff(org, companyMgr, region, t, List.of(company), List.of(), false, "COMPANY_MGR", companyCode, "", orgStart.plusDays(1));
            List<BranchRef> branches = new ArrayList<>();
            Staff trialMgr = null;
            for (int bi = 0; bi < cs.branches().size(); bi++) {
                BranchSpec bs = cs.branches().get(bi);
                String bcode = companyCode + "-" + bs.name().replaceAll("[^A-Za-z]", "").toUpperCase(Locale.ROOT).substring(0, Math.min(3, bs.name().replaceAll("[^A-Za-z]", "").length()));
                while (!branchCodes.add(bcode)) bcode = bcode + (bi + 1);
                Branch branch = persist(Branch.builder().company(company).name(cs.name() + " – " + bs.name()).code(bcode).build());
                em.flush();
                double vat = "IN".equals(region.country()) ? 18 : gulfVat(region, 5);
                jdbc.update("UPDATE branches SET city = ?, address = ?, phone = ?, email = ?, default_currency = ?, default_vat_percent = ?, trn_number = ?, "
                                + "quotation_terms = ?, created_at = ? WHERE id = ?", bs.city(), bs.area() + ", " + bs.city(), fakePhone(region.country()),
                        "info." + bs.name().toLowerCase(Locale.ROOT).replaceAll("[^a-z]", "") + "@" + t.domain(), region.currency(), vat,
                        "IN".equals(region.country()) ? null : taxNo, "Prices valid for 15 days. 50% advance to confirm. Delivery as per schedule.",
                        orgStart.plusMinutes(10 + bi), branch.getId());
                boolean wa = !t.trial() || (refs.isEmpty() && bi == 0); // trial: 1 WhatsApp number only
                String pnid = String.format("1095%s%02d%02d7731", t.code().substring(1), refs.size() + 1, bi + 1);
                if (wa) {
                    persist(WhatsAppConfiguration.builder().company(company).branch(branch).phoneNumberId(pnid).wabaId(String.format("1062%s0%d58841", t.code().substring(1), refs.size() + 1))
                            .appId("1093" + t.code().substring(1) + "4410").accessToken("local-review-token-" + pnid).verifyToken("local-verify-" + pnid)
                            .appSecret("staging-app-secret-" + pnid).displayPhoneNumber(fakePhone(region.country())).build());
                }
                Staff mgr;
                List<Staff> agents = new ArrayList<>();
                String bkey = companyCode.toLowerCase(Locale.ROOT) + "-" + (bi + 1);
                if (t.trial()) {
                    // Trial: 3 users in all (owner, one branch manager for both branches, one agent).
                    if (trialMgr == null) trialMgr = staff(org, branchMgr, region, t, List.of(company), List.of(branch), false, "BRANCH_MGR", companyCode, bkey, orgStart.plusDays(1));
                    else jdbc.update("INSERT INTO user_branch_mappings (user_id, branch_id) VALUES (?, ?)", trialMgr.id(), branch.getId());
                    mgr = trialMgr;
                    if (bi == 0) agents.add(staff(org, agent, region, t, List.of(company), List.of(branch), false, "AGENT_OWN_1", companyCode, bkey, orgStart.plusDays(1)));
                    else agents.add(trialMgr);
                } else {
                    mgr = staff(org, branchMgr, region, t, List.of(company), List.of(branch), false, "BRANCH_MGR", companyCode, bkey, orgStart.plusDays(2));
                    agents.add(staff(org, agent, region, t, List.of(company), List.of(branch), false, "AGENT_OWN_1", companyCode, bkey, orgStart.plusDays(3)));
                    agents.add(staff(org, agent, region, t, List.of(company), List.of(branch), false, "AGENT_OWN_2", companyCode, bkey, orgStart.plusDays(3)));
                }
                branches.add(new BranchRef(branch.getId(), bs, pnid, wa, mgr, agents, bi));
            }
            em.flush();
            Map<StageType, StatusRef> stages = new EnumMap<>(StageType.class);
            jdbc.query("SELECT id, status_name, stage_type FROM lead_statuses WHERE company_id = ? AND is_active = 1 ORDER BY sort_order",
                    rs -> { stages.putIfAbsent(StageType.valueOf(rs.getString(3)), new StatusRef(rs.getLong(1), rs.getString(2), StageType.valueOf(rs.getString(3)))); },
                    company.getId());
            List<SourceRef> sources = jdbc.query("SELECT id, source_name, source_code FROM lead_sources WHERE company_id = ? AND is_active = 1 ORDER BY sort_order",
                    (rs, i) -> new SourceRef(rs.getLong(1), rs.getString(2), sourceWeight(rs.getString(3), region), rs.getString(2).matches("(?i).*(ads|instagram|facebook).*")),
                    company.getId());
            List<Long> lost = new ArrayList<>();
            List<String> lostText = new ArrayList<>();
            jdbc.query("SELECT id, reason_text FROM lead_lost_reasons WHERE company_id = ? ORDER BY sort_order", rs -> { lost.add(rs.getLong(1)); lostText.add(rs.getString(2)); },
                    company.getId());
            refs.add(new CompanyRef(company.getId(), cs, region, region.currency(), branches, stages, sources, lost, lostText, products, failures, manager, t.displayName()));
        }
        return refs;
    }

    private Role role(Organization org, String name, RoleLevel level, java.util.function.Predicate<String> module, boolean own) {
        Role role = Role.builder().organization(org).roleName(name).roleLevel(level).isSystemRole(false).description(switch (name) {
            case "Org Admin" -> "Owner / administrator: everything in the organization";
            case "Company Manager" -> "Manages one company and its branches";
            case "Branch Manager" -> "Runs one branch: leads, chats, team";
            default -> "Sales / support agent of a branch";
        }).build();
        boolean agent = name.equals("Agent");
        for (String m : MODULES) {
            if (!module.test(m)) continue;
            role.getPermissions().add(RolePermission.builder().role(role).moduleName(m).canView(true).canAdd(true).canEdit(true).canDelete(!agent)
                    .canExport(!agent).canApprove(!agent).canAssign(!agent).canPrint(true).build());
        }
        if (own) role.setDataScope(com.leads.model.enums.DataScope.OWN);
        return persist(role);
    }

    private Staff staff(Organization org, Role role, Region region, TenantSpec t, List<Company> companies, List<Branch> branches, boolean trusted,
                        String persona, String company, String branch, LocalDateTime created) {
        Random r = new Random((t.code() + persona + company + branch).hashCode());
        String first, last, email;
        do {
            first = region.first()[r.nextInt(region.first().length)];
            last = region.last()[r.nextInt(region.last().length)];
            email = (first + "." + last).toLowerCase(Locale.ROOT).replaceAll("[^a-z.]", "") + "@" + t.domain();
        } while (!emails.add(email));
        User u = User.builder().organization(org).role(role).email(email).password(passwordHash).firstName(first).lastName(last)
                .phone(fakePhone(region.country())).isTrustedUser(trusted).isActive(true).build();
        u.getAllowedCompanies().addAll(companies);
        u.getAllowedBranches().addAll(branches);
        persist(u);
        em.flush();
        jdbc.update("UPDATE users SET created_at = ?, getting_started_seen = 1 WHERE id = ?", created, u.getId());
        personas.add(String.join(",", t.code(), persona, email, company, branch, region.zone()));
        logins.add("| " + t.code() + " " + t.displayName() + " | " + persona + (company.isEmpty() ? "" : " (" + company + (branch.isEmpty() ? "" : " / " + branch) + ")")
                + " | " + first + " " + last + " | " + email + " |");
        return new Staff(u.getId(), first, last);
    }

    // =========================================================================================== bulk business data

    /** One tenant's customers, leads, history, quotations, deliveries, chats and broadcasts. */
    private final class Bulk {
        final TenantSpec t; final Industry ind; final long org; final List<CompanyRef> companies; final LocalDateTime start; final Random rnd;
        int leadCount, messageCount;
        final Map<Long, List<long[]>> broadcastsByMonth = new HashMap<>(); // company -> {epochDay, recipients}

        Bulk(TenantSpec t, Industry ind, long org, List<CompanyRef> companies, LocalDateTime start, Random rnd) {
            this.t = t; this.ind = ind; this.org = org; this.companies = companies; this.start = start; this.rnd = rnd;
        }

        final class Cust {
            long id; CompanyRef company; BranchRef home; String first, last, mobile, email, city, nationality, language, companyName;
            LocalDateTime firstAt, lastAt, lastConvertedAt; int total, converted, lost; Long sourceId; Lead latest;
        }

        final class Lead {
            long id; Cust c; BranchRef branch; SourceRef source; StatusRef status; Staff assignee, assigner; LocalDateTime created, closedAt, updated;
            boolean converted; Long lostReason; String lostText, lostNotes; BigDecimal value = BigDecimal.ZERO; String number; List<Object[]> products = new ArrayList<>();
            LocalDateTime quoteAt; String quoteNumber; BigDecimal quoteTotal;
        }

        void run() {
            long customerId = nextId("customers"), leadId = nextId("leads"), lpId = nextId("lead_products"), qId = nextId("quotations"),
                    qiId = nextId("quotation_items"), dId = nextId("deliveries"), actId = nextId("lead_timeline_activities"),
                    convId = nextId("whatsapp_conversations"), msgId = nextId("whatsapp_messages"), bId = nextId("broadcasts"), brId = nextId("broadcast_recipients");

            // ---- customers: first contact over the tenant's life, busier in season / on working days / in business hours
            List<Cust> customers = new ArrayList<>(t.customers());
            int totalBranches = companies.stream().mapToInt(c -> c.branches().size()).sum();
            for (int i = 0; i < t.customers(); i++) {
                Cust c = new Cust();
                int pick = rnd.nextInt(totalBranches);
                for (CompanyRef co : companies) { if (pick < co.branches().size()) { c.company = co; break; } pick -= co.branches().size(); }
                List<BranchRef> bs = c.company.branches();
                c.home = bs.get(Math.min(bs.size() - 1, (int) Math.floor(Math.pow(rnd.nextDouble(), 1.3) * bs.size())));
                name(c, c.company.region());
                c.mobile = fakePhone(c.company.region().country());
                c.city = c.home.spec().city();
                if (rnd.nextInt(100) < (ind.b2b() ? 70 : 30)) c.email = (c.first + "." + c.last).toLowerCase(Locale.ROOT).replaceAll("[^a-z.]", "") + (i % 97) + "@example.com";
                if (ind.b2b()) c.companyName = b2bName(c, rnd);
                c.firstAt = sampleTime(c.company.region(), start, now, rnd);
                customers.add(c);
            }
            customers.sort(Comparator.comparing(c -> c.firstAt));
            for (int i = 0; i < customers.size(); i++) customers.get(i).id = customerId + i;

            // ---- leads: every customer's first enquiry, then repeat enquiries (older customers more likely to return)
            List<Lead> leads = new ArrayList<>(t.leads());
            for (Cust c : customers) leads.add(newLead(c, c.firstAt));
            int guard = 0;
            while (leads.size() < t.leads() && guard++ < t.leads() * 20) {
                Cust c = customers.get((int) Math.floor(Math.pow(rnd.nextDouble(), 1.6) * customers.size()));
                LocalDateTime from = c.firstAt.plusDays(10);
                if (!from.isBefore(now.minusHours(2))) continue;
                leads.add(newLead(c, sampleTime(c.company.region(), from, now, rnd)));
            }
            leads.sort(Comparator.comparing(l -> l.created));
            Map<String, Integer> seq = new HashMap<>();
            for (int i = 0; i < leads.size(); i++) {
                Lead l = leads.get(i);
                l.id = leadId + i;
                l.number = docNumber("LD", l.c.company, l.created, seq);
            }

            // ---- lead rows, products, quotations, deliveries, timeline
            List<Object[]> leadRows = new ArrayList<>(), lpRows = new ArrayList<>(), qRows = new ArrayList<>(), qiRows = new ArrayList<>(),
                    dRows = new ArrayList<>(), actRows = new ArrayList<>();
            long lp = lpId, q = qId, qi = qiId, d = dId, act = actId;
            for (Lead l : leads) {
                Cust c = l.c;
                CompanyRef co = c.company;
                // products and value
                if (rnd.nextInt(100) < 65) {
                    int n = 1 + (rnd.nextInt(100) < 25 ? 1 : 0) + (rnd.nextInt(100) < 8 ? 1 : 0);
                    Set<Integer> used = new HashSet<>();
                    for (int k = 0; k < n; k++) {
                        int pi = rnd.nextInt(co.products().size());
                        if (!used.add(pi)) continue;
                        ProductRef p = co.products().get(pi);
                        int qty = p.name().contains("(per") ? 20 + rnd.nextInt(400) : (rnd.nextInt(100) < 85 ? 1 : 2 + rnd.nextInt(3));
                        BigDecimal unit = p.price().multiply(BigDecimal.valueOf(0.92 + rnd.nextDouble() * 0.16)).setScale(2, RoundingMode.HALF_UP);
                        BigDecimal gross = unit.multiply(BigDecimal.valueOf(qty));
                        BigDecimal discount = rnd.nextInt(100) < 30 ? gross.multiply(BigDecimal.valueOf(0.05 + rnd.nextInt(6) / 100.0)).setScale(2, RoundingMode.HALF_UP) : BigDecimal.ZERO;
                        BigDecimal tax = gross.subtract(discount).multiply(p.tax()).divide(BigDecimal.valueOf(100), 2, RoundingMode.HALF_UP);
                        BigDecimal total = gross.subtract(discount).add(tax);
                        l.products.add(new Object[]{lp++, l.id, p.id(), qty, unit, discount, tax, total, null, p.name(), p.tax()});
                        l.value = l.value.add(total);
                    }
                }
                if (l.value.signum() == 0) {
                    ProductRef p = co.products().get(rnd.nextInt(co.products().size()));
                    l.value = p.price().multiply(BigDecimal.valueOf(Math.exp(rnd.nextGaussian() * 0.35))).setScale(2, RoundingMode.HALF_UP);
                }
                // history: assignment, status path, notes, calls
                LocalDateTime tcur = l.created;
                Staff creator = l.source.name().equalsIgnoreCase("Whatsapp") ? l.assignee != null ? l.assignee : l.branch.mgr() : l.assigner;
                actRows.add(new Object[]{act++, l.id, creator.id(), "Lead Created", "Lead #" + l.number + " created with source " + l.source.name(), "CREATED", null, null, tcur});
                if (l.assignee != null) {
                    tcur = tcur.plusMinutes(3 + rnd.nextInt(90));
                    actRows.add(new Object[]{act++, l.id, l.assigner.id(), "Lead Assigned", "Assigned to " + l.assignee.full(), "ASSIGNMENT", null, null, tcur});
                }
                List<StageType> path = path(l.status.stage());
                LocalDateTime endAt = l.closedAt != null ? l.closedAt : minTime(now.minusMinutes(5), l.created.plusDays(1 + rnd.nextInt(20)));
                StatusRef prev = co.stages().get(StageType.OPEN);
                Staff worker = l.assignee != null ? l.assignee : l.branch.mgr();
                int steps = path.size();
                for (int k = 0; k < steps; k++) {
                    StatusRef next = co.stages().get(path.get(k));
                    tcur = between(tcur, endAt, (k + 1.0) / (steps + 1.0));
                    if (rnd.nextInt(100) < 55 && path.get(k) != StageType.ASSIGNED) {
                        String call = ind.calls()[rnd.nextInt(ind.calls().length)];
                        actRows.add(new Object[]{act++, l.id, worker.id(), "Call Logged", call, "CALL_LOG", null, null, tcur.minusMinutes(20 + rnd.nextInt(200))});
                    }
                    if (path.get(k) == StageType.QUOTATION_PROVIDED) l.quoteAt = tcur;
                    actRows.add(new Object[]{act++, l.id, worker.id(), "Status Changed", "Status updated from " + prev.name() + " to " + next.name(), "STATUS_CHANGE", null, null, tcur});
                    prev = next;
                }
                if (rnd.nextInt(100) < 35) actRows.add(new Object[]{act++, l.id, worker.id(), "Note Added", ind.notes()[rnd.nextInt(ind.notes().length)], "NOTE", null, null,
                        between(l.created, endAt, 0.3)});
                if (l.status.stage() == StageType.CONVERTED) {
                    actRows.add(new Object[]{act++, l.id, worker.id(), "Lead Converted", "Lead successfully converted to Customer/Deal. "
                            + (rnd.nextBoolean() ? "Payment received." : ""), "CONVERTED", null, null, l.closedAt});
                } else if (l.status.stage() == StageType.LOST) {
                    actRows.add(new Object[]{act++, l.id, worker.id(), "Lead Marked Lost", "Reason: " + l.lostText + ". Notes: " + (l.lostNotes == null ? "" : l.lostNotes),
                            "CLOSED", null, null, l.closedAt});
                }
                l.updated = maxTime(tcur, l.closedAt == null ? tcur : l.closedAt);
                // quotation
                boolean quotable = l.quoteAt != null && !l.products.isEmpty() && rnd.nextInt(100) < 85;
                if (quotable) {
                    long qid = q++;
                    l.quoteNumber = docNumber("QT", co, l.quoteAt, seq);
                    BigDecimal sub = BigDecimal.ZERO, disc = BigDecimal.ZERO, taxSum = BigDecimal.ZERO;
                    int so = 1;
                    for (Object[] p : l.products) {
                        BigDecimal unit = (BigDecimal) p[4];
                        int qty = (int) p[3];
                        BigDecimal lineGross = unit.multiply(BigDecimal.valueOf(qty));
                        BigDecimal pd = (BigDecimal) p[5];
                        BigDecimal pdPct = lineGross.signum() == 0 ? BigDecimal.ZERO : pd.multiply(BigDecimal.valueOf(100)).divide(lineGross, 2, RoundingMode.HALF_UP);
                        qiRows.add(new Object[]{qi++, qid, p[2], p[9], "As discussed", qty, unit, pdPct, pd, p[10], p[6], p[7], so++});
                        sub = sub.add(lineGross); disc = disc.add(pd); taxSum = taxSum.add((BigDecimal) p[6]);
                    }
                    l.quoteTotal = sub.subtract(disc).add(taxSum);
                    boolean draft = Duration.between(l.quoteAt, now).toHours() < 30 && rnd.nextBoolean();
                    qRows.add(new Object[]{qid, org, co.id(), l.id, l.quoteNumber, c.first + " " + c.last, c.mobile, c.email, c.companyName, null,
                            c.city, "Thank you for your enquiry. " + (rnd.nextBoolean() ? "Prices include installation." : "Valid for 15 days."), sub, disc, taxSum,
                            l.quoteTotal, co.currency(), draft ? "DRAFT" : "SENT", worker.id(), l.quoteAt, l.quoteAt, "50% advance, balance on delivery. Prices valid 15 days."});
                    actRows.add(new Object[]{act++, l.id, worker.id(), "Quotation Created", "Quotation " + l.quoteNumber + " for " + co.currency() + " " + l.quoteTotal.toPlainString(),
                            "QUOTATION", null, null, l.quoteAt.plusMinutes(2)});
                }
                // delivery for a converted sale of goods
                if (ind.deliveries() && l.converted && rnd.nextInt(100) < 75) {
                    long did = d++;
                    LocalDate sched = l.closedAt.toLocalDate().plusDays(1 + rnd.nextInt(6));
                    LocalDate today = now.toLocalDate();
                    String st;
                    if (sched.isAfter(today)) st = "SCHEDULED";
                    else if (sched.isEqual(today)) st = rnd.nextBoolean() ? "OUT_FOR_DELIVERY" : "SCHEDULED";
                    else { int x = rnd.nextInt(100); st = x < 90 ? "DELIVERED" : x < 95 ? "NOT_DELIVERED" : "CLOSED"; }
                    LocalDateTime deliveredAt = "DELIVERED".equals(st) || "CLOSED".equals(st) ? sched.atTime(11 + rnd.nextInt(7), rnd.nextInt(60)) : null;
                    Long failure = "NOT_DELIVERED".equals(st) && !co.deliveryFailures().isEmpty() ? co.deliveryFailures().get(rnd.nextInt(co.deliveryFailures().size())) : null;
                    double lat = c.home.spec().lat() + (rnd.nextDouble() - 0.5) * 0.08, lon = c.home.spec().lon() + (rnd.nextDouble() - 0.5) * 0.08;
                    dRows.add(new Object[]{did, org, co.id(), l.branch.id(), l.id, docNumber("DL", co, l.closedAt, seq), st, sched, worker.id(), l.branch.mgr().id(),
                            c.first + " " + c.last, c.mobile, address(rnd), c.city, co.region().country().equals("IN") ? null : c.city, countryName(co.region().country()),
                            "Call before arriving", "NOT_DELIVERED".equals(st) ? 1 : "DELIVERED".equals(st) ? 1 : 0,
                            deliveredAt == null && "NOT_DELIVERED".equals(st) ? sched.atTime(15, 30) : deliveredAt, deliveredAt,
                            "DELIVERED".equals(st) ? "Delivered and signed by customer" : null, failure, failure == null ? null : "Will reschedule with customer",
                            l.branch.mgr().id(), l.closedAt, l.closedAt, BigDecimal.valueOf(lat).setScale(7, RoundingMode.HALF_UP), BigDecimal.valueOf(lon).setScale(7, RoundingMode.HALF_UP)});
                    actRows.add(new Object[]{act++, l.id, worker.id(), "Delivery Scheduled", "Delivery scheduled for " + sched, "DELIVERY_SCHEDULED", null, did, l.closedAt.plusMinutes(30)});
                    if (deliveredAt != null) actRows.add(new Object[]{act++, l.id, worker.id(), "Delivery Status Changed", "Delivery marked " + st.replace('_', ' ').toLowerCase(Locale.ROOT),
                            "DELIVERY_STATUS_CHANGE", null, did, deliveredAt});
                }
                String[] parts = {c.first, c.last};
                leadRows.add(new Object[]{l.id, org, co.id(), l.branch.id(), c.id, l.number, parts[0], parts[1], c.mobile, c.mobile, c.email, l.source.id(), l.status.id(),
                        l.assignee == null ? null : l.assignee.id(), l.assignee == null ? null : l.assigner.id(), l.converted, l.converted ? l.closedAt : null,
                        l.value.setScale(2, RoundingMode.HALF_UP), l.closedAt == null ? l.created.toLocalDate().plusDays(7 + rnd.nextInt(40)) : null,
                        rnd.nextInt(100) < 35 ? ind.notes()[rnd.nextInt(ind.notes().length)] : null, c.language, c.nationality, c.companyName,
                        ind.b2b() ? jobTitle(rnd) : null, l.lostReason, l.lostNotes, l.created, l.updated, 0L});
                for (Object[] p : l.products) lpRows.add(Arrays.copyOf(p, 9));
                // customer roll-up
                c.total++;
                if (l.converted) { c.converted++; c.lastConvertedAt = l.closedAt; }
                if (l.status.stage() == StageType.LOST) c.lost++;
                c.lastAt = c.lastAt == null || l.created.isAfter(c.lastAt) ? l.created : c.lastAt;
                if (c.latest == null || l.created.isAfter(c.latest.created)) c.latest = l;
                if (c.sourceId == null) c.sourceId = l.source.id();
            }
            leadCount = leads.size();

            List<Object[]> custRows = new ArrayList<>(customers.size());
            for (Cust c : customers) {
                String status = c.converted > 0 ? "CONVERTED" : c.total > 1 ? "EXISTING" : c.lost == c.total ? "LOST" : "NEW";
                custRows.add(new Object[]{c.id, org, c.company.id(), c.home.id(), c.sourceId, c.first + " " + c.last, c.mobile, PhoneNumberUtil.canonical(c.mobile), c.mobile,
                        c.email, c.city, c.companyName, status, c.total, c.converted, false, c.firstAt, c.lastAt, c.lastConvertedAt, c.firstAt, c.lastAt, 0L});
            }

            // ---- WhatsApp chats: the customers with the most recent enquiries; lengths vary (most short, a few long)
            List<Cust> chatters = customers.stream().filter(c -> c.home.wa() || c.company.branches().stream().anyMatch(BranchRef::wa))
                    .sorted(Comparator.comparing((Cust c) -> c.lastAt).reversed()).limit(t.conversations()).collect(Collectors.toList());
            int[] lengths = lengths(chatters.size(), t.messages(), rnd);
            List<Object[]> convRows = new ArrayList<>(chatters.size()), msgRows = new ArrayList<>(t.messages()), chargeRows = new ArrayList<>();
            long m = msgId;
            for (int i = 0; i < chatters.size(); i++) {
                Cust c = chatters.get(i);
                Lead l = c.latest;
                BranchRef br = c.home.wa() ? c.home : c.company.branches().stream().filter(BranchRef::wa).findFirst().orElseThrow();
                Staff agentStaff = l.assignee != null ? l.assignee : br.agents().get(0);
                List<Object[]> msgs = chat(c, l, br, agentStaff, lengths[i]);
                long cid = convId + i;
                LocalDateTime lastAt = null, firstAt = null, lastIn = null;
                String lastText = null; Long lastBy = null; boolean lastInbound = false; int trailingIn = 0;
                for (Object[] mm : msgs) {
                    LocalDateTime at = (LocalDateTime) mm[3];
                    boolean in = "INBOUND".equals(mm[0]);
                    String type = (String) mm[1];
                    String status = in ? "DELIVERED" : outboundStatus(at);
                    String wamid = wamid();
                    String body = (String) mm[2];
                    msgRows.add(new Object[]{m++, cid, wamid, mm[0], type, body, status, mm[4], in ? null : mm[5], at,
                            "FAILED".equals(status) ? "(#131026) Message undeliverable" : null, mm[6], mm[7], mm[8], mm[9], mm[10],
                            "TEMPLATE".equals(type) ? "UTILITY" : null, "TEMPLATE".equals(type) ? "en" : null, in ? c.language : null, in && Boolean.TRUE.equals(mm[11])});
                    if ("TEMPLATE".equals(type) && !"FAILED".equals(status)) chargeRows.add(charge(org, c.company, br, wamid, "UTILITY", c.mobile, at));
                    if (firstAt == null) firstAt = at;
                    lastAt = at; lastText = body == null ? "📍 Location" : body; lastBy = in ? null : (Long) mm[5];
                    if (in) { lastIn = at; trailingIn++; } else trailingIn = 0;
                    lastInbound = in;
                }
                boolean unread = lastInbound && Duration.between(lastAt, now).toHours() < 48;
                boolean fromAd = l.source.ads() && rnd.nextInt(100) < 40;
                convRows.add(new Object[]{cid, c.company.id(), br.id(), br.pnid(), digits(c.mobile), c.first + " " + c.last, l.id, agentStaff.id(),
                        cut(lastText, 500), lastAt, lastIn == null ? null : lastIn.atZone(SERVER_ZONE).toEpochSecond(), unread ? trailingIn : 0, "OPEN",
                        fromAd, fromAd ? ind.products()[0].name() + " – special offer" : null, rnd.nextInt(100) < 3, false, firstAt, lastAt, 0L, lastBy});
            }
            messageCount = msgRows.size();

            // ---- broadcasts (paid / legacy tenants only: no broadcast on a trial)
            List<Object[]> bRows = new ArrayList<>(), brRows = new ArrayList<>();
            long bcast = bId, rec = brId;
            if (!t.trial()) {
                for (CompanyRef co : companies) {
                    List<Cust> pool = customers.stream().filter(c -> c.company == co).toList();
                    int count = "large".equals(t.size()) ? 6 : "medium".equals(t.size()) ? 3 : 1 + rnd.nextInt(2);
                    BranchRef br = co.branches().stream().filter(BranchRef::wa).findFirst().orElseThrow();
                    for (int k = 0; k < count; k++) {
                        String campaign = ind.campaigns()[k % ind.campaigns().length];
                        LocalDateTime at = sampleTime(co.region(), maxTime(start.plusDays(20), now.minusMonths(12)), now.minusDays(2), rnd).withSecond(0);
                        int size = Math.min(pool.size(), "large".equals(t.size()) ? 400 + rnd.nextInt(800) : "medium".equals(t.size()) ? 80 + rnd.nextInt(120) : 15 + rnd.nextInt(25));
                        List<Cust> audience = new ArrayList<>(pool);
                        Collections.shuffle(audience, rnd);
                        audience = audience.subList(0, size);
                        long bidv = bcast++;
                        int sent = 0, delivered = 0, read = 0, failed = 0;
                        for (Cust c : audience) {
                            int x = rnd.nextInt(100);
                            String st = x < 55 ? "READ" : x < 85 ? "DELIVERED" : x < 93 ? "SENT" : "FAILED";
                            LocalDateTime sentAt = at.plusSeconds(rnd.nextInt(Math.max(60, size * 2)));
                            String wamid = "FAILED".equals(st) ? null : wamid();
                            brRows.add(new Object[]{rec++, bidv, c.id, c.latest.id, c.mobile, c.first + " " + c.last, wamid, st,
                                    "FAILED".equals(st) ? "(#131026) Message undeliverable" : null, "FAILED".equals(st) ? null : sentAt,
                                    "DELIVERED".equals(st) || "READ".equals(st) ? sentAt.plusSeconds(5 + rnd.nextInt(300)) : null,
                                    "READ".equals(st) ? sentAt.plusMinutes(2 + rnd.nextInt(600)) : null, "FAILED".equals(st) ? sentAt : null, at});
                            if ("FAILED".equals(st)) failed++; else { sent++; if (!"SENT".equals(st)) delivered++; if ("READ".equals(st)) read++; }
                            if (wamid != null) chargeRows.add(charge(org, co, br, wamid, "MARKETING", c.mobile, sentAt));
                        }
                        bRows.add(new Object[]{bidv, 0L, co.id(), br.id(), null, co.manager().id(), pretty(campaign), campaign, "en", null,
                                "ALL_CUSTOMERS", null, "COMPLETED", at, at, at.plusMinutes(3 + size / 60), audience.size(), sent, delivered, read,
                                failed, at.minusHours(2), at.plusMinutes(3 + size / 60)});
                        broadcastsByMonth.computeIfAbsent(co.id(), x -> new ArrayList<>()).add(new long[]{at.toLocalDate().toEpochDay(), audience.size()});
                    }
                }
            }

            // ---- write (parents first)
            batch("INSERT INTO customers (id, organization_id, company_id, home_branch_id, initial_source_id, name, mobile_number, mobile_normalized, whatsapp_number, "
                    + "email, city, customer_company_name, status, total_leads_count, converted_leads_count, is_blocked, first_lead_at, last_lead_at, last_converted_at, "
                    + "created_at, updated_at, version) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)", custRows);
            batch("INSERT INTO leads (id, organization_id, company_id, branch_id, customer_id, lead_number, first_name, last_name, phone, whatsapp_number, email, "
                    + "source_id, status_id, assigned_to_id, assigned_by_id, is_converted, converted_at, estimated_deal_value, closing_date, notes, preferred_language, "
                    + "nationality, customer_company_name, job_title, lost_reason_id, lost_notes, created_at, updated_at, version) "
                    + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)", leadRows);
            batch("INSERT INTO lead_products (id, lead_id, product_id, quantity, unit_price, discount_amount, tax_amount, total_price, notes) VALUES (?,?,?,?,?,?,?,?,?)", lpRows);
            batch("INSERT INTO quotations (id, organization_id, company_id, lead_id, quotation_number, customer_name, customer_phone, customer_email, customer_company_name, "
                    + "customer_tax_number, customer_address, notes, subtotal, total_discount, total_tax, grand_total, currency, status, created_by_id, created_at, updated_at, "
                    + "terms_and_conditions, version) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,0)", qRows);
            batch("INSERT INTO quotation_items (id, quotation_id, product_id, item_name, item_description, quantity, unit_price, discount_percent, discount_amount, "
                    + "tax_percent, tax_amount, line_total, sort_order) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)", qiRows);
            batch("INSERT INTO deliveries (id, organization_id, company_id, branch_id, lead_id, delivery_number, status, scheduled_date, assigned_to_id, assigned_by_id, "
                    + "recipient_name, recipient_phone, address_line1, city, state_or_emirate, country, delivery_notes, attempt_count, last_attempt_at, delivered_at, "
                    + "delivery_proof_notes, failure_reason_id, failure_notes, created_by_id, created_at, updated_at, latitude, longitude, version) "
                    + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,0)", dRows);
            batch("INSERT INTO lead_timeline_activities (id, lead_id, performed_by_id, title, description, activity_type, meta_data, delivery_id, created_at) "
                    + "VALUES (?,?,?,?,?,?,?,?,?)", actRows);
            batch("INSERT INTO whatsapp_conversations (id, company_id, branch_id, receiving_phone_number_id, customer_wa_id, customer_name, lead_id, assigned_agent_id, "
                    + "last_message_text, last_message_at, last_customer_message_epoch, unread_count, chat_status, is_from_ad, ad_headline, pinned, manually_unread, "
                    + "created_at, updated_at, version, last_message_sent_by_user_id) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)", convRows);
            batch("INSERT INTO whatsapp_messages (id, conversation_id, wamid, direction, message_type, body_text, status, is_auto_reply, sent_by_user_id, created_at, "
                    + "error_message, latitude, longitude, location_name, location_address, template_name, template_category, template_language, detected_language, is_from_ad) "
                    + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)", msgRows);
            batch("INSERT INTO broadcasts (id, version, company_id, branch_id, whatsapp_configuration_id, created_by_user_id, name, template_name, template_language, "
                    + "template_components_json, audience_type, audience_filter_json, status, scheduled_at, sent_at, completed_at, total_recipients, sent_count, "
                    + "delivered_count, read_count, failed_count, created_at, updated_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)", bRows);
            jdbc.update("UPDATE broadcasts b JOIN whatsapp_configurations w ON w.branch_id = b.branch_id SET b.whatsapp_configuration_id = w.id "
                    + "WHERE b.company_id IN (" + companies.stream().map(c -> String.valueOf(c.id())).collect(Collectors.joining(",")) + ")");
            batch("INSERT INTO broadcast_recipients (id, broadcast_id, customer_id, lead_id, recipient_phone, recipient_name, wamid, status, error_message, sent_at, "
                    + "delivered_at, read_at, failed_at, created_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)", brRows);
            List<Object[]> charges = chargeRows.stream().filter(Objects::nonNull).toList();
            batch("INSERT INTO whatsapp_message_charges (organization_id, company_id, branch_id, phone_number_id, wamid, category, pricing_type, pricing_model, billable, "
                    + "chargeable, recipient_market, estimated_cost, currency, rate_card_id, occurred_at, created_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)", charges);
            costActuals(charges);

            // continue the document numbering after the seeded numbers (next_value holds the last number used: the app adds 1, then uses it)
            for (Map.Entry<String, Integer> e : seq.entrySet()) {
                String[] k = e.getKey().split("\\|");
                jdbc.update("INSERT INTO document_sequences (company_id, document_type, document_year, next_value) VALUES (?,?,?,?) "
                        + "ON DUPLICATE KEY UPDATE next_value = GREATEST(next_value, VALUES(next_value))", Long.parseLong(k[1]), k[0], Integer.parseInt(k[2]), e.getValue());
            }
        }

        Lead newLead(Cust c, LocalDateTime created) {
            Lead l = new Lead();
            l.c = c;
            l.created = created;
            CompanyRef co = c.company;
            l.branch = rnd.nextInt(100) < 85 ? c.home : co.branches().get(rnd.nextInt(co.branches().size()));
            l.source = weighted(co.sources(), rnd);
            long ageDays = Duration.between(created, now).toDays();
            StageType stage = stage(ageDays, ind.conversion(), rnd);
            l.status = co.stages().get(stage);
            boolean unassigned = (stage == StageType.OPEN && rnd.nextInt(100) < 45);
            if (!unassigned) {
                int x = rnd.nextInt(100);
                List<Staff> agents = l.branch.agents();
                l.assignee = x < 85 ? agents.get(x % agents.size()) : l.branch.mgr();
                l.assigner = l.branch.mgr().id() == l.assignee.id() ? co.manager() : l.branch.mgr();
                if (stage == StageType.OPEN) l.status = co.stages().get(StageType.ASSIGNED);
            } else l.assigner = l.branch.mgr();
            if (stage == StageType.CONVERTED || stage == StageType.LOST) {
                long span = Math.max(1, Math.min(ageDays, 3 + (long) (Math.abs(rnd.nextGaussian()) * 14)));
                l.closedAt = minTime(now.minusMinutes(10), created.plusHours(6 + rnd.nextInt((int) Math.max(1, span * 24))));
                l.converted = stage == StageType.CONVERTED;
                if (stage == StageType.LOST) {
                    int i = rnd.nextInt(co.lostReasons().size());
                    l.lostReason = co.lostReasons().get(i);
                    l.lostText = co.lostReasonText().get(i);
                    l.lostNotes = rnd.nextInt(100) < 35 ? "Customer said they will contact us again if needed" : null;
                }
            }
            return l;
        }

        void name(Cust c, Region r) {
            boolean gulf = !"IN".equals(r.country());
            if (gulf && rnd.nextInt(100) < 55) {
                Expat e = RealisticCatalog.GULF_EXPATS[(int) Math.floor(Math.pow(rnd.nextDouble(), 1.4) * RealisticCatalog.GULF_EXPATS.length)];
                c.first = e.first()[rnd.nextInt(e.first().length)];
                c.last = e.last()[rnd.nextInt(e.last().length)];
                c.nationality = e.nationality();
                c.language = e.language();
            } else {
                Region src = r;
                if (!gulf && rnd.nextInt(100) < 12) src = RealisticCatalog.REGIONS.get(List.of("KERALA", "TAMIL", "KARNATAKA", "NORTH").get(rnd.nextInt(4)));
                c.first = src.first()[rnd.nextInt(src.first().length)];
                c.last = src.last()[rnd.nextInt(src.last().length)];
                c.nationality = r.country();
                c.language = gulf ? (rnd.nextInt(100) < 70 ? "ar" : "en") : (rnd.nextInt(100) < 45 ? src.language() : "en");
            }
        }

        /** One chat: {direction, type, body, at, isAutoReply, sentBy, lat, lon, locationName, locationAddress, templateName, firstFromAd}. */
        List<Object[]> chat(Cust c, Lead l, BranchRef br, Staff agentStaff, int n) {
            Map<String, String> vars = new HashMap<>();
            ProductRef product = l.products.isEmpty() ? c.company.products().get(rnd.nextInt(c.company.products().size()))
                    : c.company.products().stream().filter(p -> p.id() == (long) l.products.get(0)[2]).findFirst().orElse(c.company.products().get(0));
            vars.put("{product}", product.name());
            vars.put("{price}", c.company.currency() + " " + product.price().stripTrailingZeros().toPlainString());
            vars.put("{branch}", br.spec().name());
            vars.put("{city}", br.spec().city());
            vars.put("{biz}", c.company.bizName());
            vars.put("{name}", c.first);
            vars.put("{agent}", agentStaff.first());
            vars.put("{hours}", "IN".equals(c.company.region().country()) ? "9:30 AM to 8 PM (Sunday closed)" : "9 AM to 9 PM, Saturday to Thursday");
            String lang = c.language;
            String[] local = RealisticCatalog.LOCAL_LINES.getOrDefault(lang, RealisticCatalog.LOCAL_LINES.get("en"));
            List<Object[]> script = new ArrayList<>();
            String opener = ind.openers()[rnd.nextInt(ind.openers().length)];
            if ("ar".equals(lang) && rnd.nextInt(100) < 50) script.add(in("السلام عليكم"));
            script.add(in(opener));
            script.add(out("Hello {name}! Thank you for contacting {biz}. This is {agent} from our {branch} team 😊"));
            List<String[]> qa = new ArrayList<>(Arrays.asList(ind.qa()));
            Collections.shuffle(qa, rnd);
            for (String[] pair : qa) {
                script.add(in(pair[0]));
                script.add(out(pair[1]));
                if (rnd.nextInt(100) < 30) script.add(in(local[rnd.nextInt(local.length)]));
            }
            if (rnd.nextInt(100) < 35) script.add(new Object[]{"OUTBOUND", "LOCATION", null, null, false, null, br.spec().lat(), br.spec().lon(),
                    c.company.bizName() + " – " + br.spec().name(), br.spec().area() + ", " + br.spec().city(), null, false});
            if (l.quoteNumber != null) script.add(out("I've prepared quotation " + l.quoteNumber + " for you: " + c.company.currency() + " " + l.quoteTotal.toPlainString() + ". Sending the PDF by email."));
            if (l.converted || rnd.nextBoolean()) script.add(out(ind.closings()[rnd.nextInt(ind.closings().length)]));
            script.add(in(local[rnd.nextInt(local.length)]));
            while (script.size() < n) {
                boolean template = rnd.nextInt(100) < 30;
                script.add(template ? new Object[]{"OUTBOUND", "TEMPLATE", fill(RealisticCatalog.FOLLOW_UPS_OUT[rnd.nextInt(RealisticCatalog.FOLLOW_UPS_OUT.length)], vars),
                        null, false, null, null, null, null, null, "follow_up_reminder", false}
                        : out(RealisticCatalog.FOLLOW_UPS_OUT[rnd.nextInt(RealisticCatalog.FOLLOW_UPS_OUT.length)]));
                script.add(in(rnd.nextInt(100) < 35 ? local[rnd.nextInt(local.length)] : RealisticCatalog.FOLLOW_UPS_IN[rnd.nextInt(RealisticCatalog.FOLLOW_UPS_IN.length)]));
            }
            List<Object[]> msgs = new ArrayList<>(script.subList(0, Math.max(2, n)));
            // times: start at the enquiry; agents answer in business hours, customers whenever
            ZoneId zone = ZoneId.of(c.company.region().zone());
            LocalDateTime at = l.created;
            boolean autoReplied = false;
            List<Object[]> timed = new ArrayList<>(msgs.size());
            for (int k = 0; k < msgs.size(); k++) {
                Object[] mm = msgs.get(k).clone();
                boolean in = "INBOUND".equals(mm[0]);
                if (k > 0) {
                    boolean prevIn = "INBOUND".equals(msgs.get(k - 1)[0]);
                    if (!in && prevIn) at = agentReply(at, zone);
                    else if (in && !prevIn) at = at.plusMinutes(customerGap());
                    else at = at.plusSeconds(20 + rnd.nextInt(240));
                    if ("TEMPLATE".equals(mm[1])) at = at.plusDays(1 + rnd.nextInt(3));
                }
                if (k == 1 && !in && !autoReplied && !open(at, zone)) { // closed: the auto-reply answers first
                    Object[] auto = out("Thank you for contacting {biz}! We are closed right now and will reply from 9 AM. 🙏");
                    auto[3] = l.created.plusSeconds(3);
                    auto[4] = true;
                    auto[5] = null;
                    auto[2] = fill((String) auto[2], vars);
                    timed.add(auto);
                    autoReplied = true;
                }
                if (mm[2] != null) mm[2] = fill((String) mm[2], vars);
                mm[3] = at;
                if (!in && mm[5] == null && !Boolean.TRUE.equals(mm[4])) mm[5] = agentStaff.id();
                if (k == 0) mm[11] = l.source.ads() && rnd.nextInt(100) < 40;
                timed.add(mm);
            }
            // a chat cannot end in the future: shift it back so the last message is a little before now
            LocalDateTime last = (LocalDateTime) timed.get(timed.size() - 1)[3];
            if (last.isAfter(now)) {
                Duration shift = Duration.between(now.minusMinutes(3 + rnd.nextInt(240)), last);
                for (Object[] mm : timed) mm[3] = ((LocalDateTime) mm[3]).minus(shift);
            }
            if (timed.size() > n) timed = timed.subList(0, n); // the auto-reply counts towards the length
            return timed;
        }

        Object[] in(String text) { return new Object[]{"INBOUND", "TEXT", text, null, false, null, null, null, null, null, null, false}; }
        Object[] out(String text) { return new Object[]{"OUTBOUND", "TEXT", text, null, false, null, null, null, null, null, null, false}; }

        LocalDateTime agentReply(LocalDateTime at, ZoneId zone) {
            if (open(at, zone)) return at.plusMinutes(1 + (long) Math.min(90, Math.abs(rnd.nextGaussian()) * 12));
            ZonedDateTime local = at.atZone(SERVER_ZONE).withZoneSameInstant(zone);
            ZonedDateTime next = local.getHour() >= 21 ? local.plusDays(1).withHour(9) : local.withHour(9);
            return next.withMinute(5 + rnd.nextInt(55)).withZoneSameInstant(SERVER_ZONE).toLocalDateTime();
        }

        long customerGap() {
            int x = rnd.nextInt(100);
            if (x < 55) return 1 + rnd.nextInt(15);
            if (x < 85) return 15 + rnd.nextInt(240);
            return 600 + rnd.nextInt(3 * 1440);
        }

        boolean open(LocalDateTime at, ZoneId zone) {
            int h = at.atZone(SERVER_ZONE).withZoneSameInstant(zone).getHour();
            return h >= 9 && h < 21;
        }

        String outboundStatus(LocalDateTime at) {
            long minutes = Duration.between(at, now).toMinutes();
            int x = rnd.nextInt(100);
            if (minutes < 30) return x < 40 ? "SENT" : x < 80 ? "DELIVERED" : "READ";
            return x < 76 ? "READ" : x < 95 ? "DELIVERED" : x < 98 ? "SENT" : "FAILED";
        }

        String fill(String s, Map<String, String> vars) {
            for (Map.Entry<String, String> e : vars.entrySet()) s = s.replace(e.getKey(), e.getValue());
            return s;
        }
    }

    /** WhatsApp charge row (business-initiated template), estimated with the rate card. */
    private Object[] charge(long org, CompanyRef co, BranchRef br, String wamid, String category, String phone, LocalDateTime at) {
        String market = market(phone);
        long[] rate = rateCard.get(market + "|" + category);
        if (rate == null) return null;
        return new Object[]{org, co.id(), br.id(), br.pnid(), wamid, category, "REGULAR", "PMP", 1, 1, market,
                BigDecimal.valueOf(rate[1]).divide(BigDecimal.valueOf(1_000_000), 6, RoundingMode.HALF_UP), "USD", rate[0], at, at};
    }

    /** Meta's actual cost per number, category and day for the last 60 days (close to the estimate, as in real life). */
    private void costActuals(List<Object[]> charges) {
        LocalDate from = now.toLocalDate().minusDays(60);
        Map<String, Object[]> agg = new TreeMap<>();
        Random r = new Random(charges.size());
        for (Object[] c : charges) {
            LocalDateTime at = (LocalDateTime) c[14];
            if (at.toLocalDate().isBefore(from)) continue;
            String key = c[3] + "|" + at.toLocalDate() + "|" + c[5] + "|" + c[10];
            Object[] a = agg.computeIfAbsent(key, k -> new Object[]{c[1], c[2], c[3], at.toLocalDate(), c[5], c[10], 0L, BigDecimal.ZERO});
            a[6] = (long) a[6] + 1;
            a[7] = ((BigDecimal) a[7]).add((BigDecimal) c[11]);
        }
        List<Object[]> rows = new ArrayList<>();
        for (Object[] a : agg.values()) {
            Map<String, Object> w = jdbc.queryForMap("SELECT w.waba_id, w.display_phone_number, c.organization_id FROM whatsapp_configurations w JOIN companies c ON c.id = w.company_id "
                    + "WHERE w.phone_number_id = ?", a[2]);
            BigDecimal cost = ((BigDecimal) a[7]).multiply(BigDecimal.valueOf(0.96 + r.nextDouble() * 0.08)).setScale(6, RoundingMode.HALF_UP);
            rows.add(new Object[]{w.get("organization_id"), a[0], a[1], a[2], w.get("waba_id"), digits((String) w.get("display_phone_number")),
                    ((LocalDate) a[3]).atStartOfDay(), a[4], "REGULAR", "REST_OF_MIDDLE_EAST".equals(a[5]) ? "BH" : a[5], a[6], cost, "USD", now.minusHours(r.nextInt(20))});
        }
        batch("INSERT INTO whatsapp_cost_actuals (organization_id, company_id, branch_id, phone_number_id, waba_id, phone_number, bucket_start, category, "
                + "pricing_type, country, volume, cost, currency, synced_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)", rows);
    }

    // =========================================================================================== WhatsApp settings

    private void settings(TenantSpec t, Industry ind, List<CompanyRef> companies, LocalDateTime orgStart, Random rnd) {
        for (CompanyRef co : companies) {
            boolean india = "IN".equals(co.region().country());
            for (BranchRef br : co.branches()) {
                for (int day = 1; day <= 7; day++) {
                    boolean closed = india ? day == 7 : day == 5 && rnd.nextBoolean();
                    LocalTime open = india ? LocalTime.of(9, 30) : day == 5 ? LocalTime.of(14, 0) : LocalTime.of(9, 0);
                    LocalTime close = india ? LocalTime.of(20, 0) : LocalTime.of(21, 0);
                    jdbc.update("INSERT INTO whatsapp_business_hours (branch_id, day_of_week, is_open, open_time, close_time) VALUES (?,?,?,?,?)",
                            br.id(), day, !closed, closed ? null : open, closed ? null : close);
                }
            }
            jdbc.update("INSERT INTO whatsapp_auto_reply_settings (company_id, working_hours_enabled, working_hours_message, non_working_hours_enabled, "
                            + "non_working_hours_message, holiday_enabled, holiday_message, created_at, updated_at) VALUES (?, b'0', ?, b'1', ?, b'1', ?, ?, ?)", co.id(),
                    "Thanks for messaging " + co.bizName() + "! An agent will reply in a few minutes.",
                    "Thank you for contacting " + co.bizName() + "! We are closed right now and will reply from 9 AM. 🙏",
                    "We are closed for the holiday and will be back soon. Happy holidays from " + co.bizName() + "!", orgStart, orgStart);
            for (String[] h : holidays(co.region().country())) {
                LocalDate s = LocalDate.parse(h[1]), e = LocalDate.parse(h[2]);
                if (e.isBefore(orgStart.toLocalDate())) continue;
                long hid = insert("INSERT INTO whatsapp_holidays (company_id, name, start_date, end_date, message_text, created_at, updated_at) VALUES (?,?,?,?,?,?,?)",
                        co.id(), h[0], s, e, h[0] + " greetings from " + co.bizName() + "! We are closed today and will reply on our next working day.", orgStart, orgStart);
                for (BranchRef br : co.branches()) jdbc.update("INSERT INTO whatsapp_holiday_branches (holiday_id, branch_id) VALUES (?, ?)", hid, br.id());
            }
            for (String[] r : ind.savedReplies()) jdbc.update("INSERT INTO whatsapp_saved_replies (company_id, title, body, active) VALUES (?,?,?,1)", co.id(), r[0], r[1]);
            jdbc.update("INSERT INTO whatsapp_saved_replies (company_id, title, body, active) VALUES (?,?,?,1), (?,?,?,1)", co.id(), "Thank you",
                    "Thank you for choosing " + co.bizName() + "! 🙏 Do share your feedback.", co.id(), "Payment details",
                    "You can pay by bank transfer, card or " + ("IN".equals(co.region().country()) ? "UPI" : "cash at the branch") + ". Please share the receipt here.");
            jdbc.update("INSERT INTO whatsapp_cost_settings (organization_id, company_id, alert_threshold, alert_currency, send_limit_enabled, updated_at) "
                    + "SELECT organization_id, id, ?, 'USD', 0, ? FROM companies WHERE id = ?", "large".equals(t.size()) ? 150 : 40, orgStart, co.id());
        }
    }

    private static List<String[]> holidays(String country) {
        if ("IN".equals(country)) return List.of(new String[]{"Onam", "2025-09-04", "2025-09-05"}, new String[]{"Diwali", "2025-10-20", "2025-10-21"},
                new String[]{"Christmas", "2025-12-25", "2025-12-25"}, new String[]{"Vishu", "2026-04-14", "2026-04-14"}, new String[]{"Onam", "2026-08-25", "2026-08-26"},
                new String[]{"Diwali", "2026-11-08", "2026-11-09"}, new String[]{"Christmas", "2026-12-25", "2026-12-25"}, new String[]{"Republic Day", "2027-01-26", "2027-01-26"});
        String national = switch (country) {
            case "AE" -> "2025-12-02|2025-12-03|2026-12-02|2026-12-03|UAE National Day";
            case "OM" -> "2025-11-20|2025-11-21|2026-11-18|2026-11-19|Oman National Day";
            case "SA" -> "2025-09-23|2025-09-23|2026-09-23|2026-09-23|Saudi National Day";
            case "QA" -> "2025-12-18|2025-12-18|2026-12-18|2026-12-18|Qatar National Day";
            case "BH" -> "2025-12-16|2025-12-17|2026-12-16|2026-12-17|Bahrain National Day";
            default -> "2026-02-25|2026-02-26|2027-02-25|2027-02-26|Kuwait National Day";
        };
        String[] n = national.split("\\|");
        return List.of(new String[]{"Eid al-Adha", "2025-06-06", "2025-06-08"}, new String[]{n[4], n[0], n[1]}, new String[]{"Eid al-Fitr", "2026-03-20", "2026-03-22"},
                new String[]{"Eid al-Adha", "2026-05-26", "2026-05-29"}, new String[]{n[4], n[2], n[3]}, new String[]{"New Year", "2027-01-01", "2027-01-01"});
    }

    // =========================================================================================== platform side per tenant

    private void platformForTenant(TenantSpec t, long org, List<CompanyRef> companies, LocalDateTime orgStart, Random rnd, Bulk bulk) {
        CompanyRef main = companies.get(0);
        Region region = main.region();
        boolean india = "IN".equals(region.country());
        String billingCurrency = india ? "INR" : "AED";
        long owner = jdbc.queryForObject("SELECT owner_user_id FROM organizations WHERE id = ?", Long.class, org);

        // billing basics and profile (legal name, address, tax ids)
        BranchSpec hq = main.spec().branches().get(0);
        String gst = india ? gstin(hq.stateCode(), pan(t.orgName(), rnd), 1000 + rnd.nextInt(9000)) : null;
        String trn = india ? null : ("AE".equals(region.country()) ? "1003" : "3100") + String.format("%08d", rnd.nextInt(100_000_000)) + "003";
        jdbc.update("INSERT INTO organization_billing_basics (organization_id, country, state_code, gstin, updated_at) VALUES (?,?,?,?,?)",
                org, region.country(), india ? hq.stateCode() : null, gst, orgStart);
        jdbc.update("INSERT INTO billing_profiles (organization_id, issuing_entity_id, legal_name, address, city, postal_code, country, state_code, gstin, trn, email, updated_at) "
                        + "SELECT ?, id, ?, ?, ?, ?, ?, ?, ?, ?, ?, ? FROM issuing_entities WHERE code = ?", org, t.orgName(), hq.area(), hq.city(),
                india ? String.valueOf(600000 + rnd.nextInt(90000)) : null, region.country(), india ? hq.stateCode() : null, gst, trn, "accounts@" + t.domain(), orgStart,
                india ? "IN-MAIN" : "AE-MAIN");

        // subscription and invoices
        long finance = platformUsers.get("FINANCE");
        if (!"LEGACY".equals(t.state())) {
            long planId = jdbc.queryForObject("SELECT id FROM plans WHERE code = ?", Long.class, t.plan());
            String subStatus = switch (t.state()) { case "PAST_DUE", "SUSPENDED" -> "PAST_DUE"; case "CANCELLED" -> "CANCELLED"; default -> t.trial() ? "TRIALING" : "ACTIVE"; };
            boolean yearly = "YEARLY".equals(t.cycle());
            LocalDate subStart = orgStart.toLocalDate();
            LocalDate periodStart = subStart, periodEnd;
            if (t.trial()) periodEnd = subStart.plusDays(14);
            else { while (!(yearly ? periodStart.plusYears(1) : periodStart.plusMonths(1)).isAfter(now.toLocalDate())) periodStart = yearly ? periodStart.plusYears(1) : periodStart.plusMonths(1);
                   periodEnd = yearly ? periodStart.plusYears(1) : periodStart.plusMonths(1); }
            long sub = insert("INSERT INTO subscriptions (organization_id, plan_id, currency, status, period_start, period_end, cancel_at, gateway, gateway_ref, created_at, "
                            + "updated_at, billing_cycle, next_invoice_on) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)", org, planId, billingCurrency, subStatus, periodStart.atStartOfDay(),
                    periodEnd.atStartOfDay(), "CANCELLED".equals(t.state()) ? now.minusDays(10) : null, "manual", t.trial() ? null : "MANUAL-" + t.code().toUpperCase(Locale.ROOT),
                    orgStart, now, t.trial() ? "MONTHLY" : t.cycle(), t.trial() || "CANCELLED".equals(t.state()) ? null : periodEnd);
            if (!t.trial()) planInvoices(t, org, sub, planId, billingCurrency, yearly, subStart, rnd);
            finalStates.add(() -> jdbc.update("UPDATE subscriptions SET status = ? WHERE id = ?", subStatus, sub));
        }
        jdbc.update("UPDATE organizations SET subscription_plan = ? WHERE id = ?", t.plan(), org);

        // organization state, verification and lifecycle events (in the job's own period format, so the job sees them as done)
        finalStates.add(() -> orgState(t, org, orgStart, india));
        if (t.primaryColor() != null) jdbc.update("UPDATE organizations SET display_name = ?, primary_color = ?, accent_color = ?, login_message = ? WHERE id = ?",
                t.displayName(), t.primaryColor(), t.accentColor(), t.displayName() + " staff login", org);
        platformExtras(t, org, companies, orgStart, rnd, bulk, owner, region, main);
    }

    private void orgState(TenantSpec t, long org, LocalDateTime orgStart, boolean india) {
        LocalDateTime st;
        switch (t.state()) {
            case "TRIAL_NEW" -> trial(org, orgStart.plusDays(14).withSecond(0), false, false);
            case "TRIAL_ENDING" -> trial(org, now.plusDays(3).withSecond(0), true, false);
            case "TRIAL_ENDED" -> trial(org, now.minusDays(5).withSecond(0), true, true);
            case "PAST_DUE" -> {
                st = now.minusDays(6).withSecond(0);
                jdbc.update("UPDATE organizations SET status = 'PAST_DUE', status_changed_at = ? WHERE id = ?", st, org);
                event(org, "PAST_DUE_NOTICE", st.toString(), st);
                verified(org, orgStart, india);
            }
            case "SUSPENDED" -> {
                LocalDateTime since = now.minusDays(25).withSecond(0);
                st = since.plusDays(21);
                jdbc.update("UPDATE organizations SET status = 'SUSPENDED', status_changed_at = ? WHERE id = ?", st, org);
                event(org, "PAST_DUE_NOTICE", since.toString(), since);
                event(org, "SUSPENDED", since.toString(), st);
                verified(org, orgStart, india);
            }
            case "CANCELLED" -> {
                st = now.minusDays(10).withSecond(0);
                jdbc.update("UPDATE organizations SET status = 'CANCELLED', status_changed_at = ?, deleted_at = ? WHERE id = ?", st, st, org);
                event(org, "CANCELLED_NOTICE", "manual", st);
                verified(org, orgStart, india);
            }
            default -> {
                jdbc.update("UPDATE organizations SET status = 'ACTIVE', status_changed_at = ? WHERE id = ?", orgStart.plusDays(1), org);
                verified(org, orgStart, india);
            }
        }
    }

    private void platformExtras(TenantSpec t, long org, List<CompanyRef> companies, LocalDateTime orgStart, Random rnd, Bulk bulk, long owner, Region region,
                                CompanyRef main) {
        // terms accepted at sign-up by the owner
        for (Map<String, Object> d : jdbc.queryForList("SELECT id FROM legal_documents WHERE type IN ('TERMS', 'PRIVACY')"))
            jdbc.update("INSERT INTO legal_acceptances (user_id, organization_id, document_id, accepted_at, ip, user_agent) VALUES (?,?,?,?,?,?)", owner, org, d.get("id"),
                    orgStart, "203.0.113." + (10 + rnd.nextInt(200)), "Mozilla/5.0 (Windows NT 10.0; Win64; x64) Chrome/128.0");
        if (!"LEGACY".equals(t.state())) jdbc.update("INSERT INTO signup_attempts (ip, ip_prefix, email_domain, outcome, at) VALUES (?,?,?,?,?)",
                "203.0.113." + (10 + rnd.nextInt(200)), "203.0.113.0/24", t.domain(), "ACCEPTED", orgStart.minusMinutes(4));

        // usage counters the entitlement checks read (broadcasts and recipients per company month; AI tokens on the AI tenants)
        Map<String, long[]> monthly = new TreeMap<>();
        for (Map.Entry<Long, List<long[]>> e : bulk.broadcastsByMonth.entrySet())
            for (long[] b : e.getValue()) {
                String period = LocalDate.ofEpochDay(b[0]).format(DateTimeFormatter.ofPattern("yyyy-MM"));
                long[] v = monthly.computeIfAbsent(period, k -> new long[2]);
                v[0]++; v[1] += b[1];
            }
        for (Map.Entry<String, long[]> e : monthly.entrySet()) {
            jdbc.update("INSERT INTO usage_counters (organization_id, metric, period, used, updated_at) VALUES (?, 'broadcasts_per_month', ?, ?, ?)", org, e.getKey(), e.getValue()[0], now);
            jdbc.update("INSERT INTO usage_counters (organization_id, metric, period, used, updated_at) VALUES (?, 'broadcast_recipients_month', ?, ?, ?)", org, e.getKey(), e.getValue()[1], now);
        }
        if (List.of("t01", "t02", "t05").contains(t.code())) aiUsage(org, companies, rnd);

        // overrides a platform admin set for a couple of customers
        long admin = platformUsers.get("PLATFORM_ADMIN");
        if ("t03".equals(t.code())) jdbc.update("INSERT INTO organization_entitlement_overrides (organization_id, entitlement_key, enabled, limit_value, unlimited, reason, set_by, set_at) "
                + "VALUES (?, 'users', b'1', 25, b'0', 'Add-on: 10 extra users (purchased)', ?, ?)", org, "platform:" + admin, now.minusMonths(3));
        if ("t09".equals(t.code())) jdbc.update("INSERT INTO organization_entitlement_overrides (organization_id, entitlement_key, enabled, limit_value, unlimited, reason, set_by, set_at) "
                + "VALUES (?, 'AI', b'1', NULL, b'0', 'AI assistant pilot (3 months)', ?, ?)", org, "platform:" + admin, now.minusMonths(1));

        // invitations: one pending, one expired (paid tenants)
        if (List.of("t01", "t02", "t03", "t05", "t07").contains(t.code())) {
            long agentRole = jdbc.queryForObject("SELECT id FROM roles WHERE organization_id = ? AND role_name = 'Agent'", Long.class, org);
            BranchRef b = main.branches().get(0);
            String[] n1 = {region.first()[rnd.nextInt(region.first().length)], region.last()[rnd.nextInt(region.last().length)]};
            String[] n2 = {region.first()[rnd.nextInt(region.first().length)], region.last()[rnd.nextInt(region.last().length)]};
            jdbc.update("INSERT INTO invitations (organization_id, email, first_name, last_name, role_id, company_ids, branch_ids, is_trusted_user, token_hash, invited_by_user_id, "
                    + "expires_at, created_at) VALUES (?,?,?,?,?,?,?, b'0', ?, ?, ?, ?)", org, (n1[0] + "." + n1[1]).toLowerCase(Locale.ROOT).replaceAll("[^a-z.]", "") + ".new@" + t.domain(),
                    n1[0], n1[1], agentRole, String.valueOf(main.id()), String.valueOf(b.id()), sha256(t.code() + "inv1"), owner, now.plusDays(5), now.minusDays(2));
            jdbc.update("INSERT INTO invitations (organization_id, email, first_name, last_name, role_id, company_ids, branch_ids, is_trusted_user, token_hash, invited_by_user_id, "
                    + "expires_at, created_at) VALUES (?,?,?,?,?,?,?, b'0', ?, ?, ?, ?)", org, (n2[0] + "." + n2[1]).toLowerCase(Locale.ROOT).replaceAll("[^a-z.]", "") + ".old@" + t.domain(),
                    n2[0], n2[1], agentRole, String.valueOf(main.id()), String.valueOf(b.id()), sha256(t.code() + "inv2"), owner, now.minusDays(20), now.minusDays(27));
        }
    }

    private void trial(long org, LocalDateTime ends, boolean expiringSent, boolean endedSent) {
        jdbc.update("UPDATE organizations SET status = 'TRIAL', trial_ends_at = ?, status_changed_at = created_at WHERE id = ?", ends, org);
        if (expiringSent) event(org, "TRIAL_EXPIRING", ends.toString(), ends.minusDays(3));
        if (endedSent) event(org, "TRIAL_ENDED", ends.toString(), ends.plusHours(18));
    }

    private void verified(long org, LocalDateTime orgStart, boolean india) {
        jdbc.update("UPDATE organizations SET business_verified_at = ?, business_verified_by = ?, business_verification_note = ? WHERE id = ?", orgStart.plusDays(2),
                platformUsers.get("SUPPORT"), india ? "GST certificate and PAN checked" : "Trade licence and TRN certificate checked", org);
    }

    private void event(long org, String event, String period, LocalDateTime at) {
        jdbc.update("INSERT INTO organization_lifecycle_events (organization_id, event, period_key, created_at) VALUES (?,?,?,?)", org, event, period, at);
    }

    /** Plans the invoices of one tenant (one per billing period, paid a few days later unless the tenant is behind). */
    private void planInvoices(TenantSpec t, long org, long sub, long planId, String currency, boolean yearly, LocalDate subStart, Random rnd) {
        Map<String, Object> price = jdbc.queryForMap("SELECT price_monthly, price_yearly FROM plan_prices WHERE plan_id = ? AND currency = ?", planId, currency);
        String planName = jdbc.queryForObject("SELECT name FROM plans WHERE id = ?", String.class, planId);
        BigDecimal amount = (BigDecimal) (yearly ? price.get("price_yearly") : price.get("price_monthly"));
        List<LocalDate> periods = new ArrayList<>();
        for (LocalDate p = subStart; !p.isAfter(now.toLocalDate()); p = yearly ? p.plusYears(1) : p.plusMonths(1)) periods.add(p);
        int unpaid = "PAST_DUE".equals(t.state()) ? 1 : "SUSPENDED".equals(t.state()) ? 2 : 0;
        if ("CANCELLED".equals(t.state())) periods = periods.subList(0, Math.max(1, periods.size() - 1));
        DateTimeFormatter month = DateTimeFormatter.ofPattern("MMM yyyy", Locale.ENGLISH);
        boolean inr = "INR".equals(currency);
        for (int i = 0; i < periods.size(); i++) {
            LocalDate s = periods.get(i), e = (yearly ? s.plusYears(1) : s.plusMonths(1)).minusDays(1);
            List<BillingService.LineRequest> lines = new ArrayList<>();
            lines.add(new BillingService.LineRequest("WiseNquire " + planName + " plan – " + (yearly ? s + " to " + e : s.format(month)), null, BigDecimal.ONE, amount, "SUBSCRIPTION"));
            if (!yearly && !"STARTER".equals(t.plan()) && rnd.nextInt(100) < 25)
                lines.add(new BillingService.LineRequest("AI usage above the plan allowance – " + s.format(month), null, BigDecimal.ONE,
                        inr ? BigDecimal.valueOf(350 + rnd.nextInt(900)) : BigDecimal.valueOf(15 + rnd.nextInt(40)), "AI_USAGE"));
            boolean paid = i < periods.size() - unpaid;
            LocalDate on = paid ? minDate(now.toLocalDate(), s.plusDays(1 + rnd.nextInt(8))) : null;
            String ref = inr ? "UTR" + String.format("%012d", Math.floorMod(rnd.nextLong(), 1_000_000_000_000L)) : "FT" + String.format("%010d", Math.floorMod(rnd.nextLong(), 10_000_000_000L));
            invoiceJobs.add(new InvoiceJob(org, t.code(), sub, s, s, e, lines, currency, on, ref, inr ? "NEFT to HDFC current account" : "Bank transfer to Emirates NBD", null));
        }
        if ("t07".equals(t.code())) { // a one-off onboarding fee, then credited in full as goodwill
            LocalDate d = now.toLocalDate().minusDays(20);
            invoiceJobs.add(new InvoiceJob(org, t.code(), null, d, null, null, List.of(new BillingService.LineRequest("Onboarding & data migration (one-off)", null,
                    BigDecimal.ONE, BigDecimal.valueOf(750), "OTHER")), currency, null, null, null, "Waived as goodwill: onboarding fee included in the annual offer"));
        }
    }

    /** All tenants' invoices through the app's own billing service, in date order (tax decision, numbering per financial / calendar year), then payments. */
    private void issueInvoices() {
        long finance = platformUsers.get("FINANCE");
        PlatformTokens.Principal me = new PlatformTokens.Principal(finance, "faisal.rahman@wisenquire.test", Set.of(PlatformRole.FINANCE), 0);
        invoiceJobs.sort(Comparator.comparing(InvoiceJob::issue).thenComparing(InvoiceJob::tenant));
        for (InvoiceJob j : invoiceJobs) {
            billing.createDraft(finance, new BillingService.DraftRequest(j.org(), j.lines(), 7),
                    j.sub() == null ? null : new BillingService.Period(j.sub(), j.periodStart(), j.periodEnd()));
            long id = jdbc.queryForObject("SELECT MAX(id) FROM invoices WHERE organization_id = ?", Long.class, j.org());
            billing.issue(finance, id, new BillingService.IssueRequest(j.issue(), j.issue()));
            if (j.creditReason() != null) billing.creditNote(me, id, new BillingService.CreditRequest(j.creditReason(), null, true));
            if (j.paidOn() != null) {
                BigDecimal gross = jdbc.queryForObject("SELECT gross_total FROM invoices WHERE id = ?", BigDecimal.class, id);
                payments.recordManual(finance, id, new PaymentService.ManualPayment(gross, j.currency(), j.reference(), j.paidOn(), j.note()));
            }
        }
        System.out.println("Invoices issued: " + invoiceJobs.size());
    }

    private void aiUsage(long org, List<CompanyRef> companies, Random rnd) {
        for (CompanyRef co : companies) {
            for (BranchRef br : co.branches()) {
                if (!br.wa()) continue;
                for (int mback = 5; mback >= 0; mback--) {
                    LocalDate m = now.toLocalDate().minusMonths(mback);
                    long reqs = 120 + rnd.nextInt(900);
                    jdbc.update("INSERT INTO ai_usage_counters (branch_id, company_id, period_type, period_key, request_count, estimated_tokens, updated_at) VALUES (?,?,?,?,?,?,?)",
                            br.id(), co.id(), "MONTH", m.format(DateTimeFormatter.ofPattern("yyyy-MM")), reqs, reqs * (600 + rnd.nextInt(500)), now);
                }
                for (int d = 13; d >= 0; d--) {
                    LocalDate day = now.toLocalDate().minusDays(d);
                    long reqs = 5 + rnd.nextInt(40);
                    jdbc.update("INSERT INTO ai_usage_counters (branch_id, company_id, period_type, period_key, request_count, estimated_tokens, updated_at) VALUES (?,?,?,?,?,?,?)",
                            br.id(), co.id(), "DAY", day.toString(), reqs, reqs * (600 + rnd.nextInt(500)), now);
                    String[] features = {"REPLY_SUGGESTION", "REPLY_SUGGESTION", "MESSAGE_IMPROVEMENT", "TRANSLATION", "SUMMARIZATION", "CONVERSION_SCORING"};
                    for (int k = 0; k < Math.min(reqs, 12); k++) {
                        long in = 400 + rnd.nextInt(1400), out = 60 + rnd.nextInt(300);
                        BigDecimal usd = BigDecimal.valueOf(in * 0.15 + out * 0.60).divide(BigDecimal.valueOf(1_000_000), 10, RoundingMode.HALF_UP);
                        jdbc.update("INSERT INTO ai_call_usage (id, company_id, branch_id, provider, model_name, feature, started_at, status, input_tokens, output_tokens, "
                                        + "input_per_million, output_per_million, estimated_usd) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)", new UUID(rnd.nextLong(), rnd.nextLong()).toString(),
                                co.id(), br.id(), "OPENAI", "gpt-4o-mini", features[rnd.nextInt(features.length)],
                                day.atTime(9 + rnd.nextInt(11), rnd.nextInt(60)).atZone(SERVER_ZONE).withZoneSameInstant(ZoneOffset.UTC).toLocalDateTime(),
                                "SUCCEEDED", in, out, new BigDecimal("0.15"), new BigDecimal("0.60"), usd);
                    }
                }
            }
        }
        String month = now.toLocalDate().format(DateTimeFormatter.ofPattern("yyyy-MM"));
        String ids = companies.stream().map(c -> String.valueOf(c.id())).collect(Collectors.joining(","));
        jdbc.update("INSERT INTO usage_counters (organization_id, metric, period, used, updated_at) VALUES (?, 'ai_tokens_month', ?, "
                + "(SELECT COALESCE(SUM(estimated_tokens), 0) FROM ai_usage_counters WHERE company_id IN (" + ids + ") AND period_type = 'MONTH' AND period_key = ?), ?)",
                org, month, month, now);
    }

    // =========================================================================================== platform history

    private void platformHistory() {
        long admin = platformUsers.get("PLATFORM_ADMIN"), support = platformUsers.get("SUPPORT");
        Map<String, Long> orgOf = new HashMap<>();
        jdbc.query("SELECT id, slug, owner_user_id FROM organizations", rs -> { orgOf.put(rs.getString(2), rs.getLong(1)); orgOf.put(rs.getString(2) + ":owner", rs.getLong(3)); });
        Object[][] sessions = {{"pulsefit", support, true, "Customer cannot see Doha branch leads in the report", "SUP-1042", 9},
                {"gulfstar", admin, false, "Fix wrong currency on Kuwait branch (customer request)", "SUP-1057", 21},
                {"shifteasy", support, true, "Payment failed: checking the customer's billing contact", "SUP-1101", 5},
                {"keralaautohub", support, true, "Help with WhatsApp template rejection", "SUP-1119", 2}};
        for (Object[] s : sessions) {
            long org = orgOf.get((String) s[0]);
            LocalDateTime at = now.minusDays((int) s[5]).withHour(11).withMinute(15).withSecond(0);
            long sid = insert("INSERT INTO impersonation_sessions (platform_user_id, organization_id, target_user_id, reason, ticket_ref, read_only, started_at, expires_at, ended_at, "
                    + "ended_reason) VALUES (?,?,?,?,?,?,?,?,?,?)", s[1], org, orgOf.get(s[0] + ":owner"), s[3], s[4], s[2], at, at.plusMinutes(30), at.plusMinutes(12 + (int) s[5]), "ENDED");
            jdbc.update("INSERT INTO audit_log (organization_id, actor_user_id, impersonated_by, action, entity_type, entity_id, after_json, outcome, http_status, ip, created_at) "
                    + "VALUES (?,?,NULL,?,?,?,?,'SUCCESS',200,?,?)", org, s[1], "POST /platform/impersonation", "impersonation-session", String.valueOf(sid),
                    "{\"readOnly\":" + s[2] + ",\"ticket\":\"" + s[4] + "\"}", "198.51.100.24", at);
        }
        jdbc.update("INSERT INTO audit_log (organization_id, actor_user_id, action, entity_type, entity_id, after_json, outcome, http_status, ip, created_at) VALUES (?,?,?,?,?,?,'SUCCESS',200,?,?)",
                orgOf.get("autotrust"), admin, "POST /platform/tenants/{id}/suspend", "organization", String.valueOf(orgOf.get("autotrust")),
                "{\"status\":\"SUSPENDED\",\"reason\":\"21 days past due\"}", "198.51.100.24", now.minusDays(4));
        jdbc.update("INSERT INTO audit_log (organization_id, actor_user_id, action, entity_type, entity_id, after_json, outcome, http_status, ip, created_at) VALUES (?,?,?,?,?,?,'SUCCESS',200,?,?)",
                orgOf.get("pawcare"), admin, "POST /platform/tenants/{id}/cancel", "organization", String.valueOf(orgOf.get("pawcare")),
                "{\"status\":\"CANCELLED\",\"reason\":\"Customer closed the second branch and moved to a clinic software\"}", "198.51.100.24", now.minusDays(10));
        jdbc.update("INSERT INTO announcements (audience, severity, title, body_markdown_sanitised, starts_at, ends_at, dismissible, created_by, created_at) VALUES "
                        + "('ALL', 'INFO', ?, ?, ?, ?, b'1', ?, ?), ('ALL', 'WARN', ?, ?, ?, ?, b'1', ?, ?)",
                "Scheduled maintenance on Sunday 2:00–2:30 AM IST", "WiseNquire will be briefly unavailable for a database upgrade. WhatsApp messages received "
                        + "during this window are delivered to your inbox afterwards.", now.minusDays(1), now.plusDays(5), admin, now.minusDays(1),
                "Meta template pricing update", "Meta changed marketing template rates for India and the UAE. Your estimated WhatsApp costs now use the new rates.",
                now.minusDays(60), now.minusDays(30), admin, now.minusDays(60));
        for (int i = 0; i < 3; i++) jdbc.update("INSERT INTO signup_attempts (ip, ip_prefix, email_domain, outcome, at) VALUES (?,?,?,?,?)",
                "198.51.100." + (60 + i), "198.51.100.0/24", "mailinator.com", "RATE_LIMITED", now.minusDays(3).plusMinutes(i));
        System.out.println("Platform history done (impersonation sessions, audit entries, announcements, sign-up attempts)");
    }

    // =========================================================================================== distributions

    /** Day weight: growth over the tenant's life, weekly rhythm, seasons and festivals of the region. */
    private static double dayWeight(LocalDate d, LocalDate from, LocalDate to, Region r) {
        double life = Math.max(1, Duration.between(from.atStartOfDay(), to.atStartOfDay()).toDays());
        double w = 0.55 + 0.9 * (Duration.between(from.atStartOfDay(), d.atStartOfDay()).toDays() / life);
        boolean india = "IN".equals(r.country());
        DayOfWeek dow = d.getDayOfWeek();
        if (india) w *= dow == DayOfWeek.SUNDAY ? 0.55 : dow == DayOfWeek.SATURDAY ? 0.9 : 1;
        else w *= dow == DayOfWeek.FRIDAY ? 0.45 : dow == DayOfWeek.SATURDAY ? 0.85 : 1;
        int m = d.getMonthValue();
        if (india) {
            if (m == 10 || m == 11) w *= 1.35;
            if ("KERALA".equals(r.key()) && (m == 8 || m == 9)) w *= 1.25;
            if (m == 6 || m == 7) w *= 0.85; // monsoon
        } else {
            if (inRange(d, "2025-03-01", "2025-03-29") || inRange(d, "2026-02-18", "2026-03-19")) w *= 0.7; // Ramadan
            if (inRange(d, "2025-03-30", "2025-04-08") || inRange(d, "2026-03-20", "2026-03-29")) w *= 1.3; // Eid
            if (m == 7 || m == 8) w *= 0.75; // summer
            if (m == 11 || m == 12 || m == 1) w *= 1.2; // season
        }
        return w;
    }

    private static boolean inRange(LocalDate d, String a, String b) { return !d.isBefore(LocalDate.parse(a)) && !d.isAfter(LocalDate.parse(b)); }

    /** A time between from and to, in the company's business rhythm, returned on the storage clock. */
    private LocalDateTime sampleTime(Region r, LocalDateTime from, LocalDateTime to, Random rnd) {
        ZoneId zone = ZoneId.of(r.zone());
        LocalDate a = from.toLocalDate(), b = to.toLocalDate();
        long span = Math.max(1, Duration.between(a.atStartOfDay(), b.atStartOfDay()).toDays() + 1);
        for (int tries = 0; tries < 200; tries++) {
            LocalDate day = a.plusDays(rnd.nextInt((int) span));
            if (rnd.nextDouble() * 2.6 > dayWeight(day, a, b, r)) continue;
            int[] hours = {8, 9, 10, 10, 11, 11, 11, 12, 12, 12, 13, 13, 14, 15, 15, 16, 16, 17, 17, 18, 18, 18, 19, 19, 19, 20, 20, 21, 22, 23};
            LocalDateTime t = ZonedDateTime.of(day, LocalTime.of(hours[rnd.nextInt(hours.length)], rnd.nextInt(60), rnd.nextInt(60)), zone)
                    .withZoneSameInstant(SERVER_ZONE).toLocalDateTime();
            if (!t.isBefore(from) && !t.isAfter(to)) return t;
        }
        return between(from, to, rnd.nextDouble());
    }

    /** Stage by age: recent leads are open, older ones closed (converted at the industry's rate, the rest mostly lost). */
    private static StageType stage(long ageDays, double conversion, Random rnd) {
        int x = rnd.nextInt(1000);
        if (ageDays <= 2) return x < 500 ? StageType.OPEN : x < 800 ? StageType.ASSIGNED : StageType.IN_PROGRESS;
        if (ageDays <= 14) {
            if (x < 100) return StageType.OPEN;
            if (x < 250) return StageType.ASSIGNED;
            if (x < 520) return StageType.IN_PROGRESS;
            if (x < 700) return StageType.QUOTATION_PROVIDED;
            if (x < 760) return StageType.QUOTE_APPROVED;
            return x < 760 + conversion * 600 ? StageType.CONVERTED : StageType.LOST;
        }
        if (ageDays <= 45) {
            if (x < 40) return StageType.ASSIGNED;
            if (x < 180) return StageType.IN_PROGRESS;
            if (x < 290) return StageType.QUOTATION_PROVIDED;
            if (x < 330) return StageType.QUOTE_APPROVED;
            return x < 330 + conversion * 1100 ? StageType.CONVERTED : StageType.LOST;
        }
        if (x < 15) return StageType.ASSIGNED;
        if (x < 45) return StageType.IN_PROGRESS;
        if (x < 70) return StageType.QUOTATION_PROVIDED;
        return x < 70 + conversion * 1000 ? StageType.CONVERTED : StageType.LOST;
    }

    /** The statuses a lead passed through to reach its current one. */
    private static List<StageType> path(StageType end) {
        List<StageType> order = List.of(StageType.ASSIGNED, StageType.IN_PROGRESS, StageType.QUOTATION_PROVIDED, StageType.QUOTE_APPROVED, StageType.CONVERTED);
        if (end == StageType.OPEN) return List.of();
        if (end == StageType.LOST) return List.of(StageType.ASSIGNED, StageType.IN_PROGRESS, StageType.LOST);
        return order.subList(0, order.indexOf(end) + 1);
    }

    private static SourceRef weighted(List<SourceRef> list, Random rnd) {
        int total = list.stream().mapToInt(SourceRef::weight).sum();
        int x = rnd.nextInt(total);
        for (SourceRef s : list) { if (x < s.weight()) return s; x -= s.weight(); }
        return list.get(0);
    }

    private static int sourceWeight(String code, Region r) {
        return switch (code) {
            case "WHATSAPP" -> 24;
            case "INBOUND_CALL" -> 12;
            case "DIRECT" -> 6;
            case "WHATSAPP_MARKETING" -> 5;
            case "WEBSITE" -> 9;
            case "INSTAGRAM" -> 8;
            case "JUSTDIAL", "INDIAMART" -> "IN".equals(r.country()) ? 9 : 1;
            case "BAYUT", "PROPERTY_FINDER", "DUBIZZLE" -> "AE".equals(r.country()) ? 14 : 2;
            default -> 8;
        };
    }

    /** Messages per chat: mostly short, a few long; the counts add up to {@code total}. */
    private static int[] lengths(int chats, int total, Random rnd) {
        int[] out = new int[chats];
        if (chats == 0) return out;
        double[] w = new double[chats];
        double sum = 0;
        for (int i = 0; i < chats; i++) { w[i] = 2 + Math.min(80, -Math.log(1 - rnd.nextDouble()) * 7); sum += w[i]; }
        int assigned = 0;
        for (int i = 0; i < chats; i++) { out[i] = Math.max(2, (int) Math.round(w[i] * total / sum)); assigned += out[i]; }
        int i = 0;
        while (assigned != total && i < chats * 50) {
            int k = i % chats;
            if (assigned < total) { out[k]++; assigned++; } else if (out[k] > 2) { out[k]--; assigned--; }
            i++;
        }
        return out;
    }

    // =========================================================================================== helpers

    /**
     * Deliberately NOT a real number: the right calling code followed by zeros where no real mobile number has them
     * (e.g. +91 0000 123456, +971 000 123456). Unique per country; the app's international format check accepts it.
     */
    String fakePhone(String country) {
        int n = phoneCounters.merge(country, 1, Integer::sum) + 100_000;
        return switch (country) {
            case "IN" -> "+910000" + String.format("%06d", n % 1_000_000);
            case "AE" -> "+971000" + String.format("%06d", n % 1_000_000);
            case "SA" -> "+966000" + String.format("%06d", n % 1_000_000);
            case "OM" -> "+96800" + String.format("%06d", n % 1_000_000);
            case "QA" -> "+97400" + String.format("%06d", n % 1_000_000);
            case "BH" -> "+97300" + String.format("%06d", n % 1_000_000);
            default -> "+96500" + String.format("%06d", n % 1_000_000);
        };
    }

    private static String market(String phone) {
        String d = digits(phone);
        if (d.startsWith("91")) return "IN";
        if (d.startsWith("971")) return "AE";
        if (d.startsWith("966")) return "SA";
        if (d.startsWith("965")) return "KW";
        if (d.startsWith("968")) return "OM";
        if (d.startsWith("974")) return "QA";
        return "REST_OF_MIDDLE_EAST";
    }

    private static BigDecimal convert(double inr, String currency) {
        double rate = switch (currency) { case "AED" -> 0.0442; case "SAR" -> 0.0451; case "QAR" -> 0.0437; case "OMR", "BHD" -> 0.00452; case "KWD" -> 0.00369; default -> 1; };
        double v = inr * rate;
        double step = "INR".equals(currency) ? (v > 1000 ? 10 : 1) : (rate < 0.01 ? (v > 100 ? 1 : 0.5) : (v > 100 ? 5 : 1));
        return BigDecimal.valueOf(Math.max(step, Math.round(v / step) * step)).setScale(2, RoundingMode.HALF_UP);
    }

    /** VAT for the Gulf company's country (India keeps the product's GST rate). */
    private static double gulfVat(Region r, double indiaRate) {
        return switch (r.country()) { case "IN" -> indiaRate; case "AE", "OM" -> 5; case "SA" -> 15; case "BH" -> 10; default -> 0; };
    }

    /** A format-valid, fictional GSTIN (state code + PAN + entity + 'Z' + check digit). */
    static String gstinOf(String state, String pan) {
        String body = (state == null ? "29" : state) + pan + "1Z";
        String chars = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ";
        int sum = 0;
        for (int i = 0; i < body.length(); i++) {
            int prod = chars.indexOf(body.charAt(i)) * (i % 2 == 0 ? 1 : 2);
            sum += prod / 36 + prod % 36;
        }
        return body + chars.charAt((36 - sum % 36) % 36);
    }

    private static String gstin(String state, String pan5, int digits4) { return gstinOf(state, pan5 + String.format("%04d", digits4 % 10000) + "F"); }

    private static String pan(String name, Random rnd) {
        String letters = name.toUpperCase(Locale.ROOT).replaceAll("[^A-Z]", "");
        return "AA" + (char) ('A' + rnd.nextInt(26)) + "C" + (letters.isEmpty() ? 'X' : letters.charAt(0));
    }

    private static String b2bName(Object c, Random rnd) {
        String[] a = {"Al Futtaim", "Emirates", "Gulf", "Crescent", "Falcon", "Oasis", "Pinnacle", "Horizon", "Royal", "Silverline", "Coastal", "Sterling", "Apex"};
        String[] b = {"Trading LLC", "General Trading", "Enterprises", "Logistics FZE", "Technologies", "Retail Pvt Ltd", "Foods LLC", "Contracting Co.", "Industries"};
        return a[rnd.nextInt(a.length)] + " " + b[rnd.nextInt(b.length)];
    }

    private static String jobTitle(Random rnd) {
        String[] t = {"Purchase Manager", "Operations Head", "Owner", "Admin Manager", "HR Manager", "Logistics Coordinator", "Managing Director", "Finance Manager"};
        return t[rnd.nextInt(t.length)];
    }

    private static String address(Random rnd) {
        String[] bld = {"Green Valley Apartments", "Al Noor Building", "Palm Residency", "Skyline Heights", "Lake View Towers", "Rose Garden Villas", "City Centre Plaza"};
        return (rnd.nextBoolean() ? "Flat " : "Villa ") + (10 + rnd.nextInt(900)) + ", " + bld[rnd.nextInt(bld.length)];
    }

    private static String countryName(String iso) {
        return switch (iso) { case "IN" -> "India"; case "AE" -> "United Arab Emirates"; case "OM" -> "Oman"; case "SA" -> "Saudi Arabia"; case "QA" -> "Qatar";
            case "BH" -> "Bahrain"; default -> "Kuwait"; };
    }

    private static String pretty(String campaign) {
        String s = campaign.replace('_', ' ');
        return Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }

    private static String pickColor(Random rnd) {
        String[] c = {"#0EA5E9", "#F97316", "#22C55E", "#A855F7", "#EAB308", "#14B8A6", "#F43F5E", "#64748B"};
        return c[rnd.nextInt(c.length)];
    }

    private String docNumber(String type, CompanyRef co, LocalDateTime at, Map<String, Integer> seq) {
        int year = at.atZone(SERVER_ZONE).withZoneSameInstant(ZoneId.of(co.region().zone())).getYear();
        int v = seq.merge(type + "|" + co.id() + "|" + year, 1, Integer::sum);
        return String.format("%s-%d-%d-%06d", type, co.id(), year, v);
    }

    private String uniqueCode(String base, int max) {
        String b = base.length() > max ? base.substring(0, max) : base;
        String c = b;
        for (int i = 2; !codes.add(c); i++) c = b.substring(0, Math.min(b.length(), max - 1)) + i;
        return c;
    }

    private String wamid() {
        byte[] b = new byte[24];
        wamidRnd.nextBytes(b);
        return "wamid.HBgM" + Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    private static LocalDateTime between(LocalDateTime a, LocalDateTime b, double f) {
        if (!b.isAfter(a)) return a;
        return a.plusSeconds((long) (Duration.between(a, b).getSeconds() * Math.max(0, Math.min(1, f))));
    }

    private static LocalDateTime minTime(LocalDateTime a, LocalDateTime b) { return a.isBefore(b) ? a : b; }
    private static LocalDateTime maxTime(LocalDateTime a, LocalDateTime b) { return a.isAfter(b) ? a : b; }
    private static LocalDate minDate(LocalDate a, LocalDate b) { return a.isBefore(b) ? a : b; }

    private void batch(String sql, List<Object[]> rows) {
        for (int i = 0; i < rows.size(); i += BATCH) {
            List<Object[]> chunk = rows.subList(i, Math.min(rows.size(), i + BATCH));
            tx.executeWithoutResult(s -> jdbc.batchUpdate(sql, chunk));
        }
    }

    private long insert(String sql, Object... args) {
        org.springframework.jdbc.support.GeneratedKeyHolder kh = new org.springframework.jdbc.support.GeneratedKeyHolder();
        jdbc.update(con -> {
            var ps = con.prepareStatement(sql, java.sql.Statement.RETURN_GENERATED_KEYS);
            for (int i = 0; i < args.length; i++) ps.setObject(i + 1, args[i]);
            return ps;
        }, kh);
        return kh.getKey() == null ? 0 : kh.getKey().longValue();
    }

    private long nextId(String table) {
        Long max = jdbc.queryForObject("SELECT COALESCE(MAX(id), 0) FROM " + table, Long.class);
        return (max == null ? 0 : max) + 1;
    }

    private String counts() {
        java.util.function.Function<String, Long> c = t -> jdbc.queryForObject("SELECT COUNT(*) FROM " + t, Long.class);
        return "orgs=" + c.apply("organizations") + " users=" + c.apply("users") + " customers=" + c.apply("customers") + " leads=" + c.apply("leads")
                + " conversations=" + c.apply("whatsapp_conversations") + " messages=" + c.apply("whatsapp_messages") + " invoices=" + c.apply("invoices");
    }

    private void writeFiles(Path dir) throws Exception {
        Files.createDirectories(dir);
        List<String> csv = new ArrayList<>();
        csv.add("tenant,persona,email,company,branch,timezone");
        csv.addAll(personas);
        Files.write(dir.resolve("personas.csv"), csv);
        List<String> md = new ArrayList<>();
        md.add("# Logins of the local review database (" + DB + ")");
        md.add("");
        md.add("Generated by RealisticSeed on " + now.toLocalDate() + ". Password for every account: SEED_USER_PASSWORD in deploy/local/.env.local.");
        md.add("Tenant users sign in at http://localhost:4201/login (owners get a login code, shown on screen on this PC); platform users at /platform/login.");
        md.add("");
        md.add("| Tenant | Role | Name | Email |");
        md.add("|---|---|---|---|");
        md.addAll(logins);
        Files.write(dir.resolve("LOGINS.md"), md, StandardCharsets.UTF_8);
        System.out.println("Personas and logins: " + dir.toAbsolutePath());
    }

    private <T> T persist(T entity) { em.persist(entity); return entity; }

    private static String digits(String phone) { return phone == null ? "" : phone.replaceAll("\\D", ""); }
    private static String cut(String s, int n) { return s == null || s.length() <= n ? s : s.substring(0, n); }
    private static boolean isBlank(String s) { return s == null || s.isBlank(); }

    private static String arg(String[] args, String name, String def) {
        for (String a : args) if (a.startsWith(name + "=")) return a.substring(name.length() + 1);
        return def;
    }

    private static String hex(int bytes) {
        byte[] b = new byte[bytes];
        new SecureRandom().nextBytes(b);
        StringBuilder s = new StringBuilder();
        for (byte x : b) s.append(String.format("%02x", x));
        return s.toString();
    }

    private static String sha256(String s) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder out = new StringBuilder();
            for (byte x : d) out.append(String.format("%02x", x));
            return out.toString();
        } catch (Exception e) { throw new IllegalStateException(e); }
    }
}
