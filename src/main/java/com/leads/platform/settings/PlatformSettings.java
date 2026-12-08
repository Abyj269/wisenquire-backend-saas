package com.leads.platform.settings;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.leads.flags.FeatureFlag;
import com.leads.flags.FeatureFlags;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.Collections;
import java.util.EnumMap;
import java.util.Map;
import java.util.Optional;

/**
 * Module 21 P3 (doc section 11): the effective value of a {@link PlatformSetting}.
 * <ul>
 *   <li>Flag {@code platform.settings_db} OFF, or no console value: the caller's server value (environment), as before.</li>
 *   <li>Flag ON and a valid console value: the console value.</li>
 *   <li>A stored value that no longer validates falls back to the server value and logs a WARN.</li>
 * </ul>
 * Console values are cached for 60 s and evicted on write on this instance; other instances catch up within 60 s
 * (the same mechanism as {@link FeatureFlags}).
 */
@Slf4j
@Service
public class PlatformSettings {

    private static final String ALL = "all";

    private final JdbcTemplate jdbc;
    private final FeatureFlags flags;
    private final Cache<String, Map<PlatformSetting, String>> cache =
            Caffeine.newBuilder().expireAfterWrite(Duration.ofSeconds(60)).maximumSize(1).build();

    public PlatformSettings(JdbcTemplate jdbc, FeatureFlags flags) {
        this.jdbc = jdbc;
        this.flags = flags;
    }

    public boolean enabled() { return flags.isOn(FeatureFlag.PLATFORM_SETTINGS_DB, null); }

    public int intValue(PlatformSetting s, int serverValue) {
        return active(s).map(Integer::parseInt).orElse(serverValue);
    }

    public boolean boolValue(PlatformSetting s, boolean serverValue) {
        return active(s).map(Boolean::parseBoolean).orElse(serverValue);
    }

    public String textValue(PlatformSetting s, String serverValue) {
        return active(s).orElse(serverValue);
    }

    /** The console value that applies now: empty when the flag is off, there is none, or it no longer validates. */
    public Optional<String> active(PlatformSetting s) {
        if (!enabled()) return Optional.empty();
        String stored = stored().get(s);
        if (stored == null) return Optional.empty();
        Optional<String> valid = s.normalise(stored);
        if (valid.isEmpty()) log.warn("Platform setting {} has an invalid stored value; the server value applies.", s.key);
        return valid;
    }

    /** Every console value as stored (valid or not), regardless of the flag. */
    public Map<PlatformSetting, String> stored() {
        return cache.get(ALL, k -> load());
    }

    public void evict() { cache.invalidateAll(); }

    private Map<PlatformSetting, String> load() {
        Map<PlatformSetting, String> out = new EnumMap<>(PlatformSetting.class);
        jdbc.query("SELECT setting_key, value FROM platform_settings", rs -> {
            String key = rs.getString(1);
            String value = rs.getString(2);
            PlatformSetting.byKey(key).ifPresent(s -> out.put(s, value));
        });
        return Collections.unmodifiableMap(out);
    }
}
