# Local review database on XAMPP (`wisenquire_saas_database`)

A complete, realistic copy of a running WiseNquire SaaS on this PC: 20 fictional businesses with their leads, WhatsApp
chats, quotations, deliveries, broadcasts, subscriptions and invoices, plus the platform console. It is for clicking
through every screen and operation before the same data moves to the Docker staging stack (MySQL 8).

- Database: XAMPP MariaDB 10.4 on `127.0.0.1:3306`, user `root` (local only), database `wisenquire_saas_database`.
- Nothing in `my.ini` is changed. The scripts raise the InnoDB buffer pool to 1 GB with `SET GLOBAL` (undone when MySQL restarts; the scripts set it again).
- Not for performance numbers: MariaDB 10.4 is not MySQL 8 (timings only count on Docker / MySQL 8).

## Build (or rebuild) the data
```bash
cd wse_leads_saas_backend
bash deploy/local/seed-local.sh            # first time: creates the database, Flyway builds the schema, then the seed (about 5 minutes)
bash deploy/local/seed-local.sh --reset    # drop and rebuild (asks you to type the database name; changes made during review are lost)
bash deploy/local/seed-local.sh --extras   # add only the extra data (history, automations, purposes, custom fields, AI, Ads) to the database as it is; keeps your edits
```
The first run writes `deploy/local/.env.local` (git-ignored): the shared password `SEED_USER_PASSWORD` and the keys
(reused from `deploy/staging/.env` when it exists, so the data can later move to Docker as it is).

## Run the app
```bash
bash deploy/local/run-local.sh                       # backend  http://localhost:8081/api/v1  (Ctrl+C stops it)
#   or in PowerShell: powershell -ExecutionPolicy Bypass -File deploy\local\run-local.ps1
cd ../wse_leads_saas_frontend && npm start           # frontend http://localhost:4201  (proxy -> 8081)
```
- Tenant login: http://localhost:4201/login. Platform console: http://localhost:4201/platform/login.
- Every account: the email from `deploy/local/LOGINS.md`, password `SEED_USER_PASSWORD` from `deploy/local/.env.local`.
- Owners (Org Admin) get a login code: on this PC it is shown on screen (`APP_DEV_MACHINE=true`). Other staff sign in with the password.
- Platform users: email and password only (platform MFA is off by owner decision, `PLATFORM_MFA_REQUIRED=false`; the console has no authenticator set-up screen).
- Full manual test, sign-up to daily use: [MANUAL-TEST-FLOW.md](MANUAL-TEST-FLOW.md).
- Port 8081 busy (another backend running, e.g. from the IDE)? The script refuses to start. Stop the other one, or run
  `PORT=8082 bash deploy/local/run-local.sh` (the API is then on 8082; `npm start` still proxies to 8081).
- Sign-up (new customer): http://localhost:4201/signup (or 4200 with plain `ng serve`). Needs `signup.public` on in the database
  (`UPDATE feature_flags SET enabled_default = 1 WHERE flag_key = 'signup.public'`) and `"signupEnabled": true` in
  `wse_leads_saas_frontend/src/assets/runtime-config.json` for the "Create an account" link. On this PC no captcha, and
  the confirmation link is shown on screen instead of emailed (like the login code). Use an email at a real domain (MX check).
- Mail goes to `127.0.0.1:1025` only (start Mailpit there if you want to read it), never to Gmail.
- The `npm run start:staging` server on 4200 talks to the Docker stack, not to this database.

## What is in it
| Tenant | Business | Region / zone | Plan, state | Size |
|---|---|---|---|---|
| t01 | Kerala Auto Hub (auto parts & car service) | Kerala + Karnataka/TN, Asia/Kolkata | Business yearly, active | 2 companies, 10 branches, 50,000 leads, 200,000 messages |
| t02 | Desert Palm Properties (real estate) | Dubai + Muscat | Business yearly, active | 2 × 2 branches, 2,000 leads, 8,000 messages |
| t03 | PulseFit (gyms) | Riyadh + Doha | Growth monthly, active (+10 users add-on) | same |
| t04 | Gulf Star Car Rentals | Bahrain + Kuwait | **Legacy** existing client (agents LEVEL, no OWN) | same |
| t05 | BrightPath Academy (coaching) | Kochi + Dubai | Growth yearly, active | same |
| t06-t14 | Dental, travel, furniture, interiors, jewellery, electronics, insurance, salon, logistics | all 7 zones | Starter / Growth, active | 2 branches, 100 leads, 400 messages each |
| t15 | ShiftEasy Packers & Movers | Mumbai | **Past due** (last invoice unpaid) | small |
| t16 | AutoTrust Used Cars | Sharjah / Dubai | **Suspended** (21 days past due) | small |
| t17 | PawCare Pet Clinic | Chennai | **Cancelled** 10 days ago | small |
| t18 | Shubh Vivah Wedding Planners | Jaipur | **Trial**, day 2 | 3 users, 1 WhatsApp number, 20 leads |
| t19 | SkillUp Training Institute | Dubai | **Trial**, ends in 3 days | 3 users, 80 leads |
| t20 | SunVolt Solar | Coimbatore | **Trial ended** 5 days ago | 3 users, 100 leads |

Realistic: names that fit each region, lead sources and products per industry (JustDial / IndiaMART in India, Bayut /
Property Finder in the UAE), 18 months of history with business hours, Friday / Sunday dips, Diwali / Onam / Ramadan /
Eid seasons, a real funnel (converted at the industry's rate, lost with reasons), calls, notes, quotations, deliveries,
chats in English / Manglish / Hinglish / Tamil / Kannada / Arabic with realistic reply times, auto-replies out of hours,
templates, past broadcasts, WhatsApp cost estimates and "actual" costs, business hours, holidays, saved replies.

**Deliberately fake:** phone numbers (right country code, then zeros no real number has: `+91 0000 123456`,
`+971 000 123456`), customer emails (`@example.com`), staff emails (`@<business>.test`), WhatsApp credentials
(nothing can be sent), tax numbers (format-valid but fictional), the issuing entities ("WiseNquire Software Pvt Ltd /
FZ-LLC"), and the WhatsApp rate card (illustrative values, marked as such).

Extra data (RealisticExtras, also run at the end of a full build): customer history, lead settings, the 12 built-in lead
fields, lead purposes (every lead has one), custom fields per industry with values, WhatsApp automations with run history
taken from real chat messages, AI settings per branch (fake key: AI buttons will fail with an OpenAI error, nothing is
charged), lead scores, chat summaries, Arabic translations, Meta / Google Ads connections (fake credentials) with campaigns,
daily spend and leads linked to their ad, platform decisions on sign-up email domains. Message languages are labelled by
the app's own detector (only inbound text). Left empty on purpose: voice transcriptions (no voice notes in the data) and
the internal webhook buffer `whatsapp_status_receipts`.

Platform side: platform users (admin, support, finance), the legacy super admin (break-glass only), subscriptions,
invoices issued through the app's own billing service (GST: CGST+SGST / IGST; UAE VAT 5% / zero-rated; numbering per
financial / calendar year, in date order), payments, a credit note (t07), lifecycle events, impersonation history,
audit entries, announcements, entitlement overrides (t03, t09), invitations, sign-up attempts.

Flags switched on in this database only (code defaults unchanged): `platform.realm`, `billing.invoicing`,
`wa.cost_display`, `branding.runtime`, `entitlements.trial_limits`; `own_scope.enforced` per tenant except t04.
While `platform.realm` is on, the legacy super admin cannot sign in (break-glass property off).

## Review checklist
1. Platform console: tenant list (20, with Active / Trial / Past due / Suspended / Cancelled), a tenant's detail,
   invoices and payments, credit note, rate card, announcements, impersonation history.
2. Each role of t01: Org Admin (all), Company Manager (one company), Branch Manager (one branch), Agent (own leads/chats only).
3. t04 agent: sees the whole branch (legacy client, LEVEL scope).
4. Leads list / Kanban / detail with timeline, quotation, delivery; customers; reports over 30 / 90 / 365 days.
5. WhatsApp inbox: chats, unread, 24-hour window, templates, costs; broadcasts history.
6. Trial tenants: limits (3 users, 1 number, no broadcast), the trial banner and the Getting-started trial summary; t20 after the end of the trial (everything closed except Plan & Billing and the export).
7. Do the operations you want to check (create, edit, assign, convert, quote, deliver). Note anything wrong.

## When the review is done
The reviewed data (including your edits) moves to Docker / MySQL 8 in Phase B: the schema is built there by Flyway on
MySQL 8 itself and only the data is copied (`mysqldump --no-create-info`), then checked table by table. Not built yet.

## Undo
```bash
/c/xampp/mysql/bin/mysql.exe -uroot -e "DROP DATABASE wisenquire_saas_database"
```
Your other XAMPP databases are not touched by any of these scripts.
