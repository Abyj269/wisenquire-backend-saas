# Runbook: tenant admin (module 03 P1)

## What changed
- **V65 `organizations.slug`:** unique and URL-safe, filled from `code` (lower case, runs of other characters become `-`).
  - Empty results become `org-<id>`; duplicates get `-<id>`.
  - `organizations.name` is no longer unique (F-6), so two tenants may share a display name.
  - New organizations get a slug from the code, with `-2`, `-3`, … added if it is taken. The slug never changes after creation.
- **V66 flag `tenant.timezone_allowlist` (default OFF):**
  - When ON for an org, a company's timezone may only be *changed to* one of `Asia/Kolkata, Asia/Dubai, Asia/Muscat, Asia/Riyadh, Asia/Qatar, Asia/Bahrain, Asia/Kuwait` (D15 option A, extended). Anything else returns 400 `VALIDATION_FAILED`, with `details.allowed`.
  - A company that already has another zone can still be edited as long as its zone is left as it is.
- **Roles:** `dataScope` (LEVEL / OWN) is now writable. A role created without it is LEVEL; on update, a missing value means unchanged. A user whose own role is OWN can only create or edit OWN roles.
- **Users:**
  - `GET /tenant/users` returns only id, names, role name and active to callers without user-management rights (agents, assignment pickers). ORG admins, the super admin and `USER_MANAGEMENT:VIEW` still get the full user.
  - Create and update check the target organization, the role's organization and (for update) the user's *current* companies and branches before anything else.
- **Tenant status:** `TenantAccess.organization()` now applies D12 tenant status to org-level writes too (companies, roles, users, the org itself). A SUSPENDED org gets 423 and a PAST_DUE org past grace gets 402, on writes only.

## Start-up report
`CompanyTimezoneReport` logs one WARN per company whose timezone is outside the 7 zones:

`D15: company <name> (id <id>, org <orgId>) uses timezone '<zone>', which is not one of the 7 supported zones`

Before you turn on `tenant.timezone_allowlist` for an org, move that org's flagged companies to a supported zone in Tenant Admin → Companies. Leaving them is safe, but staff cannot pick that zone again once they change it.

## Turning the allow-list on or off
There is no admin UI for flags yet (module 21). Use SQL, as in `flags-errors-tenant-status.md`:
```sql
INSERT INTO feature_flag_overrides (flag_key, organization_id, enabled, set_by, reason)
VALUES ('tenant.timezone_allowlist', <org_id>, 1, '<you>', 'D15 allow-list');
-- rollback
DELETE FROM feature_flag_overrides WHERE flag_key = 'tenant.timezone_allowlist' AND organization_id = <org_id>;
```
SQL changes take effect within 60 s (flag cache).

## Rollback of the release
- V65 and V66 are additive; leave them in place.
- `organizations.slug` is NOT NULL with no DB default, so an older WAR could not create organizations. Before rolling back the WAR, run `ALTER TABLE organizations MODIFY slug VARCHAR(80) NULL;`. Existing rows keep their slugs.
- The dropped UNIQUE(name) does not need to come back.

# Module 03 P2 (Step 6.4): invitations, security settings, lifecycle, export

Migrations V67 (`invitations`, flag `tenant.invites_only`), V68 (`organization_exports`), V69 (`organizations.security_settings`, `organization_lifecycle_events`). All additive.

## Invitations
- `POST /tenant/invitations {organizationId, email, firstName, lastName, roleId, companyIds, branchIds, isTrustedUser}`: same role and scope rules as `POST /tenant/users`. The invite email (template INVITE) goes through the email outbox. The link is `<APP_PUBLIC_URL>/accept-invite?token=…`, valid 7 days (`tenant.invitations.expiry-days`), single use; a newer invitation for the same email replaces the pending one.
- `GET /tenant/invitations` (PENDING / ACCEPTED / REVOKED / EXPIRED; company and branch managers see only their own scope), `DELETE /tenant/invitations/{id}` (revoke).
- Invitee (public): `GET /public/invitations/{token}` (org, role, email), `POST /public/invitations/{token} {firstName, lastName, password}` creates the account once (201). Role, companies and branches are checked again at acceptance; a closed branch or a blocked org refuses it.
- Only a SHA-256 hash of the token is stored.
- **Screens (Step 6.5):** Tenant admin → Users → "Add New User": with the flag OFF the window offers "Set a password now" (default, as before) or "Send an invitation by email"; with it ON only the invitation (the super admin still sees both). The Invitations list under the users table shows status and validity, with Resend (a new link; the old one stops working), Invite again and Revoke. Resend does not keep the "trusted user" choice (the list does not return it): to keep it, use "Add New User" again. The invitee's page is `/accept-invite` (public; the token is removed from the address bar at once). Browser test: `deploy/staging/scripts/e2e-invite.sh`.
- **Flag `tenant.invites_only`** (default OFF): ON for an org = `POST /tenant/users` refuses typed passwords (400); the super admin may still create users (platform migrations).

```sql
SELECT id, email, created_at, expires_at, accepted_at, revoked_at FROM invitations WHERE organization_id = <org> ORDER BY id DESC LIMIT 20;
```

## Security settings (per organization)
- `GET` / `PUT /tenant/organizations/{id}/security-settings` (org admin). Stored in `organizations.security_settings`; NULL = defaults = today's behaviour.
  - `branchIpRestriction` (default true): branches' trusted-IP lists apply. false: never blocked or challenged because of the IP.
  - `otpForAllUsers` (default false): only trusted users get the email code. true: every user (except the super admin) gets it, unless signing in from a trusted IP.
  - `supportAccessEnabled` (default true; module 21, Step 6.6): platform support may open audited support sessions for the org. false: refused, and open sessions end at once. The org admin lists sessions with `GET /tenant/organizations/{id}/support-sessions` (see `platform-admin.md`).
- Reset an org to defaults: `UPDATE organizations SET security_settings = NULL WHERE id = <org>;`

## Lifecycle job `tenant-lifecycle` (daily 03:15 India time, Asia/Kolkata)
Owner choice "Standard". Writes are already blocked at request time (trial ended 402, PAST_DUE after 7 days 402, SUSPENDED/CANCELLED 423); the job sends emails and moves orgs on. Each step happens once (`organization_lifecycle_events`).

| Status | When | What |
|---|---|---|
| TRIAL | 3 days before `trial_ends_at` | email TRIAL_EXPIRING |
| TRIAL | at `trial_ends_at` | email TRIAL_ENDED (read-only) |
| TRIAL | 30 days after `trial_ends_at` | → CANCELLED, `deleted_at` = now, email ACCOUNT_CANCELLED |
| PAST_DUE | on entering | email PAYMENT_FAILED (read-only after 7 days) |
| PAST_DUE | 21 days after entering | → SUSPENDED, email ACCOUNT_SUSPENDED |
| SUSPENDED | — | stays until a platform admin acts |
| CANCELLED | no `deleted_at` yet | `deleted_at` = now, email ACCOUNT_CANCELLED |
| CANCELLED | 30 days after `deleted_at` | purge (see below) |

- Emails go to the org owner, or to up to 5 active org-level admins when there is no owner. Dates in emails use the first company's timezone.
- Existing clients are ACTIVE: the job does nothing to them.
- **Kill switch:** `TENANT_LIFECYCLE_ENABLED=false` (restart).

## Purge (hard delete of a CANCELLED tenant)
- **`TENANT_PURGE_MODE=DRY_RUN` (default):** once per cancellation, the job records in `audit_log` (`action = 'SYSTEM tenant-purge dry-run'`) how many rows of each table it would delete. Nothing is deleted.
- **`TENANT_PURGE_MODE=ENABLED`:** audit record with the counts, then deletes in foreign-key order in batches of 1,000 (each its own transaction; a stopped run continues next day), the organization row last, then the files under `org/{id}/`. `audit_log` is kept. If another org's row still pointed at the tenant's data, the delete fails and the purge stops (logged, retried next run).
- **Billing retention (Step 7.9):** an organization with an issued invoice or credit note is **held**: nothing is deleted until `tenant.purge.billing-retention-years` (default 8; India GST and UAE VAT require at least 6 and 5 years) after its last billing document. Recorded once per hold date as `SYSTEM tenant-purge held` (`after_json.heldUntil`). Draft-only invoices do not hold a purge.
- The tables come from the live schema (foreign keys up to `organizations`, plus `organization_id`/`company_id`/`branch_id` columns without a foreign key), so a new module's tables are covered automatically.
- **Before switching to ENABLED:** read a few dry runs.

```sql
SELECT organization_id, action, created_at, after_json FROM audit_log WHERE action LIKE 'SYSTEM tenant-purge%' ORDER BY id DESC LIMIT 10;
-- cancel an organization by hand (purge 30 days later)
UPDATE organizations SET status = 'CANCELLED', status_changed_at = NOW(6) WHERE id = <org>;
-- undo a cancellation before the purge
UPDATE organizations SET status = 'ACTIVE', status_changed_at = NOW(6), deleted_at = NULL WHERE id = <org>;
```

## Tenant export
- **Screens (Step 6.5):** Tenant admin → "Security & Data" (org admins and the super admin): the two security switches, "Request export", the status (checked every 4 s while queued or running) and Download while the link is valid. The suspended / trial-ended page links org admins to it (`/tenant?tab=security`).
- `POST /tenant/organizations/{id}/exports` (org admin; allowed while SUSPENDED or trial-expired) → 202; one at a time per org (409). `GET …/exports` (last 20), `GET …/exports/{exportId}`: when READY, `downloadPath` (relative to the API address) is a link signed with HMAC-SHA256, valid 24 hours.
- Job `tenant-export` (every 30 s) builds a ZIP: one CSV per table with only the org's rows, plus `manifest.json` (row counts, what was left out). Never exported: password/token/secret/key/credential columns, `refresh_tokens`, `password_resets`, `login_otps`. No transaction is open while the ZIP is built or uploaded.
- RUNNING for more than 2 hours → FAILED (ask again). READY past 24 hours → file deleted, EXPIRED.
- Link key: `APP_EXPORTS_SIGNING_SECRET`, or derived from the JWT secret when empty. Changing it invalidates links already handed out.

## File store
- `APP_STORAGE_TYPE=local` (default): files in `APP_STORAGE_LOCAL_DIR` (default `<user home>/wisenquire-files`). On the live WAR server make sure that folder is on a disk with space and is backed up or excluded on purpose.
- `APP_STORAGE_TYPE=s3`: `APP_STORAGE_S3_ENDPOINT` (empty = AWS), `_REGION`, `_BUCKET`, `_ACCESS_KEY`, `_SECRET_KEY`, `_PATH_STYLE` (true for SeaweedFS/MinIO). Staging uses SeaweedFS (`object-storage`).
- Keys: `org/{orgId}/exports/{exportId}.zip`.

## Logos in object storage (module 03 P4, Step 8.1)
- **Switch:** flag `tenant.logo_storage` (V115), default **OFF**, per organization. Off = base64 logos in `logo_url`, exactly as before.
- **On:** the logo pickers upload at once (`POST /tenant/{organizations|companies|branches}/{id}/logo`, PNG or JPEG checked by
  content, at most 400 KB; `DELETE` removes it). Stored at `org/{orgId}/branding/{kind}-{id}-{hash}.{png|jpg}` in the
  configured file store (local disk or S3-compatible); served at `public/logos/{kind}/{id}?v={hash}` (public, no JWT, cached
  30 days). The API returns that URL as `logoUrl`; the frontend loads it through its API address.
- **Expand step (dual write):** `logo_url` still gets the data URI, so turning the flag off restores the old behaviour at once.
  Contract later (separate step): stop writing `logo_url` and drop it once every organization has been migrated for 2 weeks.
- **Migration job `tenant-logo-migration`** (hourly at :40 India time, ShedLock): copies existing base64 logos of organizations
  with the flag on into storage (200 rows per table per run; safe to repeat). A `logo_url` that is not a PNG / JPEG data URI is
  left as it is (warning in the log). Kill switch `tenant.logo-migration.enabled=false`.
- **Quotation PDF:** the stored logo is read from storage before the PDF's transaction (hard rule 2) and inlined; if that fails
  the base64 logo is used.
- **CSP:** when the API is on another origin, `CSP_CONNECT_EXTRA` (frontend container) now also applies to `img-src`.
- **Check:** `SELECT id, logo_key IS NOT NULL AS stored, LEFT(logo_url, 22) FROM companies WHERE organization_id = ?;`
- **Rollback:** flag off for the org. Stored files stay (harmless); `logo_url` still holds every logo.

## Currency and timezone lists (Step 8.1)
`GET /tenant/reference-data` gives the company / branch forms their currencies (INR and AED first), the 7 supported timezones
and the defaults for a new company (billing country AE -> AED / Asia/Dubai, otherwise INR / Asia/Kolkata). The frontend keeps its
built-in lists as a fallback; older zones are still listed while `tenant.timezone_allowlist` is off.
