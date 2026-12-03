package com.leads.it;

import com.leads.service.CompanyClock;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.TimeZone;

import static org.junit.jupiter.api.Assertions.*;

/**
 * R20: with the container's database clock setting (connectionTimeZone +04:00, forced to the session), MySQL NOW(),
 * java.sql.Timestamp parameters and LocalDateTime values all use the server wall-clock, so SQL and Java times can be
 * compared. Before, NOW() and Timestamp parameters were UTC and LocalDateTime was Asia/Dubai (4 h apart).
 */
class DatabaseClockIT extends AbstractIntegrationTest {

    @Autowired JdbcTemplate jdbc;
    @Autowired CompanyClock clock;

    @Test
    void theTestJvmAndTheDatabaseSessionRunOnTheServerClock() {
        assertEquals("Asia/Dubai", TimeZone.getDefault().getID());
        assertEquals("+04:00", jdbc.queryForObject("SELECT @@session.time_zone", String.class));
    }

    @Test
    void mysqlNowTimestampParametersAndLocalDateTimeAgree() {
        LocalDateTime javaNow = clock.serverNow();
        LocalDateTime dbNow = jdbc.queryForObject("SELECT NOW(6)", LocalDateTime.class);
        assertTrue(Duration.between(javaNow, dbNow).abs().toSeconds() < 60, "NOW() " + dbNow + " vs Java " + javaNow);

        LocalDateTime t = LocalDateTime.of(2026, 12, 3, 23, 30, 15);
        assertEquals(t, jdbc.queryForObject("SELECT CAST(? AS DATETIME)", LocalDateTime.class, Timestamp.valueOf(t)),
                "a Timestamp parameter is stored as the same wall-clock (no shift to UTC)");
        assertEquals(t, jdbc.queryForObject("SELECT CAST(? AS DATETIME)", LocalDateTime.class, t));
    }
}
