#!/usr/bin/env bash
# Writes .env with random secrets, and adds settings that are missing from an older one. Values already set in the
# environment are used instead of random ones. Never changes a value that is there: the database keeps the passwords
# it was created with.
set -euo pipefail
cd "$(dirname "$0")/.."

secret() { od -An -N32 -tx1 /dev/urandom | tr -d ' \n'; }

add() {
  if ! grep -q "^$1=" .env; then
    echo "$1=$2" >> .env
    echo "Added $1 to .env"
  fi
}

umask 077
touch .env
# A file edited by hand may lack its last line break.
[ -z "$(tail -c 1 .env)" ] || echo >> .env

add SITE_ADDRESS "${SITE_ADDRESS:-:80}"
add AUTH_TOKEN_SECRET "${AUTH_TOKEN_SECRET:-$(secret)}"
add PAYMENT_WEBHOOK_SECRET "${PAYMENT_WEBHOOK_SECRET:-$(secret)}"
add EVAL_SETUP_ENABLED "${EVAL_SETUP_ENABLED:-true}"
add POSTGRES_PASSWORD "$(secret)"
add CATALOG_DB_PASSWORD "$(secret)"
add INVENTORY_DB_PASSWORD "$(secret)"
add CHECKOUT_DB_PASSWORD "$(secret)"
add NOTIFICATIONS_DB_PASSWORD "$(secret)"
add GRAFANA_PASSWORD "${GRAFANA_PASSWORD:-$(secret)}"
add OPS_TOKEN "${OPS_TOKEN:-$(secret)}"
