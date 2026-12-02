# Step 7.4 (module 11 P3): guided WhatsApp (BYO) setup and token health, end to end on staging against the Meta mock.
# Usage (Git Bash, from deploy/staging, staging up and seeded): bash scripts/e2e-whatsapp-byo.sh [org-admin-email]
# Turns wa.byo_setup and wa.token_health on for the admin's organization only (org overrides), then:
#   1. connects a new number the guided way (server-made verify token, Meta check, display number from Meta);
#   2. reads the setup info (Callback URL, verify token, webhook fields);
#   3. Meta's GET verification with the number's own verify token;
#   4. a webhook signed with the number's own app secret is accepted, one signed with another secret is refused;
#   5. a guided save with an expired token is refused with D12 UPSTREAM_ERROR and details.metaCode 190;
#   6. a number whose token expired: "test connection" marks it EXPIRED and emails the admin once (Mailpit).
# Leaves the flags on for that organization; scripts/reset.sh restores everything.
source "$(dirname "$0")/lib.sh"
EMAIL="${1:-org.admin@t01.staging.test}"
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
BRANCH="$(sql "SELECT b.id FROM branches b JOIN companies c ON c.id = b.company_id WHERE c.organization_id = $ORG ORDER BY b.id LIMIT 1")"

echo "== Flags wa.byo_setup and wa.token_health on for organization $ORG (the API's flag cache needs up to 60 s)"
for f in wa.byo_setup wa.token_health; do
  sql "INSERT INTO feature_flag_overrides (flag_key, organization_id, enabled, set_by, reason) VALUES ('$f', $ORG, 1, 'e2e', 'Step 7.4 e2e')
       ON DUPLICATE KEY UPDATE enabled = 1"
done
sleep 62
TOKEN="$(bash "$STAGING_DIR/scripts/login.sh" "$EMAIL" | tail -1 | tr -d '\r')"
AUTH=(-H "Authorization: Bearer $TOKEN")

echo "== 1. Guided connect"
PNID="stg-byo-$RANDOM$RANDOM"
SECRET="byo-secret-$RANDOM$RANDOM"
R="$(curl -sS "${AUTH[@]}" -H 'Content-Type: application/json' -X POST "$API/whatsapp/configs" \
  -d "{\"branchId\":$BRANCH,\"phoneNumberId\":\"$PNID\",\"wabaId\":\"stg-byo-waba\",\"accessToken\":\"EAAG-stg-byo\",\"appSecret\":\"$SECRET\",\"verifyToken\":\"browser-chosen\",\"appId\":\"stg-byo-app\"}")"
ID="$(echo "$R" | json "d.get('id')")"
VT="$(echo "$R" | json "d.get('verifyToken')")"
check "saved" "$([[ "$ID" =~ ^[0-9]+$ ]] && echo yes || echo "$R")" "yes"
check "verify token made by the server" "${VT:0:4}" "wnq_"
check "display number from Meta" "$(echo "$R" | json "d.get('displayPhoneNumber')")" "+971 4 555 0100"
check "token status after the Meta check" "$(echo "$R" | json "d.get('tokenStatus')")" "OK"

echo "== 2. Setup info"
S="$(curl -sS "${AUTH[@]}" "$API/whatsapp/configs/$ID/setup")"
check "callback URL" "$(echo "$S" | json "d['callbackUrl'].endswith('/api/v1/whatsapp/webhook')")" "True"
check "webhook fields" "$(echo "$S" | json "','.join(d['webhookFields'])")" "messages,message_template_status_update,message_template_quality_update,template_category_update"
check "guided" "$(echo "$S" | json "d['guidedSetup']")" "True"

echo "== 3. Meta's GET verification"
check "own verify token" "$(curl -sS "$API/whatsapp/webhook?hub.mode=subscribe&hub.verify_token=$VT&hub.challenge=4711")" "4711"
check "wrong verify token" "$(curl -s -o /dev/null -w '%{http_code}' "$API/whatsapp/webhook?hub.mode=subscribe&hub.verify_token=nope-$RANDOM&hub.challenge=1")" "403"

echo "== 4. Signed webhooks"
BODY="{\"object\":\"whatsapp_business_account\",\"entry\":[{\"id\":\"stg-byo-waba\",\"changes\":[{\"field\":\"messages\",\"value\":{\"messaging_product\":\"whatsapp\",\"metadata\":{\"display_phone_number\":\"97145550100\",\"phone_number_id\":\"$PNID\"},\"statuses\":[]}}]}]}"
sig() { printf '%s' "$BODY" | openssl dgst -sha256 -hmac "$1" | sed 's/^.* //'; }
check "own app secret" "$(curl -s -o /dev/null -w '%{http_code}' -X POST "$API/whatsapp/webhook" -H 'Content-Type: application/json' -H "X-Hub-Signature-256: sha256=$(sig "$SECRET")" --data-binary "$BODY")" "200"
check "another secret" "$(curl -s -o /dev/null -w '%{http_code}' -X POST "$API/whatsapp/webhook" -H 'Content-Type: application/json' -H "X-Hub-Signature-256: sha256=$(sig "not-$SECRET")" --data-binary "$BODY")" "403"

echo "== 5. Guided save with an expired token"
E="$(curl -sS "${AUTH[@]}" -H 'Content-Type: application/json' -X POST "$API/whatsapp/configs" \
  -d "{\"branchId\":$BRANCH,\"phoneNumberId\":\"expired-$RANDOM\",\"wabaId\":\"w\",\"accessToken\":\"EAAG-old\",\"appSecret\":\"s\"}")"
check "D12 code" "$(echo "$E" | json "d.get('code')")" "UPSTREAM_ERROR"
check "Meta code" "$(echo "$E" | json "d.get('details', {}).get('metaCode')")" "190"

echo "== 6. A token that expired after it was connected"
EXPIRED_PNID="expired-$RANDOM$RANDOM"
sql "UPDATE whatsapp_configurations SET phone_number_id = '$EXPIRED_PNID' WHERE id = $ID"
ADMIN_MAIL="$EMAIL"
BEFORE="$(curl -sS "$MAIL/api/v1/search?query=to:$ADMIN_MAIL%20subject:%22WhatsApp%20connection%22" | json "d.get('messages_count', d.get('total', 0))")"
T="$(curl -sS "${AUTH[@]}" -X POST "$API/whatsapp/configs/$ID/test")"
check "test connection fails" "$(echo "$T" | json "d.get('success')")" "False"
check "status EXPIRED" "$(sql "SELECT token_status FROM whatsapp_configurations WHERE id = $ID")" "EXPIRED"
curl -sS "${AUTH[@]}" -X POST "$API/whatsapp/configs/$ID/test" >/dev/null # the same day: no second email
sleep 15 # the email-outbox job sends every 10 s
AFTER="$(curl -sS "$MAIL/api/v1/search?query=to:$ADMIN_MAIL%20subject:%22WhatsApp%20connection%22" | json "d.get('messages_count', d.get('total', 0))")"
check "one alert email" "$((AFTER - BEFORE))" "1"
check "banner data: list shows EXPIRED" "$(curl -sS "${AUTH[@]}" "$API/whatsapp/configs/branch/$BRANCH" | json "[c['tokenStatus'] for c in d if c['id']==$ID][0]")" "EXPIRED"

echo
echo "e2e-whatsapp-byo: $pass passed, $fail failed"
[[ "$fail" == 0 ]]
