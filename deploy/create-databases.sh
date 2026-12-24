#!/usr/bin/env bash
# Runs once, when PostgreSQL starts with an empty volume. Each service gets a database only it can open.
set -euo pipefail

create() {
  psql -v ON_ERROR_STOP=1 -v name="$1" -v password="$2" -U postgres <<'SQL'
CREATE ROLE :"name" LOGIN PASSWORD :'password';
CREATE DATABASE :"name" OWNER :"name";
REVOKE CONNECT ON DATABASE :"name" FROM PUBLIC;
SQL
}

create catalog "$CATALOG_DB_PASSWORD"
create inventory "$INVENTORY_DB_PASSWORD"
create checkout "$CHECKOUT_DB_PASSWORD"
create notifications "$NOTIFICATIONS_DB_PASSWORD"
