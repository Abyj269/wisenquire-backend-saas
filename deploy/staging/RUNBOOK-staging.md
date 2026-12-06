# Runbook: SaaS staging (docker-compose)

Plan Phase 0, Step 3.3; `docs/saas-modules/01-foundation.md` Part A item 4. Q5 (cloud) is not decided, so staging runs as a docker-compose stack on one machine. Everything listens on `127.0.0.1` only.

## What runs

| Service | Image | Role | Host port |
|---|---|---|---|
| `mysql` | `mysql:8.0` | Database, prod server settings (`lower_case_table_names=1`, utf8mb4, UTC; the app's sessions run on +04:00, see `docs/runbooks/database-clock.md`) | 3307 (seed tool, inspection) |
| `migrate` | `local/wisenquire-backend:staging` | Flyway pre-deploy step (`migrate` = `MigrateMain`), then exits | — |
| `api` | `local/wisenquire-backend:staging` | The SaaS JAR (layered image), **prod profile unchanged**, memory capped at 1280 MB | 19090 (management: health, Prometheus) |
| `frontend` | `local/wisenquire-frontend:staging` | nginx: the Angular **production** build (made on this computer) + same-origin proxy of `/api/v1` (REST, SockJS) to `api` | **8180** (the app) |
| `object-storage` | `chrislusf/seaweedfs:3.80` | S3-compatible storage, bucket from `.env` (`S3_BUCKET`). Not used by code yet | 8333 |
| `object-storage-init` | `amazon/aws-cli` | Creates the bucket, then exits | — |
| `meta-mock` | `wiremock/wiremock:3.9.1` | Meta Graph API mock; every seeded WhatsApp config talks to it | 8089 (`/__admin/requests`) |
| `mailpit` | `axllent/mailpit:v1.21` | Catches all email, including login OTPs | 8025 (web UI) |

**Google Maps (optional):** set `GOOGLE_MAPS_API_KEY` in `.env` to a staging-only browser key restricted to `http://127.0.0.1:8180/*`, then `docker compose up -d frontend`. Empty = the delivery location picker is off. The frontend serves it as `/assets/runtime-config.json` (see `wse_leads_saas_frontend/docs/RUNTIME-CONFIG.md`).

Ports are overridable in `.env` (`STAGING_HTTP_PORT`, `STAGING_DB_PORT`, `STAGING_MAIL_UI_PORT`, ...). The default app port is 8180 because 8080 is often taken by a local Tomcat/XAMPP.

**MinIO** was planned for object storage, but MinIO no longer publishes container images (`minio/minio` and `minio/mc` are gone from Docker Hub and Quay), so staging uses SeaweedFS. Only S3 compatibility matters; the bucket is created with the standard AWS CLI.

## Prerequisites
- Docker Desktop running, with about 4 GB of memory for the stack (Settings > Resources > Memory) and a disk limit
  (Settings > Resources > Advanced > disk usage limit, e.g. 40 GB) on a drive with that much free space. See "Docker disk".
- Node.js and the frontend's `node_modules` (`npm ci` once in the frontend repo): `up.sh` builds the Angular app here,
  not inside Docker.
- Git Bash (the scripts are bash), Python 3 on PATH (`login.sh`).
- Maven at `D:\maven\apache-maven-3.9.16` (or set `MVN=/path/to/mvn`), JDK 17.
- The frontend repo checked out next to the backend (`../wse_leads_saas_frontend`), or set `FRONTEND_DIR` in `.env`.
- Run every command from `wse_leads_saas_backend/deploy/staging` in Git Bash.

## First deploy
```bash
bash scripts/init-env.sh     # once: random staging-only secrets in .env (git-ignored)
bash scripts/up.sh           # builds the JAR + both images, migrates, starts, waits for health
bash scripts/seed.sh         # 20 synthetic tenants (about 1-2 minutes); --ci = 8 small tenants, less disk
```
- `up.sh --no-build` restarts with the existing images.
- `IMAGE_REGISTRY=ghcr.io/<owner> IMAGE_TAG=sha-<commit> bash scripts/up.sh --pull` uses the images CI published
  for that commit instead of building (nothing is built on this computer). Once: `docker login ghcr.io` with your
  GitHub user and a token that has `read:packages`.

## Deploy a new version
```bash
git pull                     # backend and frontend repos
bash scripts/up.sh           # rebuilds; migrate runs the new migrations before the api starts
```
Data is kept. If the new version needs fresh seed data, run `scripts/reset.sh` (see RUNBOOK-seed-reset.md).

## Log in
1. Open http://127.0.0.1:8180.
2. Email: any persona from `personas.csv` (written by the seed, next to this file). Password: `SEED_USER_PASSWORD` in `.env`.
3. The OTP arrives in Mailpit: http://127.0.0.1:8025.

Persona emails follow one pattern (tenant `tNN`, company `cN`, branch `cNbM`):

| Persona | Email | Scope |
|---|---|---|
| ORG_ADMIN | `org.admin@t01.staging.test` | the whole tenant |
| COMPANY_MGR | `company.mgr.c1@t01.staging.test` | company c1 |
| BRANCH_MGR | `branch.mgr.c1b1@t01.staging.test` | branch c1b1 |
| AGENT_OWN_1 / _2 | `agent1.c1b1@t01.staging.test`, `agent2.c1b1@...` | branch c1b1 (OWN scope arrives with D14) |

The platform super admin is `SUPER_ADMIN_EMAIL` / `SUPER_ADMIN_PASSWORD` in `.env`.

From the command line (prints a JWT): `bash scripts/login.sh agent1.c1b1@t01.staging.test` or `bash scripts/login.sh --admin`. The OTP issue rate limit is one per user per minute.

## Checks after a deploy
```bash
curl -fsS http://127.0.0.1:19090/actuator/health/readiness          # {"status":"UP"...}
curl -s -o /dev/null -w '%{http_code}\n' http://127.0.0.1:8180/api/v1/leads             # 401
curl -s -o /dev/null -w '%{http_code}\n' http://127.0.0.1:8180/api/v1/actuator/health   # 404 (blocked at nginx)
T=$(bash scripts/login.sh branch.mgr.c1b1@t01.staging.test) && echo ok
```
Meta calls the app made: http://127.0.0.1:8089/__admin/requests.

## Logs, stop, wipe
```bash
docker compose logs -f api           # or frontend, migrate, meta-mock, ...
bash scripts/down.sh                 # stop, keep data
bash scripts/down.sh --wipe          # stop and delete all volumes (DB, object storage, media cache)
```

## Troubleshooting
| Symptom | Cause / fix |
|---|---|
| `ports are not available ... 127.0.0.1:8180` | Something else uses the port: set `STAGING_HTTP_PORT` in `.env` |
| Every POST through the browser returns 403 `Invalid CORS request` | The proxy sent a port that differs from the browser's. nginx must not send `X-Forwarded-Port: $server_port` (see `docker/nginx.conf.template` in the frontend repo) |
| API container exits at start with `Production requires ...` | `.env` is missing or was edited: `ProductionSafetyConfiguration` checks the secrets. Re-run `init-env.sh --force`, then `down.sh --wipe` (the DB password changed) |
| `migrate` fails | `docker compose logs migrate`; a migration error blocks the API on purpose |
| No OTP email | `docker compose logs api` for SMTP errors; Mailpit must be running |
| Seed refuses: `organizations is not empty` | Seed only a fresh DB: `scripts/reset.sh` |

## Docker disk (Step 7.5 clean-up)
Docker Desktop keeps everything in one disk file, `C:\Users\<you>\AppData\Local\Docker\vm-data\DockerDesktop.raw`.
It grows up to the disk limit set in Docker Desktop and frees space on Windows only when files inside are deleted.
On 2026-12-02 it filled drive C: (limit about 147 GB = the whole drive) and staging stopped. What keeps it small now:

| What | Where |
|---|---|
| Build cache kept to 5 GB | Docker Desktop > Settings > Docker Engine (`builder.gc.defaultKeepStorage`) |
| Container logs capped (3 x 10 MB each) | the same Docker Engine settings (`log-opts`) and `docker-compose.yml` (`x-logging`) |
| No Angular build inside Docker (that was >1 GB of `node_modules` layers per build) | `scripts/lib.sh` `build_frontend_image`, frontend `Dockerfile` |
| Layered backend image: a release adds a few MB, not the whole 95 MB JAR | backend `Dockerfile` |
| Old builds and old cache removed after every build and on `down.sh` | `scripts/lib.sh` `prune_docker` (never a volume) |
| Memory caps per container | `docker-compose.yml` `mem_limit` |

**You (once):** Docker Desktop > Settings > Resources > Advanced: set the **disk usage limit** to about 40 GB, and if C:
stays tight, move the **disk image location** to a drive with more free space. Apply & restart.

Clean-up by hand: `bash scripts/clean-docker.sh` (safe: keeps the staging data), `bash scripts/clean-docker.sh --deep`
(also every image not in use and all build cache; the next build is slower). `docker system df` shows what is used.

## Moving to a cloud (when Q5 is decided)
Each service maps to a managed one; the app needs no code change, only environment variables:

| Here | Cloud |
|---|---|
| `mysql` | Managed MySQL 8 (same server settings; `lower_case_table_names=1` must be set at creation) |
| `migrate` | A one-off job / pre-deploy hook with the same image and entrypoint |
| `api` | Container service (≥ 1 instance; ShedLock arrives in Part B before scaling out) |
| `frontend` | The same nginx image, or static hosting + a path-based load-balancer rule for `/api/v1` |
| `object-storage` | S3 / GCS / Azure Blob |
| `.env` | The cloud's secrets store |
| `mailpit` | A real SMTP provider (staging sender domain) |
| `meta-mock` | Keep it: staging must never call Meta with real credentials |
Terminate TLS at the load balancer and set `ALLOWED_ORIGINS` to the real staging origin.

## Two-instance job check (Step 5.22)
- Purpose: prove every scheduled job runs once per tick with two API instances (ShedLock).
- Run (Git Bash, staging up from the current code via `scripts/up.sh`): `bash scripts/two-instances-check.sh [seconds]` (default 300).
- What it does:
  1. Starts a second API from `docker-compose.two-instances.yml` (management port 19091, fast job intervals).
  2. Reads `jobs_runs_total` from both instances over the window.
  3. Checks each job's total against one run per lock (`lockAtLeastFor`), and checks that the credential migration ran once.
  4. Returns staging to one instance.
- Exit 0 = PASS. Evidence: `target/staging-evidence/two-instances-<timestamp>.txt` (backend repo; copy it elsewhere before the next `mvn clean`).


## WhatsApp BYO setup e2e (Step 7.4)
`bash scripts/e2e-whatsapp-byo.sh [org-admin-email]` turns `wa.byo_setup` and `wa.token_health` on for that admin's
organization and checks, against the Meta mock: guided connect (server-made verify token, display number from Meta),
setup info, Meta's GET verification, webhook signatures with the number's own app secret, a refused save with an
expired token (`details.metaCode` 190), and an expired token found by "test connection" that emails the admin once
(Mailpit). The Meta mock answers `expired-*` phone number IDs with error 190 (`meta-mock/mappings/62-expired-token.json`).
After adding mappings, `docker compose restart meta-mock`. Details: `docs/runbooks/whatsapp-byo.md`.

## WhatsApp cost display e2e (Step 7.5)
`bash scripts/e2e-whatsapp-costs.sh [org-admin-email] [other-org-admin-email]` turns `wa.cost_display` and
`wa.cost_actuals_sync` on for the first admin's organization, adds a test rate (IN / MARKETING 0.80 in the company's
currency, source note `e2e-7.5`) and restarts the API with both cost jobs every 20 s (`STAGING_COST_ACTUALS_CRON`,
`STAGING_COST_ALERTS_CRON`; defaults 05:10 daily and hourly). It checks, against the Meta mock: signed status webhooks
with Meta's pricing (one charge per wamid, the number's own organization, the estimate), the cost view and its label,
another organization's admin refused, the alert email (once), and actual costs read from the mock's pricing analytics
(`meta-mock/mappings/63-pricing-analytics.json`, accounts named `stg-cost-*`). On exit the flags, the test rate and the
schedules go back to normal. Details: `docs/runbooks/whatsapp-costs.md`.

## Plan enforcement e2e (Step 7.8)
`bash scripts/e2e-entitlements.sh` assigns plans to the synthetic tenants (`scripts/enforce-staging.sh`), runs the probes
in shadow mode and then with `billing.enforce` on, and reports unexpected blocks, missed blocks and wrong codes (expected
from each tenant's `/me/entitlements`). It leaves enforcement on for the planned tenants: `bash scripts/enforce-staging.sh --off`
removes it. With enforcement on, t01 (GROWTH) is over its user, branch and WhatsApp-number limits, so e2e scripts that add
those for t01 (invite, WhatsApp BYO, costs) are refused by design: run them with `--off`, or pass a LEGACY tenant's admin
(e.g. `org.admin@t04.staging.test`). Details: `docs/runbooks/plans-entitlements.md`.


## Billing e2e (Step 7.3)
`bash scripts/e2e-billing.sh [org-admin-email]` (default t04) checks that a manual "mark paid" flips PAST_DUE to ACTIVE
through the public entry point. It turns `platform.realm` on, creates the FINANCE platform user
`e2e.finance@platform.staging.test` (password = `SEED_USER_PASSWORD`), switches `billing.invoicing` on for the tenant, sets
its billing profile (India, state 29), issues an invoice from the placeholder entity IN-MAIN, puts the tenant in
PAST_DUE, checks the tenant sees the invoice, its PDF and the plans page, records the bank transfer, and expects the
invoice PAID and the tenant ACTIVE. Flags and status are restored at the end; the issued invoice stays (numbers are never
reused). Details: `docs/runbooks/billing.md`.

## Branding e2e (Step 8.2)
`bash scripts/e2e-branding.sh` (after `up.sh` + `seed.sh`; `E2E_SKIP_BUILD=1` reuses the frontend image) gives t01 and t02
their own display name, colours and login message, turns `branding.runtime` on for both, checks the public branding
endpoint (and that an unknown slug gets the default), then runs Playwright `e2e/branding.spec.ts`: each tenant's
`/t/{slug}/login`, sign-in as t01, logout, sign-in as t02 in the same tab, no t01 data left, and every API call carrying
the right `X-Tenant-Slug`. Branding and flag overrides are removed at the end. Details: `docs/runbooks/branding.md`.

## Manual testing
`bash scripts/manual-test.sh` (undo with `--off`) switches on the platform console (`platform.realm`, with platform
users `platform.admin@`, `support@`, `finance@platform.manual.test`, password `SEED_USER_PASSWORD`), public sign-up,
branding for t01 / t02, and invoicing / BYO setup / costs for t04. Users, addresses and flows: `MANUAL-TESTING.md`.
Run `--off` before the e2e scripts that expect the defaults (e2e-platform, e2e-signup, e2e-branding restore their own
flags, but platform.realm stays ON while the manual setup is on).
