# Runbook: WhatsApp BYO setup and token health (module 11 P3, Step 7.4)

Each organization or branch connects **its own** Meta app and WhatsApp number (BYO). WiseNquire never uses a platform
Meta app. This step adds a guided setup screen, safer save rules and a daily token check.

| Piece | Where |
|---|---|
| Guided setup switch | flag `wa.byo_setup` (V78), default **OFF**, per org |
| Token health switch | flag `wa.token_health` (V78), default **OFF**, per org |
| Token status | `whatsapp_configurations.token_status` (`OK`, `EXPIRING`, `EXPIRED`, `REVOKED`, `UNKNOWN`), `token_checked_at`, `token_expires_at`, `token_meta_code`, `token_alerted_at` |
| Daily job | `whatsapp-token-health` (ShedLock), `whatsapp.token-health.cron` = 04:40 India time (Asia/Kolkata), `pause-ms` 500 between numbers |
| Alert email | outbox template `WHATSAPP_TOKEN_PROBLEM`, to the org owner and active org/company-level users with `COMPANY_BRANCH_SETTINGS` edit rights (max 20), at most once per number per company day |
| Setup info | `GET /whatsapp/configs/{id}/setup` |
| Callback URL | `WHATSAPP_WEBHOOK_CALLBACK_URL`; empty = `APP_PUBLIC_URL` + `/api/v1/whatsapp/webhook` |

## What changes with `wa.byo_setup` on (per org)
- A new number gets a random verify token made by the server (`wnq_…`); the one the browser sends is ignored. An
  existing number keeps its token.
- Before saving, the Phone Number ID and token are checked with Meta (`GET /{phone-number-id}`), with no transaction
  open; the display number comes from Meta. A Meta error answers `502 UPSTREAM_ERROR` with `details.metaCode`.
- **Platform default only:** when the flag's *global default* is on, Meta's webhook GET verification no longer accepts
  the built-in default verify token (`WHATSAPP_VERIFY_TOKEN`). A per-org override does not change this (the GET has no
  organization). Before turning the default on, make sure no tenant's Meta app still uses the built-in token: re-save
  its Callback URL in Meta with the number's own verify token (shown under **Webhook setup**).

Always (flag on or off): the app secret is required (400), and a verify token already used by another number is
refused (409). An empty verify token is generated.

## Duplicate verify tokens (V78)
V78 made `verify_token` unique. Where several numbers shared a token, the first kept it and the others got
`-<id>-<random>` appended. Meta only checks the verify token when the Callback URL or token is set or edited, so
webhooks already subscribed keep working. If a tenant re-enters its Callback URL in Meta, it must use the token shown on
the **Webhook setup** screen. Report of changed rows:
`SELECT id, company_id, verify_token FROM whatsapp_configurations WHERE verify_token REGEXP '-[0-9]+-[0-9a-f]{12}$';`

## Token health (`wa.token_health` on)
- The job reads each active number at Meta with its own token. `190` = `EXPIRED`; `10`, `200`, `131005` = `REVOKED`;
  anything else (Meta unreachable, other codes) = `UNKNOWN` without an alert.
- With the App ID and app secret, Meta's `debug_token` gives the expiry: within 7 days = `EXPIRING` (shown on the
  screen, not emailed). A token that never expires stays `OK`.
- Every Meta call that fails with those codes (sends, broadcasts, templates, test connection) updates the status at
  once; a successful test connection clears `EXPIRED`/`REVOKED`/`UNKNOWN`.
- The screen shows a badge per number, a **Reconnect token** button and a banner (setup page and Live Chat).
- Tenants should use a **permanent system-user token** (Business Settings > System users, expiry "Never",
  permissions `business_management`, `whatsapp_business_management`, `whatsapp_business_messaging`).

## Turning it on
1. Staging: `bash scripts/e2e-whatsapp-byo.sh` (from `deploy/staging`) must pass.
2. Production, per org: platform console > Feature flags > `wa.byo_setup` and `wa.token_health` > org override ON.
3. After a few orgs: turn `wa.token_health` on by default. Turn `wa.byo_setup` on by default only after the check in
   "What changes" above.

## Alerts and logs
- `whatsapp-token-health: Result[...]` (INFO) after each run with numbers checked; counts per status.
- `WhatsApp Graph API call failed: code=… subcode=…` (WARN) for every Meta error (never the token).
- Metric `jobs_runs_total{job="whatsapp-token-health"}` grows once a day on one instance.
- Many `EXPIRED` at once usually means the tenant used temporary tokens; many `UNKNOWN` means Meta was unreachable.

## Rollback
Turn both flags off: no checks, no emails, the old save behaviour (typed verify token, no Meta check) and the default
verify token accepted again. V78 stays (the unique index and the token columns are harmless).

## Graph API version
`WHATSAPP_CLOUDAPI_BASEURL` / `whatsapp.cloud-api.base-url` is `https://graph.facebook.com/v20.0`. Meta's docs show
v27.0 (2026-12); after a version is retired Meta answers with the oldest supported one. Moving to a current version is
an owner decision (test templates and sends on staging first).
