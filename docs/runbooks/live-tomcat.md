# Runbook: the live Tomcat WAR (wiseNquire_saas_live) — profile and safety settings

Why this exists (2026-12-06): `src/main/resources/application.yml` still makes `windows-dev` the **default** Spring
profile. A server started without `SPRING_PROFILES_ACTIVE` therefore runs the development profile. Since this change:
- its developer-only features are OFF unless `APP_DEV_MACHINE=true` (no login code in API responses, no API docs);
- it logs a large WARNING at start-up ("This server runs the DEVELOPMENT profile 'windows-dev'…").
The container image is not affected (it always sets `SPRING_PROFILES_ACTIVE=prod` and `APP_SAFETY_STRICT=true`).

## 1. Which profile does the live server run?
Any one of these answers it:
- The Tomcat log right after a restart (`catalina.out`, or `journalctl -u tomcat*`):
  `The following 1 profile is active: "prod"` (good) or `"windows-dev"` (the default; also the big WARNING block).
- `grep -R "SPRING_PROFILES_ACTIVE\|spring.profiles.active" $CATALINA_BASE/bin/setenv.sh /etc/default/tomcat* /etc/systemd/system/tomcat*.service* 2>/dev/null`
- `ps -ef | grep -o "spring.profiles.active=[a-z-]*"`

## 2. If it runs `prod`: nothing to do
Optionally look for the new single WARN line "Production settings to fix: …" and set what it names (section 4).

## 3. If it runs `windows-dev` (the default): switch it to `prod` in a quiet hour
The dev profile keeps the live app running today (its database settings come from `application-windows-dev.yml` with
`DB_HOST`, `DB_NAME`, `DB_USERNAME`, `DB_PASSWORD`). The prod profile needs these environment variables instead
(names only; values from your password manager, never from the repo):

| Variable | Notes |
|---|---|
| `SPRING_PROFILES_ACTIVE=prod` | the switch itself |
| `DB_HOST`, `DB_PORT`, `DB_NAME`, `DB_USERNAME`, `DB_PASSWORD` | see `application-prod.yml` datasource |
| `JWT_SECRET` | ≥ 64 characters, independent (the start-up check refuses the old default) |
| `SUPER_ADMIN_EMAIL`, `SUPER_ADMIN_PASSWORD` | ≥ 16 characters; only used on an empty database |
| `ADS_CREDENTIALS_ENCRYPTION_KEY` | **must be the key the live database was written with.** If the server ran on the dev profile without this variable, the stored WhatsApp / AI / Ads credentials were encrypted with the built-in development key: re-encrypt first (`tenant-data-keys.md`, `CredentialKeyGuard`) or the credentials become unreadable |
| `SMTP_HOST`, `SMTP_USERNAME`, `SMTP_PASSWORD`, `MAIL_FROM_ADDRESS` | real mail |
| `ALLOWED_ORIGINS` | exact https origins of the frontend |
| `PLATFORM_JWT_SECRET`, `WHATSAPP_VERIFY_TOKEN` | warned about if missing (section 4) |
| `-Duser.timezone=Asia/Dubai` in `JAVA_OPTS` | `database-clock.md` |

Steps:
1. Back up the database.
2. Put the variables in `$CATALINA_BASE/bin/setenv.sh` (or the systemd unit), `chmod 600`.
3. Restart Tomcat. The log must show `profile is active: "prod"` and no `IllegalStateException` from `ProductionSafetyConfiguration`.
4. Check: login (the code arrives by email, never in the response), WhatsApp send, a stored credential works (Ads / AI), `GET /api/v1/swagger-ui.html` → 404.
5. **Rollback:** remove `SPRING_PROFILES_ACTIVE` from `setenv.sh` and restart (back to the default profile).
After the switch has run for 2 weeks, a follow-up step removes `spring.profiles.active: windows-dev` from `application.yml`.

## 4. The extra prod checks (warn by default)
`ProductionSafetyConfiguration` now also reports, by name only (never values):
`PLATFORM_JWT_SECRET` not set · `WHATSAPP_VERIFY_TOKEN` not set (built-in default in use) · `TURNSTILE_SECRET` is a
Cloudflare test key · `SIGNUP_MX_CHECK=false`.
- Default: one WARN line at start-up; the server starts (existing client servers keep working).
- `APP_SAFETY_STRICT=true`: refuse to start. The SaaS container image sets it; local staging and CI set `false`
  because they use test keys on purpose.

## 5. Developer machines
Run the backend with `SPRING_PROFILES_ACTIVE=windows-dev` and `APP_DEV_MACHINE=true` (VS Code: `.vscode/launch.json`,
"WiseNquire backend (windows-dev, developer machine)") to keep the login code in the response and Swagger.
Without the marker the code is not shown; read it from the email instead.
