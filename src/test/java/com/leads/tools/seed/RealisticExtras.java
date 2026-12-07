package com.leads.tools.seed;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.leads.LeadsSystemApplication;
import com.leads.model.enums.PredefinedLeadField;
import com.leads.service.LanguageDetectionService;
import com.leads.tools.seed.RealisticCatalog.Industry;
import com.leads.tools.seed.RealisticCatalog.TenantSpec;
import com.leads.util.AdTenantCredentialEncryptor;
import com.leads.util.AiCredentialEncryptor;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Second pass over the local review database (wisenquire_saas_database): the data the first seed left empty, so every
 * screen has something to review. Each part fills its tables only while they are still empty, so it can run on the
 * database the owner is already reviewing (seed-local.sh --extras) without touching their edits, and it also runs at
 * the end of a full RealisticSeed. Test scope only: never in the WAR.
 * <ul>
 *   <li>message languages: the app's own detector over every inbound text (the first seed labelled by customer)</li>
 *   <li>lead settings, the 12 built-in lead fields, lead purposes (mandatory field; existing leads get one), custom fields with values</li>
 *   <li>customer history (change log), WhatsApp automations with their run history</li>
 *   <li>AI: provider settings (fake key), branch limits, conversion scores, chat summaries, Arabic translations</li>
 *   <li>Ads: Meta / Google connections (fake credentials), campaigns and ads, daily spend, leads linked to their ad</li>
 *   <li>platform decisions on sign-up email domains</li>
 * </ul>
 */
public final class RealisticExtras {

    private static final ZoneId ZONE = ZoneId.of("Asia/Dubai");
    private static final int BATCH = 2000;

    record Co(long id, long org, String slug, String name, String currency, LocalDateTime created, TenantSpec t, Industry ind) {
        boolean india() { return "INR".equals(currency); }
    }
    record Person(long id, String name) { String first() { return name.split(" ")[0]; } }

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final LanguageDetectionService languages;
    private final LocalDateTime now = LocalDateTime.now(ZONE).withNano(0);
    private final List<Co> companies;
    private final Map<Long, Co> byId;
    private final Map<Long, String> stageOf = new HashMap<>();   // lead_statuses.id -> stage_type
    private final Map<Long, String> userName = new HashMap<>();

    RealisticExtras(ConfigurableApplicationContext ctx) {
        this.jdbc = ctx.getBean(JdbcTemplate.class);
        this.json = ctx.getBean(ObjectMapper.class);
        this.languages = ctx.getBean(LanguageDetectionService.class);
        Map<String, TenantSpec> bySlug = RealisticCatalog.TENANTS.stream().collect(Collectors.toMap(t -> t.domain().replace(".test", ""), t -> t));
        this.companies = jdbc.query("SELECT c.id, c.organization_id, o.slug, c.name, c.currency, c.created_at FROM companies c "
                + "JOIN organizations o ON o.id = c.organization_id ORDER BY c.id", (rs, i) -> {
            TenantSpec t = bySlug.get(rs.getString(3));
            return t == null ? null : new Co(rs.getLong(1), rs.getLong(2), rs.getString(3), rs.getString(4), rs.getString(5),
                    rs.getTimestamp(6).toLocalDateTime(), t, RealisticCatalog.INDUSTRIES.get(t.industry()));
        }).stream().filter(Objects::nonNull).toList();   // companies added by hand during review are left alone
        this.byId = companies.stream().collect(Collectors.toMap(Co::id, c -> c));
        jdbc.query("SELECT id, stage_type FROM lead_statuses", rs -> { stageOf.put(rs.getLong(1), rs.getString(2)); });
        jdbc.query("SELECT id, CONCAT(first_name, ' ', COALESCE(last_name, '')) FROM users", rs -> { userName.put(rs.getLong(1), rs.getString(2).trim()); });
    }

    public static void main(String[] args) {
        Map<String, String> env = System.getenv();
        RealisticSeed.guard(env);
        int exit = 0;
        String[] cli = RealisticSeed.springProperties(env).entrySet().stream().map(e -> "--" + e.getKey() + "=" + e.getValue()).toArray(String[]::new);
        try (ConfigurableApplicationContext ctx = new SpringApplicationBuilder(LeadsSystemApplication.class).web(WebApplicationType.SERVLET).run(cli)) {
            JdbcTemplate jdbc = ctx.getBean(JdbcTemplate.class);
            String db = jdbc.queryForObject("SELECT DATABASE()", String.class);
            if (!RealisticSeed.DB.equals(db)) throw new IllegalStateException("Connected to " + db + "; refusing to write.");
            Long orgs = jdbc.queryForObject("SELECT COUNT(*) FROM organizations", Long.class);
            if (orgs == null || orgs == 0) throw new IllegalStateException("No tenants yet: run seed-local.sh first.");
            new RealisticExtras(ctx).runAll();
        } catch (RuntimeException e) {
            System.err.println("EXTRAS FAILED: " + e.getMessage());
            e.printStackTrace();
            exit = 1;
        }
        System.exit(exit);
    }

    void runAll() {
        long t0 = System.currentTimeMillis();
        part("Message languages (app detector)", null, this::messageLanguages);
        part("Lead settings", "company_lead_settings", this::leadSettings);
        part("Built-in lead fields", "predefined_field_configs", this::predefinedFields);
        part("Lead purposes", "lead_purposes", this::leadPurposes);
        part("Custom fields", "dynamic_field_definitions", this::customFields);
        part("Customer history", "customer_change_logs", this::customerHistory);
        part("Automations", "automations", this::automations);
        part("AI settings and results", "ai_provider_configs", this::ai);
        part("Ads", "ad_account_connections", this::ads);
        part("Sign-up email domains", "disposable_email_domains", this::emailDomains);
        System.out.printf("Extras done in %ds%n", (System.currentTimeMillis() - t0) / 1000);
    }

    private void part(String label, String table, Runnable work) {
        if (table != null) {
            Long rows = jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Long.class);
            if (rows != null && rows > 0) {
                System.out.printf("  %-34s skipped (%s already has %d rows)%n", label, table, rows);
                return;
            }
        }
        long t0 = System.currentTimeMillis();
        String result = run(work);
        System.out.printf("  %-34s %s (%ds)%n", label, result, (System.currentTimeMillis() - t0) / 1000);
    }

    private String lastResult = "";
    private String run(Runnable work) { lastResult = "done"; work.run(); return lastResult; }

    // =========================================================================================== message languages

    /** The app labels only inbound text, with its own heuristic (non-Latin script, else Latin stopwords, else null). */
    private void messageLanguages() {
        Map<String, Optional<String>> cache = new HashMap<>();
        List<Object[]> updates = new ArrayList<>();
        jdbc.query("SELECT id, direction, message_type, body_text, detected_language FROM whatsapp_messages", rs -> {
            String want = null;
            if ("INBOUND".equals(rs.getString(2)) && "TEXT".equals(rs.getString(3)) && rs.getString(4) != null) {
                want = cache.computeIfAbsent(rs.getString(4), b -> Optional.ofNullable(languages.detect(b))).orElse(null);
            }
            if (!Objects.equals(want, rs.getString(5))) updates.add(new Object[]{want, rs.getLong(1)});
        });
        batch("UPDATE whatsapp_messages SET detected_language = ? WHERE id = ?", updates);
        lastResult = updates.size() + " messages relabelled";
    }

    // =========================================================================================== lead settings

    private static final Map<String, Integer> LOST_AFTER_DAYS = Map.of("real_estate", 120, "coaching", 90, "wedding", 180, "solar", 90,
            "interiors", 120, "training", 90, "insurance", 90, "logistics", 90);

    private void leadSettings() {
        List<Object[]> rows = new ArrayList<>();
        for (Co c : companies) {
            List<Long> open = jdbc.queryForList("SELECT id FROM lead_statuses WHERE company_id = ? AND stage_type = 'OPEN' ORDER BY id LIMIT 1", Long.class, c.id());
            boolean auto = Set.of("large", "medium").contains(c.t().size()) && !"LEGACY".equals(c.t().state());
            rows.add(new Object[]{c.id(), auto, auto ? "ROUND_ROBIN" : null, true, open.isEmpty() ? null : open.get(0),
                    LOST_AFTER_DAYS.getOrDefault(c.ind().key(), 60), true, "FIRST_MATCH", ts(c.created().plusDays(2)), ts(c.created().plusDays(2))});
        }
        batch("INSERT INTO company_lead_settings (company_id, auto_assign_enabled, auto_assign_strategy, link_product_enabled, default_status_id, "
                + "customer_lost_after_days, whatsapp_auto_create_lead_enabled, automation_conflict_strategy, created_at, updated_at) VALUES (?,?,?,?,?,?,?,?,?,?)", rows);
        lastResult = rows.size() + " companies";
    }

    private static final Set<String> CLOSING_DATE_INDUSTRIES = Set.of("real_estate", "interiors", "solar", "wedding", "logistics", "insurance",
            "used_cars", "furniture", "coaching", "training");

    private void predefinedFields() {
        List<Object[]> rows = new ArrayList<>();
        for (Co c : companies) {
            for (PredefinedLeadField f : PredefinedLeadField.values()) {
                boolean visible = true, mandatory = false;
                if (f.isLocked()) { visible = true; mandatory = true; }
                else switch (f) {
                    case EMAIL -> { visible = true; mandatory = c.ind().b2b(); }
                    case COMPANY_NAME -> { visible = c.ind().b2b(); mandatory = c.ind().b2b(); }
                    case CLOSING_DATE -> { visible = CLOSING_DATE_INDUSTRIES.contains(c.ind().key()); mandatory = false; }
                    case NATIONALITY, PREFERRED_LANGUAGE -> { visible = !c.india(); mandatory = false; }
                    default -> { visible = true; mandatory = false; }
                }
                rows.add(new Object[]{c.id(), f.name(), visible, mandatory, ts(c.created().plusDays(3)), ts(c.created().plusDays(3))});
            }
        }
        batch("INSERT INTO predefined_field_configs (company_id, field_key, is_visible, is_mandatory, created_at, updated_at) VALUES (?,?,?,?,?,?)", rows);
        lastResult = rows.size() + " field settings";
    }

    /** Three high-potential and two potential purposes per industry; the irrelevant ones are the same everywhere. */
    private static final Map<String, String[]> PURPOSES = Map.ofEntries(
            Map.entry("auto_parts", new String[]{"Spare part purchase", "Car service / repair booking", "Accident repair (insurance claim)", "Price check for a part", "Accessories enquiry"}),
            Map.entry("real_estate", new String[]{"Buy property (end use)", "Buy property (investment)", "Rent apartment / villa", "Property valuation", "Off-plan project information"}),
            Map.entry("fitness", new String[]{"Annual membership", "Personal training", "Ladies-only batch", "Free trial session", "Price comparison"}),
            Map.entry("car_rental", new String[]{"Monthly rental", "Daily / weekly rental", "Chauffeur service", "Corporate fleet quote", "Rate enquiry only"}),
            Map.entry("coaching", new String[]{"Admission for long-term course", "Crash course admission", "Online course enrolment", "Fee structure enquiry", "Scholarship test"}),
            Map.entry("dental", new String[]{"Treatment booking", "Implant / crown consultation", "Braces / aligners consultation", "Check-up and cleaning", "Insurance coverage question"}),
            Map.entry("travel", new String[]{"Holiday package booking", "Visa and tickets", "Group / corporate tour", "Package price comparison", "Destination ideas"}),
            Map.entry("solar", new String[]{"Rooftop installation (home)", "Commercial installation", "Subsidy application help", "Site survey request", "Bill-saving estimate"}),
            Map.entry("furniture", new String[]{"Buy furniture for new home", "Office furniture order", "Custom-made furniture", "Showroom visit", "Price check"}),
            Map.entry("interiors", new String[]{"Full home interior", "Modular kitchen", "Office fit-out", "Design consultation", "Budget estimate"}),
            Map.entry("jewellery", new String[]{"Wedding jewellery purchase", "Gold purchase", "Diamond jewellery", "Old gold exchange", "Rate enquiry"}),
            Map.entry("electronics", new String[]{"Mobile phone purchase", "Laptop / TV purchase", "EMI purchase", "Price check", "Exchange offer"}),
            Map.entry("insurance", new String[]{"New health policy", "Motor insurance", "Group / corporate policy", "Renewal quote", "Claim help"}),
            Map.entry("salon", new String[]{"Bridal package", "Hair treatment booking", "Regular appointment", "Price enquiry", "Membership enquiry"}),
            Map.entry("logistics", new String[]{"Air freight shipment", "Sea freight shipment", "Door-to-door cargo", "Customs clearance", "Rate enquiry"}),
            Map.entry("packers", new String[]{"House shifting (intercity)", "Local house shifting", "Office relocation", "Storage", "Rate enquiry"}),
            Map.entry("used_cars", new String[]{"Buy a used car", "Sell my car", "Car exchange", "Finance enquiry", "Price check"}),
            Map.entry("pet_clinic", new String[]{"Vaccination", "Consultation for illness", "Surgery / procedure", "Grooming", "Pet boarding"}),
            Map.entry("wedding", new String[]{"Full wedding planning", "Destination wedding", "Decor only", "Budget estimate", "Venue suggestions"}),
            Map.entry("training", new String[]{"Course enrolment", "Corporate training", "Certification exam prep", "Course fee enquiry", "Demo class"}));
    private static final String[] IRRELEVANT = {"Job / career enquiry", "Wrong number / spam", "Vendor or sales pitch"};

    private void leadPurposes() {
        int purposes = 0;
        List<Object[]> updates = new ArrayList<>();
        for (Co c : companies) {
            String[] own = PURPOSES.get(c.ind().key());
            Map<String, List<Long>> ids = new HashMap<>();
            int order = 1;
            for (int i = 0; i < own.length + IRRELEVANT.length; i++) {
                String name = i < own.length ? own[i] : IRRELEVANT[i - own.length];
                String cls = i < 3 ? "HIGH_POTENTIAL" : i < own.length ? "POTENTIAL" : "IRRELEVANT";
                long id = insert("INSERT INTO lead_purposes (company_id, purpose_name, description, classification, is_active, sort_order, created_at, updated_at) "
                        + "VALUES (?,?,?,?, b'1', ?,?,?)", c.id(), name, null, cls, order++, ts(c.created()), ts(c.created()));
                ids.computeIfAbsent(cls, k -> new ArrayList<>()).add(id);
                purposes++;
            }
            jdbc.query("SELECT id, status_id FROM leads WHERE company_id = ? AND purpose_id IS NULL", rs -> {
                long lead = rs.getLong(1);
                Random r = new Random(lead * 31 + 7);
                String stage = stageOf.getOrDefault(rs.getLong(2), "OPEN");
                int p = r.nextInt(100);
                String cls = switch (stage) {
                    case "CONVERTED" -> p < 75 ? "HIGH_POTENTIAL" : "POTENTIAL";
                    case "LOST" -> p < 20 ? "IRRELEVANT" : p < 55 ? "HIGH_POTENTIAL" : "POTENTIAL";
                    default -> p < 8 ? "IRRELEVANT" : p < 53 ? "HIGH_POTENTIAL" : "POTENTIAL";
                };
                List<Long> pool = ids.get(cls);
                updates.add(new Object[]{pool.get(r.nextInt(pool.size())), lead});
            }, c.id());
        }
        batch("UPDATE leads SET purpose_id = ? WHERE id = ?", updates);
        lastResult = purposes + " purposes, " + updates.size() + " leads given a purpose";
    }

    /** name, label, type, options (SELECT) or "min-max" (NUMBER). */
    private static final Map<String, String[][]> FIELDS = Map.ofEntries(
            Map.entry("auto_parts", new String[][]{{"vehicle_make", "Vehicle make", "SELECT", "Maruti Suzuki|Hyundai|Toyota|Mahindra|Tata|Honda|Kia"},
                    {"vehicle_year", "Vehicle year", "NUMBER", "2010-2025"}, {"fuel_type", "Fuel type", "SELECT", "Petrol|Diesel|CNG|Electric"}}),
            Map.entry("real_estate", new String[][]{{"budget_range", "Budget", "SELECT", "Below 1M|1M - 2M|2M - 5M|Above 5M"},
                    {"move_in", "Planning to move", "SELECT", "Immediately|1-3 months|3-6 months|Just exploring"}, {"property_use", "Use", "SELECT", "End use|Investment"}}),
            Map.entry("fitness", new String[][]{{"fitness_goal", "Goal", "SELECT", "Weight loss|Muscle gain|General fitness|Rehab / injury"},
                    {"preferred_slot", "Preferred time", "SELECT", "Early morning|Morning|Evening|Late night"}}),
            Map.entry("car_rental", new String[][]{{"rental_type", "Rental type", "SELECT", "Daily|Weekly|Monthly"},
                    {"licence_country", "Driving licence", "SELECT", "Local|GCC|International|India"}}),
            Map.entry("coaching", new String[][]{{"student_class", "Student class", "SELECT", "Class 9|Class 10|Class 11|Class 12|Repeater|Graduate"},
                    {"exam_target", "Target exam", "SELECT", "NEET|JEE|KEAM|IELTS|Other"}}),
            Map.entry("dental", new String[][]{{"treatment_interest", "Treatment", "SELECT", "Cleaning|Root canal|Implant|Braces / aligners|Whitening"},
                    {"has_insurance", "Has dental insurance", "SELECT", "Yes|No"}}),
            Map.entry("travel", new String[][]{{"travel_month", "Travel month", "SELECT", "Jan|Feb|Mar|Apr|May|Jun|Jul|Aug|Sep|Oct|Nov|Dec"},
                    {"travellers", "Travellers", "NUMBER", "1-8"}}),
            Map.entry("solar", new String[][]{{"roof_type", "Roof type", "SELECT", "RCC|Metal sheet|Tiled"},
                    {"monthly_bill", "Monthly electricity bill", "SELECT", "Below 2,000|2,000 - 5,000|5,000 - 10,000|Above 10,000"}}),
            Map.entry("furniture", new String[][]{{"room", "Room", "SELECT", "Living|Bedroom|Dining|Office|Outdoor"},
                    {"style", "Style", "SELECT", "Modern|Classic|Arabic majlis|Minimal"}}),
            Map.entry("interiors", new String[][]{{"property_type", "Property type", "SELECT", "Apartment|Villa|Office|Retail"},
                    {"area_sqft", "Area (sq ft)", "NUMBER", "600-6000"}}),
            Map.entry("jewellery", new String[][]{{"occasion", "Occasion", "SELECT", "Wedding|Engagement|Gift|Investment"},
                    {"metal", "Metal", "SELECT", "Gold 22K|Gold 18K|Diamond|Platinum"}}),
            Map.entry("electronics", new String[][]{{"category", "Category", "SELECT", "Mobile|Laptop|TV|Accessories"},
                    {"payment_mode", "Payment", "SELECT", "Cash|Card|EMI"}}),
            Map.entry("insurance", new String[][]{{"policy_type", "Policy type", "SELECT", "Health|Motor|Life|Travel|Group medical"},
                    {"renewal_month", "Renewal month", "SELECT", "Jan|Feb|Mar|Apr|May|Jun|Jul|Aug|Sep|Oct|Nov|Dec"}}),
            Map.entry("salon", new String[][]{{"service_for", "Service for", "SELECT", "Women|Men|Bride|Kids"},
                    {"preferred_slot", "Preferred time", "SELECT", "Morning|Afternoon|Evening"}}),
            Map.entry("logistics", new String[][]{{"shipment_type", "Shipment", "SELECT", "Air|Sea|Road|Courier"},
                    {"destination_country", "Destination", "SELECT", "India|UAE|Saudi Arabia|UK|USA"}}),
            Map.entry("packers", new String[][]{{"move_type", "Move type", "SELECT", "Local|Intercity|International|Office"},
                    {"house_size", "House size", "SELECT", "1 BHK|2 BHK|3 BHK|Villa"}}),
            Map.entry("used_cars", new String[][]{{"body_type", "Body type", "SELECT", "Hatchback|Sedan|SUV|Pickup"},
                    {"budget_range", "Budget", "SELECT", "Below 30k|30k - 60k|60k - 100k|Above 100k"}}),
            Map.entry("pet_clinic", new String[][]{{"pet_type", "Pet", "SELECT", "Dog|Cat|Bird|Other"},
                    {"visit_reason", "Reason", "SELECT", "Vaccination|Illness|Grooming|Check-up"}}),
            Map.entry("wedding", new String[][]{{"wedding_month", "Wedding month", "SELECT", "Jan|Feb|Mar|Apr|May|Jun|Jul|Aug|Sep|Oct|Nov|Dec"},
                    {"guest_count", "Guests", "SELECT", "Below 100|100 - 300|300 - 600|600+"}}),
            Map.entry("training", new String[][]{{"course_mode", "Mode", "SELECT", "Online|Classroom|Weekend"},
                    {"experience_years", "Work experience", "SELECT", "0-2 years|3-5 years|6-10 years|10+ years"}}));

    private void customFields() {
        int defs = 0;
        List<Object[]> updates = new ArrayList<>();
        for (Co c : companies) {
            String[][] fields = FIELDS.get(c.ind().key());
            LocalDateTime since = c.created().plusDays(30);
            int order = 1;
            for (String[] f : fields) {
                String options = null;
                if ("SELECT".equals(f[2])) {
                    List<Map<String, String>> opts = new ArrayList<>();
                    for (String o : f[3].split("\\|")) opts.add(Map.of("label", o, "value", slug(o)));
                    options = toJson(opts);
                }
                jdbc.update("INSERT INTO dynamic_field_definitions (company_id, module, field_name, field_label, field_type, is_mandatory, is_active, sort_order, "
                        + "grid_width, options_json, placeholder, default_value, regex_validation, created_at, updated_at) VALUES (?, 'LEAD', ?,?,?, b'0', b'1', ?, 6, ?, ?, NULL, NULL, ?, ?)",
                        c.id(), f[0], f[1], f[2], order++, options, "NUMBER".equals(f[2]) ? "e.g. " + f[3].split("-")[0] : null, ts(since), ts(since));
                defs++;
            }
            jdbc.query("SELECT id, created_at FROM leads WHERE company_id = ? AND dynamic_values IS NULL", rs -> {
                long lead = rs.getLong(1);
                if (rs.getTimestamp(2).toLocalDateTime().isBefore(since)) return;     // leads from before the fields existed stay empty
                Random r = new Random(lead * 17 + 3);
                if (r.nextInt(100) >= 85) return;                                      // not every agent fills them in
                Map<String, Object> values = new LinkedHashMap<>();
                for (String[] f : fields) {
                    if (r.nextInt(100) >= 90) continue;
                    if ("SELECT".equals(f[2])) {
                        String[] opts = f[3].split("\\|");
                        values.put(f[0], slug(opts[r.nextInt(opts.length)]));
                    } else {
                        String[] range = f[3].split("-");
                        int lo = Integer.parseInt(range[0]), hi = Integer.parseInt(range[1]);
                        int v = lo + r.nextInt(hi - lo + 1);
                        values.put(f[0], hi > 1000 ? v / 50 * 50 : v);
                    }
                }
                if (!values.isEmpty()) updates.add(new Object[]{toJson(values), lead});
            }, c.id());
        }
        batch("UPDATE leads SET dynamic_values = ? WHERE id = ?", updates);
        lastResult = defs + " fields, values on " + updates.size() + " leads";
    }

    // =========================================================================================== customer history

    private record LeadRow(long id, long customer, String number, LocalDateTime created, String source, long branch, String branchName,
                           Long assignedTo, Long assignedBy, boolean converted, LocalDateTime convertedAt) { }

    private void customerHistory() {
        Map<Long, List<LeadRow>> leadsOf = new HashMap<>();
        jdbc.query("SELECT l.id, l.customer_id, l.lead_number, l.created_at, s.source_name, l.branch_id, b.name, l.assigned_to_id, l.assigned_by_id, "
                + "l.is_converted, l.converted_at FROM leads l LEFT JOIN lead_sources s ON s.id = l.source_id JOIN branches b ON b.id = l.branch_id "
                + "WHERE l.customer_id IS NOT NULL ORDER BY l.created_at, l.id", rs -> {
            leadsOf.computeIfAbsent(rs.getLong(2), k -> new ArrayList<>()).add(new LeadRow(rs.getLong(1), rs.getLong(2), rs.getString(3),
                    rs.getTimestamp(4).toLocalDateTime(), rs.getString(5), rs.getLong(6), rs.getString(7), (Long) rs.getObject(8), (Long) rs.getObject(9),
                    rs.getBoolean(10), rs.getTimestamp(11) == null ? null : rs.getTimestamp(11).toLocalDateTime()));
        });
        List<Object[]> rows = new ArrayList<>();
        String sql = "INSERT INTO customer_change_logs (customer_id, activity_type, title, description, performed_by_id, created_at) VALUES (?,?,?,?,?,?)";
        int[] total = {0};
        jdbc.query("SELECT id, company_id, created_at, email, is_blocked, blocked_at, blocked_by_user_id FROM customers ORDER BY id", rs -> {
            long id = rs.getLong(1);
            Co c = byId.get(rs.getLong(2));
            if (c == null) return;
            List<LeadRow> ls = leadsOf.getOrDefault(id, List.of());
            Random r = new Random(id * 13 + 5);
            LocalDateTime created = rs.getTimestamp(3).toLocalDateTime();
            LeadRow first = ls.isEmpty() ? null : ls.get(0);
            rows.add(new Object[]{id, "CREATED", "Customer Created", first == null ? "Customer added manually."
                    : "Created from a " + Objects.toString(first.source(), "direct") + " enquiry at " + first.branchName() + ".",
                    first == null ? null : first.assignedBy(), ts(created)});
            for (LeadRow l : ls) {
                boolean otherBranch = first != null && l.branch() != first.branch();
                rows.add(new Object[]{id, "LEAD_LINKED", otherBranch ? "New Lead at Another Branch" : "New Lead Created",
                        "Lead " + l.number() + " (" + Objects.toString(l.source(), "Direct") + ") at " + l.branchName() + ".", l.assignedBy(),
                        ts(l.created().plusSeconds(2))});
                if (l.converted() && l.convertedAt() != null) {
                    rows.add(new Object[]{id, "CONVERTED", "Converted", "A lead for this customer was converted (" + l.number() + ").", null, ts(l.convertedAt())});
                }
            }
            String email = rs.getString(4);
            if (email != null && first != null && r.nextInt(100) < 8) {
                LocalDateTime at = min(created.plusDays(1 + r.nextInt(30)).plusHours(r.nextInt(8)), now.minusHours(1));
                rows.add(new Object[]{id, "FIELD_UPDATE", "Customer Updated", "Email: \"\" -> \"" + email + "\"", first.assignedTo(), ts(at)});
            }
            if (first != null && r.nextInt(100) < 5) {
                LeadRow last = ls.get(ls.size() - 1);
                String[] notes = c.ind().notes();
                LocalDateTime at = min(last.created().plusHours(2 + r.nextInt(70)), now.minusMinutes(30));
                rows.add(new Object[]{id, "NOTE", "Note Added", notes[r.nextInt(notes.length)], last.assignedTo(), ts(at)});
            }
            if (rs.getBoolean(5) && rs.getTimestamp(6) != null) {
                rows.add(new Object[]{id, "FIELD_UPDATE", "Customer Blocked", "Blocked: no more WhatsApp messages or new enquiries from this number.",
                        rs.getObject(7), rs.getTimestamp(6)});
            }
            if (rows.size() >= 20_000) { total[0] += rows.size(); batch(sql, rows); rows.clear(); }
        });
        total[0] += rows.size();
        batch(sql, rows);
        lastResult = total[0] + " history entries";
    }

    // =========================================================================================== automations

    private record Auto(String name, String description, String status, String trigger, Map<String, Object> triggerJson,
                        List<Map<String, Object>> actions, int priority, boolean stop, String[] keywords) { }

    private void automations() {
        int autos = 0, runs = 0;
        long nextExec = 1 + Optional.ofNullable(jdbc.queryForObject("SELECT MAX(id) FROM automation_executions", Long.class)).orElse(0L);
        for (Co c : companies) {
            List<Person> mgr = jdbc.query("SELECT u.id, CONCAT(u.first_name, ' ', COALESCE(u.last_name, '')) FROM users u JOIN roles r ON r.id = u.role_id "
                    + "JOIN user_company_mappings m ON m.user_id = u.id WHERE m.company_id = ? AND u.is_active = 1 AND r.role_name IN ('Company Manager', 'Org Admin') "
                    + "ORDER BY r.role_name = 'Company Manager' DESC, u.id LIMIT 1", (rs, i) -> new Person(rs.getLong(1), rs.getString(2).trim()), c.id());
            Map<String, Object> branch = jdbc.queryForMap("SELECT name, COALESCE(address, '') address, COALESCE(city, '') city FROM branches WHERE company_id = ? ORDER BY id LIMIT 1", c.id());
            boolean trial = c.t().trial();
            LocalDateTime created = min(c.created().plusDays(trial ? 1 : 20), now.minusHours(20));
            List<Auto> list = new ArrayList<>();
            List<Map<String, Object>> welcome = new ArrayList<>();
            welcome.add(send("w1", "Welcome message", "Hi {{customer.firstName}} 👋 Thank you for contacting {{business.name}}! Our team will reply in a few minutes. "
                    + "Meanwhile, please tell us what you are looking for."));
            if (!mgr.isEmpty()) welcome.add(Map.of("id", "w2", "type", "ASSIGN_CUSTOMER", "label", "Assign to " + mgr.get(0).first(),
                    "assignToUserId", mgr.get(0).id(), "assignToUserName", mgr.get(0).name()));
            list.add(new Auto("Welcome new chats", "Greets every new WhatsApp chat and hands it to the manager.", "ACTIVE", "NEW_CONVERSATION",
                    Map.of("type", "NEW_CONVERSATION"), welcome, 10, false, null));
            String priceWords = "coaching".equals(c.ind().key()) || "training".equals(c.ind().key()) ? "fee, fees, price, cost" : "price, rate, cost, charges";
            list.add(new Auto("Price enquiry reply", "Answers price questions straight away while an agent prepares the quote.", trial ? "DRAFT" : "ACTIVE", "KEYWORD",
                    Map.of("type", "KEYWORD", "keyword", priceWords, "matchType", "CONTAINS", "caseSensitive", false),
                    List.of(send("p1", "Price reply", "Thanks for asking, {{customer.firstName}}! Prices depend on the exact model and options. "
                            + "Our team is preparing the best price for you and will share it here shortly."), Map.of("id", "p2", "type", "END_AUTOMATION", "label", "End")),
                    20, true, priceWords.split(", ")));
            if (!trial) {
                String address = (branch.get("address") + ", " + branch.get("city")).replaceAll("^, |, $", "");
                list.add(new Auto("Share our location", "Sends the main branch address when a customer asks where we are.", "ACTIVE", "KEYWORD",
                        Map.of("type", "KEYWORD", "keyword", "location, address, where are you, map", "matchType", "CONTAINS", "caseSensitive", false),
                        List.of(send("l1", "Send address", "📍 " + branch.get("name") + "\n" + address + "\nOpen 9:30 AM to 8:00 PM. See you soon!"),
                                Map.of("id", "l2", "type", "END_AUTOMATION", "label", "End")), 30, true, new String[]{"location", "address", "where are you", "map"}));
                list.add(new Auto("Festive offer reply", "Seasonal: switch on during festival offers.", "PAUSED", "KEYWORD",
                        Map.of("type", "KEYWORD", "keyword", "offer, discount", "matchType", "CONTAINS", "caseSensitive", false),
                        List.of(Map.of("id", "f1", "type", "WAIT", "label", "Short pause", "waitDuration", 5, "waitUnit", "SECONDS"),
                                send("f2", "Offer details", "🎉 Our festive offer is on! Ask us for this week's special price, {{customer.firstName}}.")), 40, true, null));
                list.add(new Auto("Collect requirement (draft)", "Asks new enquiries for their requirement before an agent joins.", "DRAFT", "INCOMING_MESSAGE",
                        Map.of("type", "INCOMING_MESSAGE"), List.of(send("d1", "Ask requirement", "Could you share a few details about what you need, so we can help faster?")),
                        90, false, null));
            }
            for (Auto a : list) {
                long id = insert("INSERT INTO automations (company_id, branch_id, name, description, status, trigger_type, trigger_json, conditions_json, actions_json, "
                                + "priority, stop_on_match, trigger_count, success_count, failure_count, created_by_user_id, created_at, updated_at, version) "
                                + "VALUES (?, NULL, ?,?,?,?,?, '[]', ?,?,?, 0, 0, 0, ?,?,?, 0)", c.id(), a.name(), a.description(), a.status(), a.trigger(),
                        toJson(a.triggerJson()), toJson(a.actions()), a.priority(), a.stop(), mgr.isEmpty() ? null : mgr.get(0).id(), ts(created), ts(created));
                autos++;
                if (!"ACTIVE".equals(a.status())) continue;
                long[] next = {nextExec};
                runs += automationRuns(c, id, a, created, next);
                nextExec = next[0];
            }
        }
        lastResult = autos + " automations, " + runs + " runs";
    }

    private static Map<String, Object> send(String id, String label, String text) {
        return Map.of("id", id, "type", "SEND_MESSAGE", "label", label, "messageText", text, "interactiveType", "NONE");
    }

    /** Run history taken from the real inbound messages that would have triggered the automation (last 120 days). */
    private int automationRuns(Co c, long automationId, Auto a, LocalDateTime created, long[] nextExec) {
        LocalDateTime from = max(created, now.minusDays(120));
        int cap = "large".equals(c.t().size()) ? 600 : "medium".equals(c.t().size()) ? 250 : 80;
        List<Object[]> hits;   // at, body, wa id, name, customer id
        if (a.keywords() == null) {
            hits = jdbc.query("SELECT v.created_at, (SELECT m.body_text FROM whatsapp_messages m WHERE m.conversation_id = v.id AND m.direction = 'INBOUND' ORDER BY m.id LIMIT 1), "
                    + "v.customer_wa_id, v.customer_name, l.customer_id FROM whatsapp_conversations v LEFT JOIN leads l ON l.id = v.lead_id "
                    + "WHERE v.company_id = ? AND v.created_at >= ? ORDER BY v.created_at DESC LIMIT " + cap,
                    (rs, i) -> new Object[]{rs.getTimestamp(1).toLocalDateTime(), rs.getString(2), rs.getString(3), rs.getString(4), rs.getObject(5)}, c.id(), ts(from));
        } else {
            String like = Arrays.stream(a.keywords()).map(k -> "LOWER(m.body_text) LIKE ?").collect(Collectors.joining(" OR "));
            List<Object> args = new ArrayList<>(List.of(c.id(), ts(from)));
            for (String k : a.keywords()) args.add("%" + k.toLowerCase(Locale.ROOT) + "%");
            hits = jdbc.query("SELECT m.created_at, m.body_text, v.customer_wa_id, v.customer_name, l.customer_id FROM whatsapp_messages m "
                    + "JOIN whatsapp_conversations v ON v.id = m.conversation_id LEFT JOIN leads l ON l.id = v.lead_id WHERE v.company_id = ? AND m.created_at >= ? "
                    + "AND m.direction = 'INBOUND' AND m.message_type = 'TEXT' AND (" + like + ") ORDER BY m.created_at DESC LIMIT " + cap,
                    (rs, i) -> new Object[]{rs.getTimestamp(1).toLocalDateTime(), rs.getString(2), rs.getString(3), rs.getString(4), rs.getObject(5)}, args.toArray());
        }
        List<Object[]> execs = new ArrayList<>(), steps = new ArrayList<>();
        int ok = 0, failed = 0;
        LocalDateTime last = null;
        for (Object[] h : hits) {
            long exec = nextExec[0]++;
            LocalDateTime at = ((LocalDateTime) h[0]).plusSeconds(1);
            String name = (String) h[3];
            Random r = new Random(exec * 7 + automationId);
            String failure = r.nextInt(100) < 3 ? (r.nextBoolean() ? "WhatsApp API error (131000): Something went wrong. Please try again."
                    : "Meta did not answer in time (timeout); the message was not sent.") : null;
            LocalDateTime t = at;
            steps.add(new Object[]{exec, "TRIGGER", "Trigger: " + a.trigger(), "COMPLETED", ts(t), "Matched inbound message: " + cut((String) h[1], 500)});
            boolean stopped = false;
            for (Map<String, Object> act : a.actions()) {
                if (stopped) break;
                String type = (String) act.get("type"), label = (String) act.get("label");
                t = t.plusSeconds(1 + r.nextInt(2));
                if (failure != null && "SEND_MESSAGE".equals(type)) {
                    steps.add(new Object[]{exec, type, label, "FAILED", ts(t), failure});
                    stopped = true;
                    continue;
                }
                String detail = switch (type) {
                    case "SEND_MESSAGE" -> "Sent: " + cut(render((String) act.get("messageText"), name, c.name()), 500);
                    case "WAIT" -> { t = t.plusSeconds(((Number) act.get("waitDuration")).longValue()); yield "Waited " + act.get("waitDuration") + " second(s)"; }
                    case "ASSIGN_CUSTOMER" -> "Assigned to " + act.get("assignToUserName");
                    default -> "Workflow ended";
                };
                steps.add(new Object[]{exec, type, label, "COMPLETED", ts(t), detail});
            }
            execs.add(new Object[]{exec, automationId, h[4], h[2], name, failure == null ? "COMPLETED" : "FAILED", ts(at), ts(t), failure});
            if (failure == null) ok++; else failed++;
            if (last == null || at.isAfter(last)) last = at;
        }
        batch("INSERT INTO automation_executions (id, automation_id, customer_id, customer_phone, customer_name, status, started_at, completed_at, failure_reason) "
                + "VALUES (?,?,?,?,?,?,?,?,?)", execs);
        batch("INSERT INTO automation_execution_steps (execution_id, node_type, node_label, status, executed_at, detail) VALUES (?,?,?,?,?,?)", steps);
        jdbc.update("UPDATE automations SET trigger_count = ?, success_count = ?, failure_count = ?, last_triggered_at = ? WHERE id = ?",
                ok + failed, ok, failed, last == null ? null : ts(last), automationId);
        return execs.size();
    }

    private static String render(String template, String customerName, String business) {
        String first = customerName == null || customerName.isBlank() ? "" : customerName.trim().split("\\s+")[0];
        return template.replace("{{customer.firstName}}", first).replace("{{business.name}}", business);
    }

    // =========================================================================================== AI

    private static final Map<String, String> ARABIC = Map.of(
            "السلام عليكم", "Peace be upon you (hello)",
            "ممكن ترسل الموقع؟", "Can you send the location?",
            "كم السعر النهائي؟", "What is the final price?",
            "تمام، شكراً", "OK, thanks",
            "إن شاء الله أمر عليكم بكرة", "God willing, I will come by tomorrow");

    private void ai() {
        List<Long> aiCompanies = jdbc.queryForList("SELECT DISTINCT company_id FROM ai_call_usage WHERE company_id IS NOT NULL", Long.class);
        AiCredentialEncryptor keys = new AiCredentialEncryptor();
        int configs = 0, scores = 0, summaries = 0, translations = 0;
        for (Long companyId : aiCompanies) {
            Co c = byId.get(companyId);
            if (c == null) continue;
            LocalDateTime since = min(c.created().plusDays(45), now.minusDays(30));
            Long fallbackUser = jdbc.queryForObject("SELECT o.owner_user_id FROM organizations o WHERE o.id = ?", Long.class, c.org());
            List<Long> branches = jdbc.queryForList("SELECT id FROM branches WHERE company_id = ? ORDER BY id", Long.class, c.id());
            boolean big = "large".equals(c.t().size());
            for (Long b : branches) {
                jdbc.update("INSERT INTO ai_provider_configs (company_id, branch_id, provider, model_name, api_key, is_active, is_selected, version, created_at, updated_at) "
                        + "VALUES (?,?, 'OPENAI', 'gpt-4o-mini', ?, b'1', b'1', 0, ?, ?)", c.id(), b, keys.convertToDatabaseColumn("sk-local-review-NOT-A-REAL-KEY-" + b),
                        ts(since), ts(since));
                jdbc.update("INSERT INTO ai_branch_settings (branch_id, company_id, daily_request_cap, monthly_request_cap, monthly_token_cap, notify_threshold_percent, "
                        + "version, created_at, updated_at) VALUES (?,?,?,?,?, 80, 0, ?, ?)", b, c.id(), big ? 400 : 200, big ? 6000 : 3000, big ? 8_000_000L : 5_000_000L,
                        ts(since), ts(since));
                configs++;
            }
            jdbc.update("INSERT INTO ai_model_rates (company_id, provider, model_name, input_per_million, output_per_million) VALUES "
                    + "(?, 'OPENAI', 'gpt-4o-mini', 0.15, 0.60), (?, 'OPENAI', 'gpt-4o', 2.50, 10.00)", c.id(), c.id());
            scores += scores(c, since, fallbackUser);
            summaries += summaries(c, since, fallbackUser);
            translations += translations(c, since, fallbackUser);
        }
        lastResult = configs + " branches set up, " + scores + " lead scores, " + summaries + " chat summaries, " + translations + " translations";
    }

    private int scores(Co c, LocalDateTime since, Long fallbackUser) {
        List<Object[]> rows = new ArrayList<>();
        Set<Long> seen = new HashSet<>();
        jdbc.query("SELECT l.id, l.status_id, l.assigned_to_id, v.id, v.assigned_agent_id, v.last_message_at, "
                + "(SELECT COUNT(*) FROM whatsapp_messages m WHERE m.conversation_id = v.id), "
                + "(SELECT GROUP_CONCAT(m.body_text ORDER BY m.id DESC SEPARATOR '\\n') FROM whatsapp_messages m WHERE m.conversation_id = v.id AND m.direction = 'INBOUND' AND m.message_type = 'TEXT') "
                + "FROM leads l JOIN whatsapp_conversations v ON v.lead_id = l.id WHERE l.company_id = ? AND v.last_message_at >= ? ORDER BY v.last_message_at DESC LIMIT 300", rs -> {
            String stage = stageOf.getOrDefault(rs.getLong(2), "OPEN");
            if (Set.of("CONVERTED", "LOST").contains(stage) || !seen.add(rs.getLong(1))) return;
            Random r = new Random(rs.getLong(1) * 11);
            int base = switch (stage) { case "QUOTE_APPROVED" -> 75; case "QUOTATION_PROVIDED" -> 60; case "IN_PROGRESS" -> 42; case "ASSIGNED" -> 28; default -> 18; };
            int score = Math.min(97, base + r.nextInt(22));
            String strength = score < 20 ? "VERY_LOW" : score < 40 ? "LOW" : score < 60 ? "MEDIUM" : score < 80 ? "HIGH" : "VERY_HIGH";
            String urgency = score > 70 ? "HIGH" : score > 45 ? "MEDIUM" : "LOW";
            List<String> said = rs.getString(8) == null ? List.of() : Arrays.stream(rs.getString(8).split("\n")).distinct().limit(2).toList();
            boolean budget = said.stream().anyMatch(s -> s.toLowerCase(Locale.ROOT).matches(".*(price|rate|cost|fee|discount|budget|emi|السعر).*"));
            String responsiveness = score > 65 ? "Replies within minutes" : score > 40 ? "Replies within a few hours" : "Slow to reply";
            List<String> objections = score < 45 ? List.of("Comparing prices with other shops") : score < 65 ? List.of("Wants to discuss with family first") : List.of();
            String rationale = switch (strength) {
                case "VERY_HIGH", "HIGH" -> "The customer is engaged and asking specific questions about price and availability. A quotation has been discussed and the replies are quick. Follow up today to close.";
                case "MEDIUM" -> "The customer showed clear interest but has not committed yet. They are still comparing options. A call with a firm offer could move this forward.";
                default -> "Only a first enquiry so far, with slow or short replies. No budget or timeline shared yet. Keep in touch with a light follow-up.";
            };
            Long by = rs.getObject(5) != null ? rs.getLong(5) : rs.getObject(3) != null ? rs.getLong(3) : fallbackUser;
            LocalDateTime at = min(rs.getTimestamp(6).toLocalDateTime().plusMinutes(5 + r.nextInt(240)), now.minusMinutes(5));
            Map<String, Object> signals = new LinkedHashMap<>();
            signals.put("responsiveness", responsiveness);
            signals.put("budgetMentioned", budget);
            signals.put("objections", objections);
            signals.put("buyingIntentPhrases", said);
            rows.add(new Object[]{rs.getLong(1), c.id(), score, strength, urgency, rationale, toJson(signals), rs.getInt(7), rs.getLong(4), by, ts(at), ts(at), ts(at)});
        }, c.id(), ts(since));
        batch("INSERT INTO lead_conversion_scores (lead_id, company_id, score, strength_label, urgency_label, rationale, signals_json, based_on_message_count, "
                + "based_on_conversation_id, provider, model_name, generated_by_user_id, generated_at, created_at, updated_at) VALUES (?,?,?,?,?,?,?,?,?, 'OPENAI', 'gpt-4o-mini', ?,?,?,?)", rows);
        return rows.size();
    }

    private int summaries(Co c, LocalDateTime since, Long fallbackUser) {
        List<Object[]> rows = new ArrayList<>();
        jdbc.query("SELECT v.id, v.customer_name, v.assigned_agent_id, v.last_message_at, l.status_id, "
                + "(SELECT COUNT(*) FROM whatsapp_messages m WHERE m.conversation_id = v.id) n, "
                + "(SELECT m.body_text FROM whatsapp_messages m WHERE m.conversation_id = v.id AND m.direction = 'INBOUND' AND m.message_type = 'TEXT' ORDER BY m.id LIMIT 1), "
                + "(SELECT m.body_text FROM whatsapp_messages m WHERE m.conversation_id = v.id AND m.direction = 'INBOUND' AND m.message_type = 'TEXT' ORDER BY m.id DESC LIMIT 1) "
                + "FROM whatsapp_conversations v LEFT JOIN leads l ON l.id = v.lead_id WHERE v.company_id = ? AND v.last_message_at >= ? "
                + "HAVING n >= 6 ORDER BY v.last_message_at DESC LIMIT 250", rs -> {
            Random r = new Random(rs.getLong(1) * 19);
            String customer = Objects.toString(rs.getString(2), "The customer");
            Long agentId = rs.getObject(3) != null ? rs.getLong(3) : fallbackUser;
            String agent = userName.getOrDefault(agentId, "the team").split(" ")[0];
            String stage = rs.getObject(5) == null ? "OPEN" : stageOf.getOrDefault(rs.getLong(5), "OPEN");
            String progress = switch (stage) {
                case "QUOTATION_PROVIDED" -> agent + " sent a quotation and is waiting for the customer's decision.";
                case "QUOTE_APPROVED" -> "The customer approved the quotation; " + agent + " is arranging the next steps.";
                case "CONVERTED" -> "The deal was closed and the customer was thanked.";
                case "LOST" -> "The enquiry was marked lost.";
                case "IN_PROGRESS" -> agent + " shared details and is discussing the requirement.";
                default -> agent + " replied with the basic details; no quotation yet.";
            };
            String next = switch (stage) {
                case "QUOTATION_PROVIDED" -> "Call to confirm the quotation.";
                case "QUOTE_APPROVED" -> "Confirm the date and collect the advance.";
                case "CONVERTED" -> "Ask for a review and offer a follow-up service.";
                case "LOST" -> "No action needed; re-engage during the next offer.";
                default -> "Send a quotation and follow up within 24 hours.";
            };
            String summary = customer + " first wrote: \"" + cut(rs.getString(7), 160) + "\". " + progress
                    + (rs.getString(8) != null && !Objects.equals(rs.getString(7), rs.getString(8)) ? " Latest message from the customer: \"" + cut(rs.getString(8), 160) + "\"." : "")
                    + " Next step: " + next;
            LocalDateTime at = min(rs.getTimestamp(4).toLocalDateTime().plusMinutes(3 + r.nextInt(600)), now.minusMinutes(5));
            rows.add(new Object[]{rs.getLong(1), c.id(), summary, rs.getInt(6), agentId, ts(at), ts(at)});
        }, c.id(), ts(since));
        batch("INSERT INTO whatsapp_conversation_summaries (conversation_id, company_id, summary_text, based_on_message_count, provider, model_name, "
                + "generated_by_user_id, created_at, updated_at) VALUES (?,?,?,?, 'OPENAI', 'gpt-4o-mini', ?,?,?)", rows);
        return rows.size();
    }

    private int translations(Co c, LocalDateTime since, Long fallbackUser) {
        List<Object[]> rows = new ArrayList<>();
        jdbc.query("SELECT m.id, m.body_text, m.created_at, v.assigned_agent_id FROM whatsapp_messages m JOIN whatsapp_conversations v ON v.id = m.conversation_id "
                + "WHERE v.company_id = ? AND m.detected_language = 'ar' AND m.created_at >= ? ORDER BY m.created_at DESC LIMIT 200", rs -> {
            String english = ARABIC.get(rs.getString(2));
            if (english == null) return;
            Random r = new Random(rs.getLong(1));
            LocalDateTime at = min(rs.getTimestamp(3).toLocalDateTime().plusMinutes(1 + r.nextInt(90)), now.minusMinutes(1));
            rows.add(new Object[]{rs.getLong(1), c.id(), english, rs.getObject(4) != null ? rs.getLong(4) : fallbackUser, ts(at)});
        }, c.id(), ts(since));
        batch("INSERT INTO whatsapp_message_translations (message_id, company_id, source_language, translated_text, provider, model_name, generated_by_user_id, created_at) "
                + "VALUES (?,?, 'ar', ?, 'OPENAI', 'gpt-4o-mini', ?, ?)", rows);
        return rows.size();
    }

    // =========================================================================================== Ads

    /** Typical cost per lead in INR by industry (ad spend / leads), and INR per unit of each company currency. */
    private static final Map<String, Integer> CPL_INR = Map.ofEntries(Map.entry("auto_parts", 180), Map.entry("real_estate", 900), Map.entry("fitness", 250),
            Map.entry("car_rental", 400), Map.entry("coaching", 300), Map.entry("dental", 350), Map.entry("travel", 500), Map.entry("solar", 700),
            Map.entry("furniture", 450), Map.entry("interiors", 900), Map.entry("jewellery", 400), Map.entry("electronics", 200), Map.entry("insurance", 500),
            Map.entry("salon", 150), Map.entry("logistics", 600), Map.entry("packers", 300), Map.entry("used_cars", 600), Map.entry("pet_clinic", 200),
            Map.entry("wedding", 1200), Map.entry("training", 350));
    private static final Map<String, Double> INR_PER = Map.of("INR", 1.0, "AED", 22.7, "SAR", 22.2, "QAR", 22.9, "OMR", 216.0, "BHD", 221.0, "KWD", 271.0);

    private record AdRef(long id, String provider, LocalDate start, LocalDate end) { }

    private void ads() {
        AdTenantCredentialEncryptor enc = new AdTenantCredentialEncryptor();
        int connections = 0, ads = 0, insights = 0, linked = 0;
        for (Co c : companies) {
            if (c.t().trial()) continue;
            Map<String, List<String>> sourcesBy = new HashMap<>();
            for (String s : jdbc.queryForList("SELECT DISTINCT s.source_name FROM leads l JOIN lead_sources s ON s.id = l.source_id WHERE l.company_id = ? "
                    + "AND s.source_name IN ('Facebook Ads', 'Instagram Ads', 'Google Ads')", String.class, c.id())) {
                sourcesBy.computeIfAbsent(s.startsWith("Google") ? "GOOGLE" : "META", k -> new ArrayList<>()).add(s);
            }
            if (sourcesBy.isEmpty()) continue;
            Random r = new Random(c.id() * 101);
            List<String> products = jdbc.queryForList("SELECT product_name FROM product_masters WHERE company_id = ? ORDER BY id", String.class, c.id());
            if (products.isEmpty()) products = List.of(c.ind().label());
            LocalDateTime lastLead = jdbc.queryForObject("SELECT MAX(created_at) FROM leads WHERE company_id = ?", LocalDateTime.class, c.id());
            LocalDateTime lastSync = min(now.minusHours(2), lastLead == null ? now.minusHours(2) : lastLead.plusDays(1));
            LocalDate from = max(c.created(), now.minusMonths(18)).toLocalDate();
            LocalDate today = now.toLocalDate();
            boolean live = Set.of("ACTIVE", "LEGACY").contains(c.t().state());
            for (Map.Entry<String, List<String>> e : sourcesBy.entrySet()) {
                String provider = e.getKey();
                long conn;
                if ("META".equals(provider)) {
                    conn = insert("INSERT INTO ad_account_connections (company_id, branch_id, provider, external_account_id, display_name, is_active, access_token, app_id, "
                                    + "last_sync_at, last_sync_status, created_at, updated_at) VALUES (?, NULL, 'META', ?, ?, ?, ?, ?, ?, 'SUCCESS', ?, ?)", c.id(),
                            "act_" + (100_000_000_000L + Math.abs(r.nextLong() % 900_000_000_000L)), c.name() + " - Meta Ads", live,
                            enc.convertToDatabaseColumn("local-review-meta-token-" + c.id()), "1095" + (100_000_000 + r.nextInt(900_000_000)),
                            ts(lastSync), ts(from.atTime(10, 0)), ts(lastSync));
                } else {
                    conn = insert("INSERT INTO ad_account_connections (company_id, branch_id, provider, external_account_id, display_name, is_active, google_developer_token, "
                                    + "google_client_id, google_client_secret, google_refresh_token, last_sync_at, last_sync_status, created_at, updated_at) "
                                    + "VALUES (?, NULL, 'GOOGLE', ?, ?, ?, ?, ?, ?, ?, ?, 'SUCCESS', ?, ?)", c.id(),
                            String.format("%03d-%03d-%04d", 100 + r.nextInt(900), r.nextInt(1000), r.nextInt(10000)), c.name() + " - Google Ads", live,
                            enc.convertToDatabaseColumn("local-review-dev-token-" + c.id()), "000000000000-localreview" + c.id() + ".apps.googleusercontent.com",
                            enc.convertToDatabaseColumn("local-review-client-secret-" + c.id()), enc.convertToDatabaseColumn("local-review-refresh-token-" + c.id()),
                            ts(lastSync), ts(from.atTime(10, 0)), ts(lastSync));
                }
                connections++;
                // Campaigns one after another (30-75 days each), two ads per campaign.
                List<AdRef> refs = new ArrayList<>();
                LocalDate start = from;
                DateTimeFormatter month = DateTimeFormatter.ofPattern("MMM yyyy", Locale.ENGLISH);
                while (!start.isAfter(today)) {
                    LocalDate end = start.plusDays(30 + r.nextInt(46));
                    boolean current = !end.isBefore(today);
                    String product = products.get(r.nextInt(products.size()));
                    String campaignName = product + " - " + start.format(month);
                    String campaignId = "META".equals(provider) ? "12021" + (1_000_000_000L + Math.abs(r.nextLong() % 9_000_000_000L)) : String.valueOf(20_000_000_000L + Math.abs(r.nextLong() % 9_000_000_000L));
                    String[] kinds = "META".equals(provider) ? new String[]{"Lead form", "Click to WhatsApp"} : new String[]{"Search", "Performance Max"};
                    String status = !live ? "PAUSED" : current ? "ACTIVE" : ChronoUnit.DAYS.between(end, today) < 30 ? "PAUSED" : "ARCHIVED";
                    for (int k = 0; k < 2; k++) {
                        String adId = "META".equals(provider) ? "12021" + (1_000_000_000L + Math.abs(r.nextLong() % 9_000_000_000L)) : String.valueOf(600_000_000_000L + Math.abs(r.nextLong() % 99_000_000_000L));
                        String objective = "META".equals(provider) ? (k == 0 ? "OUTCOME_LEADS" : "OUTCOME_ENGAGEMENT") : (k == 0 ? "SEARCH" : "PERFORMANCE_MAX");
                        long id = insert("INSERT INTO ads (company_id, branch_id, connection_id, provider, external_ad_id, external_campaign_id, external_adset_id, ad_name, "
                                        + "campaign_name, adset_name, status, objective, created_at, updated_at) VALUES (?, NULL, ?,?,?,?,?,?,?,?,?,?,?,?)", c.id(), conn, provider, adId,
                                campaignId, "META".equals(provider) ? campaignId.substring(0, 10) + k : null, kinds[k] + " - " + product, campaignName,
                                "META".equals(provider) ? (c.india() ? "Kerala / South India, 25-55" : "UAE & GCC, 25-55") : null, status, objective,
                                ts(start.atTime(9, 30)), ts(min(end.atTime(23, 0), lastSync)));
                        refs.add(new AdRef(id, provider, start, current ? today : end));
                        ads++;
                    }
                    start = end.plusDays(1);
                }
                // Leads from these sources get the ad that was running that day.
                Map<Long, Map<LocalDate, Integer>> perAdDay = new HashMap<>();
                List<Object[]> links = new ArrayList<>();
                String in = e.getValue().stream().map(s -> "?").collect(Collectors.joining(","));
                List<Object> args = new ArrayList<>(List.of(c.id()));
                args.addAll(e.getValue());
                jdbc.query("SELECT l.id, l.created_at FROM leads l JOIN lead_sources s ON s.id = l.source_id WHERE l.company_id = ? AND l.ad_id IS NULL AND s.source_name IN (" + in + ")", rs -> {
                    LocalDate d = rs.getTimestamp(2).toLocalDateTime().toLocalDate();
                    List<AdRef> running = refs.stream().filter(a -> !d.isBefore(a.start()) && !d.isAfter(a.end())).toList();
                    if (running.isEmpty()) return;
                    AdRef ad = running.get((int) (rs.getLong(1) % running.size()));
                    links.add(new Object[]{ad.id(), rs.getLong(1)});
                    perAdDay.computeIfAbsent(ad.id(), k -> new HashMap<>()).merge(d, 1, Integer::sum);
                }, args.toArray());
                batch("UPDATE leads SET ad_id = ? WHERE id = ?", links);
                linked += links.size();
                // Daily spend: what those leads cost plus the days without a lead.
                double cpl = CPL_INR.getOrDefault(c.ind().key(), 400), rate = INR_PER.getOrDefault(c.currency(), 1.0);
                List<Object[]> rows = new ArrayList<>();
                for (AdRef a : refs) {
                    Map<LocalDate, Integer> days = perAdDay.getOrDefault(a.id(), Map.of());
                    for (LocalDate d = a.start(); !d.isAfter(a.end()); d = d.plusDays(1)) {
                        double inr = days.getOrDefault(d, 0) * cpl * (0.7 + r.nextDouble() * 0.6) + cpl * 0.4 * (0.6 + r.nextDouble() * 0.8);
                        long impressions = Math.round(inr / (120 + r.nextInt(100)) * 1000);
                        long clicks = Math.round(impressions * (0.008 + r.nextDouble() * 0.014));
                        rows.add(new Object[]{a.id(), d, BigDecimal.valueOf(inr / rate).setScale(2, RoundingMode.HALF_UP), c.currency(), impressions, clicks,
                                ts(d.plusDays(1).atTime(3, 0)), ts(d.plusDays(1).atTime(3, 0))});
                    }
                }
                batch("INSERT INTO ad_insights (ad_id, stat_date, spend, currency, impressions, clicks, created_at, updated_at) VALUES (?,?,?,?,?,?,?,?)", rows);
                insights += rows.size();
            }
        }
        lastResult = connections + " connections, " + ads + " ads, " + insights + " daily spend rows, " + linked + " leads linked to their ad";
    }

    // =========================================================================================== platform

    private void emailDomains() {
        Object[][] rows = {
                {"33mail.com", false, "Allowed: alias service used by a real customer (ticket from Shubh Vivah's owner)."},
                {"anonaddy.me", false, "Allowed: privacy alias service, the sign-ups were genuine businesses."},
                {"instant-inbox.xyz", true, "Blocked: 14 throw-away trial sign-ups in one week."},
                {"mailbox-temp.in", true, "Blocked: disposable inbox seen in trial abuse."},
                {"quick-temp-mail.net", true, "Blocked: disposable inbox."},
                {"tempmail-ae.com", true, "Blocked: disposable inbox (UAE trial abuse)."}};
        List<Object[]> batchRows = new ArrayList<>();
        int i = 0;
        for (Object[] r : rows) batchRows.add(new Object[]{r[0], r[1], r[2], ts(now.minusDays(90 - 12L * i++))});
        batch("INSERT INTO disposable_email_domains (domain, blocked, note, created_at) VALUES (?,?,?,?)", batchRows);
        lastResult = rows.length + " platform decisions";
    }

    // =========================================================================================== helpers

    private static String slug(String s) { return s.trim().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "_").replaceAll("^_+|_+$", ""); }

    private static String cut(String s, int max) { return s == null ? "" : s.length() <= max ? s : s.substring(0, max - 1) + "…"; }

    private static LocalDateTime min(LocalDateTime a, LocalDateTime b) { return a.isBefore(b) ? a : b; }

    private static LocalDateTime max(LocalDateTime a, LocalDateTime b) { return a.isAfter(b) ? a : b; }

    private static Timestamp ts(LocalDateTime t) { return t == null ? null : Timestamp.valueOf(t); }

    private String toJson(Object o) {
        try { return json.writeValueAsString(o); } catch (Exception e) { throw new IllegalStateException(e); }
    }

    private void batch(String sql, List<Object[]> rows) {
        for (int i = 0; i < rows.size(); i += BATCH) jdbc.batchUpdate(sql, rows.subList(i, Math.min(rows.size(), i + BATCH)));
    }

    private long insert(String sql, Object... args) {
        org.springframework.jdbc.support.GeneratedKeyHolder keys = new org.springframework.jdbc.support.GeneratedKeyHolder();
        jdbc.update(con -> {
            var ps = con.prepareStatement(sql, java.sql.Statement.RETURN_GENERATED_KEYS);
            for (int i = 0; i < args.length; i++) ps.setObject(i + 1, args[i]);
            return ps;
        }, keys);
        return Objects.requireNonNull(keys.getKey()).longValue();
    }
}
