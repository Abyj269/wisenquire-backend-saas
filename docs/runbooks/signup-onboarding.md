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
   4. limits per day: 3 per IP, 10 per /24, 5 per email domain (`SIGNUP_LIMIT_*`). Over the limit → 429;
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

