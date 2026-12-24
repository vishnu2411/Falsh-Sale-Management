#!/usr/bin/env bash
# Plays the 8 PM sale against the running system and prints a report. Then it compares the databases with each other,
# because only they can prove that nothing was oversold. Resets the products of the stores called "sale-...".
#
#   RATE=3000 BUYERS=50 SECONDS_AT_PEAK=60 scripts/load-test.sh
#
# The load comes from this same server, so it takes processor time away from the system it measures.
set -euo pipefail
cd "$(dirname "$0")/.."

sql() { docker compose exec -T postgres psql -U postgres "$1" -Atc "$2"; }

# From inside Docker's network straight to the edge, with the site's real name so that its certificate is valid.
site=$(grep '^SITE_ADDRESS=' .env | cut -d= -f2-)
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

echo
echo "Waiting for open orders to finish"
for _ in $(seq 100); do
  open=$(sql checkout "SELECT count(*) FROM orders WHERE status NOT IN ('CONFIRMED', 'CANCELLED', 'REFUNDED')")
  [ "$open" = 0 ] && break
  sleep 1
done

sales="store_id LIKE 'sale-%'"
echo
echo "| Check | Result | Must be |"
echo "| --- | --- | --- |"
echo "| Units oversold | $(sql inventory "SELECT coalesce(sum(greatest(held + sold - initial, 0)), 0) FROM stock") | 0 |"
echo "| Products whose reservations do not add up to their stock | $(sql inventory "
  SELECT count(*) FROM stock s WHERE available + held + sold <> initial
    OR held <> (SELECT coalesce(sum(qty), 0) FROM reservation r WHERE r.store_id = s.store_id AND r.product_id = s.product_id AND status = 'HELD')") | 0 |"
echo "| Confirmed orders without a sale, or sales without a confirmed order | $(diff \
  <(sql checkout "SELECT id || ' ' || reservation_id FROM orders WHERE status = 'CONFIRMED' AND $sales ORDER BY 1") \
  <(sql inventory "SELECT order_id || ' ' || id FROM reservation WHERE status = 'CONFIRMED' AND $sales ORDER BY 1") | grep -c '^[<>]' || true) | 0 |"
echo "| Payments kept without a confirmed order, or the reverse | $(sql checkout "
  SELECT count(*) FROM orders o LEFT JOIN mock_payment p ON p.order_id = o.id
  WHERE (o.status = 'CONFIRMED') <> coalesce(p.outcome = 'succeeded' AND p.refunded_at IS NULL, false)") | 0 |"
echo "| Orders still open | $open | 0 |"
echo "| Products whose shown stock differs from the real one | $(diff \
  <(sql inventory "SELECT store_id, product_id, available FROM stock ORDER BY 1, 2") \
  <(sql catalog "SELECT store_id, product_id, stock FROM product_view ORDER BY 1, 2") | grep -c '^[<>]' || true) | 0 |"
echo
echo "Server: $(nproc) processors, $(free -g | awk '/^Mem/ {print $2}') GB, $(git rev-parse --short HEAD), $(date -u '+%Y-%m-%d %H:%M UTC')"
