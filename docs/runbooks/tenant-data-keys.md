# Runbook: per-tenant credential keys (module 11 P2, Step 7.3b)

## What it is
The stored WhatsApp credentials (access token, app secret), AI provider API keys and Ads credentials (Meta access token,
Google developer token, client secret, refresh token) can be encrypted with **each organization's own data key** instead
of the one shared key.

| Piece | Where |
|---|---|
| Shared key (v1 formats, as before) | env `ADS_CREDENTIALS_ENCRYPTION_KEY` |
| Master key (wraps every data key) | env `TENANT_DATA_KEK`, Base64 of 32 random bytes |
| Previous master key (only while replacing it) | env `TENANT_DATA_KEK_PREVIOUS` |
| Data keys (wrapped, never in plain) | table `tenant_data_keys` (V77, which also widens the Ads columns), one row per org and key version |
| Switch | flag `crypto.tenant_keys` (V77), default **OFF**, per org override |
| Background job | `tenant-key-reencrypt` (ShedLock), every 10 min (`crypto.reencrypt.check-ms`) |
| Platform console | `GET /platform/tenants/{id}/data-keys`, `POST /platform/tenants/{id}/data-keys/rotate` |

Stored formats: `wa:v1:…`, `ai:v1:…` and plain Base64 (Ads) are the shared-key formats. `v2:{orgId}:{keyVersion}:{iv}:{ciphertext}`
is the per-tenant format; the org and version are bound into the encryption, so a value copied to another org does not decrypt.
Both formats are always readable, whatever the flag says.

## The master key
- Generate: `openssl rand -base64 32`. Store it in the secrets store of the deployment, **and with the database backups**:
  without it, every v2 value is unreadable (the tenants would have to enter their credentials again).
- Never log it, never put it in a ticket, never commit it. Staging generates its own (`deploy/staging/scripts/init-env.sh`,
  `lib.sh` adds one to an older `.env`).
- Start-up check: if `crypto.tenant_keys` is on anywhere (default or any org) and `TENANT_DATA_KEK` is missing, the server
  refuses to start. Without the flag it only logs a warning.

## The shared key's development fallback
`ADS_CREDENTIALS_ENCRYPTION_KEY` has a built-in development value. Since Step 7.3b it is only accepted in the development
profiles (`windows-dev`, the default profile, and `it`); every other profile refuses to start without a real key (`prod`
already did). In `windows-dev` a missing key is logged as an ERROR at start-up. **A real deployment must not run on
`windows-dev` without the key**: check the start-up log of each deployment for
`ADS_CREDENTIALS_ENCRYPTION_KEY is not set`. Moving such a deployment to a real key is a planned change on its own
(its stored values were encrypted with the development key and must be re-encrypted).

## Turning it on
1. Set `TENANT_DATA_KEK` (and keep `ADS_CREDENTIALS_ENCRYPTION_KEY`) and restart.
2. Turn the flag on for one org: platform console → Feature flags → `crypto.tenant_keys` → org override ON.
3. New saves for that org are written as v2 at once. Within 10 minutes the job moves the org's existing values.
4. Check: `GET /platform/tenants/{id}/data-keys` → `credentials.pending = 0`, `currentVersion = 1`.
5. When a few orgs are fine, turn the default on (`PUT /platform/feature-flags/crypto.tenant_keys`).

## Rotating an org's data key
`POST /platform/tenants/{id}/data-keys/rotate` with `{"reason": "…"}` (platform admin, audited). A new key version is
created; new saves use it; the job moves the old values and marks the old version `retired_at` once nothing uses it.
Retired keys are kept (a restored backup still reads) and are removed only with the organization (purge).

## Replacing the master key
1. Set `TENANT_DATA_KEK_PREVIOUS` = the current key, `TENANT_DATA_KEK` = a new key; restart every instance.
2. The job re-wraps every data key (`kek_ref` changes to the new key's reference; the credentials themselves are untouched).
3. Check: `SELECT kek_ref, COUNT(*) FROM tenant_data_keys GROUP BY kek_ref` shows one value.
4. Remove `TENANT_DATA_KEK_PREVIOUS` and restart. Keep the old key with the backups taken before the change.

## Rollback
1. Turn `crypto.tenant_keys` off (default and every org override).
2. Wait for the job (or watch `pending` per org): it moves every v2 value back to the shared-key format.
3. Check `SELECT COUNT(*) FROM whatsapp_configurations WHERE access_token LIKE 'v2:%'` (and the same for `app_secret`,
   `ai_provider_configs.api_key`, the four `ad_account_connections` columns) is 0.
4. Only then deploy a release older than Step 7.3b (it cannot read v2). V77 stays (additive).

## Alerts and logs
- `tenant-key-reencrypt: … could not be moved` (WARN, per value, never the value): usually a missing or wrong master key.
- `Data key … is wrapped by an unknown master key` (WARN): set `TENANT_DATA_KEK_PREVIOUS` to the key it was wrapped with.
- Metric `jobs_runs_total{job="tenant-key-reencrypt"}` should grow every 10 minutes on exactly one instance.

## Not in this step
- A cloud KMS for the master key (today: environment / secrets store). `kek_ref` already names the key, so a KMS can be
  added later; an unwrap through a KMS is an external call and must stay outside transactions (hard rule 2), which the key
  ring already does (own connection, cached keys).
- The platform login secret (`totp:v1:`) is platform data, not tenant data: it stays on the shared key.
