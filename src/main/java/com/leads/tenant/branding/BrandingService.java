package com.leads.tenant.branding;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.leads.flags.FeatureFlag;
import com.leads.flags.FeatureFlags;
import com.leads.tenant.logo.LogoService;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Module 24 (Step 8.2): pre-login display branding by organization slug. Only display fields; never status, plan or
 * counts. An unknown slug, an organization without flag branding.runtime, or one that is not usable (suspended,
 * cancelled, inactive) gets the same default brand, so the answer never tells whether a tenant exists. Cached 5 min.
 */
@Service
@RequiredArgsConstructor
public class BrandingService {

    /** What the login page shows; null fields = the default brand's. */
    public record Branding(String displayName, String logoUrl, String primaryColor, String accentColor, String loginMessage) { }

    public static final Branding DEFAULT = new Branding(null, null, null, null, null);

    private final JdbcTemplate jdbc;
    private final FeatureFlags flags;
    private final LogoService logos;
    private final Cache<String, Branding> cache = Caffeine.newBuilder().expireAfterWrite(Duration.ofMinutes(5)).maximumSize(10_000).build();

    public Branding forSlug(String rawSlug) {
        String slug = rawSlug == null ? "" : rawSlug.trim().toLowerCase(Locale.ROOT);
        if (!slug.matches("[a-z0-9][a-z0-9-]{0,62}")) return DEFAULT;
        return cache.get(slug, this::load);
    }

    public void evict(String slug) { if (slug != null) cache.invalidate(slug.toLowerCase(Locale.ROOT)); }

    private Branding load(String slug) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT id, name, display_name, primary_color, accent_color, login_message, logo_url, logo_key, logo_hash, "
                + "status, is_active, deleted_at FROM organizations WHERE slug = ?", slug);
        if (rows.isEmpty()) return DEFAULT;
        Map<String, Object> o = rows.get(0);
        long id = ((Number) o.get("id")).longValue();
        boolean active = Boolean.TRUE.equals(o.get("is_active")) || (o.get("is_active") instanceof Number n && n.intValue() == 1);
        String status = String.valueOf(o.get("status"));
        if (!active || o.get("deleted_at") != null || "SUSPENDED".equals(status) || "CANCELLED".equals(status)) return DEFAULT;
        if (!flags.isOn(FeatureFlag.BRANDING_RUNTIME, id)) return DEFAULT;
        String name = o.get("display_name") != null ? (String) o.get("display_name") : (String) o.get("name");
        String logo = logos.display(LogoService.Kind.ORGANIZATION, id, id, null, (String) o.get("logo_key"), (String) o.get("logo_hash"));
        return new Branding(name, logo, (String) o.get("primary_color"), (String) o.get("accent_color"), (String) o.get("login_message"));
    }
}
