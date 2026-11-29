#!/usr/bin/env bash
# Module 03 P2 (Step 6.5): invite -> accept from the email -> sign in, in the browser (Playwright, frontend repo).
#   scripts/e2e-invite.sh [admin email]   default org.admin@t01.staging.test; needs scripts/up.sh + scripts/seed.sh
# Turns flag tenant.invites_only ON for the admin's org, rebuilds the frontend image from the frontend repo
# (E2E_SKIP_BUILD=1 to reuse it), runs the test, then turns the flag off again. Each run leaves one new user
# (e2e.invite.<time>@<tenant domain>); scripts/reset.sh removes them.
# One-time on this machine, in the frontend repo: npm install, then npx playwright install chromium.
source "$(dirname "$0")/lib.sh"
EMAIL="${1:-org.admin@t01.staging.test}"
FRONTEND="$(cd "${FRONTEND_DIR:-$STAGING_DIR/../../../wse_leads_saas_frontend}" && pwd)"
BASE="http://127.0.0.1:${STAGING_HTTP_PORT:-8180}"
sql() { compose exec -T -e MYSQL_PWD="$DB_ROOT_PASSWORD" mysql mysql -uroot -N -B "$DB_NAME" -e "$1" | tr -d '\r'; }

read -r ORG < <(sql "SELECT organization_id FROM users WHERE email = '$EMAIL'")
[[ -n "${ORG:-}" && "$ORG" != "NULL" ]] || { echo "User $EMAIL not found or has no org: run scripts/seed.sh" >&2; exit 1; }

start_api_and_frontend() {
  compose up -d --no-deps api >/dev/null && wait_healthy api 420
  # nginx resolves the API address once at start: restart it after the API container changes.
  compose up -d --no-deps frontend >/dev/null && compose restart frontend >/dev/null && wait_healthy frontend 120
  for ((i = 0; i < 60; i++)); do
    curl -fsS -o /dev/null "$BASE/login" 2>/dev/null && break; sleep 2
  done
}

restore() {
  echo "== Restoring: flag tenant.invites_only off for org $ORG"
  sql "DELETE FROM feature_flag_overrides WHERE flag_key = 'tenant.invites_only' AND organization_id = $ORG" || true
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

echo "== Flag tenant.invites_only ON for org $ORG"
sql "INSERT INTO feature_flag_overrides (flag_key, organization_id, enabled, set_by, reason) VALUES ('tenant.invites_only', $ORG, 1, 'e2e-invite', 'Step 6.5 e2e')
     ON DUPLICATE KEY UPDATE enabled = 1"
compose stop api >/dev/null   # a fresh start drops the 60-second flag cache
start_api_and_frontend

echo "== Playwright: invite and accept"
(cd "$FRONTEND" && E2E_BASE="$BASE" E2E_MAIL="http://127.0.0.1:${STAGING_MAIL_UI_PORT:-8025}" E2E_EMAIL="$EMAIL" \
  E2E_PASSWORD="$SEED_USER_PASSWORD" npx playwright test -c e2e/playwright.config.ts invite-accept)
echo "PASS"
