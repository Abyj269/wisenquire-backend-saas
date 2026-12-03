# Plans and entitlements (module 22, Step 7.1)

## What exists
- **V95 tables:**
  - `plans`;
  - `plan_prices` (INR, AED; monthly and yearly; a new row per change, from `valid_from`);
  - `plan_entitlements` (FEATURE `enabled` / LIMIT `limit_value`, where NULL = unlimited);
  - `subscriptions` (one per org);
  - `organization_entitlement_overrides`;
  - `usage_counters`;
  - `entitlement_shadow_events`.
- **Seeded plans:**

  | Code | Price / month (INR, AED) | Limits | Features |
  |---|---|---|---|
  | `TRIAL` | — | 14 days; 3 users; 1 WhatsApp number; 50 template messages a day | No broadcast until verified |
  | `LEGACY` | — | none | Everything on |
  | `STARTER` (**DRAFT**) | ₹1,499 / AED 99 | 5 users, 1 company, 2 branches, 1 number; broadcasts 2,000 recipients a month, 2 active; 5 automations; 200k AI tokens a month; 1 ad connection; 5 GB storage | No deliveries, no advanced reports |
  | `GROWTH` (**DRAFT**) | ₹3,999 / AED 249 | 15 users, 2 companies, 5 branches, 3 numbers; broadcasts 15,000 a month, 5 active; 25 automations; 1M AI tokens; 3 ad connections; 20 GB | Everything on |
  | `BUSINESS` (**DRAFT**) | ₹9,999 / AED 599 | 50 users, 5 companies, 20 branches, 10 numbers; broadcasts 100,000 a month, 20 active; 100 automations; 5M AI tokens; 10 ad connections; 100 GB | Everything on |

  - Yearly price = 10 × monthly.
  - Prices exclude GST / VAT.
  - Owner decision 2026-11-30: the three paid plans are drafts. Change them in the platform console (FINANCE) or with
    the endpoints below before launch.
- **Migration:** every organization that existed at V95 got a subscription: TRIAL orgs → TRIAL, everyone else →
  LEGACY. **Existing clients are unchanged.**

## How an entitlement is decided (`PlanEntitlements`)
1. **Order:** the org's override, then its subscription's plan, then **deny**, for a key the plan lacks.
   - An org without a subscription row counts as TRIAL while its status is TRIAL, and LEGACY otherwise.
2. **Enforcement:**
   - **Enforced** when flag `billing.enforce` is on for the org, or for the confirmed trial limits. Those apply to plan
     TRIAL with org status TRIAL and flag `entitlements.trial_limits` on, exactly as in module 20.
   - **Otherwise shadow mode:** the call goes ahead, and the would-be block is:
     - logged (`Entitlement shadow block: org … plan … key …`);
     - counted (Micrometer `entitlement.shadow.blocks{key,plan}`);
     - stored in `entitlement_shadow_events`.
3. **A verified trial** (module 21's business-verification toggle) may broadcast.
4. **Counting:**
   - **Metered** (`broadcast_recipients_month`, `ai_tokens_month`, `broadcasts_per_month`, `storage_mb`):
     `usage_counters`, per calendar month in the org's first company's timezone (`'ALL'` for storage). `consume` is
     one conditional UPDATE, so concurrent calls never pass the limit.
   - **Everything else is counted live:** users, companies, branches, WhatsApp numbers, active automations, active
     broadcasts, ad connections, template messages today, and leads created this month (`leads_per_month`, each
     company's month in its own timezone, Step 7.6). Deactivating a user, company or branch frees its slot at once;
     switching it back on is checked again.
5. **Cache:** 60 s per org. Platform changes clear it on the instance that made them; other instances catch up within
   60 s.
6. **Wiring:**
   - Module 20: users (create, invite, accept), WhatsApp numbers, template sends, broadcasts on trial.
   - **Step 7.6 (CRM modules):** `companies` (create, re-activate), `branches` (create, re-activate), `users`
     (re-activate), `leads_per_month` (every lead create; the WhatsApp auto-create path checks first and **skips with a
     log line**, never failing the webhook), feature `QUOTATIONS` (create, update, send; reading and PDFs stay open),
     feature `DELIVERIES` (create, and switching the company's module on; `GET /settings/delivery-settings` returns
     `planAllowsDeliveries`, and the module is usable when that and the company switch are both on).
   - **Step 7.7 (messaging modules):** inbox template sends (trial cap, plus the tenant's own monthly limit `WA_SEND_LIMIT`);
     broadcasts: `broadcast_active_per_org` (create when scheduled, send), the tenant limit and `broadcast_recipients_month`
     (consumed in the send transaction, so a refusal counts nothing); the **scheduler** marks a refused scheduled broadcast
     FAILED with `failure_code` / `failure_message` (V83) instead of retrying it every minute; automations: feature
     `AUTOMATION` + `automations` on publish; AI: the organization's `ai_tokens_month`, reserved with the per-branch
     counters before the provider call, given back on failure and corrected to the real usage afterwards
     (`EntitlementService.record`, never refuses); ads: feature `ADS` + `ad_connections` on connect / re-activation, and
     the hourly sync skips organizations without ADS (enforced) or SUSPENDED / CANCELLED.
   - The global upgrade dialog shows only while flag `errors.ui_handler` is on for the org: turn it on with
     `billing.enforce` (Step 7.8). Pages still show their own error message.
   - Frontend (Step 7.6): `EntitlementsService` (`GET /me/entitlements`), `*appHasFeature`, `<app-locked-feature>`;
     Quotations and Deliveries hide their create actions and show a locked card when the plan lacks the feature.
   - `leads_per_month` exists on every plan as unlimited (V101): set real limits on the paid plans before Step 7.8.

## Shadow-mode report (before switching enforcement on)
```sql
SELECT entitlement_key, COUNT(*) AS blocks, COUNT(DISTINCT organization_id) AS orgs, MAX(at) AS last
FROM entitlement_shadow_events WHERE at > NOW() - INTERVAL 30 DAY GROUP BY entitlement_key ORDER BY blocks DESC;
```
- Per tenant: `GET /platform/tenants/{id}/entitlements` shows `shadowBlocksLast30Days`.

## Switch enforcement on (per org; Step 7.8 does it on staging)
- **On:**
  ```sql
  INSERT INTO feature_flag_overrides (flag_key, organization_id, enabled, set_by, reason)
  VALUES ('billing.enforce', <org>, 1, 'ops', 'enforce plan') ON DUPLICATE KEY UPDATE enabled = 1;
  ```
- **Rollback:** delete the override. It applies within 60 s, or restart the API.
- **Before switching on for an existing client:** move them off LEGACY onto a real plan, or keep LEGACY (it never
  blocks).

## Staging enforcement check (Step 7.8)
- `bash scripts/enforce-staging.sh` (from `deploy/staging`) puts synthetic tenants on real plans (t01 GROWTH INR, first AED
  tenant STARTER, first other INR tenant STARTER, next BUSINESS; the rest stay LEGACY as controls) and turns
  `billing.enforce` and `errors.ui_handler` on for them only. `--off` undoes it (subscriptions marked `gateway = 'staging-enforce'`).
- `bash scripts/e2e-entitlements.sh` runs the probes twice: shadow mode (everything must go through; would-be blocks
  recorded) and enforced (each write must be refused exactly when the tenant's `/me/entitlements` says so, with
  `ENTITLEMENT_LIMIT` 409 or `FEATURE_NOT_IN_PLAN` 403; reads must keep working). Report: unexpected blocks, missed
  blocks, wrong codes. Use a fresh `reset.sh --ci` for a clean run (the probes create data).
- Integration tests: `mvn verify -Dit.billingEnforce=true` runs the isolation matrix with enforcement on for every org
  (the matrix orgs are LEGACY, so every row must stay the same).
- Production defaults are not touched by any of this.

## Platform endpoints (`/platform/**`)

| Endpoint | Who | What |
|---|---|---|
| `GET /platform/plans` | SUPPORT, FINANCE, ADMIN | Plans with current prices, entitlements and subscriber counts |
| `PUT /platform/plans/{code}/entitlements/{key}` | FINANCE, ADMIN | Feature `{enabled}`, or limit `{limit}` / `{unlimited:true}`. Applies to every subscriber |
| `POST /platform/plans/{code}/prices` | FINANCE, ADMIN | `{currency, priceMonthly, priceYearly, validFrom?}` |
| `GET /platform/tenants/{id}/entitlements` | SUPPORT, FINANCE, ADMIN | Plan, features, limits with use, overrides, shadow blocks |
| `PUT` / `DELETE /platform/tenants/{id}/entitlement-overrides/{key}` | FINANCE, ADMIN | Per-org exception (a reason is required) |
| `PUT /platform/tenants/{id}/subscription` | FINANCE, ADMIN | `{planCode, status?, periodEnd?, currency?, reason}`. Payment and invoices come in Step 7.2 |

- Keys are code-owned: the `Feature` enum names and the `Metric` keys. An unknown key gets 404.
- Every change is in `audit_log` (`impersonated_by` = the platform user).

## Tenant endpoint
- `GET /me/entitlements` returns:
  - the plan;
  - the subscription status and trial end;
  - `enforced`;
  - `features`;
  - `limits` (`limit`, null = unlimited, and `used`).

  The frontend's `*appHasFeature` and usage meters use it (Step 7.3).
- **New tenants:** self-signup gets TRIAL. `POST /platform/tenants` gets TRIAL, the named plan when it exists, or
  LEGACY. `organizations.subscription_plan` is kept equal to the plan code, for plan-targeted announcements.
