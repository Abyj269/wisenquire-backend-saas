# Break-glass: bring back the legacy super-admin (module 21, Step 6.7)

**Removal date.** This property exists for **one release after the platform realm is proven in production**. After
that release it is deleted from the code, together with the tenant-realm super-admin and the `ROLE_SUPER_ADMIN`
strings in the tenant `@PreAuthorize` expressions. This is an owner decision (CLAUDE.md, v3.1).

## What it does
While flag `platform.realm` is ON, the old tenant-realm super-admin (`users.is_super_admin = 1`, or a role at level
`SUPER_ADMIN`) is shut out:
- it cannot sign in at `/auth/login` (401);
- tokens it already has get 401;
- it gets no `ROLE_SUPER_ADMIN`;
- `TenantAccess.isSuper` returns false, so the bypass is off;
- `GET/POST /tenant/organizations` (super-admin only) can no longer be reached. Tenants are created at
  `POST /platform/tenants`.

Platform staff use the platform console (`/platform/**`, password + TOTP). They reach tenant data only through an
audited support session.

**Break-glass** gives the legacy super-admin its old powers back while the realm stays ON. Use it only when the
platform console cannot be used. For example: the platform key is lost, every platform admin is locked out, or
the realm itself has a bug.

## Turn it on
1. Set the environment variable on the API, then restart it:
   ```
   PLATFORM_BREAK_GLASS_LEGACY_SUPER_ADMIN=true        # property app.platform.break-glass.legacy-super-admin
   ```
   - WAR deployments: add `-Dapp.platform.break-glass.legacy-super-admin=true` to Tomcat's `CATALINA_OPTS`.
2. Check the start-up log for `BREAK-GLASS: app.platform.break-glass.legacy-super-admin=true …`.
3. Sign in with the legacy super-admin account (`SUPER_ADMIN_EMAIL`). Every such login writes:
   - a WARN log line, `BREAK-GLASS login of the legacy super-admin …`;
   - an `audit_log` row:
     ```sql
     SELECT created_at, actor_user_id, ip FROM audit_log WHERE entity_type = 'break-glass' ORDER BY id DESC;
     ```
4. Record who turned it on, when and why, in the incident ticket.

## Turn it off again (as soon as the incident is over)
1. Remove the variable, or set it to `false`, and restart the API.
2. Check that the legacy login is refused again (401), and that `GET /platform/me` works for a platform admin.

## Other way back: switch the whole realm off
- If the platform realm itself is the problem, switch the flag off:
  ```sql
  UPDATE feature_flags SET enabled_default = 0 WHERE flag_key = 'platform.realm';
  ```
- This applies within 60 seconds, or at once after an API restart. Everything then works exactly as before module 21:
  - the legacy super-admin is back;
  - `/platform/**` answers 404;
  - support-session tokens are refused.
- The flag cannot be changed from the console (`PUT /platform/feature-flags/platform.realm` → 409), because that
  would switch the console off.

## Before turning the realm on in production (checklist)
- [ ] `PLATFORM_JWT_SECRET` is set (Base64, at least 32 bytes) and differs from `JWT_SECRET`.
- [ ] The legacy super-admins are in `platform_users` (V90 copied them; check with
      `SELECT email, roles FROM platform_users;`).
- [ ] Every platform account has a strong, unique password. MFA is off by default (owner decision 2026-11-30); switch
      it on with `PLATFORM_MFA_REQUIRED=true` once the console has its code screen (`platform-admin.md`, "MFA").
- [ ] This runbook is linked from the incident checklist.
