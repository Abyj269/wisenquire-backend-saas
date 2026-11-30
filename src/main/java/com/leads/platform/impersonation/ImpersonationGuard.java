package com.leads.platform.impersonation;

import com.leads.config.TenantContext;
import com.leads.flags.FeatureFlag;
import com.leads.flags.FeatureFlags;
import com.leads.tenant.security.OrgSecuritySettings;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Module 21 P2 (Step 6.6): is the support session behind a tenant token still open? Checked on every request made
 * with an impersonation token (one primary-key read). The answer comes from the row, not the token: ending the
 * session, its expiry, the org switching support access off or flag {@code platform.realm} going off stops the
 * token at once.
 */
@Component
@RequiredArgsConstructor
public class ImpersonationGuard {

    private final JdbcTemplate jdbc;
    private final FeatureFlags flags;
    private final OrgSecuritySettings securitySettings;

    public Optional<TenantContext.Impersonation> check(TenantContext.Impersonation claimed, long userId, Long organizationId) {
        if (!flags.isOn(FeatureFlag.PLATFORM_REALM, null)) return Optional.empty();
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT platform_user_id, organization_id, target_user_id, read_only FROM impersonation_sessions "
                        + "WHERE id = ? AND ended_at IS NULL AND expires_at > NOW(6)", claimed.sessionId());
        if (rows.isEmpty()) return Optional.empty();
        Map<String, Object> r = rows.get(0);
        long org = ((Number) r.get("organization_id")).longValue();
        if (((Number) r.get("target_user_id")).longValue() != userId || organizationId == null || org != organizationId) return Optional.empty();
        if (!securitySettings.forLogin(org).supportAccessEnabled()) return Optional.empty();
        Object ro = r.get("read_only");
        boolean readOnly = !(Boolean.FALSE.equals(ro) || (ro instanceof Number n && n.intValue() == 0));
        return Optional.of(new TenantContext.Impersonation(claimed.sessionId(), ((Number) r.get("platform_user_id")).longValue(), readOnly));
    }
}
