# Self-signup, legal versions and trial limits (module 20, Step 6.9a)

## Switch
- **Flag `signup.public`** (V52, default OFF). While it is off, `/public/signup`, `/public/signup/resend` and
  `/public/verify-email` answer 404. `GET /public/legal/{type}/current` always works.
  ```sql
  UPDATE feature_flags SET enabled_default = 1 WHERE flag_key = 'signup.public';   -- open (staging / when ready)
  UPDATE feature_flags SET enabled_default = 0 WHERE flag_key = 'signup.public';   -- close (rollback)
  ```
- **Keep it OFF in production** until all of these are in place:
  - the real legal texts are loaded (below);
  - `TURNSTILE_SECRET` is set;
  - module 11's per-tenant keys are done;
  - billing (module 22) is ready.

## Flow
1. **Sign-up request.** `POST /public/signup` runs these checks in order:
   1. the input;
   2. the current TERMS and PRIVACY accepted;
   3. Turnstile;
   4. limits per day: 3 per IP, 10 per /24, 5 per email domain (`SIGNUP_LIMIT_*`). Over the limit → 429.
      Free-mail providers (Gmail, Outlook/Hotmail, Yahoo, iCloud, Zoho, Rediffmail, …; list `SignupRules.FREE_MAIL`)
      are exempt from the per-domain limit: a business email is **not** required (owner decision 2026-12-07);
   5. disposable or undeliverable domain → 400.

   It then stores a pending sign-up and sends the verification email through the outbox. The answer is always
   **202**, also for an email that already has an account; that address gets the `ACCOUNT_EXISTS` email instead.
2. **Verification.** `POST /public/verify-email {token}` (24 h, single use) creates everything in one transaction:
   - an org in TRIAL for 14 days;
   - a company (currency from the country: IN→INR, AE→AED, OM→OMR, SA→SAR, QA→QAR, BH→BHD, KW→KWD; timezone from the
     7 allowed zones) with the default pipeline;
   - a branch;
   - the roles Admin (org-level), Manager (branch, all its data) and Agent (branch, own records only);
   - the owner;
   - org flag overrides: `own_scope.enforced` on, `own_scope.include_unassigned` off, `entitlements.trial_limits` on;
   - billing basics (country, state, GSTIN) and the legal acceptances.

   It then returns a login answer. A second or concurrent call with the same link gets 409 and creates nothing.
3. **Audit.** Every decision is in `audit_log` with `entity_type = 'signup'` (`entity_id` = outcome, or the new
   org id).
   ```sql
   SELECT created_at, entity_id AS outcome, ip FROM audit_log WHERE entity_type = 'signup' ORDER BY id DESC LIMIT 50;
   SELECT outcome, COUNT(*) FROM signup_attempts WHERE at > NOW() - INTERVAL 1 DAY GROUP BY outcome;   -- spikes
   ```

## One email = one account
`users.email` is unique (case-insensitive) on the whole platform. Sign-up (at the request and again at the link),
invitations (at invite and at accept) and the tenant admin's "Set a password now" / edit user all refuse an email that
already has an account. Sign-up never says so on screen (the address gets an "account exists" email instead); the
others answer 409 "This email already has an account."

## Developer machine (2026-12-07)
- With `APP_DEV_MACHINE=true` (windows-dev profile), `app.signup.dev-link-in-response` is on: `POST /public/signup` and
  `/public/signup/resend` answer 202 with `{devVerifyLink}` and send **no** verification email; the sign-up page shows
  "open the confirmation link" (development builds only). Same rule as the login code (`app.security.otp.expose-in-response`).
  Always `false` in `application-prod.yml`.
- `deploy/local/run-local.sh` / `.ps1` and `.vscode/launch.json` also set `CAPTCHA_MODE=disabled` and the three
  `SIGNUP_LIMIT_*` to 100, so sign-up can be tried many times on one PC. The MX check stays on (use a real domain).
- Fix 2026-12-07: the mail-server check asked DNS for MX, A and AAAA in one query; Java sends that as an ANY query,
  which many resolvers answer empty (RFC 8482), so every domain (gmail.com too) was refused as "no mail server".
  It now asks one type at a time.

## Trial status and the end of the trial (owner decision 2026-12-07, no flag)
- `GET /auth/profile` (and the login answer) carry `trial` for organizations in status TRIAL: `endsAt`, `daysLeft`,
  `expired`, and the limits when `entitlements.trial_limits` is on. Other organizations (existing clients are ACTIVE) get
  nothing, so nothing changes for them.
- **App:** a banner above every page ("Free trial · N days left · ends <date>", amber in the last 3 days, "View plans"
  for billing users) and a trial box on Getting started.
- **After `trial_ends_at`:** `JwtAuthenticationFilter` answers **402 `TENANT_TRIAL_EXPIRED`** to every tenant call,
  reads included, except `/auth/**`, `/billing/**` (not the webhook), `/me/**`, `/public/**` and
  `/tenant/organizations/{id}/exports[/{id}]` (`TrialStatus.allowedAfterEnd`). Platform staff and support sessions are
  not blocked. The app sends every page except Plan & Billing to `/account/trial-ended` (end date, View plans, Sign out,
  data export for org admins).
- **Reopen an org:** extend the trial or change the plan in the platform console (status ACTIVE).

## Invitations on a developer machine (2026-12-07)
- `app.invite.dev-link-in-response` (on with `APP_DEV_MACHINE=true`, always `false` in `application-prod.yml`): invite and
  resend answer with `devInviteLink` and queue **no** email; the Invitations panel shows the link with "Copy link".
- Resend revokes the old invitation and creates a new one; the list shows only the newest invitation per email.
- Fix: `deploy/local/run-local.*` now set `app.mail.from-address`; without it every outbox email failed with
  "Illegal address".

## Captcha: Cloudflare Turnstile (owner decision 2026-11-30)
- **Settings:**
  - `CAPTCHA_MODE=turnstile` (default). `disabled` is for tests and local development only, and logs a WARN.
  - `TURNSTILE_SECRET`: the secret key from the Cloudflare dashboard. The site key goes into the frontend runtime
    config in Step 6.9b. **Without a secret, sign-up is refused** (404 "not available") rather than left unprotected.
  - Staging uses Cloudflare's official always-pass test secret `1x0000000000000000000000000000000AA`.
  - The check calls Cloudflare with no database transaction open.
- **Password reset:** `CAPTCHA_PASSWORD_RESET=true` also protects `POST /public/password-reset` (the body then needs
  `captchaToken`). Switch it on only after the forgot-password page sends the token (Step 6.9b).

## Email domains
- **Bundled list:** `src/main/resources/signup/disposable-domains.txt`. Sub-domains of a listed domain are refused too.
- **Platform overrides:**
  ```sql
  INSERT INTO disposable_email_domains (domain, blocked, note) VALUES ('example-temp.com', 1, 'seen in abuse');   -- block
  INSERT INTO disposable_email_domains (domain, blocked, note) VALUES ('yopmail.com', 0, 'customer request');     -- allow
  ```
- **Mail-server check:** a domain with no MX, A or AAAA record is refused. If DNS itself fails, the sign-up is allowed
  and recorded as `ACCEPTED_DNS_UNAVAILABLE`. Switch the check off with `SIGNUP_MX_CHECK=false`.

## Legal documents (V85)
- **Starting texts.** The seeded TERMS, PRIVACY and DPA are clearly marked **DRAFT** placeholders (version `draft-1`,
  owner decision). They do not require re-acceptance, so nobody is prompted.
- **Publish the lawyer's text:**
  ```sql
  INSERT INTO legal_documents (type, version, content_markdown, content_hash, requires_reacceptance)
  VALUES ('TERMS', '2027-01', '<markdown text>', SHA2('<markdown text>', 256), 1);
  ```
  - The newest published version is "current".
  - Sign-up must accept the current TERMS and PRIVACY.
  - With `requires_reacceptance = 1`, every user (DPA: only the org owner) gets it in `pendingAcceptances` on
    `GET /auth/profile`. The app blocks until they call `POST /me/legal-acceptances {documentIds}`.
- **Who accepted what:**
  ```sql
  SELECT a.accepted_at, a.user_id, d.type, d.version, a.ip FROM legal_acceptances a JOIN legal_documents d ON d.id = a.document_id
  WHERE a.organization_id = <org> ORDER BY a.id;
  ```

## Trial limits (flag `entitlements.trial_limits`, V89, default OFF; on per org for self-signups)
- **Applies to** TRIAL orgs that have the flag on. Everyone else is unlimited, exactly as before.

  | Limit | Value | What happens |
  |---|---|---|
  | Users | 3 | User create and invite: 409 `ENTITLEMENT_LIMIT` (`details.metric = users`) |
  | WhatsApp numbers | 1 | Adding a second number is refused |
  | Template messages a day | 50, in the company's timezone | The 51st gets 429 `TRIAL_SEND_CAP` |
  | Broadcasts | none until the business is verified | 403 `FEATURE_NOT_IN_PLAN`. Verify with `POST /platform/tenants/{id}/business-verification` (module 21) |

- **Template messages** are the business-initiated ones. Failed sends, text replies and previous days don't count.
- **When a trial org is paid** (status ACTIVE), the limits stop.
- **Module 22** replaces these code defaults (`TrialEntitlements`) with plan data.

## Frontend (Step 6.9b)
- **Pages:**
  - `/signup`: form, Turnstile widget, Terms and Privacy checkboxes with versions, then "check your inbox" with a resend
    button (60 s cooldown).
  - `/verify-email?token=…`: creates the workspace, signs the owner in and opens `/getting-started` with the set-up
    wizard.
  - `/legal/terms`, `/legal/privacy`, `/legal/dpa`.
- **Re-acceptance:** a blocking pop-up appears when `pendingAcceptances` is not empty. It is not shown in support
  sessions.
- **Runtime config (per server):**
  - `turnstileSiteKey` (`TURNSTILE_SITE_KEY`) must be the site key that matches the backend's `TURNSTILE_SECRET`.
  - `signupEnabled` (`SIGNUP_ENABLED=true`) shows "Create an account" on the login page. Set it only where
    `signup.public` is on.
- **CSP:** `script-src` and `frame-src` allow `https://challenges.cloudflare.com` (Turnstile) only.
- **Forgot password:** sends the Turnstile token where a site key is set. Switch on `CAPTCHA_PASSWORD_RESET=true` only
  after that frontend is live.
- **Staging:**
  - Cloudflare's always-pass test keys (site `1x00000000000000000000AA`, secret `1x0000000000000000000000000000000AA`).
  - `SIGNUP_MX_CHECK=false` (test addresses use reserved domains).
  - The sign-up link is on.
  - Browser test: `deploy/staging/scripts/e2e-signup.sh`.

