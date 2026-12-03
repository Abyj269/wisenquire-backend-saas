#!/usr/bin/env bash
# Start staging: images, the Flyway pre-deploy step, then the stack.
#   scripts/up.sh             build both images here (backend JAR + layered image; Angular on the host + nginx image)
#   scripts/up.sh --no-build  reuse the images already on this computer
#   scripts/up.sh --pull      use the images CI published instead of building (no build at all on this computer):
#                             IMAGE_REGISTRY=ghcr.io/<owner> IMAGE_TAG=sha-<commit> scripts/up.sh --pull
#                             (once: docker login ghcr.io -u <github-user>, password = a token with read:packages)
source "$(dirname "$0")/lib.sh"
MODE="${1:-build}"
case "$MODE" in
  build|--build)
    echo "== Building backend JAR (saas-jar profile)"
    (cd "$BACKEND_DIR" && "$MVN" -B -q -DskipTests clean package -Psaas-jar -Dmaven.compiler.release=17)
    echo "== Building images"
    compose build migrate
    build_frontend_image
    # A rebuilt tag leaves the previous image behind as <none>: remove those and old build cache right away.
    prune_docker >/dev/null
    ;;
  --pull)
    [[ "${IMAGE_REGISTRY:-local}" != local && -n "${IMAGE_TAG:-}" ]] || { echo "--pull needs IMAGE_REGISTRY and IMAGE_TAG" >&2; exit 1; }
    echo "== Pulling $IMAGE_REGISTRY/wisenquire-{backend,frontend}:$IMAGE_TAG"
    compose pull migrate frontend
    docker image prune -f >/dev/null
    ;;
  --no-build) ;;
  *) echo "Unknown option $MODE (use --no-build or --pull)" >&2; exit 1 ;;
esac
echo "== Starting (migrate runs first; api waits for it)"
compose up -d --no-build
wait_healthy mysql 240
# Step 6.3: a failed Flyway step must stop here (compose can leave the old API running and report success).
for ((i = 0; i < 300; i += 3)); do
  MIG="$(compose ps -a -q migrate)"; [[ -n "$MIG" ]] && [[ "$(docker inspect -f '{{.State.Status}}' "$MIG")" == exited ]] && break; sleep 3
done
MIG_EXIT="$(docker inspect -f '{{.State.ExitCode}}' "$MIG" 2>/dev/null || echo missing)"
[[ "$MIG_EXIT" == 0 ]] || { echo "Flyway migrate step failed (exit $MIG_EXIT):" >&2; compose logs --tail 40 migrate >&2; exit 1; }
wait_healthy api 420
# nginx now looks the API address up while running (resolver), so a recreated API needs no frontend restart.
wait_healthy frontend 120
echo
echo "Staging is up:"
echo "  App (frontend + API)  http://127.0.0.1:${STAGING_HTTP_PORT:-8180}"
echo "  OTP emails (Mailpit)  http://127.0.0.1:${STAGING_MAIL_UI_PORT:-8025}"
echo "  Meta mock requests    http://127.0.0.1:${STAGING_META_MOCK_PORT:-8089}/__admin/requests"
echo "  Object storage (S3)   http://127.0.0.1:${STAGING_S3_PORT:-8333}  bucket ${S3_BUCKET}"
echo "  Health                http://127.0.0.1:${STAGING_MGMT_PORT:-19090}/actuator/health"
echo "Next: scripts/seed.sh (first time), then log in as a persona (RUNBOOK-staging.md)."
