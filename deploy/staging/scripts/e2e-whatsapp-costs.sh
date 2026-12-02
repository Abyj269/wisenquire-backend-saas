# Step 7.5 (module 23 P3): WhatsApp cost display, end to end on staging against the Meta mock.
# Usage (Git Bash, from deploy/staging, staging up and seeded): bash scripts/e2e-whatsapp-costs.sh [org-admin-email] [other-org-admin-email]
# Turns wa.cost_display and wa.cost_actuals_sync on for the admin's organization only (org overrides), adds a test rate,
# restarts the API with both cost jobs every 20 s, then:
#   1. connects a number with its own app secret;
#   2. a signed status webhook with Meta's pricing creates one charge; a replay and the "read" status add none;
#   3. the cost view shows the estimate from the rate and the label; another organization's admin is refused;
#   4. an alert amount below the estimate emails the admin once (Mailpit);
#   5. the actuals job reads the mock's pricing analytics with the number's own token; the view shows Meta's figure.
# On exit: flags, test rate and schedules back to normal (the test number and its rows stay; scripts/reset.sh clears all).
source "$(dirname "$0")/lib.sh"
EMAIL="${1:-org.admin@t01.staging.test}"
OTHER="${2:-org.admin@t02.staging.test}"
BASE="http://127.0.0.1:${STAGING_HTTP_PORT:-8180}"
API="$BASE/api/v1"
MAIL="http://127.0.0.1:${STAGING_MAIL_UI_PORT:-8025}"
PY="$(command -v python || command -v python3)"
sql() { compose exec -T -e MYSQL_PWD="$DB_ROOT_PASSWORD" mysql mysql -uroot -N -B "$DB_NAME" -e "$1" | tr -d '\r'; }
json() { "$PY" -c "import json,sys; d=json.load(sys.stdin); print(eval(sys.argv[1], {}, {'d': d}))" "$1"; }
pass=0; fail=0
check() { if [[ "$2" == "$3" ]]; then echo "PASS $1"; pass=$((pass + 1)); else echo "FAIL $1: expected [$3], got [$2]"; fail=$((fail + 1)); fi; }

ORG="$(sql "SELECT organization_id FROM users WHERE email = '$EMAIL'")"
[[ -n "$ORG" ]] || { echo "User $EMAIL not found: run scripts/seed.sh" >&2; exit 1; }
read -r COMPANY BRANCH < <(sql "SELECT c.id, b.id FROM branches b JOIN companies c ON c.id = b.company_id WHERE c.organization_id = $ORG ORDER BY c.id, b.id LIMIT 1")
CUR="$(sql "SELECT currency FROM companies WHERE id = $COMPANY")"
case "$CUR" in AED|INR|USD|SAR|EUR|GBP) ;; *) CUR=USD ;; esac

restore() {
  echo "== Restoring: flags, test rate and job schedules"
  sql "DELETE FROM feature_flag_overrides WHERE flag_key IN ('wa.cost_display', 'wa.cost_actuals_sync') AND organization_id = $ORG" || true
  sql "DELETE FROM wa_rate_card WHERE source_note = 'e2e-7.5'" || true
  compose up -d --no-deps api >/dev/null && wait_healthy api 420 || true
  compose up -d --no-deps frontend >/dev/null && wait_healthy frontend 120 || true
}
trap restore EXIT

echo "== Flags on for organization $ORG; test rate IN/MARKETING 0.80 $CUR; cost jobs every 20 s"
for f in wa.cost_display wa.cost_actuals_sync; do
  sql "INSERT INTO feature_flag_overrides (flag_key, organization_id, enabled, set_by, reason) VALUES ('$f', $ORG, 1, 'e2e', 'Step 7.5 e2e')
       ON DUPLICATE KEY UPDATE enabled = 1"
done
sql "DELETE FROM wa_rate_card WHERE source_note = 'e2e-7.5'"
sql "INSERT INTO wa_rate_card (market, category, currency, unit_cost, valid_from, source_note) VALUES ('IN', 'MARKETING', '$CUR', 0.80, '2026-01-01', 'e2e-7.5')"
compose restart meta-mock >/dev/null && wait_healthy meta-mock 60
STAGING_COST_ACTUALS_CRON="*/20 * * * * *" STAGING_COST_ALERTS_CRON="*/20 * * * * *" compose up -d --no-deps api
wait_healthy api 420
compose up -d --no-deps frontend >/dev/null && wait_healthy frontend 120
TOKEN="$(bash "$STAGING_DIR/scripts/login.sh" "$EMAIL" | tail -1 | tr -d '\r')"
AUTH=(-H "Authorization: Bearer $TOKEN")

echo "== 1. A number with its own app secret"
N="$RANDOM$RANDOM"
PNID="stg-cost-pn-$N"
WABA="stg-cost-waba-$N"
SECRET="cost-secret-$N"
R="$(curl -sS "${AUTH[@]}" -H 'Content-Type: application/json' -X POST "$API/whatsapp/configs" \
  -d "{\"branchId\":$BRANCH,\"phoneNumberId\":\"$PNID\",\"wabaId\":\"$WABA\",\"accessToken\":\"EAAG-stg-cost\",\"appSecret\":\"$SECRET\",\"displayPhoneNumber\":\"+971 4 555 0100\"}")"
ID="$(echo "$R" | json "d.get('id')")"
check "saved" "$([[ "$ID" =~ ^[0-9]+$ ]] && echo yes || echo "$R")" "yes"

echo "== 2. Signed status webhooks with Meta's pricing"
WAMID="wamid.stg.cost.$N"
NOW="$(date +%s)"
status_body() { echo "{\"object\":\"whatsapp_business_account\",\"entry\":[{\"id\":\"another-account\",\"changes\":[{\"field\":\"messages\",\"value\":{\"messaging_product\":\"whatsapp\",\"metadata\":{\"display_phone_number\":\"97145550100\",\"phone_number_id\":\"$PNID\"},\"statuses\":[{\"id\":\"$WAMID\",\"status\":\"$1\",\"timestamp\":\"$NOW\",\"recipient_id\":\"919876500$((N % 1000))\",\"pricing\":{\"billable\":true,\"pricing_model\":\"PMP\",\"type\":\"regular\",\"category\":\"marketing\"}}]}}]}]}"; }
post_signed() { local body="$1"; curl -s -o /dev/null -w '%{http_code}' -X POST "$API/whatsapp/webhook" -H 'Content-Type: application/json' \
  -H "X-Hub-Signature-256: sha256=$(printf '%s' "$body" | openssl dgst -sha256 -hmac "$SECRET" | sed 's/^.* //')" --data-binary "$body"; }
check "delivered accepted" "$(post_signed "$(status_body delivered)")" "200"
check "replay accepted" "$(post_signed "$(status_body delivered)")" "200"
check "read accepted" "$(post_signed "$(status_body read)")" "200"
check "one charge" "$(sql "SELECT COUNT(*) FROM whatsapp_message_charges WHERE wamid = '$WAMID'")" "1"
check "the number's organization" "$(sql "SELECT organization_id FROM whatsapp_message_charges WHERE wamid = '$WAMID'")" "$ORG"
check "estimate" "$(sql "SELECT CONCAT(currency, ' ', estimated_cost) FROM whatsapp_message_charges WHERE wamid = '$WAMID'")" "$CUR 0.800000"

echo "== 3. The cost view"
V="$(curl -sS "${AUTH[@]}" "$API/whatsapp/costs?companyId=$COMPANY&groupBy=number")"
check "label" "$(echo "$V" | json "d['label']")" "Estimate — Meta's invoice is authoritative."
check "number row" "$(echo "$V" | json "[r['estimated'][0]['currency'] + ' ' + str(r['estimated'][0]['amount']) for r in d['rows'] if r['key']=='$PNID'][0]")" "$CUR 0.8"
OTHER_TOKEN="$(bash "$STAGING_DIR/scripts/login.sh" "$OTHER" | tail -1 | tr -d '\r')"
check "another organization refused" "$(curl -s -o /dev/null -w '%{http_code}' -H "Authorization: Bearer $OTHER_TOKEN" "$API/whatsapp/costs?companyId=$COMPANY")" "403"

echo "== 4. Alert amount below the estimate"
BEFORE="$(curl -sS "$MAIL/api/v1/search?query=to:$EMAIL%20subject:%22WhatsApp%20costs%22" | json "d.get('messages_count', d.get('total', 0))")"
S="$(curl -sS "${AUTH[@]}" -H 'Content-Type: application/json' -X PUT "$API/whatsapp/cost-settings?companyId=$COMPANY" \
  -d "{\"alertThreshold\":0.50,\"alertCurrency\":\"$CUR\",\"sendLimitEnabled\":false}")"
check "settings saved" "$(echo "$S" | json "str(d.get('alertThreshold'))")" "0.5"
sleep 50 # the alert job runs every 20 s, the email outbox every 10 s
AFTER="$(curl -sS "$MAIL/api/v1/search?query=to:$EMAIL%20subject:%22WhatsApp%20costs%22" | json "d.get('messages_count', d.get('total', 0))")"
check "one alert email" "$((AFTER - BEFORE))" "1"
check "view says exceeded" "$(curl -sS "${AUTH[@]}" "$API/whatsapp/costs?companyId=$COMPANY" | json "d['threshold']['exceeded']")" "True"

echo "== 5. Actual costs from Meta's pricing analytics"
for ((i = 0; i < 20; i++)); do
  [[ "$(sql "SELECT COUNT(*) FROM whatsapp_cost_actuals WHERE waba_id = '$WABA'")" -ge 2 ]] && break; sleep 3
done
check "actual rows" "$(sql "SELECT COUNT(*) FROM whatsapp_cost_actuals WHERE waba_id = '$WABA'")" "2"
check "matched to the number's branch" "$(sql "SELECT COUNT(*) FROM whatsapp_cost_actuals WHERE waba_id = '$WABA' AND branch_id = $BRANCH")" "2"
A="$(curl -sS "${AUTH[@]}" "$API/whatsapp/costs?companyId=$COMPANY&groupBy=category&from=2026-11-30&to=2026-11-30")"
check "actual in the view" "$(echo "$A" | json "[m['currency'] + ' ' + str(m['amount']) for m in d['total']['actual']][0]")" "USD 0.0214"
sleep 25 # the job runs again
check "a second run adds no rows" "$(sql "SELECT COUNT(*) FROM whatsapp_cost_actuals WHERE waba_id = '$WABA'")" "2"

echo
echo "e2e-whatsapp-costs: $pass passed, $fail failed"
[[ "$fail" == 0 ]]
