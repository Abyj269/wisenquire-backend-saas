#!/usr/bin/env bash
# Module 21 (Step 6.8): platform console -> find a tenant -> read-only support session, in the browser (Playwright).
#   scripts/e2e-platform.sh [tenant user email]   default org.admin@t01.staging.test; needs scripts/up.sh + scripts/seed.sh
# Turns flag platform.realm ON (platform-wide), creates or refreshes the platform user e2e.support@platform.staging.test
# (role SUPPORT, password = SEED_USER_PASSWORD), rebuilds the frontend image (E2E_SKIP_BUILD=1 to reuse it), runs the
# test, then turns the flag off again. While the flag is on, the legacy tenant super-admin cannot sign in.
source "$(dirname "$0")/lib.sh"
TENANT_EMAIL="${1:-org.admin@t01.staging.test}"
PLATFORM_EMAIL="e2e.support@platform.staging.test"
FRONTEND="$(cd "${FRONTEND_DIR:-$STAGING_DIR/../../../wse_leads_saas_frontend}" && pwd)"
BASE="http://127.0.0.1:${STAGING_HTTP_PORT:-8180}"
sql() { compose exec -T -e MYSQL_PWD="$DB_ROOT_PASSWORD" mysql mysql -uroot -N -B "$DB_NAME" -e "$1" | tr -d '\r'; }

read -r FOUND < <(sql "SELECT COUNT(*) FROM users WHERE email = '$TENANT_EMAIL'")
[[ "${FOUND:-0}" == "1" ]] || { echo "User $TENANT_EMAIL not found: run scripts/seed.sh" >&2; exit 1; }

start_api_and_frontend() {
  compose up -d --no-deps api >/dev/null && wait_healthy api 420
  # nginx resolves the API address once at start: restart it after the API container changes.
  compose up -d --no-deps frontend >/dev/null && compose restart frontend >/dev/null && wait_healthy frontend 120
  for ((i = 0; i < 60; i++)); do
    curl -fsS -o /dev/null "$BASE/login" 2>/dev/null && break; sleep 2
  done
}

restore() {
  echo "== Restoring: flag platform.realm off"
  sql "UPDATE feature_flags SET enabled_default = 0 WHERE flag_key = 'platform.realm'" || true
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

echo "== Flag platform.realm ON; platform user $PLATFORM_EMAIL (SUPPORT)"
sql "UPDATE feature_flags SET enabled_default = 1 WHERE flag_key = 'platform.realm'"
# Same BCrypt hash as the seeded tenant users, so the password is SEED_USER_PASSWORD (no plain password in SQL).
sql "INSERT INTO platform_users (email, password_hash, full_name, roles)
     SELECT '$PLATFORM_EMAIL', password, 'E2E Support', 'SUPPORT' FROM users WHERE email = '$TENANT_EMAIL'
     ON DUPLICATE KEY UPDATE password_hash = VALUES(password_hash), roles = 'SUPPORT', is_active = b'1', session_version = platform_users.session_version + 1"
compose stop api >/dev/null   # a fresh start drops the 60-second flag cache
start_api_and_frontend

echo "== Playwright: platform console and support session"
(cd "$FRONTEND" && E2E_BASE="$BASE" E2E_PLATFORM_EMAIL="$PLATFORM_EMAIL" E2E_PLATFORM_PASSWORD="$SEED_USER_PASSWORD" E2E_TENANT_EMAIL="$TENANT_EMAIL" \
  npx playwright test -c e2e/playwright.config.ts platform-support)
echo "PASS"
