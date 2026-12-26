#!/usr/bin/env bash
# Plays the 8 PM sale against the running system and prints a report. Then it compares the databases with each other,
# because only they can prove that nothing was oversold. Resets the products of the stores called "sale-...".
#
#   RATE=3000 BUYERS=50 SECONDS_AT_PEAK=60 scripts/load-test.sh
#
# The load comes from this same server, so it takes processor time away from the system it measures.
set -euo pipefail
cd "$(dirname "$0")/.."

# From inside Docker's network straight to the edge, with the site's real name so that its certificate is valid.
site=$(grep '^SITE_ADDRESS=' .env | cut -d= -f2-)
site=${site%%,*}
edge=$(docker compose ps -q edge)
network=$(docker inspect "$edge" --format '{{range $name, $_ := .NetworkSettings.Networks}}{{$name}}{{end}}')
address=$(docker inspect "$edge" --format '{{range .NetworkSettings.Networks}}{{.IPAddress}}{{end}}')
if [[ $site == :* ]]; then base="http://edge$site"; site=edge; else base="https://$site"; fi

sale() {
  docker run --rm --network "$network" --add-host "$site:$address" -v "$PWD/load:/load:ro" -e BASE_URL="$base" "$@" \
    grafana/k6:2.4.0 run --quiet --log-output=stderr /load/sale.js
}

# Java is slow until it has compiled the busy parts of the code, and nobody opens a sale on a cold system.
echo "Warming up"
sale -e RATE=1000 -e BUYERS=20 -e SECONDS=20 -e STORES=50 > /dev/null 2>&1 || true

echo "Setting up the units, then the sale. This takes a few minutes."
code=0
sale -e RATE="${RATE:-3000}" -e BUYERS="${BUYERS:-50}" -e SECONDS="${SECONDS_AT_PEAK:-60}" \
  -e STORES="${STORES:-500}" -e PRODUCTS="${PRODUCTS:-20}" -e UNITS="${UNITS:-5}" || code=$?
# 99 means a limit in the script was broken. The checks below still make sense then, but not if there was no sale.
if [ "$code" != 0 ] && [ "$code" != 99 ]; then echo "The load test did not run" >&2; exit 1; fi
[ "$code" = 0 ] || echo "**More units of the hot product were reserved than exist.**"

scripts/check-consistency.sh
