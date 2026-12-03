# Shared helpers for the staging scripts (sourced, not run).
set -euo pipefail
STAGING_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
BACKEND_DIR="$(cd "$STAGING_DIR/../.." && pwd)"
MVN="${MVN:-/d/maven/apache-maven-3.9.16/bin/mvn}"
cd "$STAGING_DIR"
[[ -f .env ]] || { echo "No .env: run scripts/init-env.sh first." >&2; exit 1; }
# Module 21 (Step 6.6): a .env from before the platform realm gets its own platform token key (staging only).
grep -q "^PLATFORM_JWT_SECRET=" .env || echo "PLATFORM_JWT_SECRET=$(openssl rand -base64 48 | tr -d '\r\n')" >> .env
# Module 11 P2 (Step 7.3b): master key for the per-tenant credential keys (an older .env gets one).
grep -q "^TENANT_DATA_KEK=" .env || echo "TENANT_DATA_KEK=$(openssl rand -base64 32 | tr -d '\r\n')" >> .env
set -a; . ./.env; set +a
compose() { docker compose "$@"; }

wait_healthy() {  # wait_healthy <service> <timeout-seconds>
  local svc="$1" limit="${2:-300}" id status
  for ((i = 0; i < limit; i += 3)); do
    id="$(compose ps -q "$svc" 2>/dev/null || true)"
    if [[ -n "$id" ]]; then
      status="$(docker inspect -f '{{if .State.Health}}{{.State.Health.Status}}{{else}}{{.State.Status}}{{end}}' "$id")"
      [[ "$status" == healthy || "$status" == running && "$svc" != api ]] && return 0
      [[ "$status" == exited || "$status" == dead ]] && { echo "$svc $status" >&2; compose logs --tail 80 "$svc" >&2; return 1; }
    fi
    sleep 3
  done
  echo "$svc not healthy after ${limit}s" >&2; compose logs --tail 80 "$svc" >&2; return 1
}

FRONTEND_DIR="$(cd "${FRONTEND_DIR:-$STAGING_DIR/../../../wse_leads_saas_frontend}" && pwd)"
export FRONTEND_DIR

# Step 7.5 (Docker clean-up): the Angular app is built here on the host with the production configuration, then
# packed into the small nginx image. No Node or node_modules inside Docker (that used >1 GB of Docker disk per build).
build_frontend_image() {
  echo "== Building the frontend (production configuration) in $FRONTEND_DIR"
  (cd "$FRONTEND_DIR" && { [[ -d node_modules ]] || npm ci --no-audit --no-fund; } && npx ng build --configuration production >/dev/null)
  compose build frontend
}

# Frees Docker disk without touching data: stopped containers, unused networks, dangling images (old builds of a
# re-used tag), build cache older than 3 days and Testcontainers leftovers. Volumes (the staging DB) are kept.
prune_docker() {
  echo "== Docker clean-up (volumes are kept)"
  docker container prune -f --filter "label=org.testcontainers=true" >/dev/null 2>&1 || true
  docker container prune -f >/dev/null
  docker network prune -f >/dev/null
  docker image prune -f >/dev/null
  docker builder prune -f --filter "until=72h" >/dev/null
  docker system df
}
