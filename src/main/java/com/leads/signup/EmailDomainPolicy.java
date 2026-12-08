package com.leads.signup;

import com.leads.platform.settings.PlatformSetting;
import com.leads.platform.settings.PlatformSettings;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import javax.naming.directory.Attribute;
import javax.naming.directory.InitialDirContext;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Hashtable;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Module 20 P2 (Step 6.9a) item 3: may this email domain sign up? Blocked: the bundled disposable-domain list
 * ({@code signup/disposable-domains.txt}) and platform overrides ({@code disposable_email_domains}, which can also allow
 * a listed domain), and a domain with neither an MX nor an A record. The DNS lookup is an external call: never made
 * with a transaction open. If DNS itself fails, the domain is allowed (and the caller records it) rather than
 * blocking real customers. {@code app.signup.mx-check=false} skips DNS (tests).
 */
@Slf4j
@Component
public class EmailDomainPolicy {

    public enum Verdict { ALLOWED, DISPOSABLE, NO_MAIL_SERVER, DNS_UNAVAILABLE }

    private final JdbcTemplate jdbc;
    private final boolean mxCheck;
    private final Set<String> bundled;
    private PlatformSettings settings;

    public EmailDomainPolicy(JdbcTemplate jdbc, @Value("${app.signup.mx-check:true}") boolean mxCheck) {
        this.jdbc = jdbc;
        this.mxCheck = mxCheck;
        this.bundled = load();
    }

    /** Module 21 P3: the console may override the MX check (optional, so unit tests need no settings). */
    @Autowired(required = false)
    public void setSettings(PlatformSettings settings) { this.settings = settings; }

    boolean mxCheck() { return settings == null ? mxCheck : settings.boolValue(PlatformSetting.SIGNUP_MX_CHECK, mxCheck); }

    static Set<String> load() {
        Set<String> out = new HashSet<>();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(new ClassPathResource("signup/disposable-domains.txt").getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) {
                String d = line.trim().toLowerCase(Locale.ROOT);
                if (!d.isEmpty() && !d.startsWith("#")) out.add(d);
            }
        } catch (Exception e) {
            log.error("Could not read signup/disposable-domains.txt", e);
        }
        return out;
    }

    public static String domainOf(String email) {
        int at = email == null ? -1 : email.lastIndexOf('@');
        return at < 0 ? "" : email.substring(at + 1).trim().toLowerCase(Locale.ROOT);
    }

    /** The list decision only (no DNS). A sub-domain of a listed domain counts as listed. */
    public boolean disposable(String domain) {
        List<Map<String, Object>> override = jdbc.queryForList("SELECT blocked FROM disposable_email_domains WHERE domain = ?", domain);
        if (!override.isEmpty()) {
            Object b = override.get(0).get("blocked");
            return Boolean.TRUE.equals(b) || (b instanceof Number n && n.intValue() == 1);
        }
        for (String d = domain; d.contains("."); d = d.substring(d.indexOf('.') + 1)) if (bundled.contains(d)) return true;
        return false;
    }

    public Verdict check(String email) {
        String domain = domainOf(email);
        if (domain.isEmpty()) return Verdict.NO_MAIL_SERVER;
        if (disposable(domain)) return Verdict.DISPOSABLE;
        if (!mxCheck()) return Verdict.ALLOWED;
        try {
            Hashtable<String, String> env = new Hashtable<>();
            env.put("java.naming.factory.initial", "com.sun.jndi.dns.DnsContextFactory");
            env.put("com.sun.jndi.dns.timeout.initial", "2000");
            env.put("com.sun.jndi.dns.timeout.retries", "1");
            InitialDirContext dns = new InitialDirContext(env);
            try {
                // One query per type: asking JNDI for several types at once sends a single ANY query, which many
                // resolvers answer with nothing (RFC 8482), so every domain looked like it had no mail server.
                for (String type : new String[]{"MX", "A", "AAAA"}) {
                    Attribute a = dns.getAttributes(domain, new String[]{type}).get(type);
                    if (a != null && a.size() > 0) return Verdict.ALLOWED;
                }
                return Verdict.NO_MAIL_SERVER;
            } finally {
                dns.close();
            }
        } catch (javax.naming.NameNotFoundException e) {
            return Verdict.NO_MAIL_SERVER;
        } catch (Exception e) {
            log.warn("DNS lookup for {} failed: {}", domain, e.getMessage());
            return Verdict.DNS_UNAVAILABLE;
        }
    }

    int bundledSize() { return bundled.size(); }
}
