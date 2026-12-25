#!/usr/bin/env bash
# Installs or updates the system on an Ubuntu server. Run it as root. Safe to run again.
#
#   PAYMENT_WEBHOOK_SECRET  required the first time
#   SITE_ADDRESS            optional. Defaults to a free sslip.io name for this server's public address
#   BRANCH                  optional. Defaults to main
set -euo pipefail

REPO=https://github.com/vishnu2411/Falsh-Sale-Management.git
DIR=/opt/flash-sale
BRANCH=${BRANCH:-main}

[ "$(id -u)" = 0 ] || { echo "Run this with sudo" >&2; exit 1; }

if ! docker compose version > /dev/null 2>&1 || ! docker buildx version > /dev/null 2>&1; then
  apt-get update -q
  DEBIAN_FRONTEND=noninteractive apt-get install -y -q docker.io docker-compose-v2 docker-buildx git
fi

[ -d "$DIR/.git" ] || git clone -q "$REPO" "$DIR"
cd "$DIR"
git fetch -q origin "$BRANCH"
git checkout -q --detach FETCH_HEAD

if [ ! -e .env ]; then
  : "${PAYMENT_WEBHOOK_SECRET:?Set PAYMENT_WEBHOOK_SECRET for the first deployment}"
  if [ -z "${SITE_ADDRESS:-}" ]; then
    # Google Cloud's metadata service knows the public address. The server itself sees only the private one.
    ip=$(curl -fsS -H 'Metadata-Flavor: Google' \
      http://metadata.google.internal/computeMetadata/v1/instance/network-interfaces/0/access-configs/0/external-ip)
    SITE_ADDRESS="${ip//./-}.sslip.io"
  fi
  export PAYMENT_WEBHOOK_SECRET SITE_ADDRESS
fi
# Also adds settings that are new in this version.
scripts/make-env.sh

docker compose up -d --build --wait --wait-timeout 300 --remove-orphans
# Compose does not notice a changed settings file, so these would keep running with the old one.
docker compose up -d --wait --no-deps --force-recreate edge prometheus loki alloy grafana
docker compose ps
echo
echo "Running $(git rev-parse --short HEAD) at $(grep '^SITE_ADDRESS=' .env | cut -d= -f2-)"
echo "The dashboard is at /grafana. User: admin. To see its password: sudo grep GRAFANA_PASSWORD $DIR/.env"
echo "AI apps connect to /mcp. To see the token: sudo grep OPS_TOKEN $DIR/.env"
