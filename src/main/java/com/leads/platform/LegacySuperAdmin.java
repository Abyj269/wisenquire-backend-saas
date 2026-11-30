package com.leads.platform;

import com.leads.flags.FeatureFlag;
import com.leads.flags.FeatureFlags;
import com.leads.model.entity.User;
import com.leads.model.enums.RoleLevel;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Module 21 P2 (Step 6.7) item 3: is the old tenant-realm super-admin still allowed?
 * <ul>
 *   <li>Flag {@code platform.realm} OFF: yes, exactly as before.</li>
 *   <li>Flag ON: no. Such a user cannot sign in, its tokens are refused, it gets no {@code ROLE_SUPER_ADMIN} and
 *       {@code TenantAccess.isSuper} is false. Platform staff use the platform console and support sessions.</li>
 *   <li>Break-glass {@code app.platform.break-glass.legacy-super-admin=true}: yes again, with the flag ON. Kept for one
 *       release after the realm is proven in production, then removed (docs/runbooks/PLATFORM_BREAK_GLASS.md).</li>
 * </ul>
 */
@Slf4j
@Component
public class LegacySuperAdmin {

    private final FeatureFlags flags;
    private volatile boolean breakGlass;

    public LegacySuperAdmin(FeatureFlags flags, @Value("${app.platform.break-glass.legacy-super-admin:false}") boolean breakGlass) {
        this.flags = flags;
        this.breakGlass = breakGlass;
    }

    @PostConstruct
    void warn() {
        if (breakGlass) log.warn("BREAK-GLASS: app.platform.break-glass.legacy-super-admin=true. The legacy tenant-realm super-admin works even "
                + "with platform.realm ON. Turn it off as soon as the incident is over (docs/runbooks/PLATFORM_BREAK_GLASS.md).");
    }

    /** A user the old design treats as the platform super-admin. */
    public static boolean isLegacySuper(User user) {
        return user != null && (Boolean.TRUE.equals(user.getIsSuperAdmin())
                || (user.getRole() != null && user.getRole().getRoleLevel() == RoleLevel.SUPER_ADMIN));
    }

    public boolean breakGlass() { return breakGlass; }

    /** True while the legacy super-admin may act (realm off, or break-glass on). */
    public boolean allowed() {
        return breakGlass || !flags.isOn(FeatureFlag.PLATFORM_REALM, null);
    }

    /** A user who may sign in / be authenticated in the tenant realm, as far as this rule goes. */
    public boolean mayAuthenticate(User user) {
        return !isLegacySuper(user) || allowed();
    }

    /** Tests only: the property is read once at start-up in production. */
    public void setBreakGlassForTests(boolean value) { this.breakGlass = value; }
}
