# Performance baseline (plan §6 Phase 0.5, guide Step 4.1)

k6 load scenarios L1–L7 against the local staging stack, with realistic latency on the fake Meta and a fake AI provider.
Nothing here is part of the application build; it only needs Docker and the staging stack.

## Run
Docker needs at least 6 GiB of memory (Docker Desktop > Settings > Resources): the staging containers' limits add up to
about 4 GiB with the slow fake Meta. With less, the VM swaps and the run measures the laptop; the runner refuses to start
(`MIN_DOCKER_MEM_GB`), and it stops early if the API becomes unhealthy between scenarios.
```bash
cd wse_leads_saas_backend/deploy/staging
bash scripts/up.sh && bash scripts/reset.sh          # FULL seed: 20 tenants, ~59.5k leads, ~238k messages
cd ../..
bash perf/scripts/run-baseline.sh                    # all scenarios, ~1.5-2 h; or e.g. "... L1 L3"
python perf/scripts/summarize.py perf/results/<RUN_ID> > summary.md
```
- k6 runs from the `grafana/k6` image on the staging network and calls the app through nginx (`frontend:8080`).
- Results (k6 summaries, logs, 5-second server samples, MySQL top statements): `perf/results/<RUN_ID>/` (git-ignored).
- After a run the normal, instant fake Meta is back and the fake AI is removed.

## Scenarios
| # | File | Shape |
|---|---|---|
| L1 | `scenarios/L1-login.js` | 50 logins a minute (password + emailed code via Mailpit) + `/auth/profile` |
| L2 | `scenarios/L2-leads.js` | 30 lead creates a minute + list pages of 15 / 50 / 100 (also L2N: during L6) |
| L3 | `scenarios/L3-kanban.js` | Kanban board: `GET /leads?size=50` per status column, t01 |
| L4 | `scenarios/L4-reports.js` | 6 reports + `/leads/metrics` over 30 / 90 / 365 days, t01 |
| L5 | `scenarios/L5-webhook.js` | 200 signed webhooks a second for 60 s over 10 numbers |
| L6 | `scenarios/L6-broadcast.js` | one broadcast to 10,000 recipients (fake Meta 300–1500 ms per send) |
| L7 | `scenarios/L7-mixed.js` | `L7_VUS` users (default 100) for 30 min + AI suggest-reply at 5 a second; isolation checked on every list |

## How it simulates reality
- **Latency:** `docker-compose.perf.yml` answers every fake-Meta and fake-AI call after 300–1500 ms (`scripts/prepare-mocks.py`).
- **Client addresses:** each virtual user sends its own `X-Forwarded-For`, as clients behind a load balancer would;
  otherwise the per-IP login limit (30 a minute) would refuse most of L1.
- **AI:** the branch of the first t01 number gets an OpenAI connection whose API base URL is the fake AI (test
  configuration through the normal settings API; no code change).
- **Limits of a laptop run:** the app, MySQL, nginx, the mocks and k6 share one machine (8 cores, 16 GB): absolute
  numbers are pessimistic; compare runs on the same machine.

## Nightly
`.github/workflows/perf-nightly.yml` (manual; the schedule waits for a self-hosted staging runner).
