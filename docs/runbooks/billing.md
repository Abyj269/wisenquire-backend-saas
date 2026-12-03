# Runbook: billing — issuing entities, GST / VAT, invoices, credit notes (module 22 P3, Step 7.2 part A)

Who issues invoices (issuing entities), to whom (billing profiles), with which tax (data-driven rules), numbered
gap-free per entity and period, corrected only by credit notes; payments, the monthly invoice job, reminders, dunning
and the e-invoicing port (Step 7.2 part B). The billing screens are Step 7.3.

> **Everything tax-related is DRAFT.** The two seeded issuing entities are PLACEHOLDERS (owner decision 2026-12-03),
> the tax rules (GST 18%, export with/without LUT, UAE international) and the SAC code `998314` are assumptions, and the
> PDF wording needs sign-off by the chartered accountant (India) and the UAE accountant (Q6, Q7). Flag
> `billing.invoicing` stays **OFF** in production until then: without it nothing can be issued.

| Piece | Where |
|---|---|
| Issuing entities | `issuing_entities` (V96); seeded `IN-MAIN` (GSTIN `29AAAAA0000A1ZY`, INR, `INV/` `CN/`, financial year) and `AE-MAIN` (TRN `100000000000003`, AED, `INV-` `CN-`, calendar year), both `placeholder = 1` |
| Billing profiles | `billing_profiles` (V96): one per organization, created from the sign-up data; India unless the country is not IN |
| Tax rules | `tax_rules` (V97), `draft = 1` |
| Documents | `invoices`, `invoice_lines`, `credit_notes`, `credit_note_lines`, `billing_sequences` (V98) |
| Flag | `billing.invoicing` (V98), default OFF, per org |
| Platform API | `/platform/billing/**` (PLATFORM_ADMIN / FINANCE), every change audited |
| Tenant API | `/billing/profile`, `/billing/invoices(/{id}/pdf)`, `/billing/credit-notes(/{id}/pdf)`: org admins (or a role with `BILLING:VIEW`) |

## Before real invoicing (owner)
1. Platform console / `PUT /platform/billing/issuing-entities/{id}`: the real legal name, address, GSTIN and state (India)
   or TRN (UAE), the LUT reference and validity if exports are zero-rated, the series prefixes, then `placeholder: false`.
   The GSTIN check character and its state are validated; an Indian series must give numbers of at most 16 characters.
2. Which entity bills which customers (Q6): `PUT /platform/billing/profiles/{org}` with `issuingEntityId`.
3. With the CA: the GST rate, SAC code, export treatment, UAE international treatment and numbering style (calendar
   year or continuous). A change is a new tax rule from its start date (`POST /platform/billing/tax-rules`); issued
   invoices keep theirs (snapshotted per line). Mark signed-off rules `draft: false`.
4. Issue sample invoices on staging (GST intra-state, inter-state, export; UAE domestic, international) and a credit
   note; send the PDFs for sign-off.
5. Then `billing.invoicing` on per org (platform console > Feature flags).

## How an invoice is made
- `POST /platform/billing/invoices` {organizationId, lines[{description, sacCode?, quantity, unitPrice, source?}], dueDays?}
  creates a DRAFT (entity and currency from the tenant's profile). Drafts can be deleted; the tenant never sees them.
- `POST /platform/billing/invoices/{id}/issue` {issueDate?, supplyDate?}: in one transaction it decides the tax
  (place of supply: the GSTIN's state for B2B, else the address state; same state as the entity = CGST + SGST, another
  = IGST, outside India = export, zero-rated with a valid LUT; UAE: VAT 5% at home), snapshots it per line, freezes both
  parties and takes the next number. The issue date defaults to today in the entity's timezone, is never in the future
  and never before the series' last document.
- Numbers: `INV/26-27/000123` (India, financial year April–March in India time, restarts at 1), `INV-2027-000123`
  (UAE, calendar year) or `INV-000123` (continuous). Gap-free: a refused issue rolls back; numbering for one entity is
  serialised by a row lock on the entity (milliseconds).
- `POST .../void` {reason}: only issued, unpaid, without credit notes; the number is kept.
- `POST .../credit-notes` {reason, fullInvoice | lines[{invoiceLineId, net}]}: never more than is left per line; a whole
  line reverses its tax components exactly, a part is pro rata; its own series (`CN/26-27/000045`).
- PDFs: GST Tax Invoice (India) and UAE Tax Invoice layouts, INR with lakh grouping, amount in words. A placeholder
  entity's documents carry the watermark "DRAFT - placeholder issuer, not a valid tax invoice".

## Payments (part B)
- **Manual (bank transfer):** `POST /platform/billing/invoices/{id}/payments` {amount, currency, reference, paidOn?, note?}.
  Same currency as the invoice, never more than is owed (gross - credited - paid), one payment per reference. A part
  payment keeps the invoice ISSUED; the last one makes it PAID. Audited. A paid (or part-paid) invoice cannot be voided:
  issue a credit note.
- **Gateways:** `POST /billing/webhook/{provider}` (public; the provider's signature over the raw body; 256 KB max).
  Stored once in `payment_events` (provider + event id): a replay answers `REPLAY` and changes nothing. The invoice is
  found from the reference WiseNquire gave the gateway (`inv_<invoice id>`, or a unique invoice number), never from
  the tenant fields of the body. A wrong amount / currency or unknown invoice is kept with its `error` (200, so the
  gateway stops retrying): check `GET /platform/billing/payment-events`. No real adapter exists yet (Razorpay /
  Cashfree for INR, Telr / PayTabs / Network International for AED come later); `manual` has no webhook (404).
- **Status (D6):** when an organization in PAST_DUE has no overdue invoice left, it and its subscription return to
  ACTIVE at once. A failed gateway payment moves ACTIVE -> PAST_DUE only with flag `billing.dunning`.

## Monthly invoices and reminders (part B)
- FINANCE starts billing a tenant with `PUT /platform/tenants/{id}/subscription` {planCode, status: ACTIVE, currency,
  billingCycle: MONTHLY|YEARLY, nextInvoiceOn, reason}. While `nextInvoiceOn` is empty nothing is invoiced; TRIAL and
  LEGACY (every existing client) never are.
- Job `billing-monthly-invoices` (daily 02:00 India time): when `nextInvoiceOn` has come (issuing entity's timezone)
  and the org has `billing.invoicing`, one invoice per period with the plan price in the entity's currency (missed
  periods are caught up, at most 12 per run), then `nextInvoiceOn` moves on. A period is never invoiced twice.
  Default: **drafts** for FINANCE to check and issue; `billing.monthly.auto-issue=true` issues them and emails
  INVOICE_ISSUED. A plan without a price in that currency is skipped (log `[BILLING MONTHLY]`).
- Job `billing-reminders` (daily 09:00 India time): reminder email (INVOICE_REMINDER to the billing email, else the owner
  / org admins) 3 days before the due date, on it, and 3 and 7 days after; each step once per invoice, only the latest
  step if days were missed. With `billing.dunning`, 1 day after the due date the org goes ACTIVE -> PAST_DUE; the
  module 03 lifecycle job then emails PAYMENT_FAILED, makes it read-only after 7 days and SUSPENDED after 21.
- Run now (staging): `POST /platform/billing/jobs/monthly-invoices/run` {organizationId?, issue?} and
  `POST /platform/billing/jobs/reminders/run` {organizationId?}. Audited.

## E-invoicing (part B, India)
- Only with flag `billing.einvoice` on for the org AND `einvoiceEnabled: true` on the issuing entity. After the issue
  has committed, the provider registers the invoice (no transaction open); the result is in `einvoice_records` and in
  the issue response (`einvoice`). The only provider is a no-op (status SKIPPED): the IRP / GSP integration is built
  only if the CA confirms e-invoicing applies (aggregate turnover above Rs 5 crore in any year since FY 2017-18).

## Screens (Step 7.3)
- **Tenant: Plan & billing** (`/billing`; org admins or a role with BILLING:VIEW, read only): current plan and status
  (with the open balance when PAST_DUE), usage meters (amber from 80%), the plans offered (`GET /billing/plans`) with
  what blocks a downgrade, the billing profile (GST state, GSTIN with its check character, or TRN; org admins edit),
  invoices and credit notes with PDFs. The upgrade dialog and the PAST_DUE banner link here. Tenants cannot change
  plan themselves yet (no gateway): the page says to contact the account manager.
- **Platform console** (FINANCE / PLATFORM_ADMIN): *Invoices* (filter, new draft, issue, void, record payment, credit
  note, PDFs, payment events, run the monthly / reminder jobs), *Billing setup* (issuing entities with the PLACEHOLDER
  badge and the e-invoicing switch, tax rules), *Plans* (prices per currency, limits and features, Publish / Back to
  draft), and on a tenant: *Plan & billing* (change plan, billing cycle, next invoice date).
- **Offering a plan:** `PUT /platform/plans/{code}` {draft: false} (console: Publish). Tenants see public, non-draft
  plans that have a price in their billing currency. While every paid plan is DRAFT, the tenant page says plans are
  being finalised.
- **Downgrade blocking:** a plan change where current use (users, companies, branches, WhatsApp numbers, active
  automations, running broadcasts, ad connections) is above the new plan's limit (the org's override first) is refused
  with 409 `ENTITLEMENT_LIMIT` listing the blockers; FINANCE can force it (`force: true`, audited as `forcedOver`). The
  tenant keeps what it has but cannot add more. Monthly counters never block.

## Open items
- ~~Tenant purge deletes invoices~~ fixed in Step 7.9: a purge is held until `tenant.purge.billing-retention-years`
  (default 8) after the organization's last issued invoice or credit note (`tenant-admin.md`). Confirm the period with
  the CA (the property can change it).
- **GST state:** an Indian organization without a GST state (or GSTIN) cannot be invoiced. The monthly job skips it
  (log `[BILLING MONTHLY] ... no GST state`, counted as skipped); its Plan & billing page asks for the state. FINANCE
  can also set it (`PUT /platform/billing/profiles/{org}`). Sign-up still treats the state as optional.
- A real payment gateway adapter (owner chooses; 5-8 days each) and a real e-invoicing provider (only if it applies).
- Before `billing.dunning` goes on: agree the timing (PAST_DUE 1 day after the due date, read-only 7 days later,
  suspended after 21) with the owner.

## Rollback
Turn `billing.invoicing` off: no new numbers (the monthly job then skips the org). `billing.dunning` off: no automatic
status change. `billing.monthly.enabled=false` / `billing.reminders.enabled=false` stop the jobs. Issued documents are never deleted; corrections are credit notes.
