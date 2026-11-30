package com.leads.common.db;

import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The row-lock clause for "claim the next rows" queries. {@code FOR UPDATE SKIP LOCKED} needs MySQL 8.0+ or MariaDB
 * 10.6+; older servers (e.g. a local MariaDB 10.4) reject it, so they get plain {@code FOR UPDATE}. That is safe here:
 * the jobs that claim rows run under ShedLock (one instance at a time), and a locking read that waits re-checks the
 * row's latest committed state, so a row is never claimed twice. Detected once at start-up.
 */
@Slf4j
@Component
public class LockClauseSupport {

    public static final String SKIP_LOCKED = "FOR UPDATE SKIP LOCKED";
    public static final String PLAIN = "FOR UPDATE";

    private static final Pattern VERSION = Pattern.compile("(\\d+)\\.(\\d+)");

    private final DataSource dataSource;
    private volatile boolean skipLocked;

    public LockClauseSupport(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    @PostConstruct
    void detect() {
        String product = null;
        String version = null;
        try (Connection c = dataSource.getConnection()) {
            DatabaseMetaData md = c.getMetaData();
            product = md.getDatabaseProductName();
            version = md.getDatabaseProductVersion();
        } catch (Exception e) {
            log.warn("Could not read the database version ({}); using plain FOR UPDATE", e.getMessage());
        }
        skipLocked = supportsSkipLocked(product, version);
        log.info("Database {} {}: row-claim lock clause '{}'", product, version, forUpdateClause());
    }

    /** {@code FOR UPDATE SKIP LOCKED} where the database supports it, else {@code FOR UPDATE}. */
    public String forUpdateClause() {
        return skipLocked ? SKIP_LOCKED : PLAIN;
    }

    public boolean skipLockedSupported() {
        return skipLocked;
    }

    /**
     * MySQL 8.0+ and MariaDB 10.6+ support SKIP LOCKED; anything else (or unknown) does not. MariaDB reached through
     * MySQL Connector/J reports product "MySQL" and a version such as {@code 5.5.5-10.4.27-MariaDB}, so the version
     * text decides which server it is, and the "5.5.5-" compatibility prefix is skipped.
     */
    static boolean supportsSkipLocked(String productName, String productVersion) {
        if (productName == null || productVersion == null) return false;
        String product = productName.toLowerCase(Locale.ROOT);
        String version = productVersion.trim();
        boolean mariaDb = product.contains("mariadb") || version.toLowerCase(Locale.ROOT).contains("mariadb");
        if (mariaDb) {
            if (version.startsWith("5.5.5-")) version = version.substring("5.5.5-".length());
            return atLeast(version, 10, 6);
        }
        if (product.contains("mysql")) return atLeast(version, 8, 0);
        return false;
    }

    private static boolean atLeast(String version, int major, int minor) {
        Matcher m = VERSION.matcher(version);
        if (!m.find()) return false;
        int maj = Integer.parseInt(m.group(1));
        int min = Integer.parseInt(m.group(2));
        return maj > major || (maj == major && min >= minor);
    }
}
