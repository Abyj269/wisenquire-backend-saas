#!/usr/bin/env bash
# Runs the backend on this PC (http://localhost:8081/api/v1) against the local review database wisenquire_saas_database
# on XAMPP. Frontend: in wse_leads_saas_frontend run "npm start" -> http://localhost:4201 (its proxy points to 8081).
# Same storage clock as the servers (Asia/Dubai, +04:00); login codes are shown on screen (developer machine only);
# mail goes to 127.0.0.1:1025 (start Mailpit there to read it, otherwise it just waits in the outbox), never to Gmail.
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
BACKEND="$(cd "$HERE/../.." && pwd)"
DB=wisenquire_saas_database
MYSQL="${XAMPP_MYSQL:-/c/xampp/mysql/bin/mysql.exe}"
MVN="${MVN:-/d/maven/apache-maven-3.9.16/bin/mvn}"
[[ -f "$HERE/.env.local" ]] || { echo "No deploy/local/.env.local: run deploy/local/seed-local.sh first." >&2; exit 1; }
set -a; source "$HERE/.env.local"; set +a

sql() { "$MYSQL" -uroot -h127.0.0.1 -P3306 -N -B -e "$1"; }
sql "SELECT 1" >/dev/null 2>&1 || { echo "XAMPP MySQL is not reachable on 127.0.0.1:3306: start MySQL in the XAMPP Control Panel." >&2; exit 1; }
[[ "$(sql "SELECT COUNT(*) FROM information_schema.schemata WHERE schema_name = '$DB'")" == 1 ]] || { echo "Database $DB not found: run seed-local.sh." >&2; exit 1; }
[[ "$(sql "SELECT @@innodb_buffer_pool_size")" -ge 1073741824 ]] || sql "SET GLOBAL innodb_buffer_pool_size = 1073741824"

PORT="${PORT:-8081}"
if (exec 3<>"/dev/tcp/127.0.0.1/$PORT") 2>/dev/null; then
  echo "Port $PORT is already in use (another backend is running?). Stop it, or run on another port: PORT=8082 bash deploy/local/run-local.sh" >&2
  echo "(the frontend 'npm start' proxy expects 8081)" >&2; exit 1
fi
export SERVER_PORT=$PORT
export SPRING_PROFILES_ACTIVE=windows-dev APP_DEV_MACHINE=true DB_NAME=$DB
# Local sign-up testing: no captcha, the verification link is shown on screen (APP_DEV_MACHINE), and room for many test sign-ups.
export CAPTCHA_MODE="${CAPTCHA_MODE:-disabled}" SIGNUP_LIMIT_PER_IP="${SIGNUP_LIMIT_PER_IP:-100}" SIGNUP_LIMIT_PER_NETWORK="${SIGNUP_LIMIT_PER_NETWORK:-100}" SIGNUP_LIMIT_PER_DOMAIN="${SIGNUP_LIMIT_PER_DOMAIN:-100}"
export JAVA_TOOL_OPTIONS="-Duser.timezone=Asia/Dubai"
export SPRING_APPLICATION_JSON='{
  "spring.datasource.url": "jdbc:mysql://127.0.0.1:3306/wisenquire_saas_database?useSSL=false&allowPublicKeyRetrieval=true&characterEncoding=UTF-8&useUnicode=true&cachePrepStmts=true&prepStmtCacheSize=250&prepStmtCacheSqlLimit=2048",
  "spring.datasource.hikari.data-source-properties.connectionTimeZone": "+04:00",
  "spring.datasource.hikari.data-source-properties.forceConnectionTimeZoneToSession": "true",
  "spring.mail.host": "127.0.0.1", "spring.mail.port": 1025, "spring.mail.username": "", "spring.mail.password": "",
  "app.mail.from-address": "no-reply@wisenquire.local",
  "spring.mail.properties.mail.smtp.auth": "false", "spring.mail.properties.mail.smtp.starttls.enable": "false"
}'
echo "== Backend on http://localhost:$PORT with $DB (Ctrl+C stops it). Frontend: cd wse_leads_saas_frontend && npm start -> http://localhost:4201"
cd "$BACKEND"
exec "$MVN" -B -q spring-boot:run -Dmaven.compiler.release=17
