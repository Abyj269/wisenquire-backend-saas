#!/usr/bin/env bash
# Module 24 (Step 8.2) "done when": one frontend build serves 2 tenants with different branding; logging out as A and
# in as B shows none of A's (Playwright, frontend e2e/branding.spec.ts).
#   scripts/e2e-branding.sh            needs scripts/up.sh + scripts/seed.sh; E2E_SKIP_BUILD=1 reuses the frontend image
# Sets display name, colours and login message for t01 and t02, turns branding.runtime on for both, runs the test,
# then removes the branding and the flag overrides again. Also checks the public branding endpoint with curl.
source "$(dirname "$0")/lib.sh"
FRONTEND="$(cd "${FRONTEND_DIR:-$STAGING_DIR/../../../wse_leads_saas_frontend}" && pwd)"
BASE="http://127.0.0.1:${STAGING_HTTP_PORT:-8180}"
sql() { compose exec -T -e MYSQL_PWD="$DB_ROOT_PASSWORD" mysql mysql -uroot -N -B "$DB_NAME" -e "$1" | tr -d '\r'; }
fail() { echo "FAIL: $*" >&2; exit 1; }

EMAIL_A="org.admin@t01.staging.test"; EMAIL_B="org.admin@t02.staging.test"
read -r ORG_A SLUG_A < <(sql "SELECT o.id, o.slug FROM organizations o JOIN users u ON u.organization_id = o.id WHERE u.email = '$EMAIL_A'")
read -r ORG_B SLUG_B < <(sql "SELECT o.id, o.slug FROM organizations o JOIN users u ON u.organization_id = o.id WHERE u.email = '$EMAIL_B'")
[[ -n "${SLUG_A:-}" && -n "${SLUG_B:-}" ]] || fail "t01 / t02 not found: run scripts/seed.sh"
echo "== Tenants: A org $ORG_A /t/$SLUG_A, B org $ORG_B /t/$SLUG_B"

restore() {
  echo "== Restoring: branding cleared, branding.runtime overrides removed"
  sql "UPDATE organizations SET display_name = NULL, primary_color = NULL, accent_color = NULL, login_message = NULL WHERE id IN ($ORG_A, $ORG_B)" || true
  sql "DELETE FROM feature_flag_overrides WHERE flag_key = 'branding.runtime' AND organization_id IN ($ORG_A, $ORG_B)" || true
  compose restart api >/dev/null && wait_healthy api 420 && compose restart frontend >/dev/null || true
}
trap restore EXIT

if [[ "${E2E_SKIP_BUILD:-}" != "1" ]]; then
  echo "== Rebuilding the frontend image from $FRONTEND"
  build_frontend_image
fi

echo "== Branding: A green, B purple; flag branding.runtime ON for both"
sql "UPDATE organizations SET display_name = 'Alpha Motors E2E', primary_color = '#0a7f5a', accent_color = '#f59e0b', login_message = 'Alpha staff login' WHERE id = $ORG_A"
sql "UPDATE organizations SET display_name = 'Bravo Clinics E2E', primary_color = '#6d28d9', accent_color = '#0ea5e9', login_message = 'Bravo staff login' WHERE id = $ORG_B"
for O in $ORG_A $ORG_B; do
  sql "INSERT INTO feature_flag_overrides (flag_key, organization_id, enabled, set_by, reason) VALUES ('branding.runtime', $O, b'1', 'e2e-branding', 'Step 8.2 staging check')
       ON DUPLICATE KEY UPDATE enabled = b'1', set_by = 'e2e-branding', reason = 'Step 8.2 staging check'"
done
compose restart api >/dev/null && wait_healthy api 420   # flag and branding caches start empty
compose up -d --no-deps frontend >/dev/null && compose restart frontend >/dev/null && wait_healthy frontend 120

echo "== Public branding endpoint"
curl -fsS "$BASE/api/v1/public/tenants/$SLUG_A/branding" | grep -q '"displayName":"Alpha Motors E2E"' || fail "A's branding"
UNKNOWN=$(curl -fsS "$BASE/api/v1/public/tenants/no-such-tenant-e2e/branding")
[[ "$UNKNOWN" == *'"displayName":null'* ]] || fail "unknown slug must get the default: $UNKNOWN"

echo "== Playwright: two tenants, one build"
(cd "$FRONTEND" && E2E_BASE="$BASE" E2E_PASSWORD="$SEED_USER_PASSWORD" \
  E2E_SLUG_A="$SLUG_A" E2E_EMAIL_A="$EMAIL_A" E2E_NAME_A="Alpha Motors E2E" E2E_COLOR_A="#0a7f5a" \
  E2E_SLUG_B="$SLUG_B" E2E_EMAIL_B="$EMAIL_B" E2E_NAME_B="Bravo Clinics E2E" E2E_COLOR_B="#6d28d9" \
  E2E_CURRENCY_A="${E2E_CURRENCY_A:-INR}" E2E_TZ_A="${E2E_TZ_A:-Asia/Kolkata}" E2E_CURRENCY_B="${E2E_CURRENCY_B:-AED}" E2E_TZ_B="${E2E_TZ_B:-Asia/Dubai}" \
  npx playwright test -c e2e/playwright.config.ts branding)
echo "PASS"
