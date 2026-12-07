# Runs the backend (http://localhost:8081/api/v1) against the local review database wisenquire_saas_database on XAMPP.
# PowerShell version of run-local.sh, same settings as the usual command plus the review database:
#   powershell -ExecutionPolicy Bypass -File deploy\local\run-local.ps1
# Frontend: cd ..\wse_leads_saas_frontend; npm start  -> http://localhost:4201 (proxy -> 8081).
$ErrorActionPreference = 'Stop'
$here = Split-Path -Parent $MyInvocation.MyCommand.Path
$backend = (Resolve-Path (Join-Path $here '..\..')).Path
$envFile = Join-Path $here '.env.local'
if (-not (Test-Path $envFile)) { throw "No deploy\local\.env.local: run deploy/local/seed-local.sh first." }

# Secrets (password, encryption key, JWT keys) from .env.local; never printed.
foreach ($line in Get-Content $envFile) {
    if ($line -match '^\s*([A-Za-z_][A-Za-z0-9_]*)=(.*)$') { Set-Item -Path "Env:$($Matches[1])" -Value $Matches[2] }
}

$port = if ($env:PORT) { $env:PORT } else { '8081' }
if (Get-NetTCPConnection -LocalPort $port -State Listen -ErrorAction SilentlyContinue) {
    throw "Port $port is already in use (another backend running?). Stop it first, or set `$env:PORT = '8082'."
}

$mysql = 'C:\xampp\mysql\bin\mysql.exe'
$exists = & $mysql -u root -h '127.0.0.1' -P 3306 -N -B -e "SELECT COUNT(*) FROM information_schema.schemata WHERE schema_name='wisenquire_saas_database'"
if ($LASTEXITCODE -ne 0) { throw "XAMPP MySQL is not reachable on 127.0.0.1:3306: start MySQL in the XAMPP Control Panel." }
if ("$exists".Trim() -ne '1') { throw "Database wisenquire_saas_database not found: run deploy/local/seed-local.sh." }
$pool = & $mysql -u root -h '127.0.0.1' -P 3306 -N -B -e "SELECT @@innodb_buffer_pool_size"
if ([int64]"$pool".Trim() -lt 1073741824) { & $mysql -u root -h '127.0.0.1' -P 3306 -e "SET GLOBAL innodb_buffer_pool_size = 1073741824" }

if (-not $env:JAVA_HOME) { $env:JAVA_HOME = 'C:\Program Files\Java\jdk-21.0.12' }
$env:SERVER_PORT = $port
$env:SPRING_PROFILES_ACTIVE = 'windows-dev'
$env:APP_DEV_MACHINE = 'true'
# Local sign-up testing: no captcha, the verification link is shown on screen (APP_DEV_MACHINE), and room for many test sign-ups.
if (-not $env:CAPTCHA_MODE) { $env:CAPTCHA_MODE = 'disabled' }
foreach ($n in 'SIGNUP_LIMIT_PER_IP', 'SIGNUP_LIMIT_PER_NETWORK', 'SIGNUP_LIMIT_PER_DOMAIN') { if (-not [Environment]::GetEnvironmentVariable($n)) { [Environment]::SetEnvironmentVariable($n, '100') } }
$env:DB_NAME = 'wisenquire_saas_database'
$env:JAVA_TOOL_OPTIONS = '-Duser.timezone=Asia/Dubai'
$env:SPRING_APPLICATION_JSON = @'
{
  "spring.datasource.url": "jdbc:mysql://127.0.0.1:3306/wisenquire_saas_database?useSSL=false&allowPublicKeyRetrieval=true&characterEncoding=UTF-8&useUnicode=true&cachePrepStmts=true&prepStmtCacheSize=250&prepStmtCacheSqlLimit=2048",
  "spring.datasource.hikari.data-source-properties.connectionTimeZone": "+04:00",
  "spring.datasource.hikari.data-source-properties.forceConnectionTimeZoneToSession": "true",
  "spring.mail.host": "127.0.0.1", "spring.mail.port": 1025, "spring.mail.username": "", "spring.mail.password": "",
  "app.mail.from-address": "no-reply@wisenquire.local",
  "spring.mail.properties.mail.smtp.auth": "false", "spring.mail.properties.mail.smtp.starttls.enable": "false"
}
'@
Write-Host "== Backend on http://localhost:$port with wisenquire_saas_database (Ctrl+C stops it)"
Set-Location $backend
& 'D:\maven\apache-maven-3.9.16\bin\mvn.cmd' spring-boot:run
