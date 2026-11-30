# Platform realm and support sessions (module 21, Step 6.6)

## What changed
- **Platform staff have their own realm.** Their accounts live in `platform_users` (V90), not in `users`. They sign in at
  `POST /platform/auth/login` with a password, then an authenticator code at `POST /platform/auth/mfa`. The token has
  `aud=platform`, is signed with its own key (`PLATFORM_JWT_SECRET`), lasts 30 minutes (`PLATFORM_JWT_EXPIRATION_MS`)
  and has no refresh token.
- **The two realms never accept each other's tokens.** A platform token on a tenant endpoint gets 401, and a tenant
  token on `/platform/**` gets 401. `/platform/**` has its own security chain (`PlatformSecurityConfig`).
- **Support sessions (V91).** A platform user opens a time-boxed session for one tenant user and works in the tenant app
  with a tenant token. Every request made with that token is audited.
- **Not changed yet:** the old tenant-realm super-admin and the `isSuper` bypass stay until Step 6.7.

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
3. **Set up MFA right away for every platform account.** Do this as soon as the flag is on, because the first password
   login of an account without MFA is the one that sets it up. Steps for each account:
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
