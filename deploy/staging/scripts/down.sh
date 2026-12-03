#!/usr/bin/env bash
# Stop staging. Data stays in the volumes unless --wipe (deletes the DB, object storage and media cache).
#   scripts/down.sh            stop
#   scripts/down.sh --wipe     stop and delete all staging data
# Both also free Docker disk that is safe to free (prune_docker in lib.sh: never a volume that is still used).
source "$(dirname "$0")/lib.sh"
if [[ "${1:-}" == "--wipe" ]]; then compose down -v --remove-orphans; else compose down --remove-orphans; fi
prune_docker
