#!/bin/sh
# Invoked through server-control in the installer's PostgreSQL container without a TTY.
set -eu
password=$(cat "$POSTGRES_PASSWORD_FILE")
test "${#password}" -eq 64
case "$password" in *[!0-9a-f]*) exit 1 ;; esac
# psql hashes the new credential on the client before sending ALTER ROLE.
printf '%s\n%s\n' "$password" "$password" |
  psql -X -w -U autplay -d autplay -v ON_ERROR_STOP=1 -c '\password autplay'
PGPASSWORD="$password" psql -X -w -h postgres -U autplay -d autplay -Atc 'SELECT 1' >/dev/null
exit 0
