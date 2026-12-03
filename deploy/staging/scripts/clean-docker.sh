#!/usr/bin/env bash
# Frees Docker disk on this computer without touching staging data (runbook: RUNBOOK-staging.md, "Docker disk").
#   scripts/clean-docker.sh          stopped containers, unused networks, dangling images, build cache older than 3 days
#   scripts/clean-docker.sh --deep   also every image no container uses and all build cache (the next build is slower)
source "$(dirname "$0")/lib.sh"
if [[ "${1:-}" == "--deep" ]]; then
  docker container prune -f >/dev/null
  docker image prune -a -f >/dev/null
  docker builder prune -a -f >/dev/null
fi
prune_docker
