# Runbook: WhatsApp cost display (module 23 P3, Step 7.5)

Tenants connect their own Meta app and pay Meta directly (BYO). WiseNquire only **shows** what WhatsApp messages
cost: an estimate from Meta's published rates and, where available, Meta's own figures. Nothing is invoiced or rebilled.
Every view carries the label **"Estimate — Meta's invoice is authoritative."**

| Piece | Where |
|---|---|
| Capture and views | flag `wa.cost_display` (V52), default **OFF**, per org |
| Actuals sync | flag `wa.cost_actuals_sync` (V107), default **OFF**, per org |
| Send limit | flag `wa.tenant_send_limit` (V52), default **OFF**; the hook exists, the send paths call it from Step 7.7 |
| Charges | `whatsapp_message_charges` (V105): one row per wamid, org/company/branch from the receiving number |
| Actuals | `whatsapp_cost_actuals` (V106): half-hour buckets per account, phone, category, type and country |
| Rate card | `wa_rate_card` (V107), platform console > **WhatsApp rates** (`/platform/wa-rate-card`) |
| Settings | `whatsapp_cost_settings` (V107): alert amount and optional monthly send limit per company |
| Views | `GET /whatsapp/costs`, `GET /whatsapp/costs/organization`, `GET/PUT /whatsapp/cost-settings`; page `/whatsapp-costs` |
| Jobs | `whatsapp-cost-actuals` (05:10 India time, Asia/Kolkata), `whatsapp-cost-alerts` (hourly at :15), both ShedLock |
| Alert email | outbox template `WHATSAPP_COST_ALERT`, same recipients as the token alert, at most once per company month |

## How the estimate works
- Meta sends `pricing {billable, pricing_model, type, category}` on the **delivered** and **read** statuses
  (per-message pricing since July 2025). The first one is stored; a replay or the second status adds nothing.
- Charged = `type` is `regular` (`billable` is being deprecated by Meta and is used only when no type is sent).
  Free types (`free_customer_service`, `free_entry_point`, ...) are stored with cost 0.
- The status webhook has **no recipient country**: the market comes from the recipient's calling code
  (IN, AE, SA, KW, OM, QA, IQ; Bahrain, Jordan, Lebanon, Yemen = REST_OF_MIDDLE_EAST; anything else = OTHER).
  A message sent to a WhatsApp user id (BSUID) without a phone number has no market and no estimate.
- The rate used is the one for market x category valid on the message's UTC date, in the **company's currency**,
  else USD. It is stored on the row: a later rate never changes it.
- Estimates use **list rates**: Meta's volume tiers (utility, authentication) and the first 1,000 free service messages
  per number per month are not taken off. The page says so.

## Entering the rate card (platform admin)
1. Open Meta's rate cards (business.whatsapp.com/products/platform-pricing, "Rates"), in the currency your tenants'
   WhatsApp accounts use (INR for India: Meta requires INR billing for Indian accounts from 1 January 2027; AED or USD
   for the Gulf).
2. Platform console > **WhatsApp rates** > **Add rate**: market, category, currency, rate per message, the date Meta's
   rate starts (UTC), and a source note (e.g. "Meta INR rate card, Jan 2027"). Enter at least MARKETING, UTILITY and
   AUTHENTICATION for India and each Gulf market you serve, plus OTHER.
3. The same market, category, currency and start date replaces a rate. A new start date closes the previous rate.
   Messages that had **no** rate in the period are filled in at once; existing estimates stay.
4. A mistaken rate can be removed (estimates already taken from it stay). Every change is in the platform audit log.
5. Meta changes rates only on the first day of a quarter, with a month's notice: add the new rates before that day.

Until a rate exists, the page shows "N messages have no rate yet".

## Actual costs (`wa.cost_actuals_sync`)
- Once a day the job reads `GET /{waba}?fields=currency,pricing_analytics.start().end().granularity(HALF_HOUR).dimensions([PHONE,PRICING_CATEGORY,PRICING_TYPE,COUNTRY])`
  for the last `whatsapp.cost-actuals.lookback-days` (3) days, with the token of one active number on that account, and
  upserts the points (running it again gives the same rows; Meta's later corrections overwrite). No transaction is open
  during the call.
- Cost is in the WhatsApp account's currency (`currency` field). Accounts that share a Solution Partner's credit line
  get no cost from Meta.
- A token error (190, 10, 200, 131005) updates the number's token status (module 11, when `wa.token_health` is on).
- **To confirm with a real Meta app before turning it on for tenants:** the permission Meta requires
  (expected: `whatsapp_business_management`) and how late the figures arrive. `whatsapp.cost-actuals.granularity` can
  be set to `DAILY` if Meta refuses half-hour data over 3 days (DAILY buckets are UTC days).

## Alert and send limit
- A company sets an alert amount and currency on the WhatsApp costs page. The hourly job emails the WhatsApp admins
  once per company month when the month-to-date estimate (in that currency) reaches it; changing the amount allows a new
  email that month. The page also shows a banner.
- The monthly send limit counts outbound template messages (including broadcasts and automations, failed ones not
  counted) of the company month. Service-window replies are never counted. Over the limit, a template send gets 429
  `WA_SEND_LIMIT`. Wired in Step 7.7 into inbox template sends and broadcasts (a scheduled broadcast refused by it is
  marked FAILED with the reason); the inbox and broadcast pages show a banner.

## Turning it on
1. Staging: `bash scripts/e2e-whatsapp-costs.sh` (from `deploy/staging`) must pass.
2. Enter the rate card (above).
3. Production, per org: platform console > Feature flags > `wa.cost_display` > org override ON. Turn
   `wa.cost_actuals_sync` on per org only after checking one real account.
4. After a few orgs: turn `wa.cost_display` on by default.

## Alerts and logs
- `whatsapp-cost-actuals: Result[accounts=…, points=…, failed=…]` (INFO) after each daily run; `failed` > 0 with
  `account of config N failed (Meta code 190)` (WARN) = an expired tenant token.
- `whatsapp-cost-alerts: N alert(s) sent` (INFO).
- `WhatsApp charge capture failed for status …` (WARN): pricing could not be stored; the status itself was kept.
- Metrics `jobs_runs_total{job="whatsapp-cost-actuals"}` (daily) and `{job="whatsapp-cost-alerts"}` (hourly).

## Rollback
Turn the flags off: nothing is captured or synced, no alerts, the page and menu entry disappear (the API answers
`enabled: false`), the send limit is not checked. The tables and their rows stay.
