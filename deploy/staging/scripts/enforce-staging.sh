# Step 7.8 (module 22): plan enforcement ON for synthetic staging tenants. Staging only: production defaults and
# migrations are never touched (only subscriptions and per-org flag overrides in the staging database).
# Usage (Git Bash, from deploy/staging, staging up and seeded):
#   bash scripts/enforce-staging.sh          assign plans + billing.enforce and errors.ui_handler ON for those orgs
#   bash scripts/enforce-staging.sh --off    remove the subscriptions and overrides made here (back to LEGACY, shadow mode)
# Assignment (the draft plan values from V95/V101; issuing entities do not exist yet, so India / UAE are covered by the
# company currency INR / AED):
#   t01                         GROWTH    India (INR), large: 10 branches against a limit of 5
#   first AED tenant of t02-t05 STARTER   Gulf: 2 companies against 1, no DELIVERIES
#   first INR tenant of t02-t08 STARTER   STARTER in both currencies
#   next tenant                 BUSINESS
#   the others                  LEGACY    controls: nothing may change for them
source "$(dirname "$0")/lib.sh"
sql() { compose exec -T -e MYSQL_PWD="$DB_ROOT_PASSWORD" mysql mysql -uroot -N -B "$DB_NAME" -e "$1" | tr -d '\r'; }
MARK="staging-enforce"

org_of() { sql "SELECT organization_id FROM companies WHERE code = 'STG-$(echo "$1" | tr a-z A-Z)-C1'"; }
cur_of() { sql "SELECT currency FROM companies WHERE code = 'STG-$(echo "$1" | tr a-z A-Z)-C1'"; }

if [[ "${1:-}" == "--off" ]]; then
  echo "== Enforcement OFF: removing the staging subscriptions and overrides"
  sql "DELETE o FROM feature_flag_overrides o JOIN subscriptions s ON s.organization_id = o.organization_id
       WHERE s.gateway = '$MARK' AND o.flag_key IN ('billing.enforce', 'errors.ui_handler') AND o.set_by = '$MARK'"
  sql "DELETE FROM subscriptions WHERE gateway = '$MARK'"
  echo "Done. The plan cache clears within 60 s."
  exit 0
fi

TENANTS=$(sql "SELECT DISTINCT LOWER(SUBSTRING(code, 5, 3)) FROM companies WHERE code REGEXP '^STG-T[0-9]{2}-C1$' ORDER BY 1")
[[ -n "$TENANTS" ]] || { echo "No synthetic tenants: run scripts/seed.sh" >&2; exit 1; }
declare -A PLAN
PLAN[t01]=GROWTH
for t in $TENANTS; do [[ "$t" =~ ^t0[2-5]$ && -z "${AED_STARTER:-}" && "$(cur_of "$t")" == AED ]] && { PLAN[$t]=STARTER; AED_STARTER=$t; }; done
for t in $TENANTS; do [[ "$t" != t01 && -z "${PLAN[$t]:-}" && -z "${INR_STARTER:-}" && "$(cur_of "$t")" == INR ]] && { PLAN[$t]=STARTER; INR_STARTER=$t; }; done
for t in $TENANTS; do [[ "$t" != t01 && -z "${PLAN[$t]:-}" && -z "${BUSINESS:-}" ]] && { PLAN[$t]=BUSINESS; BUSINESS=$t; }; done

echo "== Plans (enforced) and controls (LEGACY)"
printf '%-6s %-8s %-9s %s\n' tenant currency plan org
for t in $TENANTS; do
  org=$(org_of "$t"); cur=$(cur_of "$t"); plan=${PLAN[$t]:-LEGACY}
  printf '%-6s %-8s %-9s %s\n' "$t" "$cur" "$plan" "$org"
  [[ "$plan" == LEGACY ]] && continue
  sql "INSERT INTO subscriptions (organization_id, plan_id, currency, status, gateway)
       SELECT $org, id, '$cur', 'ACTIVE', '$MARK' FROM plans WHERE code = '$plan'
       ON DUPLICATE KEY UPDATE plan_id = VALUES(plan_id), currency = VALUES(currency), status = 'ACTIVE', gateway = '$MARK'"
  for f in billing.enforce errors.ui_handler; do
    sql "INSERT INTO feature_flag_overrides (flag_key, organization_id, enabled, set_by, reason) VALUES ('$f', $org, 1, '$MARK', 'Step 7.8 staging enforcement')
         ON DUPLICATE KEY UPDATE enabled = 1, set_by = '$MARK'"
  done
done
echo "Done. The plan and flag caches clear within 60 s (or restart the api)."
