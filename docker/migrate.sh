#!/bin/sh
# Flyway pre-deploy step (com.leads.tools.MigrateMain): applies pending migrations and exits 0, or exits non-zero.
# Uses only the DB_* variables (or DB_URL). Run once per release, before the app containers start:
#   docker run --rm --env-file prod.env --entrypoint migrate <backend-image>
set -eu
exec java -cp /app -Dloader.main=com.leads.tools.MigrateMain org.springframework.boot.loader.launch.PropertiesLauncher "$@"
