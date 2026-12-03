# Runbook: database clock (R20)

WiseNquire stores every date-time as the **server wall-clock, Asia/Dubai (+04:00)**. Tenants never see it: every
screen, report and "today" converts to the company's own timezone (India by default since 2026-12-03). This storage
clock stays Asia/Dubai (owner decision 2026-12-03); moving it would shift every stored value.

## The problem this fixes
Three kinds of time reached MySQL, and they did not agree:

| Written as | Old setting (`serverTimezone=UTC`) | New setting |
|---|---|---|
| `LocalDateTime` (all JPA entities, most JDBC) | Dubai time | Dubai time |
| `java.sql.Timestamp` parameters (email outbox, announcements, plan prices, ...) | converted to **UTC** by the driver | Dubai time |
| MySQL `NOW()` / `CURRENT_TIMESTAMP` / column defaults (65 places) | **UTC** (the MySQL session runs on UTC) | Dubai time |

So any comparison between them was 4 hours off: announcements starting late, trial ends and invitation expiries 4 h
off, `created_at` defaults shown 4 h early, and the WhatsApp token alert able to email twice on the same day.

## The setting
Two environment variables (read by `application-prod.yml` as driver properties):

| Variable | Old (default for the WAR) | New (container image default) |
|---|---|---|
| `DB_CONNECTION_TIME_ZONE` | `UTC` | `+04:00` |
| `DB_FORCE_SESSION_TIME_ZONE` | `false` | `true` |

With the new values the driver does not convert and the MySQL session runs on +04:00, so `NOW()`, `Timestamp` and
`LocalDateTime` agree. MySQL's own server setting (`--default-time-zone=+00:00`) does not need to change, and no
time zone tables are needed (an offset, not a zone name).

- **Container image, staging, CI and the integration tests** use the new values (Dockerfile ENV,
  `application-it.yml`; the test JVM runs on Asia/Dubai, `pom.xml`). `DatabaseClockIT` checks it.
- **The live WAR (`wiseNquire_saas_live` on Tomcat)** keeps the old values until you switch it (hard rule 4).
- The Flyway step (`migrate`) and the seed tool: the seed uses the new values; `MigrateMain` still connects the old
  way (migrations do not compare times).

## Switching the live WAR
1. Check the MySQL server: `SELECT @@global.time_zone, @@system_time_zone;` (expect `+00:00` / UTC).
2. In a quiet hour, add to Tomcat's environment (`setenv.sh` / service config):
   `DB_CONNECTION_TIME_ZONE=+04:00` and `DB_FORCE_SESSION_TIME_ZONE=true`; restart Tomcat.
3. Check: a new email in `email_outbox` has `created_at` close to Dubai time now.
4. Rows written **before** the switch by `NOW()` or a `Timestamp` stay 4 h behind. Effects are one-off and small:
   pending emails may send at once, open invitations / sign-up links / exports expire 4 h earlier, an announcement
   already scheduled may start 4 h early. If that matters, correct the open rows (for example
   `UPDATE invitations SET expires_at = expires_at + INTERVAL 4 HOUR WHERE accepted_at IS NULL AND revoked_at IS NULL;`)
   in the same window.
5. Rollback: remove the two variables and restart.

## Rule for new code
Pass Java time (`CompanyClock.serverNow()`, `LocalDateTime`) for anything compared with Java time; never rely on the
session time zone. New code written this way is correct under both settings (as `WhatsAppTokenStatusStore` now is).
