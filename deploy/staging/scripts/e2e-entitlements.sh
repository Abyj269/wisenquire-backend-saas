# Step 7.8 (module 22): plan enforcement on staging, end to end. Staging only.
# Usage (Git Bash, from deploy/staging, staging up and seeded): bash scripts/e2e-entitlements.sh
#   1. assigns the plans (scripts/enforce-staging.sh) and keeps enforcement OFF for a shadow run: every probe must go
#      through, and the would-be blocks are recorded (entitlement_shadow_events);
#   2. switches enforcement ON and runs the probes again: each one must be blocked exactly when the tenant's plan says
#      so (/me/entitlements: feature off, or used + 1 > limit), with the right code; reads must keep working;
#   3. prints the report: unexpected blocks (refused but should work) and missed blocks (should be refused but went through).
# Leaves enforcement ON for the planned tenants; `bash scripts/enforce-staging.sh --off` undoes it, scripts/reset.sh clears the data.
source "$(dirname "$0")/lib.sh"
BASE="http://127.0.0.1:${STAGING_HTTP_PORT:-8180}"
API="$BASE/api/v1"
PY="$(command -v python || command -v python3)"
sql() { compose exec -T -e MYSQL_PWD="$DB_ROOT_PASSWORD" mysql mysql -uroot -N -B "$DB_NAME" -e "$1" | tr -d '\r'; }
REPORT="$(mktemp)"; trap 'rm -f "$REPORT"' EXIT
ok=0; unexpected=0; missed=0; wrongcode=0

bash "$STAGING_DIR/scripts/enforce-staging.sh" | tee /dev/stderr | awk 'NR>2 && NF==4 {print}' > "$REPORT.plans" || true
TENANTS=$(awk '{print $1}' "$REPORT.plans")

set_enforce() {  # set_enforce 0|1 : only the orgs this script's plans enforce
  sql "UPDATE feature_flag_overrides o JOIN subscriptions s ON s.organization_id = o.organization_id
       SET o.enabled = $1 WHERE s.gateway = 'staging-enforce' AND o.flag_key = 'billing.enforce'"
  echo "== billing.enforce = $1 for the planned tenants; waiting 62 s for the plan and flag caches" >&2
  sleep 62
}

# Expected outcome from the tenant's own /me/entitlements: "allow", "feature" (403 FEATURE_NOT_IN_PLAN) or "limit" (409).
expect() {  # expect <token> <feature|-> <metric|->
  curl -sS -H "Authorization: Bearer $1" "$API/me/entitlements" | "$PY" -c '
import json, sys
e = json.load(sys.stdin); feature, metric = sys.argv[1], sys.argv[2]
if not e.get("enforced"): print("allow"); sys.exit()
if feature != "-" and e.get("features", {}).get(feature) is False: print("feature"); sys.exit()
if metric != "-":
    l = e.get("limits", {}).get(metric) or {}
    if l.get("limit") is not None and (l.get("used") or 0) + 1 > l["limit"]: print("limit"); sys.exit()
print("allow")' "$2" "$3"
}

# probe <phase> <tenant> <plan> <name> <token> <feature> <metric> <method> <path> [json-body]
probe() {
  local phase=$1 t=$2 plan=$3 name=$4 token=$5 feature=$6 metric=$7 method=$8 path=$9 body=${10:-}
  local want; want=$([[ "$phase" == shadow ]] && echo allow || expect "$token" "$feature" "$metric")
  local before; before=$(sql "SELECT COUNT(*) FROM entitlement_shadow_events WHERE organization_id = $ORG")
  local out code
  if [[ -n "$body" ]]; then out=$(curl -sS -w '\n%{http_code}' -X "$method" -H "Authorization: Bearer $token" -H 'Content-Type: application/json' "$API$path" -d "$body")
  else out=$(curl -sS -w '\n%{http_code}' -X "$method" -H "Authorization: Bearer $token" "$API$path"); fi
  code=$(echo "$out" | tail -1); local resp; resp=$(echo "$out" | sed '$d')
  local err; err=$(echo "$resp" | "$PY" -c 'import json,sys
try: print(json.load(sys.stdin).get("code") or "")
except Exception: print("")' 2>/dev/null)
  local shadow=""; [[ "$phase" == shadow && $(sql "SELECT COUNT(*) FROM entitlement_shadow_events WHERE organization_id = $ORG") -gt $before ]] && shadow=" (would block)"
  local verdict
  case "$want" in
    allow)   [[ "$code" =~ ^2 ]] && verdict=OK || verdict=UNEXPECTED-BLOCK ;;
    feature) [[ "$code" == 403 && "$err" == FEATURE_NOT_IN_PLAN ]] && verdict=OK || { [[ "$code" =~ ^2 ]] && verdict=MISSED-BLOCK || verdict=WRONG-CODE; } ;;
    limit)   [[ "$code" == 409 && "$err" == ENTITLEMENT_LIMIT ]] && verdict=OK || { [[ "$code" =~ ^2 ]] && verdict=MISSED-BLOCK || verdict=WRONG-CODE; } ;;
  esac
  case "$verdict" in OK) ok=$((ok+1));; UNEXPECTED-BLOCK) unexpected=$((unexpected+1));; MISSED-BLOCK) missed=$((missed+1));; *) wrongcode=$((wrongcode+1));; esac
  printf '%-16s %-7s %-4s %-8s %-22s expected %-7s got %s %s%s\n' "$verdict" "$phase" "$t" "$plan" "$name" "$want" "$code" "$err" "$shadow" | tee -a "$REPORT"
  LAST="$resp"
}

run_phase() {  # run_phase shadow|enforced <branch-index>
  local phase=$1 bi=$2
  for t in $TENANTS; do
    local plan; plan=$(awk -v t="$t" '$1==t {print $3}' "$REPORT.plans")
    ORG=$(awk -v t="$t" '$1==t {print $4}' "$REPORT.plans")
    local T; T=$(echo "$t" | tr a-z A-Z)
    local C1; C1=$(sql "SELECT id FROM companies WHERE code = 'STG-$T-C1'")
    local B; B=$(sql "SELECT id FROM branches WHERE company_id = $C1 AND is_active = 1 ORDER BY id LIMIT 1 OFFSET $bi")
    [[ -n "$B" ]] || B=$(sql "SELECT id FROM branches WHERE company_id = $C1 AND is_active = 1 ORDER BY id LIMIT 1")
    local LEAD; LEAD=$(sql "SELECT l.id FROM leads l JOIN lead_statuses s ON s.id = l.status_id WHERE l.company_id = $C1 AND s.stage_type = 'OPEN' ORDER BY l.id LIMIT 1")
    local STATUS; STATUS=$(sql "SELECT id FROM lead_statuses WHERE company_id = $C1 AND is_default = 1 LIMIT 1")
    local SOURCE; SOURCE=$(sql "SELECT id FROM lead_sources WHERE company_id = $C1 ORDER BY id LIMIT 1")
    local ROLE; ROLE=$(sql "SELECT id FROM roles WHERE organization_id = $ORG AND role_name = 'Agent' LIMIT 1")
    sql "INSERT INTO company_delivery_settings (company_id, delivery_module_enabled, require_approval_for_postpone, require_approval_for_close)
         VALUES ($C1, 1, 1, 1) ON DUPLICATE KEY UPDATE delivery_module_enabled = 1" # so a delivery probe reaches the plan check
    local TOKEN; TOKEN=$(bash "$STAGING_DIR/scripts/login.sh" "org.admin@$t.staging.test" | tail -1 | tr -d '\r')
    local U="$RANDOM$RANDOM"

    # Reads keep working for every tenant, whatever the plan.
    probe "$phase" "$t" "$plan" read-leads "$TOKEN" - - GET "/leads?companyId=$C1&size=1"
    probe "$phase" "$t" "$plan" read-quotations "$TOKEN" - - GET "/quotations?companyId=$C1&size=1"
    probe "$phase" "$t" "$plan" read-deliveries "$TOKEN" - - GET "/deliveries?companyId=$C1&size=1"
    probe "$phase" "$t" "$plan" read-broadcasts "$TOKEN" - - GET "/broadcasts?companyId=$C1&size=1"
    probe "$phase" "$t" "$plan" read-companies "$TOKEN" - - GET "/tenant/companies?organizationId=$ORG"

    # Writes gated by the plan.
    probe "$phase" "$t" "$plan" new-company "$TOKEN" - companies POST /tenant/companies \
      "{\"organizationId\":$ORG,\"name\":\"E2E company $U\",\"code\":\"E2E$U\",\"timezone\":\"Asia/Kolkata\"}"
    probe "$phase" "$t" "$plan" new-branch "$TOKEN" - branches POST /tenant/branches "{\"companyId\":$C1,\"name\":\"E2E branch $U\",\"code\":\"E2EB$U\"}"
    probe "$phase" "$t" "$plan" invite-user "$TOKEN" - users POST /tenant/invitations \
      "{\"organizationId\":$ORG,\"roleId\":$ROLE,\"email\":\"e2e$U@$t.staging.test\",\"firstName\":\"E2E\",\"companyIds\":[$C1],\"branchIds\":[$B]}"
    probe "$phase" "$t" "$plan" whatsapp-number "$TOKEN" - whatsapp_numbers POST /whatsapp/configs \
      "{\"branchId\":$B,\"phoneNumberId\":\"e2e-pn-$U\",\"wabaId\":\"e2e-waba\",\"accessToken\":\"EAAG-e2e\",\"appSecret\":\"e2e-secret-$U\",\"displayPhoneNumber\":\"+91 98 $U\"}"
    probe "$phase" "$t" "$plan" automation-draft "$TOKEN" - - POST /automations \
      "{\"companyId\":$C1,\"branchId\":$B,\"name\":\"E2E $U\",\"triggerType\":\"KEYWORD\",\"triggerJson\":\"{\\\"keyword\\\":\\\"e2e-never-$U\\\",\\\"matchType\\\":\\\"EXACT_MATCH\\\"}\",\"actionsJson\":\"[{\\\"type\\\":\\\"SEND_MESSAGE\\\",\\\"messageText\\\":\\\"E2E\\\"}]\"}"
    local AUTO; AUTO=$(echo "$LAST" | "$PY" -c 'import json,sys
try: print(json.load(sys.stdin).get("id") or "")
except Exception: print("")')
    [[ -n "$AUTO" ]] && probe "$phase" "$t" "$plan" automation-publish "$TOKEN" AUTOMATION automations POST "/automations/$AUTO/publish"
    # One META connection per branch: use a branch that has none yet (a re-run would otherwise get "already exists").
    local BAD; BAD=$(sql "SELECT b.id FROM branches b WHERE b.company_id = $C1 AND b.is_active = 1 AND NOT EXISTS (SELECT 1 FROM ad_account_connections a
      WHERE a.branch_id = b.id AND a.provider = 'META') ORDER BY b.id LIMIT 1")
    if [[ -n "$BAD" ]]; then
      probe "$phase" "$t" "$plan" ad-connection "$TOKEN" ADS ad_connections POST /ads/connections \
        "{\"companyId\":$C1,\"branchId\":$BAD,\"provider\":\"META\",\"externalAccountId\":\"act_e2e$U\",\"displayName\":\"E2E\",\"accessToken\":\"EAAG-e2e\"}"
    else
      echo "SKIPPED          $phase  $t  $plan  ad-connection: every branch already has a META connection (reset.sh for a clean run)" | tee -a "$REPORT"
    fi
    # A fresh open lead for the quotation and delivery probes (some small tenants have no open lead).
    probe "$phase" "$t" "$plan" new-lead "$TOKEN" - leads_per_month POST /leads \
      "{\"companyId\":$C1,\"branchId\":$B,\"firstName\":\"E2E lead\",\"phone\":\"+9198$(printf '%08d' $((U % 100000000)))\",\"statusId\":$STATUS,\"sourceId\":$SOURCE}"
    local NEWLEAD; NEWLEAD=$(echo "$LAST" | "$PY" -c 'import json,sys
try: print(json.load(sys.stdin).get("id") or "")
except Exception: print("")')
    [[ -n "$NEWLEAD" ]] && LEAD=$NEWLEAD
    probe "$phase" "$t" "$plan" scheduled-broadcast "$TOKEN" BROADCAST broadcast_active_per_org POST /broadcasts \
      "{\"companyId\":$C1,\"branchId\":$B,\"whatsappConfigurationId\":$(sql "SELECT id FROM whatsapp_configurations WHERE branch_id = $B AND is_active = 1 ORDER BY id LIMIT 1" | head -1 | sed 's/^$/0/'),\"name\":\"E2E $U\",\"templateName\":\"hello_world\",\"audienceType\":\"CUSTOM_NUMBERS\",\"customNumbers\":[\"919876500001\"],\"scheduledAt\":\"2030-01-01T10:00:00\"}"
    probe "$phase" "$t" "$plan" delivery "$TOKEN" DELIVERIES - POST /deliveries \
      "{\"leadId\":$LEAD,\"scheduledDate\":\"2030-01-02\",\"recipientName\":\"E2E\",\"recipientPhone\":\"+919876500002\",\"addressLine1\":\"E2E street\"}"
    probe "$phase" "$t" "$plan" quotation "$TOKEN" QUOTATIONS - POST /quotations "{\"leadId\":$LEAD,\"items\":[{\"itemName\":\"E2E\",\"quantity\":1,\"unitPrice\":10}]}"
  done
}

set_enforce 0
echo "== 1. Shadow mode (plans assigned, enforcement off): everything must go through" >&2
run_phase shadow 0
set_enforce 1
echo "== 2. Enforced: blocked exactly when the plan says so" >&2
run_phase enforced 1

echo
echo "== Would-be blocks recorded in shadow mode, by key:"
sql "SELECT e.entitlement_key, COUNT(*) FROM entitlement_shadow_events e JOIN subscriptions s ON s.organization_id = e.organization_id
     WHERE s.gateway = 'staging-enforce' GROUP BY e.entitlement_key ORDER BY 1"
echo
echo "e2e-entitlements: $ok ok, $unexpected unexpected blocks, $missed missed blocks, $wrongcode wrong codes"
[[ $((unexpected + missed + wrongcode)) == 0 ]]
