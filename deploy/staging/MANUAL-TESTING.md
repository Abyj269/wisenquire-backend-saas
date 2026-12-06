# Manual testing on local staging (dummy tenants and users)

Everything here is local and synthetic: `*.staging.test` / `*.manual.test` addresses, no real email leaves the machine
(Mailpit catches it), WhatsApp goes to a Meta mock. Never use these users or this setup in production.

## Start
```bash
cd wse_leads_saas_backend/deploy/staging
bash scripts/up.sh                 # build + start (Docker Desktop running)
bash scripts/seed.sh --ci          # first time only: 8 tenants, 117 users (reset: bash scripts/reset.sh --ci)
bash scripts/manual-test.sh        # switch on the manual-test setup (undo: bash scripts/manual-test.sh --off)
```
**Password of every dummy user** (tenant users and the platform users below): `SEED_USER_PASSWORD` in `deploy/staging/.env`.

## Addresses
| What | URL |
|---|---|
| App (tenant login) | http://127.0.0.1:8180/login |
| Branded login t01 / t02 | http://127.0.0.1:8180/t/stg-t01/login · http://127.0.0.1:8180/t/stg-t02/login |
| Sign-up (new customer) | http://127.0.0.1:8180/signup |
| Platform console | http://127.0.0.1:8180/platform/login |
| Mailpit (OTP codes, invitations, verification, invoices, reminders) | http://127.0.0.1:8025 |
| Meta mock (what WhatsApp would have received) | http://127.0.0.1:8089/__admin/requests |
| API health | http://127.0.0.1:19090/actuator/health |

Login = email + password, then a 6-digit OTP: open Mailpit, newest mail to that address.

## Tenants
| Tenant | Slug | Plan | Companies / timezone | Turned on by manual-test.sh |
|---|---|---|---|---|
| t01 "Alpha Motors" | stg-t01 | GROWTH (enforced; over its limits on purpose) | 2 companies, Asia/Kolkata, INR | branding (green), logo storage, WhatsApp costs |
| t02 "Bravo Clinics" | stg-t02 | STARTER (enforced) | Asia/Dubai + Asia/Muscat (AED) and one INR company | branding (purple), logo storage, WhatsApp costs |
| t03 | stg-t03 | BUSINESS (enforced) | Gulf zones | — |
| t04 | stg-t04 | LEGACY (no limits, like an existing client) | Asia/Bahrain | invoicing, BYO guided setup, token health, costs, logo storage |
| t05 | stg-t05 | STARTER (enforced) | — | — |
| t06–t08 | stg-t06…08 | LEGACY | small | — |

## Users (same pattern in every tenant; replace `t01` with `t02` … `t08`)
| Persona | Email | Sees |
|---|---|---|
| Organization admin | `org.admin@t01.staging.test` | everything in the org; tenant admin, billing, audit log, security & data |
| Company manager | `company.mgr.c1@t01.staging.test` (also `c2` in t01) | company c1 |
| Branch manager | `branch.mgr.c1b1@t01.staging.test` (`c1b2`, `c1b3`, `c2b1`… in t01) | branch c1b1 |
| Agent (OWN scope) | `agent1.c1b1@t01.staging.test`, `agent2.c1b1@t01.staging.test` | only leads / chats assigned to them |
The full list (117 users) is `deploy/staging/personas.csv`.

## Platform users (WiseNquire staff; console only)
| Role | Email | Can |
|---|---|---|
| Platform admin | `platform.admin@platform.manual.test` | everything: tenants, status, flags, announcements, rates, plans, billing |
| Support | `support@platform.manual.test` | find tenants, read-only support sessions |
| Finance | `finance@platform.manual.test` | plans, invoices, payments, billing setup |
While the setup is on (`platform.realm`), the old tenant "super admin" login is switched off by design.

## Flows to try
1. **New customer, start to end:** `/signup` (Turnstile test widget, needs internet) → verification mail in Mailpit →
   the trial workspace opens → `/getting-started` wizard (company, branch, WhatsApp) → Tenant admin → invite a teammate →
   accept the invitation from Mailpit in a private window. Trial limits: 3 users, 1 number, 50 template messages a day,
   no broadcast until verified. Then, as platform admin: Tenants → find it → verify the business / change its plan.
2. **Customer created by staff instead:** platform admin → Tenants → New tenant → the owner invitation arrives in Mailpit.
3. **Isolation:** sign in as `agent1.c1b1@t01…` (only own leads and chats), as `branch.mgr.c1b1@t01…` (one branch),
   then as `org.admin@t02…` (nothing of t01). Log out as t01 and in as t02 in the same tab: nothing of t01 stays.
4. **Branding:** open the two branded login addresses; Tenant admin → Organization → display name, colours, message, logo.
5. **Plans and limits:** as `org.admin@t01…` add a user or branch → "Plan limit reached" dialog (t01 is over GROWTH);
   Plan & billing shows the meters and plans. As platform admin / finance: Plans (edit limits, publish a plan) and a
   tenant's Plan & billing (change plan; a downgrade below use is refused unless forced).
6. **Billing (t04):** finance → Invoices → New invoice for t04 (org id 4) → Issue (number `INV/26-27/…`, placeholder
   issuer watermark on the PDF) → Record payment → PAID. As `org.admin@t04…`: Plan & billing → the invoice and its PDF.
   Run "Reminders" / "Monthly invoices" from the Invoices page to see the jobs (mails in Mailpit).
7. **WhatsApp (t04):** WhatsApp Setup → guided 5 steps (the Meta mock answers; a real number needs your own Meta app);
   Live Chat, templates, broadcasts (sends go to the mock), WhatsApp Costs (t01, t04).
8. **Sales:** leads (Kanban, filters, assign), customers, quotations (PDF, send via WhatsApp → mock), deliveries
   (if switched on for the company), reports and dashboard (amounts in INR / AED, dates in the company's timezone).
9. **Support session:** support user → Tenants → a tenant → Open support session (read-only, red banner) → the tenant
   admin sees it under Tenant admin → Security & Data → Support sessions, and in the Audit log.
10. **Security & data:** Tenant admin → Security & Data (2FA policy, support access switch, full data export).

## Reset
- Undo the manual-test switches: `bash scripts/manual-test.sh --off`
- Fresh data: `bash scripts/reset.sh --ci` then `bash scripts/manual-test.sh` again (logs everyone out).
