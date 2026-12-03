#!/usr/bin/env bash
# Module 22 P3 (Step 7.3 "done when"): a manual "mark paid" flips PAST_DUE to ACTIVE, through the public entry point.
#   scripts/e2e-billing.sh [tenant admin email]   default org.admin@t04.staging.test; needs scripts/up.sh + scripts/seed.sh
# Steps: flag platform.realm ON and a FINANCE platform user (e2e.finance@platform.staging.test, password =
# SEED_USER_PASSWORD); billing.invoicing ON for the tenant; a draft invoice is made and issued (placeholder issuing
# entity IN-MAIN, DRAFT tax rules); the tenant is put in PAST_DUE; the tenant sees the invoice and its plan page;
# FINANCE records the whole amount as a bank transfer; the tenant must be ACTIVE again and the invoice PAID.
# Restores the flags and the status at the end. The issued invoice stays in staging (numbers are never reused).
source "$(dirname "$0")/lib.sh"
TENANT_EMAIL="${1:-org.admin@t04.staging.test}"
FINANCE_EMAIL="e2e.finance@platform.staging.test"
BASE="http://127.0.0.1:${STAGING_HTTP_PORT:-8180}"
API="$BASE/api/v1"
PY="$(command -v python || command -v python3)" || { echo "python is required" >&2; exit 1; }
sql() { compose exec -T -e MYSQL_PWD="$DB_ROOT_PASSWORD" mysql mysql -uroot -N -B "$DB_NAME" -e "$1" | tr -d '\r'; }
json() { "$PY" -c "import sys, json; d = json.load(sys.stdin); print($1)"; }
fail() { echo "FAIL: $*" >&2; exit 1; }

read -r ORG < <(sql "SELECT organization_id FROM users WHERE email = '$TENANT_EMAIL'")
[[ -n "${ORG:-}" ]] || fail "user $TENANT_EMAIL not found: run scripts/seed.sh"
read -r BEFORE < <(sql "SELECT status FROM organizations WHERE id = $ORG")
echo "== Tenant $TENANT_EMAIL, organization $ORG (status $BEFORE)"

restore() {
  echo "== Restoring: platform.realm off, billing.invoicing override removed, status $BEFORE"
  sql "UPDATE feature_flags SET enabled_default = 0 WHERE flag_key = 'platform.realm'" || true
  sql "DELETE FROM feature_flag_overrides WHERE flag_key = 'billing.invoicing' AND organization_id = $ORG" || true
  sql "UPDATE organizations SET status = '$BEFORE', status_changed_at = NOW(6) WHERE id = $ORG" || true
  compose restart api >/dev/null && wait_healthy api 420 && compose restart frontend >/dev/null || true
}
trap restore EXIT

echo "== Flags: platform.realm ON, billing.invoicing ON for org $ORG; platform user $FINANCE_EMAIL (FINANCE)"
sql "UPDATE feature_flags SET enabled_default = 1 WHERE flag_key = 'platform.realm'"
sql "INSERT INTO feature_flag_overrides (flag_key, organization_id, enabled, set_by, reason) VALUES ('billing.invoicing', $ORG, b'1', 'e2e-billing', 'Step 7.3 staging check')
     ON DUPLICATE KEY UPDATE enabled = b'1', set_by = 'e2e-billing', reason = 'Step 7.3 staging check'"
# Same BCrypt hash as the seeded tenant users, so the password is SEED_USER_PASSWORD (no plain password in SQL).
sql "INSERT INTO platform_users (email, password_hash, full_name, roles)
     SELECT '$FINANCE_EMAIL', password, 'E2E Finance', 'FINANCE' FROM users WHERE email = '$TENANT_EMAIL'
     ON DUPLICATE KEY UPDATE password_hash = VALUES(password_hash), roles = 'FINANCE', is_active = b'1', session_version = platform_users.session_version + 1"
compose restart api >/dev/null && wait_healthy api 420   # a fresh start drops the 60-second flag cache
compose restart frontend >/dev/null && wait_healthy frontend 120

echo "== Platform login (FINANCE)"
BODY=$("$PY" -c "import json, sys; print(json.dumps({'email': sys.argv[1], 'password': sys.argv[2]}))" "$FINANCE_EMAIL" "$SEED_USER_PASSWORD")
PTOKEN=$(curl -fsS -H 'Content-Type: application/json' -d "$BODY" "$API/platform/auth/login" | json "(d.get('session') or {}).get('accessToken', '')")
[[ -n "$PTOKEN" ]] || fail "platform login gave no token (MFA required on staging?)"
P=(-H "Authorization: Bearer $PTOKEN" -H 'Content-Type: application/json')

echo "== Billing profile (India, Karnataka, no GSTIN = B2C)"
curl -sS --fail-with-body "${P[@]}" -X PUT -d '{"legalName": "E2E Staging Tenant", "country": "IN", "stateCode": "29", "address": "1 MG Road", "city": "Bengaluru", "postalCode": "560001"}'   "$API/platform/billing/profiles/$ORG" >/dev/null || fail "billing profile"

echo "== Draft and issue an invoice"
INV=$(curl -sS --fail-with-body "${P[@]}" -d "{\"organizationId\": $ORG, \"lines\": [{\"description\": \"E2E WiseNquire plan\", \"quantity\": 1, \"unitPrice\": 1000}]}" \
  "$API/platform/billing/invoices" | json "d['id']")
ISSUED=$(curl -sS --fail-with-body "${P[@]}" -d '{}' "$API/platform/billing/invoices/$INV/issue")
NUMBER=$(echo "$ISSUED" | json "d['number']")
GROSS=$(echo "$ISSUED" | json "d['gross_total']")
echo "   issued $NUMBER for INR $GROSS"

echo "== Tenant PAST_DUE"
sql "UPDATE organizations SET status = 'PAST_DUE', status_changed_at = NOW(6) WHERE id = $ORG"
compose restart api >/dev/null && wait_healthy api 420

echo "== The tenant sees the invoice and its plan page"
TTOKEN=$(bash "$STAGING_DIR/scripts/login.sh" "$TENANT_EMAIL" | tail -1)
T=(-H "Authorization: Bearer $TTOKEN")
curl -fsS "${T[@]}" "$API/billing/invoices?organizationId=$ORG" | json "[i['number'] for i in d]" | grep -qF "$NUMBER" || fail "tenant does not see $NUMBER"
[[ "$(curl -fsS "${T[@]}" "$API/billing/plans?organizationId=$ORG" | json "d['subscription']['organizationStatus']")" == "PAST_DUE" ]] || fail "plans page status"
curl -fsS -o /dev/null "${T[@]}" "$API/billing/invoices/$INV/pdf" || fail "tenant PDF"

echo "== FINANCE records the bank transfer"
PAID=$(curl -sS --fail-with-body "${P[@]}" -d "{\"amount\": $GROSS, \"currency\": \"INR\", \"reference\": \"E2E-NEFT-$INV\"}" "$API/platform/billing/invoices/$INV/payments" \
  | json "d['invoice_status']")
[[ "$PAID" == "PAID" ]] || fail "invoice is $PAID, expected PAID"
read -r AFTER < <(sql "SELECT status FROM organizations WHERE id = $ORG")
[[ "$AFTER" == "ACTIVE" ]] || fail "organization is $AFTER, expected ACTIVE"
echo "   $NUMBER PAID; organization $ORG PAST_DUE -> $AFTER"
echo "PASS"
