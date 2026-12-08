# Manual test flow on this PC: from sign-up to daily use

For clicking through the whole SaaS by hand on the local review database (`wisenquire_saas_database`, XAMPP).
Everything is local and fake: no real email or WhatsApp message leaves the machine. Labels below are the ones on screen.

Related documents:
- Accounts of the 20 seeded tenants and the platform users: [LOGINS.md](LOGINS.md)
- Starting the app, what each seeded tenant shows: [RUNBOOK-local-xampp.md](RUNBOOK-local-xampp.md)
- The same flows on the Docker staging stack (Mailpit, Meta mock): [../staging/MANUAL-TESTING.md](../staging/MANUAL-TESTING.md)
- Sign-up rules: [../../docs/runbooks/signup-onboarding.md](../../docs/runbooks/signup-onboarding.md) · platform console:
  [../../docs/runbooks/platform-admin.md](../../docs/runbooks/platform-admin.md) · billing: [../../docs/runbooks/billing.md](../../docs/runbooks/billing.md)

## 0. Start
1. XAMPP Control Panel: MySQL running.
2. Backend (Git Bash, from `wse_leads_saas_backend`): `bash deploy/local/run-local.sh`, wait for "Started LeadsSystemApplication".
   It switches on the developer-machine conveniences: login code and sign-up link shown on screen, no captcha, 100 sign-ups a day.
3. Frontend (from `wse_leads_saas_frontend`): `npm start` → http://localhost:4201 (plain `ng serve` → http://localhost:4200 works too).
4. Once per database (done 2026-12-07): `UPDATE feature_flags SET enabled_default = 1 WHERE flag_key = 'signup.public'`, and
   `"signupEnabled": true` in `wse_leads_saas_frontend/src/assets/runtime-config.json` (git-ignored) for the "Create an account" link.

Below, `APP` = http://localhost:4201 (or :4200). Password of every seeded account: `SEED_USER_PASSWORD` in `deploy/local/.env.local`.

**Reading an email (invitations, password reset).** Only the sign-up link and the login code are shown on screen. Other mails
wait in the database; the newest, with their links:
```bash
/c/xampp/mysql/bin/mysql.exe -uroot wisenquire_saas_database -e "SELECT id, to_address, template, variables_json FROM email_outbox ORDER BY id DESC LIMIT 5\G"
```
Copy the `link` from `variables_json` into the browser (or run Mailpit on port 1025 and read them at http://127.0.0.1:8025).

**The new tenant's id** (needed in the platform console):
```bash
/c/xampp/mysql/bin/mysql.exe -uroot wisenquire_saas_database -e "SELECT id, name, status FROM organizations ORDER BY id DESC LIMIT 3"
```

## 1. Sign-up
Open `APP/login` → "Create an account" (or `APP/signup`).

| Field | Enter |
|---|---|
| Business name | `Test Motors Kochi` |
| Your name | `Rahul Menon` |
| Phone (optional) | `+91 98470 00001` |
| Email | any address at a real domain, new each time: `rahul.test1@gmail.com`, `rahul.test2@gmail.com`, … Gmail, Outlook etc. are fine (no business email needed); throwaway-mail domains are refused; nothing is sent |
| Password / Repeat the password | `Test@12345` |
| Country | India |
| Time zone | India (IST, UTC+5:30) |
| State (for GST, optional) | Kerala |
| GSTIN (optional) | empty |
| I accept the Terms of Service / the Privacy Policy | tick both |

**Create account** → "Check your inbox" with a yellow box: click **open the confirmation link** → "Creating your workspace…"
→ you are signed in as the owner and land on Getting started.

Expect: a TRIAL tenant for 14 days with 3 users, 1 WhatsApp number, 50 business-started WhatsApp messages a day, no broadcast.

Also try:
- Same email again → still "Check your inbox", no link box, no second tenant (one email = one account on the whole platform).
- After confirming, sign up again with that same email → "Check your inbox" but no link box and no second tenant (that address
  gets an "account exists" email in `email_outbox`). (Seeded `.test` addresses are refused earlier: `.test` has no mail server.)
- Tenant & RBAC → Add New User with an email that already exists (any tenant) → "This email already has an account."
- Open the link a second time (copy it first) → "Your email is already confirmed".
- A UAE sign-up: Country United Arab Emirates, Time zone UAE (GST, UTC+4) → no GST fields, company currency AED.

## 2. Getting started
"SET UP YOUR WORKSPACE": the steps are buttons that open the right page (no forms here); "X of 4 done" updates as you go.
1. **Company details** → Tenant & RBAC, Companies & Branches: the company and branch created by sign-up. Open the company,
   **Add branch**: Branch Name `Kochi Main 2`, Branch Code `KOC-2`, City `Kochi` → **Create Branch**.
2. **Invite** → section 3.
3. **Connect WhatsApp** → section 6.
4. **Customers** (optional, "Coming soon").
5. **Open dashboard**.

**Trial details.** Above every page a blue banner: "Free trial · 14 days left · ends <date>" with **View plans** (amber in
the last 3 days). Under the wizard heading a box shows the days left, the end date and the limits (3 users, 1 WhatsApp
number, 50 business-started messages a day, broadcasts after verification or a plan). Existing (ACTIVE) clients see none.

**After the trial ends** (`vijay.subramanian@sunvolt.test`, section 9): every page opens "Your free trial has ended" with
the end date, **View plans**, **Sign out** and, for the org admin, **Prepare a new export** / **Download**. Only Plan &
Billing still opens; the API answers 402 `TENANT_TRIAL_EXPIRED` to everything except sign-in, billing and the export.

## 3. Team (menu Tenant & RBAC → "Users & Tenant Scoping")
1. "4-Tier Roles & Minute Permissions": the roles created by sign-up: **Admin** (organisation), **Manager** (branch, all its data),
   **Agent** (branch, own records only).
2. **Add New User** → How should this person get access? **Send an invitation by email**:

   | First Name | Last Name | Email | Assign Role | Branches |
   |---|---|---|---|---|
   | Anu | Joseph | `anu.test1@gmail.com` | Manager (BRANCH) | the sign-up branch |
   | Vishnu | Nair | `vishnu.test1@gmail.com` | Agent (BRANCH) | the sign-up branch |

   **Send Invitation** → "Invitation sent to …". The Invitations panel shows them as Waiting. On this PC no email is sent:
   a yellow box "Developer machine: no email was sent" shows the link with **Copy link**.
3. Accept: copy the link from the yellow box (or `email_outbox`, section 0), open it in a **private window** → "Join Test Motors Kochi" →
   First name, Choose a password `Test@12345`, Repeat → **Create my account** → sign in. Do both.
4. **Trial limit:** after both joined (owner + 2 = 3 users), invite a third (`sneha.test1@gmail.com`) → refused with a
   409 plan-limit error (users 3 of 3). Pending invitations do not count; the limit is checked at invite and again at accept.
5. **Resend** a waiting invitation → a new link in the yellow box; the old link stops working. The panel keeps one row
   per email (resending three times still shows one Waiting row, no extra Revoked rows).

## 4. Leads (menu Lead Pipeline)
1. **Create New Lead**, three times:

   | Phone Number | First Name | Last Name | Lead Purpose | Lead Source | Assigned To |
   |---|---|---|---|---|---|
   | `+91 98470 10001` | Arun | Kumar | first in the list | Walk-in (or any) | Vishnu Nair |
   | `+91 98470 10002` | Meera | Pillai | first in the list | any | Vishnu Nair |
   | `+91 98470 10003` | Faisal | Rahman | first in the list | any | (empty) |

   Notes & Requirements: `Needs brake service quote`. → **Create Lead**. New leads start at "Lead Opened", assigned ones at "Lead Assigned".
2. Switch **Kanban** / **Grid Table**; filters; search `Arun`.
3. Open Arun (`APP/leads/<id>`): change "Target Closing Date" and "Estimated Deal Value" → **Save Changes**; in the
   Activity panel write a note and send it (optionally attach a file).
4. Grid: **Reassign** on Faisal → Assign to Sales Executive: Vishnu, Assignment Notes → **Confirm Reassignment**.
5. Lost: on Meera choose a Lost stage → Reason (list) + Notes (both required) → **Mark as Lost**.
6. **Isolation:** sign in as Vishnu (Agent) → only his assigned leads; before step 4 he must not see Faisal (unassigned
   leads are hidden from Agents in new tenants). Sign in as Anu (Manager) → all leads of her branch.
7. Settings that shape the lead form are in **Dynamic Settings** (Fields & Forms, Lead Statuses, Lead Purposes, Lost Reasons, Lead Sources, Product Master).

## 5. Quotations, conversion, customers, deliveries
1. Lead Arun → tab Quotations → **New Quotation** (or menu Quotations → New Quotation → pick the lead).
   Line Items: **+ Add Custom Line** `Brake pad set` Qty 2, Unit Price 2500, VAT % 18; second line `Labour` 1 × 800.
   **Save Quotation** → **Print Preview** → **Download PDF** (INR, date in Asia/Kolkata).
   "Send via WhatsApp" needs a connected number and a chat with this customer: expected to fail here.
2. **Convert** Arun → Customer Account Name `Arun Kumar`, Final Agreed Deal Value `5800`, Conversion Notes → **Complete Conversion**.
3. Menu **Customers** ("Customer Master"): Arun is there (customers come only from leads and chats; there is no add button). Edit → Save.
4. Deliveries: **Dynamic Settings → Delivery Management → tick "Enable Delivery Management" → Save Changes**; the menu
   item Deliveries appears. On a lead → **Schedule Delivery**: Delivery Date tomorrow, Recipient Name `Arun Kumar`,
   Recipient Phone `+91 98470 10001`, Address Line 1 `MG Road, Kochi` → **Schedule Delivery**. See it in Deliveries and
   `APP/deliveries/calendar`. (The map picker needs a Google Maps key; leave it.)

## 6. WhatsApp (bring your own Meta app)
Menu **WhatsApp Setup** → **Add Number** → steps 1 Meta app, 2 Permanent token (instructions only, **Next**) → 3 Credentials:
Branch, Phone Number ID `123456789012345`, WhatsApp Business Account ID `987654321098765`, Access Token `test-token`,
App Secret `test-secret`, Webhook Verify Token `local-verify`, Display Phone Number `+91 98470 00001` → **Save and continue**
→ 4 Webhook (copy fields) → 5 **Test Connection**. With fake values the test **fails** (no Meta on this PC): expected.
A real test needs your own Meta developer test number.
- Trial limit: a second number is refused (1 number in the trial).
- With a fake number: **WhatsApp Templates → Create Template** and **Broadcasts → Create Campaign** open, but sending fails at Meta.
- **Broadcasts** during the trial: refused ("not in your plan") until the business is verified (section 8.2).
- To see real-looking chats, templates, costs and broadcasts, sign in as `divya.mathew@keralaautohub.test` (seeded):
  WhatsApp Inbox (24-hour window, Send Template, Create Lead from this Chat), WhatsApp Costs, Broadcasts history.

## 7. The rest, as the owner
- **Dashboard**, **Reports** (30 / 90 / 365 days; "today" follows the company time zone).
- **Plan & Billing**: Current plan (Trial, "Trial ends"), Usage meters, Plans (cannot be chosen here: "contact your account
  manager"), Billing details (Legal name, Address, City, PIN code, GST state, GSTIN) → **Save billing details**.
  The Plans list shows only plans the platform has published (Platform → Plans → **Publish**; **Back to draft** hides
  one again). Published locally on 2026-12-07 (prices exclude GST / VAT; Trial and Legacy are never listed):

  | Plan | INR month / year | AED month / year | Users | Companies | Branches | WhatsApp numbers | Automations | Broadcast recipients a month | Deliveries | Advanced reports |
  |---|---|---|---|---|---|---|---|---|---|---|
  | Starter | 1,499 / 14,990 | 99 / 990 | 5 | 1 | 2 | 1 | 5 | 2,000 | no | no |
  | Growth | 3,999 / 39,990 | 249 / 2,490 | 15 | 2 | 5 | 3 | 25 | 15,000 | yes | yes |
  | Business | 9,999 / 99,990 | 599 / 5,990 | 50 | 5 | 20 | 10 | 100 | 100,000 | yes | yes |

  Check: three cards in INR with these limits; Current plan still Trial; a card lists anything you already use more of
  than that plan allows.
- **Choose a plan and pay** (flag `billing.manual_checkout`, on in this local database): each card other than the current one has
  **Choose monthly** / **Choose yearly** (org admin only; others see "Ask your organization administrator").
  1. Growth → **Choose monthly** → confirm. An invoice is issued at once (`INV/26-27/…`, 3,999 + GST) and a yellow box
     "Growth plan (monthly): waiting for your payment" shows the amount, due date (7 days) and where to pay: account name,
     bank, account number, IFSC and UPI ID, each with a copy button. These are fake local details (HDFC Bank (TEST),
     `000000000000`, `HDFC0000000`, `wisenquire@upi`): do not pay. The plan does **not** change yet.
  2. **Invoice PDF**: the same details are printed under "How to pay".
  3. Type a reference, e.g. `UTR123456` → **Send reference** → "Reference sent".
  4. Choosing another plan replaces the waiting invoice (the old one becomes VOID); **Cancel this plan choice** voids it too.
  5. Section 8 step 7b: finance records the payment → the plan starts that day; Plan & Billing shows Growth, Monthly, next invoice in a month.
  With the flag off the cards say "To move to this plan, contact your WiseNquire account manager", as before.
- **Locked menu items** (trial before business verification): **Broadcasts** is dimmed with a lock; clicking it opens
  "Not included in your plan" with a Plan & billing button instead of the page. The same dialog appears whenever the
  server refuses something for the plan (e.g. inviting a 4th user). Existing clients never see locks (limits not enforced).
- **Sidebar**: on a small window the menu scrolls; Getting Started stays at the bottom.
- Tenant & RBAC → **Security & Data**: Branch IP restriction, Email code for all users, Support access, Support sessions.
- `APP/audit-log` (no menu item): sign-up, invitations and your changes.
- Password change: only through **Forgot password?** on the login page (link read from `email_outbox`). There is no profile or 2FA page.

## 8. Platform console
`APP/platform/login` as `arjun.varma@wisenquire.test` (platform admin), email and password only. (No authenticator step:
MFA is off by owner decision, `PLATFORM_MFA_REQUIRED=false`.)
1. **Tenants** → search `Test Motors` → open it: TRIAL, trial end, users, usage, "Limits enforced".
2. **Business verified → Change** → tick "The business is verified", Note `GST certificate checked` → **Save**.
   As Rahul: Broadcasts → Create Campaign is no longer refused for the plan.
3. **Extend trial**: Days `7`, Reason `sales call` → confirm. Plan & Billing shows the new end date.
4. **Suspend** (Reason required) → Rahul's next click shows the suspended page. **Reactivate** → works again.
5. Plan & billing card → **Change plan**: Plan `STARTER`, Status ACTIVE, Currency INR, Billing cycle MONTHLY, Reason → **Save**.
   The trial limits stop; Plan & Billing shows Starter.
6. **Open support session** as `neha.kapoor@wisenquire.test` (support): Reason `ticket 101`, Length 30 → **Start and open in a
   new tab** → red banner, read-only. As Rahul: Security & Data → Support sessions, and `APP/audit-log`.
   (If Rahul switched "Support access" off, the button is disabled: that is the check.)
7. Billing as `faisal.rahman@wisenquire.test` (finance): **Invoices → New invoice**: Organization id (section 0), Days to pay `15`,
   line `WiseNquire Starter – December 2026`, SAC `998314`, Qty 1, Unit price `1999` → **Save draft** → Open → **Issue**
   (number `INV/26-27/…`, CGST+SGST for Kerala) → **Record payment**: Amount = the total, reference `UTR123456`, today → **Record**
   → PAID. As Rahul: Plan & Billing → Invoices → **PDF**. Try a **Credit note** on another invoice.
   7b. **Invoices → Plan requests** (as finance): the plan Rahul chose in section 7, its invoice, amount and the reference he
   typed → **Open invoice** → **Record payment** (Amount = the total, reference = his UTR, today) → **Record**. As Rahul: the
   yellow box is gone and the plan is Growth from today. The request moves to "Paid" in the list.
   **Billing setup** → the banknote button on an issuing entity: where tenants pay (account name, bank, account number,
   IFSC, UPI ID; IBAN / SWIFT for the UAE entity; a note). "no pay-to" marks an entity without them.
8. Also look at **Plans** (Publish, + Price, edit limits), **Feature flags** (+ Override per organization), **Announcements**,
   **WhatsApp rates**, **Billing setup**, **Support sessions**.
9. Staff-created customer: **Tenants → New tenant** (Organization name, Start as Trial, Trial days 14, Owner email
   `owner.test1@gmail.com`, names) → **Create and invite** → owner accepts the link from `email_outbox`.

## 9. Other states (seeded tenants, no waiting)
| Owner account | Shows |
|---|---|
| `neha.agarwal@shubhvivah.test` | trial, day 2 |
| `shamma.almazrouei@skillup.test` | trial ends in 3 days |
| `vijay.subramanian@sunvolt.test` | trial ended: only "Your free trial has ended", Plan & Billing and the export. On Plan & Billing he can still choose a plan and fill in the billing details; once finance records the payment the account is ACTIVE again |
| `yash.deshmukh@shifteasy.test` | past due |
| `hamad.alshamsi@autotrust.test` | suspended |
| `keerthana.raman@pawcare.test` | cancelled |
| `majid.janahi@gulfstar.test` and its agents | legacy client: agents see the whole branch |

Owners get a 4-digit login code after the password; on this PC it is shown on screen.

## Note what is wrong
For each problem: the section and step, the account, what you expected, what happened, a screenshot.

## Reset
- Remove your test sign-ups and edits: `bash deploy/local/seed-local.sh --reset` (rebuilds everything, about 5 minutes).
- Close sign-up again: `UPDATE feature_flags SET enabled_default = 0 WHERE flag_key = 'signup.public'`.
