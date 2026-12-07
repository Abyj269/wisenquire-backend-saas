#!/usr/bin/env bash
# Local review database on XAMPP (MariaDB, root, no password): creates wisenquire_saas_database, builds the schema with the
# app's own Flyway migrations and fills it with 20 realistic fictional tenants (RealisticSeed, test scope: never in the WAR).
#   deploy/local/seed-local.sh            create the database if missing and seed it (refuses a database that has data)
#   deploy/local/seed-local.sh --reset    DROP the database and build it again (asks first; --yes skips the question)
#   deploy/local/seed-local.sh --extras   add only the extra data (customer history, automations, purposes, custom fields, AI, Ads,
#                                         email domains) to the database as it is now; review edits are kept, filled tables are skipped
# Secrets live in deploy/local/.env.local (git-ignored, created on the first run). Runbook: deploy/local/RUNBOOK-local-xampp.md
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
BACKEND="$(cd "$HERE/../.." && pwd)"
DB=wisenquire_saas_database
MYSQL="${XAMPP_MYSQL:-/c/xampp/mysql/bin/mysql.exe}"
MVN="${MVN:-/d/maven/apache-maven-3.9.16/bin/mvn}"
ENV_FILE="$HERE/.env.local"

# ---- .env.local: reuse the staging keys when they exist (the data can then move to Docker without re-encrypting)
if [[ ! -f "$ENV_FILE" ]]; then
  STG="$BACKEND/deploy/staging/.env"
  from_staging() { [[ -f "$STG" ]] && grep -E "^$1=" "$STG" | head -1 | cut -d= -f2- || true; }
  ADS=$(from_staging ADS_CREDENTIALS_ENCRYPTION_KEY); [[ -n "$ADS" ]] || ADS=$(openssl rand -base64 32)
  PWD_SEED=$(from_staging SEED_USER_PASSWORD); [[ -n "$PWD_SEED" ]] || PWD_SEED="Review-$(openssl rand -hex 6)"
  JWT=$(from_staging JWT_SECRET); [[ -n "$JWT" ]] || JWT=$(openssl rand -hex 32)
  PJWT=$(from_staging PLATFORM_JWT_SECRET); [[ -n "$PJWT" ]] || PJWT=$(openssl rand -base64 48)
  umask 077
  cat > "$ENV_FILE" <<EOF
# Local review database (deploy/local). Git-ignored: never commit. Created by seed-local.sh on $(date +%F).
# Password of every seeded account (tenant users and platform users):
SEED_USER_PASSWORD=$PWD_SEED
# Must stay the same for the life of the database (it decrypts the seeded WhatsApp credentials).
ADS_CREDENTIALS_ENCRYPTION_KEY=$ADS
JWT_SECRET=$JWT
PLATFORM_JWT_SECRET=$PJWT
EOF
  echo "Created $ENV_FILE (the login password is SEED_USER_PASSWORD in that file)."
fi
set -a; source "$ENV_FILE"; set +a

sql() { "$MYSQL" -uroot -h127.0.0.1 -P3306 -N -B -e "$1"; }
sql "SELECT 1" >/dev/null 2>&1 || { echo "XAMPP MySQL is not reachable on 127.0.0.1:3306: start MySQL in the XAMPP Control Panel." >&2; exit 1; }

if [[ "${1:-}" == "--reset" ]]; then
  if [[ "${2:-}" != "--yes" ]]; then
    read -r -p "DROP database $DB and build it again? Every change made during review is lost. Type the database name to confirm: " answer
    [[ "$answer" == "$DB" ]] || { echo "Not confirmed; nothing changed."; exit 1; }
  fi
  sql "DROP DATABASE IF EXISTS $DB"
  echo "Dropped $DB."
fi
MAIN=com.leads.tools.seed.RealisticSeed
if [[ "${1:-}" == "--extras" ]]; then
  [[ "$(sql "SELECT COUNT(*) FROM information_schema.schemata WHERE schema_name = '$DB'")" == 1 ]] || { echo "Database $DB not found: run seed-local.sh first." >&2; exit 1; }
  MAIN=com.leads.tools.seed.RealisticExtras
fi
sql "CREATE DATABASE IF NOT EXISTS $DB CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci"
# XAMPP ships a 16 MB buffer pool; 1 GB for this session of MySQL only (my.ini is not changed; a MySQL restart undoes it).
[[ "$(sql "SELECT @@innodb_buffer_pool_size")" -ge 1073741824 ]] || sql "SET GLOBAL innodb_buffer_pool_size = 1073741824"

echo "== Seeding $DB (schema by Flyway, then 20 tenants; about 5 minutes)"
cd "$BACKEND"
export SEED_TARGET=local DB_NAME=$DB DB_HOST=127.0.0.1 DB_PORT=3306 DB_USERNAME=root DB_PASSWORD=""
export MAVEN_OPTS="-Duser.timezone=Asia/Dubai -Xmx3g ${MAVEN_OPTS:-}"
"$MVN" -B -q test-compile org.codehaus.mojo:exec-maven-plugin:3.5.0:java -Dmaven.compiler.release=17 \
  -Dexec.mainClass=$MAIN -Dexec.classpathScope=test -Dexec.args="--out=deploy/local"
echo "Done. Logins: deploy/local/LOGINS.md (password: SEED_USER_PASSWORD in deploy/local/.env.local). Start the app: deploy/local/run-local.sh"
