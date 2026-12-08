# Platform realm and support sessions (module 21, Step 6.6)

## What changed
- **Platform staff have their own realm.** Their accounts live in `platform_users` (V90), not in `users`. They sign in at
  `POST /platform/auth/login` with email and password. **Owner decision 2026-11-30: no MFA for now**
  (`PLATFORM_MFA_REQUIRED`, default `false`); see "MFA" below. The token has
  `aud=platform`, is signed with its own key (`PLATFORM_JWT_SECRET`), lasts 30 minutes (`PLATFORM_JWT_EXPIRATION_MS`)
  and has no refresh token.
- **The two realms never accept each other's tokens.** A platform token on a tenant endpoint gets 401, and a tenant
  token on `/platform/**` gets 401. `/platform/**` has its own security chain (`PlatformSecurityConfig`).
- **Support sessions (V91).** A platform user opens a time-boxed session for one tenant user and works in the tenant app
  with a tenant token. Every request made with that token is audited.
- **Step 6.7: the legacy super-admin is off while the realm is ON.** It cannot sign in, its tokens get 401, it gets no
  `ROLE_SUPER_ADMIN`, and the `isSuper` bypass is off. With the flag OFF it works as before. The way back is
  `PLATFORM_BREAK_GLASS.md`.

## Flag `platform.realm` (V92, default OFF)
- **OFF (as before).** Every `/platform/**` path answers 404 `FEATURE_DISABLED`, and support-session tokens are refused.
- It is platform-wide: set the global default, not an org override.
  ```sql
  UPDATE feature_flags SET enabled_default = 1 WHERE flag_key = 'platform.realm';   -- on
  UPDATE feature_flags SET enabled_default = 0 WHERE flag_key = 'platform.realm';   -- off (rollback)
  ```
- The API caches flags for 60 s. Wait a minute or restart the API.

## Before turning the realm on
1. **Set `PLATFORM_JWT_SECRET`.** It is Base64 and must decode to at least 32 bytes, for example `openssl rand -base64 48`.
   - It must differ from `JWT_SECRET`; if it is the same, the API refuses to start.
   - Without it, platform logins answer 404 "not configured", with a WARN at start-up.
   - Staging: `scripts/lib.sh` adds one to an older `.env` automatically.
2. **Check that the migrated accounts are there.** V90 copied every `users.is_super_admin = 1` row into `platform_users`
   as `PLATFORM_ADMIN`, with the same email and password and MFA not set up.
   ```sql
   SELECT id, email, roles, mfa_secret IS NOT NULL AS mfa, is_active FROM platform_users;
   ```
3. **Give every platform account a strong, unique password.** With MFA off, the password alone opens the console,
   including support sessions on tenants.

## MFA (off by default; owner decision 2026-11-30)
- **Off (`PLATFORM_MFA_REQUIRED=false`, the default).** `POST /platform/auth/login` answers `{mfaRequired: false, session:
  {accessToken, …}}`. The console's login page is email and password only.
- **On (`PLATFORM_MFA_REQUIRED=true`, then restart the API).** Login answers with a challenge, and
  `POST /platform/auth/mfa` needs an authenticator code. **The console has no code screen yet**: it shows "this server asks
  for an authenticator code". Build that screen before switching MFA on. Recommended before the realm goes live in
  production.
- **Setting up an account with MFA on:**
   1. Call `POST /platform/auth/login {email, password}`. The answer includes `mfaSecret` and `otpauthUri`.
   2. Add the account to an authenticator app: scan the `otpauthUri` as a QR code, or type in `mfaSecret`.
   3. Call `POST /platform/auth/mfa {challengeId, code}`. The answer returns **10 recovery codes, once**.
   4. Store the recovery codes in the password manager. Each one works once, in place of a code:
      `{challengeId, recoveryCode}`.
   5. To get a new set, call `POST /platform/auth/recovery-codes {code}` with a platform token. This needs a current code,
      and the old set stops working.

## Accounts
- **Roles** (`platform_users.roles`, comma-separated): `PLATFORM_ADMIN`, `SUPPORT`, `FINANCE`.
  - Roles are re-read on every request, so a change applies at once.
  - SUPPORT can only open read-only sessions. Sessions that can make changes need PLATFORM_ADMIN.
  - FINANCE cannot open sessions.
- **Add an account** (until the console's user screen exists).
  - Generate a BCrypt hash, for example with `htpasswd -bnBC 10 "" '<password>' | tr -d ':\n'`.
  - Then insert the row:
    ```sql
    INSERT INTO platform_users (email, password_hash, full_name, roles) VALUES ('ops@example.com', '<bcrypt>', 'Name', 'SUPPORT');
    ```
- **Lock an account out:**
  ```sql
  UPDATE platform_users SET is_active = 0, session_version = session_version + 1 WHERE email = '…';
  ```
- **Reset MFA** (for a lost phone and lost recovery codes). Do this only after checking who is asking:
  ```sql
  UPDATE platform_users SET mfa_secret = NULL, mfa_last_step = NULL, session_version = session_version + 1 WHERE email = '…';
  DELETE FROM platform_recovery_codes WHERE platform_user_id = <id>;
  ```
  The next login sets MFA up again.
- **Limits:**
  - 5 logins per minute per email and 20 per minute per IP.
  - A challenge lasts 5 minutes and allows 5 attempts.
  - An authenticator code works once.

## Support sessions
- **Start a session.** Call `POST /platform/tenants/{orgId}/impersonate` with:

  | Field | Rule |
  |---|---|
  | `reason` | Required, 10–500 characters |
  | `ticketRef` | Optional |
  | `targetUserId` | Optional. Defaults to the org's first active org admin |
  | `minutes` | 1–60, default 30 |
  | `readOnly` | Default `true`. `false` needs PLATFORM_ADMIN |

  It answers 201 with a **tenant** access token for that user. Use it as `Authorization: Bearer …` in the tenant API or
  app.
- **What a support-session token can do:**
  - **Read-only session:** POST, PUT, PATCH and DELETE get 403 `IMPERSONATION_READ_ONLY`.
  - **Any session, even one that can make changes:** `/auth/**` actions and the org's security settings are refused.
  - It gets no live updates (websocket) and no refresh token.
- **What ends a session.** Each of these stops the token at the next request with 401 `SESSION_REVOKED`:
  - `POST /platform/impersonation/{id}/end` (SUPPORT can end their own sessions, PLATFORM_ADMIN any);
  - the expiry time passing;
  - the tenant switching support access off;
  - flag `platform.realm` going off.
- **Audit.**
  - Every request in a session, reads included, writes one `audit_log` row:
    - `entity_type = 'support-session'`;
    - `entity_id` = the session id;
    - `actor_user_id` = the impersonated user;
    - `impersonated_by` = the platform user.
  - Changes recorded by `@Audited` controllers also carry `impersonated_by`.
  - Logs carry the session id in the MDC key `impersonationSessionId`, and the platform user id in `platformUserId`.
  ```sql
  SELECT created_at, action, outcome, http_status FROM audit_log WHERE entity_type = 'support-session' AND entity_id = '<session id>' ORDER BY id;
  ```
- **The tenant's view.**
  - The org admin lists sessions with `GET /tenant/organizations/{id}/support-sessions`.
  - The org admin switches support access off with `PUT /tenant/organizations/{id}/security-settings {"supportAccessEnabled": false}`.
    Support access is **on by default** (owner decision 2026-11-29). Switching it off ends open sessions at once
    (`ended_reason = SUPPORT_ACCESS_OFF`).
- **Platform list:** `GET /platform/impersonation[?organizationId=]`. SUPPORT sees their own sessions; PLATFORM_ADMIN sees everyone's.

## Rollback
- Turn `platform.realm` off. Nothing else changes for tenants.
- V90–V92 only add tables and a flag row. Leave them in place.

## Platform console (Step 6.7)
Roles below: **A** = PLATFORM_ADMIN, **S** = SUPPORT. Every change is written to `audit_log`, with
`impersonated_by` = the platform user and `organization_id` = the tenant (NULL for platform-wide changes).

| Endpoint | Who | What |
|---|---|---|
| `GET /platform/tenants?q=&page=&size=` | A, S | Search by name, slug, code or id, any user's email, or a WhatsApp `phone_number_id` (exact). `matchedOn` says what matched. |
| `GET /platform/tenants/{id}` | A, S | The tenant's details. |
| `GET /platform/tenants/{id}/usage` | A, S | Seats, companies and branches, WhatsApp numbers and messages, AI tokens, broadcasts, export storage, last activity. "This month" is each company's own month. Cost, seat limit and invoices are null until modules 22/23. |
| `POST /platform/tenants` | A | Creates the org, an "Organization Admin" role, and an owner invitation (email through the outbox). Replaces `POST /tenant/organizations`. |
| `POST /platform/tenants/{id}/status` | A | `SUSPEND`, `REACTIVATE`, or `EXTEND_TRIAL` with `days`. A reason is required. |
| `POST /platform/tenants/{id}/business-verification` | A | `{verified, note}`. Module 20 reads it for trials. |
| `/platform/announcements` | A writes, S reads | Audience ALL, PLAN (matched on `organizations.subscription_plan` until module 22) or ORG. HTML is removed on save. Tenants read `GET /me/announcements`; it is cached for 60 s per org and cleared on write on the same instance. |
| `/platform/feature-flags` | A writes, S reads | Global defaults and per-org overrides (`set_by = platform:<id>`). `platform.realm` cannot be changed here (409); use SQL. |
| `/platform/ai-rates` | A writes, FINANCE reads | Platform AI rates. Replaces the legacy `PUT /ai-usage/rates`. |

**First install with the realm ON.** `DataInitializer` seeds the first **platform** admin (`SUPER_ADMIN_EMAIL` /
`SUPER_ADMIN_PASSWORD`) into `platform_users`, instead of a tenant super-admin. With MFA on, MFA is set up at its first login.

## Console (Step 6.8, frontend)
- **Where:** `/platform` in the normal app. It is a separate bundle with its own login, guard and layout. The platform
  token is kept in that tab's `sessionStorage` only, never in `localStorage`.
- **Screens:**
  - Tenants: search, detail, usage, status actions, business verification.
  - Support sessions, Feature flags, Announcements (with preview).
  - Plans and Invoices: placeholders until module 22.
- **Support session:** "Open support session" on a tenant opens the tenant app in a **new tab**. The token travels in the
  URL fragment, is removed from the address bar at once, and is kept in that tab's `sessionStorage`.
  - The tab shows a red banner (read-only or changes, and the end time) and a Leave button.
  - It never touches the tenant user's own login in other tabs.
  - When the session ends or expires, the tab shows "Support session ended".
- **Tenant side:** Tenant admin → Security & Data has the "Support access" switch and the list of support sessions.
- **Browser test:** `deploy/staging/scripts/e2e-platform.sh`.


## Platform settings (module 21 P3, V120)
Console page: **Settings** (`/platform/settings`). PLATFORM_ADMIN changes, SUPPORT reads, FINANCE has no access.

| Setting | Server variable (fallback) | Allowed |
|---|---|---|
| `signup.limit_per_ip_per_day` | `SIGNUP_LIMIT_PER_IP` (3) | 1–1000 |
| `signup.limit_per_network_per_day` | `SIGNUP_LIMIT_PER_NETWORK` (10) | 1–1000 |
| `signup.limit_per_domain_per_day` | `SIGNUP_LIMIT_PER_DOMAIN` (5) | 1–1000 |
| `signup.mx_check` | `SIGNUP_MX_CHECK` (true) | true / false |
| `captcha.password_reset` | `CAPTCHA_PASSWORD_RESET` (false) | true / false; true is refused (409) while the server has no `TURNSTILE_SECRET` or runs `CAPTCHA_MODE=disabled` |
| `mail.product_name` | `APP_MAIL_PRODUCT_NAME` (WiseNquire) | 2–40 characters, no `<>"`; emails only |

- **Flag `platform.settings_db` (default OFF):** OFF means console values are stored but ignored, and the server
  variables apply exactly as before. Switch it on in Feature flags.
- **Effect:** within 60 s on every instance, with no restart. A value that no longer validates is ignored (WARN in the
  log) and the server value applies.
- **Audit:** every change and removal is recorded in `audit_log` (`entity_type = 'platform-setting'`, with the old
  value, new value and reason).
- **Log to watch:** `WARN … signup.mx_check switched off by platform user N`.
- **Not here, on purpose:** secrets, database, storage, `CAPTCHA_MODE`, `PLATFORM_MFA_REQUIRED`, break-glass,
  `TENANT_PURGE_MODE`.
- **Reset without the console:**
  - Remove all console values: `DELETE FROM platform_settings;` (or one key: `... WHERE setting_key = '…'`).
  - Or switch the flag off: `UPDATE feature_flags SET enabled_default = 0 WHERE flag_key = 'platform.settings_db';`
  - Both take effect within 60 s.
- **Rollback:** switch the flag off. The table can stay (expand-only).

### Sign-up open / closed (doc 11.2a)
- `GET /public/signup/status` returns `{open}` from `signup.public`.
- The login page shows "Create an account" only when `signupEnabled` is true in `runtime-config.json` **and**
  sign-up is open. The sign-up page shows "not open" before the form.
- Open or close sign-up in Feature flags → `signup.public` (within 60 s).
