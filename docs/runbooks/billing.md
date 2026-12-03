# Runbook: billing — issuing entities, GST / VAT, invoices, credit notes (module 22 P3, Step 7.2 part A)

Who issues invoices (issuing entities), to whom (billing profiles), with which tax (data-driven rules), numbered
gap-free per entity and period, corrected only by credit notes. Payments, the monthly invoice job, reminders and
e-invoicing are Step 7.2 part B; the billing screens are Step 7.3.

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

## Open items
- **Tenant purge deletes invoices.** `TenantPurge` removes every row of an organization, which now includes its
  invoices and credit notes; GST and UAE VAT require keeping them for years. Purge runs in DRY_RUN mode today
  (`TENANT_PURGE_MODE`); decide the retention rule before enabling it.
- Part B: payment gateway port and manual "mark paid", webhook with `payment_events`, monthly invoice job, reminders,
  the e-invoicing port (NoOp).

## Rollback
Turn `billing.invoicing` off: no new numbers. Issued documents are never deleted; corrections are credit notes.
