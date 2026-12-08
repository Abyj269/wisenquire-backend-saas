# Runbook: feature flags, error codes, tenant status, actor memo

01-foundation Part B items 1–5 (Phase 1, Step 5.1). Migrations V51 (organization status) and V52 (feature flags).

## Feature flags (D13)
- **Where:** `feature_flags` (global default) and `feature_flag_overrides` (per organization). Keys are code-owned: `com.leads.flags.FeatureFlag`. A test fails if the table and the enum differ.
- **Resolution:** the org's override, else the default. Cached per org for 60 s; a write through `FeatureFlags` evicts this instance at once. A change made directly in SQL takes effect within 60 s.
- **Every flag starts OFF** (old behaviour).
- **The platform API (with audit) comes with module 21.** Until then, change flags with SQL on the database the app uses:

```sql
-- Turn a flag on for one organization (reason is required)
INSERT INTO feature_flag_overrides (flag_key, organization_id, enabled, set_by, reason)
VALUES ('errors.uniform_not_found', <org_id>, 1, '<your name>', '<why>')
ON DUPLICATE KEY UPDATE enabled = VALUES(enabled), set_by = VALUES(set_by), reason = VALUES(reason), set_at = CURRENT_TIMESTAMP(6);

-- Back to the default for that organization
DELETE FROM feature_flag_overrides WHERE flag_key = 'errors.uniform_not_found' AND organization_id = <org_id>;

-- Change the global default (all organizations without an override)
UPDATE feature_flags SET enabled_default = 1 WHERE flag_key = '<key>';
```
- **What the browser sees:** `GET /api/v1/me/feature-flags` returns the exposed flags for the caller's own organization.
- **Hygiene:** each flag has an owner and an `expires_at` (enum and table). CI prints a warning for expired flags (`FeatureFlagHygieneTest`). Remove a flag once it has been at 100% for 2 weeks.

| Flag | Default | Owner | What it does when ON |
|---|---|---|---|
| `errors.uniform_not_found` | OFF | module 01 | Missing and out-of-scope records both return **404 NOT_FOUND** with the same message (fixes F-9). OFF: missing 400, out of scope 403, as before. Permission denials stay 403 either way. |
| *(see "Flag record" below for every flag)* | | | |

**Rollback** for any flag: delete the override or set the default back to 0; effective within 60 s.

## Error codes (D12)
Every error body is now:
```json
{ "code": "NOT_FOUND", "message": "Record not found.", "details": {}, "traceId": "…" }
```
- `message` is unchanged, so the current frontend keeps working.
- `traceId` equals the `X-Request-Id` response header and the `traceId` in the logs: search the logs with it.
- The closed list of codes is `com.leads.exception.ErrorCode` and the `ErrorCode` schema in OpenAPI.
- A 401 with code `SESSION_REVOKED` means the token's session version is stale (the user's access was changed or the role edited): log in again.
- A 429 `RATE_LIMITED` carries `Retry-After: 60`.

## Tenant status (V51)
`organizations.status`: `TRIAL`, `ACTIVE` (all existing organizations), `PAST_DUE`, `SUSPENDED`, `CANCELLED`. Enforced in `TenantAccess.company()` for API requests. Reads are always allowed; writes are blocked:

| Status | Writes |
|---|---|
| SUSPENDED, CANCELLED | 423 `TENANT_SUSPENDED` |
| PAST_DUE, more than `app.tenant.past-due-grace-days` (default 7) after `status_changed_at` | 402 `TENANT_PAST_DUE` |
| TRIAL after `trial_ends_at` | 402 `TENANT_TRIAL_EXPIRED` |

- The platform super admin and system jobs/webhooks are not blocked by this check.
- Nothing sets a non-ACTIVE status yet (modules 20, 21, 22 will). To suspend by hand: `UPDATE organizations SET status = 'SUSPENDED', status_changed_at = NOW(6) WHERE id = <org_id>;` and to restore: `status = 'ACTIVE'`. Effective immediately (no cache).
- `is_active` still exists and still blocks everything when 0 (expand/contract: it is removed in a later phase).

## Actor memo (Part B item 1)
- The JWT filter loads the signed-in user once per request (with role, permissions and allowed companies/branches) and `TenantAccess.actor()` and `AuthService.getCurrentUser()` reuse it. STOMP: once per frame.
- **Kill switch:** `APP_TENANT_ACTORMEMO_ENABLED=false` (environment) or `app.tenant.actor-memo.enabled=false`, then restart. Use it if anything behaves oddly right after a user's own access was edited, or on a `LazyInitializationException` mentioning `User`.

## Flag record (Phase 1 close 2026-11-27; Phase 2 flags added 2026-11-30)
Defaults are the `feature_flags.enabled_default` values shipped by the migrations. **Prod** = every existing client WAR and the SaaS live deployment: defaults only, no overrides until the owner turns a flag on per org.
**Staging** = the seeded synthetic tenants. **Dev / IT** = defaults; the integration tests turn flags on per test, and the isolation matrix runs with the F-12 and AI flags ON.

| Flag | Default (dev, prod) | Staging | Owner | Expires | In use since | ON means |
|---|---|---|---|---|---|---|
| `errors.uniform_not_found` | OFF | OFF | module-01 | 2027-06-30 | Step 5.2 | missing and out-of-scope records both 404 |
| `errors.ui_handler` | OFF | OFF | module-01 | 2027-06-30 | Step 5.3 | global D12 error UI in the frontend |
| `own_scope.enforced` | OFF | **ON** (seed, every org) | module-01 | 2027-12-31 | modules 06–12, 16, 18 | roles with data_scope OWN see only their own records |
| `own_scope.include_unassigned` | OFF | OFF | module-01 | 2027-12-31 | modules 06, 12 | OWN users also see and may claim unassigned leads/chats |
| `own_scope.customer_via_chats` | **ON** (V75) | ON | module-07 | 2027-12-31 | module 12 | OWN users also see customers through their chats (inert while `own_scope.enforced` is off) |
| `tenant.timezone_allowlist` | OFF | OFF | module-03 | 2027-12-31 | module 03 | company timezones limited to the 7 year-1 zones |
| `lead_settings.company_wide_writes` | OFF | OFF | module-04 | 2027-12-31 | modules 04, 15 | lead settings and saved-reply writes need company-wide scope |
| `products.company_wide_writes` | OFF | OFF | module-05 | 2027-12-31 | module 05 | product writes need company-wide scope |
| `delivery_settings.company_wide_writes` | OFF | OFF | module-09 | 2027-12-31 | module 09 | delivery settings writes need company-wide scope |
| `documents.company_code_prefix` | OFF | OFF | module-06 | 2027-12-31 | module 06 | new document numbers carry the company's random code |
| `broadcast.chunked_tx` | OFF | OFF | module-16 | 2027-06-30 | module 16 | chunked broadcast send, recovery, streamed audience |
| `ai.short_transactions` | OFF | OFF | module-18 | 2027-06-30 | module 18 | no transaction or counter lock during AI provider calls |
| `auth.subject_user_id` | OFF | OFF | module-02 | 2027-06-30 | Step 6.1 | JWT subject is the user id (old email tokens still accepted) |
| `auth.refresh_tokens` | OFF | OFF | module-02 | 2027-06-30 | Step 6.1 (keep OFF until the frontend refresh step) | 15-minute access + rotating 7-day refresh tokens (`docs/runbooks/auth-sessions.md`) |
| `broadcast.queue_v2` | OFF | OFF | module-16 | 2027-12-31 | not yet (P5) | durable broadcast queue |
| `webhook.async_inbox` | OFF | OFF | module-12 | 2027-12-31 | not yet (P5) | webhook inbox table |
| `reports.sql_v2` | OFF | OFF | module-10 | 2027-12-31 | not yet (P5) | reports in SQL |
| `tenant.invites_only` | OFF | OFF (e2e-invite.sh turns it ON for t01 during its run) | module-03 | 2027-12-31 | Step 6.4 | users of the org join by invitation; `POST /tenant/users` refuses a typed password (super admin excepted) |
| `platform.realm` | OFF | OFF (e2e-platform.sh turns it ON during its run) | module-21 | 2027-12-31 | Step 6.6 (6.7: also switches the legacy super-admin off) | `/platform/**` console and support sessions; legacy tenant super-admin shut out unless break-glass. Platform-wide (global default only; SQL only, the console refuses to change it) |
| `signup.public` | OFF | OFF (e2e-signup.sh turns it ON during its run) | module-20 | 2028-06-30 | Step 6.9a | public self-signup (`/public/signup`, `/public/verify-email`). Keep OFF in prod until billing (Phase 3), per-tenant keys (module 11, moved to Phase 3), the real legal texts and the Turnstile key pair are live |
| `entitlements.trial_limits` | OFF | OFF; ON per org for every self-signup tenant (set by provisioning) | module-20 | 2028-06-30 | Step 6.9a | trial limits for TRIAL orgs: 3 users, 1 WhatsApp number, 50 template messages a day, no broadcast until verified |
| `billing.enforce` | OFF | OFF (Step 7.8 turns it on per org) | module-22 | 2028-06-30 | Step 7.1 (shadow mode while OFF) | plan entitlements enforced for the org; OFF = would-be blocks only logged (`entitlement_shadow_events`); the trial limits stay enforced via `entitlements.trial_limits` (`plans-entitlements.md`) |
| `billing.einvoice` | OFF | OFF unless the CA confirms e-invoicing applies (turnover above Rs 5 crore) and a real provider exists | module-22 | 2028-06-30 | Step 7.2 B (V99; port + no-op provider) | India e-invoicing (IRN) after issue, only for an issuing entity with `einvoice_enabled`; the no-op provider records SKIPPED (`billing.md`) |
| `billing.invoicing` | OFF | OFF until the real issuing entities, tax rules and PDFs are signed off (CA / accountant) | module-22 | 2028-06-30 | Step 7.2 (V98) | issuing invoices and credit notes (numbering, tax snapshot); OFF = drafts only (`billing.md`) |
| `billing.dunning` | OFF | OFF until the owner decides (it can make a tenant read-only) | module-22 | 2028-06-30 | Step 7.2 B (V102) | an invoice unpaid 1 day after its due date, or a failed gateway payment, moves the organization ACTIVE -> PAST_DUE (then the lifecycle job's grace and suspension); OFF = reminders only (`billing.md`) |
| `billing.manual_checkout` | OFF | ON per org (or default) once the issuing entities have real bank / UPI details | module-22 | 2028-06-30 | owner 2026-12-07 (V103) | the org admin chooses a plan on Plan & billing, the invoice is issued with where to pay, FINANCE records the payment and the plan starts; OFF = "contact your account manager" (`billing.md`, Manual checkout) |
| `tenant.logo_storage` | OFF | OFF; ON per org (then `tenant-logo-migration` copies its base64 logos) | module-03 | 2027-12-31 | Step 8.1 (V115) | logos uploaded to object storage and served by URL; logo_url kept as well (dual write) (`tenant-admin.md`) |
| `crypto.tenant_keys` | OFF | OFF until `TENANT_DATA_KEK` is set; then ON per org (staging: all orgs re-encrypted, Step 7.3b) | module-11 | 2028-06-30 | Step 7.3b (V77) | credentials (WhatsApp, AI, Ads) encrypted with the organization's own data key; the `tenant-key-reencrypt` job moves existing rows both ways (`tenant-data-keys.md`) |
| `wa.byo_setup` | OFF | OFF; ON per org for the guided setup | module-11 | 2028-06-30 | Step 7.4 (V78) | guided WhatsApp setup: server-made verify token, Meta check outside transactions, the default verify token refused (`whatsapp-byo.md`) |
| `wa.token_health` | OFF | OFF; ON per org with `wa.byo_setup` | module-11 | 2028-06-30 | Step 7.4 (V78) | daily `whatsapp-token-health` job and token status from failed Meta calls; one email per number per company day (`whatsapp-byo.md`) |
| `wa.cost_display` | OFF | OFF; ON per org once the rate card is entered | module-23 | 2028-06-30 | Step 7.5 | capture of Meta's per-message pricing from status webhooks, estimates, the WhatsApp costs page and the cost alert (`whatsapp-costs.md`) |
| `wa.cost_actuals_sync` | OFF | OFF; ON per org after a staging check with a real Meta app | module-23 | 2028-06-30 | Step 7.5 (V107) | daily read of Meta's actual costs (pricing analytics) with the tenant's own token |
| `wa.tenant_send_limit` | OFF | OFF; ON per org when a tenant wants its own monthly limit | module-23 | 2028-06-30 | Step 7.5 (hook), Step 7.7 (inbox templates, broadcasts) | the tenant-set monthly limit on template sends (429 `WA_SEND_LIMIT`) |
| `branding.runtime` | OFF | OFF; ON per org once its branding is filled in (`e2e-branding.sh` turns it on for t01 / t02 during its run) | module-24 | 2028-06-30 | Step 8.2 (V116) | per-tenant display branding on `/t/{slug}/login` and in the app; X-Tenant-Slug checked against the token's org (`branding.md`) |

- Related properties (not flags; set per deployment): `PLATFORM_MFA_REQUIRED` (default false, owner decision 2026-11-30), `PLATFORM_BREAK_GLASS_LEGACY_SUPER_ADMIN` (default false), `CAPTCHA_MODE` (turnstile) / `TURNSTILE_SECRET`, `CAPTCHA_PASSWORD_RESET` (default false), `TENANT_PURGE_MODE` (DRY_RUN), `TENANT_LIFECYCLE_ENABLED`. Frontend runtime config: `turnstileSiteKey`, `signupEnabled` (default false).
- Rule (DoD 3): a flag that has been ON for every org for 2 weeks is removed with its old code path. The two "kept for one release" rollbacks, `broadcast.chunked_tx` and `ai.short_transactions`, expire on 2027-06-30.
- Check the live state: `SELECT f.flag_key, f.enabled_default, o.organization_id, o.enabled FROM feature_flags f LEFT JOIN feature_flag_overrides o ON o.flag_key = f.flag_key ORDER BY f.flag_key;`

