#!/usr/bin/env bash
# Writes .env with random secrets. Values already set in the environment are used instead.
# Never overwrites a .env: the database keeps the passwords it was created with.
set -euo pipefail
cd "$(dirname "$0")/.."

if [ -e .env ]; then
  echo ".env already exists, leaving it alone"
  exit 0
fi

secret() { od -An -N32 -tx1 /dev/urandom | tr -d ' \n'; }

umask 077
cat > .env <<EOF
SITE_ADDRESS=${SITE_ADDRESS:-:80}
AUTH_TOKEN_SECRET=${AUTH_TOKEN_SECRET:-$(secret)}
PAYMENT_WEBHOOK_SECRET=${PAYMENT_WEBHOOK_SECRET:-$(secret)}
EVAL_SETUP_ENABLED=${EVAL_SETUP_ENABLED:-true}
POSTGRES_PASSWORD=$(secret)
CATALOG_DB_PASSWORD=$(secret)
INVENTORY_DB_PASSWORD=$(secret)
CHECKOUT_DB_PASSWORD=$(secret)
NOTIFICATIONS_DB_PASSWORD=$(secret)
EOF
echo "Wrote .env"
