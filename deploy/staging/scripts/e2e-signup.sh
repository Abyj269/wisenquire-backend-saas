#!/usr/bin/env bash
# Module 20 (Step 6.9b): sign up -> verify email -> seeded workspace -> invite a teammate, in the browser (Playwright).
#   scripts/e2e-signup.sh        needs scripts/up.sh; internet access (Cloudflare's Turnstile TEST keys still call Cloudflare)
# Turns flag signup.public ON (platform-wide), clears the staging sign-up attempt counters (the per-IP / per-domain
# limits would otherwise stop repeated runs), rebuilds the frontend image (E2E_SKIP_BUILD=1 to reuse it), runs the
# test, then turns the flag off again. Each run leaves one new trial tenant (e2e-<time>@signup.staging.test).
source "$(dirname "$0")/lib.sh"
FRONTEND="$(cd "${FRONTEND_DIR:-$STAGING_DIR/../../../wse_leads_saas_frontend}" && pwd)"
BASE="http://127.0.0.1:${STAGING_HTTP_PORT:-8180}"
sql() { compose exec -T -e MYSQL_PWD="$DB_ROOT_PASSWORD" mysql mysql -uroot -N -B "$DB_NAME" -e "$1" | tr -d '\r'; }

start_api_and_frontend() {
  compose up -d --no-deps api >/dev/null && wait_healthy api 420
  # nginx resolves the API address once at start: restart it after the API container changes.
  compose up -d --no-deps frontend >/dev/null && compose restart frontend >/dev/null && wait_healthy frontend 120
  for ((i = 0; i < 60; i++)); do
    curl -fsS -o /dev/null "$BASE/login" 2>/dev/null && break; sleep 2
  done
}

restore() {
  echo "== Restoring: flag signup.public off"
  sql "UPDATE feature_flags SET enabled_default = 0 WHERE flag_key = 'signup.public'" || true
  # Flags are cached for 60 s in the API: restart it so the change applies at once.
  compose restart api >/dev/null && wait_healthy api 420 && compose restart frontend >/dev/null || true
}
trap restore EXIT

if [[ "${E2E_SKIP_BUILD:-}" != "1" ]]; then
  # The Angular build needs ~1.5 GB: with Docker Desktop's default 2 GB the API gets OOM-killed if it keeps running.
  echo "== Rebuilding the frontend image from $FRONTEND (API stopped meanwhile)"
  compose stop frontend api
  compose build frontend
fi

echo "== Flag signup.public ON; staging sign-up counters cleared"
sql "UPDATE feature_flags SET enabled_default = 1 WHERE flag_key = 'signup.public'"
sql "DELETE FROM signup_attempts"
compose stop api >/dev/null   # a fresh start drops the 60-second flag cache
start_api_and_frontend

echo "== Playwright: sign-up and onboarding"
(cd "$FRONTEND" && E2E_BASE="$BASE" E2E_MAIL="http://127.0.0.1:${STAGING_MAIL_UI_PORT:-8025}" npx playwright test -c e2e/playwright.config.ts signup-onboarding)
echo "PASS"
