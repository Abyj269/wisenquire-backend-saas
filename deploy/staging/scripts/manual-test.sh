#!/usr/bin/env bash
# Staging only: switches on everything needed to click through the whole SaaS by hand, with dummy users.
#   scripts/manual-test.sh          turn the manual-test setup ON (after up.sh + seed.sh)
#   scripts/manual-test.sh --off    turn it OFF again (back to the defaults the e2e scripts expect)
# ON:
#   - platform console: flag platform.realm ON (the legacy super-admin login stops working while it is on) and three
#     platform users (ADMIN, SUPPORT, FINANCE) with the seed password (SEED_USER_PASSWORD in .env);
#   - public sign-up: flag signup.public ON, sign-up counters cleared;
#   - t01 / t02: branding (display name, colours, login message) + branding.runtime, logo storage, WhatsApp cost display;
#   - t04 (LEGACY plan): invoicing, BYO guided setup, token health; billing profile India / Karnataka.
# Nothing is deleted; --off clears the branding and the overrides set here and turns the two platform-wide flags off.
source "$(dirname "$0")/lib.sh"
sql() { compose exec -T -e MYSQL_PWD="$DB_ROOT_PASSWORD" mysql mysql -uroot -N -B "$DB_NAME" -e "$1" | tr -d '\r'; }
MARK="manual-test"
org() { sql "SELECT organization_id FROM users WHERE email = '$1'"; }
read -r T01 < <(org org.admin@t01.staging.test); read -r T02 < <(org org.admin@t02.staging.test); read -r T04 < <(org org.admin@t04.staging.test)
[[ -n "${T01:-}" && -n "${T02:-}" && -n "${T04:-}" ]] || { echo "t01 / t02 / t04 not found: run scripts/seed.sh" >&2; exit 1; }

override() { # flag org
  sql "INSERT INTO feature_flag_overrides (flag_key, organization_id, enabled, set_by, reason) VALUES ('$1', $2, b'1', '$MARK', 'manual testing')
       ON DUPLICATE KEY UPDATE enabled = b'1', set_by = '$MARK', reason = 'manual testing'"
}

if [[ "${1:-}" == "--off" ]]; then
  echo "== Manual-test setup OFF"
  sql "UPDATE feature_flags SET enabled_default = 0 WHERE flag_key IN ('platform.realm', 'signup.public')"
  sql "DELETE FROM feature_flag_overrides WHERE set_by = '$MARK'"
  sql "UPDATE organizations SET display_name = NULL, primary_color = NULL, accent_color = NULL, login_message = NULL WHERE id IN ($T01, $T02)"
  sql "UPDATE platform_users SET is_active = b'0' WHERE email LIKE '%@platform.manual.test'"
else
  echo "== Manual-test setup ON (t01 = org $T01, t02 = org $T02, t04 = org $T04)"
  sql "UPDATE feature_flags SET enabled_default = 1 WHERE flag_key IN ('platform.realm', 'signup.public')"
  sql "DELETE FROM signup_attempts"
  for ROLE in PLATFORM_ADMIN SUPPORT FINANCE; do
    EMAIL="$(echo "$ROLE" | tr 'A-Z_' 'a-z.')@platform.manual.test"
    # Same BCrypt hash as the seeded tenant users: the password is SEED_USER_PASSWORD (no plain password in SQL).
    sql "INSERT INTO platform_users (email, password_hash, full_name, roles)
         SELECT '$EMAIL', password, 'Manual $ROLE', '$ROLE' FROM users WHERE email = 'org.admin@t01.staging.test'
         ON DUPLICATE KEY UPDATE password_hash = VALUES(password_hash), roles = '$ROLE', is_active = b'1', session_version = platform_users.session_version + 1"
  done
  sql "UPDATE organizations SET display_name = 'Alpha Motors', primary_color = '#0a7f5a', accent_color = '#f59e0b', login_message = 'Alpha Motors staff login' WHERE id = $T01"
  sql "UPDATE organizations SET display_name = 'Bravo Clinics', primary_color = '#6d28d9', accent_color = '#0ea5e9', login_message = 'Bravo Clinics staff login' WHERE id = $T02"
  for O in $T01 $T02; do override branding.runtime $O; override tenant.logo_storage $O; override wa.cost_display $O; done
  for F in billing.invoicing wa.byo_setup wa.token_health wa.cost_display tenant.logo_storage; do override $F $T04; done
  sql "INSERT INTO billing_profiles (organization_id, issuing_entity_id, legal_name, country, state_code, address, city, postal_code)
       SELECT $T04, id, 'Staging T04 Pvt Ltd', 'IN', '29', '1 MG Road', 'Bengaluru', '560001' FROM issuing_entities WHERE code = 'IN-MAIN'
       ON DUPLICATE KEY UPDATE state_code = COALESCE(billing_profiles.state_code, '29')"
fi
echo "== Restarting the API (flags are cached for 60 s)"
compose restart api >/dev/null && wait_healthy api 420
compose restart frontend >/dev/null && wait_healthy frontend 120
echo "Done. See RUNBOOK-staging.md, section 'Manual testing'."
