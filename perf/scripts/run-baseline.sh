#!/usr/bin/env bash
# Phase 0.5 (guide Step 4.1): runs the k6 baseline L1-L7 against the local staging stack and keeps every result in
# perf/results/<RUN_ID>/ (k6 summaries, logs, metric samples, MySQL top statements). Needs: scripts/up.sh + the FULL
# seed (scripts/reset.sh), Docker. k6 runs from the grafana/k6 image on the staging network (nothing installed locally).
#   perf/scripts/run-baseline.sh                 all scenarios (about 1.5-2 h)
#   perf/scripts/run-baseline.sh L1 L3           only those (L2N = L2 during the L6 broadcast)
# Env: L7_VUS (default 100, the owner's first-year assumption), L7_DURATION (30m), K6_IMAGE.
set -uo pipefail
PERF="$(cd "$(dirname "$0")/.." && pwd)"
STAGING="$PERF/../deploy/staging"
cd "$STAGING"
source scripts/lib.sh
# lib.sh turns on exit-on-error; k6 exits 99 when a threshold is missed, which is a result to record, not a failure.
set +e
RUN_ID="${RUN_ID:-$(date +%Y%m%d-%H%M)}"
OUT="$PERF/results/$RUN_ID"; mkdir -p "$OUT"
K6_IMAGE="${K6_IMAGE:-grafana/k6:0.54.0}"
NET="wisenquire-staging_default"
sql() { compose exec -T -e MYSQL_PWD="$DB_ROOT_PASSWORD" mysql mysql -uroot -N -B "$DB_NAME" -e "$1" | tr -d '\r'; }
rootsql() { compose exec -T -e MYSQL_PWD="$DB_ROOT_PASSWORD" mysql mysql -uroot -N -B -e "$1" | tr -d '\r'; }
winpath() { cygpath -w "$1" 2>/dev/null || echo "$1"; }
SCENARIOS=("$@"); [[ ${#SCENARIOS[@]} -eq 0 ]] && SCENARIOS=(L1 L2 L3 L4 L5 L6 L7)
echo "== Run $RUN_ID: ${SCENARIOS[*]} -> $OUT"

# ---- pre-flight: the Docker VM must hold every container's memory limit, or it swaps and the numbers measure the
# laptop, not the app (2026-12-06: a 1.9 GiB VM stalled MySQL for minutes). Override with MIN_DOCKER_MEM_GB.
DOCKER_MEM_GB=$(( $(docker info --format '{{.MemTotal}}') / 1024 / 1024 / 1024 ))
if (( DOCKER_MEM_GB < ${MIN_DOCKER_MEM_GB:-6} )); then
  echo "!! Docker has ${DOCKER_MEM_GB} GiB of memory; the run needs at least ${MIN_DOCKER_MEM_GB:-6} GiB (Docker Desktop > Settings > Resources, or .wslconfig)."
  exit 2
fi
api_healthy() { [[ "$(docker inspect -f '{{.State.Health.Status}}' wisenquire-staging-api-1 2>/dev/null)" == "healthy" ]]; }

# ---- mocks with latency (fake Meta 300-1500 ms, fake AI 300-1500 ms)
python "$PERF/scripts/prepare-mocks.py"
compose -f docker-compose.yml -f "$PERF/docker-compose.perf.yml" up -d --force-recreate meta-mock ai-mock >/dev/null
sleep 5

# ---- test data
read -r T01 < <(sql "SELECT organization_id FROM users WHERE email = 'org.admin@t01.staging.test'")
NUMBERS=$(sql "SELECT w.phone_number_id FROM whatsapp_configurations w JOIN companies c ON c.id = w.company_id WHERE c.organization_id = $T01 AND w.is_active = b'1' ORDER BY w.id LIMIT 10" | paste -sd, -)
read -r L6_CONFIG < <(sql "SELECT w.id FROM whatsapp_configurations w JOIN companies c ON c.id = w.company_id WHERE c.organization_id = $T01 AND w.is_active = b'1' ORDER BY w.id LIMIT 1")
read -r AI_BRANCH < <(sql "SELECT branch_id FROM whatsapp_configurations WHERE id = $L6_CONFIG")
read -r AI_CONV < <(sql "SELECT id FROM whatsapp_conversations WHERE branch_id = $AI_BRANCH ORDER BY last_message_at DESC LIMIT 1")
echo "   t01 org $T01; webhook numbers: $NUMBERS; broadcast config $L6_CONFIG; AI branch $AI_BRANCH, conversation $AI_CONV"
# The AI provider of that branch points at the fake AI (the API base URL override: test configuration, no code change).
TOKEN=$(bash scripts/login.sh org.admin@t01.staging.test | tail -1)
# The seed already gives the branch an OpenAI connection: edit that one (same id) instead of adding a second.
curl -s -o "$OUT/ai-existing.json" -H "Authorization: Bearer $TOKEN" "http://127.0.0.1:${STAGING_HTTP_PORT:-8180}/api/v1/ai/settings/providers/branch/$AI_BRANCH"
EXISTING=$(python -c "import json,sys; d=json.load(open(sys.argv[1])); d=d if isinstance(d,list) else d.get('content',[]); print(next((str(x['id']) for x in d if x.get('provider')=='OPENAI'),''))" "$(winpath "$OUT/ai-existing.json")" 2>/dev/null)
ID_FIELD=""; [[ -n "$EXISTING" ]] && ID_FIELD="\"id\": $EXISTING, "
curl -s -o "$OUT/ai-provider.json" -w "   AI provider (existing ${EXISTING:-none}): %{http_code}\n" -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -d "{${ID_FIELD}\"branchId\": $AI_BRANCH, \"provider\": \"OPENAI\", \"modelName\": \"perf-model\", \"apiKey\": \"perf-key-not-secret\", \"apiBaseUrlOverride\": \"http://ai-mock:8080/v1\", \"isActive\": true}" \
  "http://127.0.0.1:${STAGING_HTTP_PORT:-8180}/api/v1/ai/settings/providers"
AI_ID=$(python -c "import json,sys; print(json.load(open(sys.argv[1])).get('id',''))" "$(winpath "$OUT/ai-provider.json")" 2>/dev/null)
[[ -n "$AI_ID" ]] && curl -s -o /dev/null -w "   AI provider selected: %{http_code}\n" -X POST -H "Authorization: Bearer $TOKEN" \
  "http://127.0.0.1:${STAGING_HTTP_PORT:-8180}/api/v1/ai/settings/providers/$AI_ID/select"

run_k6() { # name script [extra -e ...]
  local name="$1" script="$2"; shift 2
  echo "== $name ($(date +%H:%M:%S))"
  rootsql "TRUNCATE TABLE performance_schema.events_statements_summary_by_digest" >/dev/null 2>&1
  bash "$PERF/scripts/sample-metrics.sh" "$OUT/$name.metrics" & local sampler=$!
  local pass=(); for v in $(compgen -e | grep -E '^L[1-7]_' || true); do pass+=(-e "$v=${!v}"); done
  # MSYS_NO_PATHCONV: Git Bash must not rewrite the container paths (/perf/...) into Windows paths.
  MSYS_NO_PATHCONV=1 docker run --rm --network "$NET" -v "$(winpath "$PERF"):/perf" -v "$(winpath "$STAGING/personas.csv"):/perf/personas.csv:ro" \
    -e SEED_USER_PASSWORD="$SEED_USER_PASSWORD" -e RUN_ID="$RUN_ID" -e L5_NUMBERS="$NUMBERS" -e L6_CONFIG_ID="$L6_CONFIG" -e L6_BRANCH_ID="$AI_BRANCH" \
    -e L7_AI_CONVERSATION="$AI_CONV" -e L7_VUS="${L7_VUS:-100}" -e L7_DURATION="${L7_DURATION:-30m}" "${pass[@]}" "$@" \
    "$K6_IMAGE" run --quiet --summary-trend-stats "avg,min,med,max,p(90),p(95),p(99)" --summary-export "/perf/results/$RUN_ID/$name.json" "/perf/scenarios/$script" > "$OUT/$name.log" 2>&1
  local rc=$?
  touch "$OUT/$name.metrics.stop"; wait $sampler 2>/dev/null; rm -f "$OUT/$name.metrics.stop"
  rootsql "SELECT ROUND(SUM_TIMER_WAIT/1e12,3) AS total_s, COUNT_STAR AS calls, ROUND(AVG_TIMER_WAIT/1e9,2) AS avg_ms, LEFT(DIGEST_TEXT, 160) FROM performance_schema.events_statements_summary_by_digest WHERE SCHEMA_NAME = '$DB_NAME' ORDER BY SUM_TIMER_WAIT DESC LIMIT 15" > "$OUT/$name.top-sql.tsv" 2>/dev/null
  echo "   $name exit=$rc (k6 thresholds: 0 = all met, 99 = some not met)"
  # A pause between scenarios: separate metric windows, and every user may get a new login code (1 a minute).
  [[ "${NO_COOLDOWN:-}" == "1" ]] || sleep "${COOLDOWN:-70}"
}

for s in "${SCENARIOS[@]}"; do
  # A scenario that broke the stack would make every later number meaningless: stop instead.
  if ! api_healthy; then echo "!! API not healthy before $s: stopping (results so far are in $OUT)"; break; fi
  case "$s" in
    L1) run_k6 L1 L1-login.js ;;
    L2) run_k6 L2 L2-leads.js ;;
    L3) run_k6 L3 L3-kanban.js ;;
    L4) run_k6 L4 L4-reports.js ;;
    L5) run_k6 L5 L5-webhook.js ;;
    L6|L2N)
      # Noisy neighbour: the broadcast starts, then L2 runs while it sends (compare with the L2 run alone).
      ( run_k6 L6 L6-broadcast.js ) & bc=$!
      sleep 45
      run_k6 L2N L2-leads.js
      wait $bc ;;
    L7) run_k6 L7 L7-mixed.js ;;
  esac
done

# ---- back to the normal (instant) staging mocks
compose -f docker-compose.yml -f "$PERF/docker-compose.perf.yml" rm -sf ai-mock >/dev/null 2>&1
compose up -d --force-recreate meta-mock >/dev/null
echo "== Done: $OUT  (summary: python perf/scripts/summarize.py $OUT)"
