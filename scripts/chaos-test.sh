#!/usr/bin/env bash
# Kills one part of the system after another in the middle of a sale, then checks that nothing was lost, sold twice or
# told twice. Resets the products of the stores called "sale-...". Buyers see errors while something is down, so do
# not run it while somebody else is using the site.
#
#   scripts/chaos-test.sh                       every part, about 4 minutes
#   scripts/chaos-test.sh notifications kafka   only these
#
#   DOWN_SECONDS=20 RATE=300 BUYERS=20 change how long each part stays dead, and the load
set -euo pipefail
cd "$(dirname "$0")/.."

victims=("$@")
[ $# -gt 0 ] || victims=(notifications catalog inventory checkout kafka redis postgres)
down=${DOWN_SECONDS:-8}

sql() { docker compose exec -T postgres psql -U postgres "$1" -Atc "$2" < /dev/null; }
orders() { sql checkout "SELECT count(*) FROM orders"; }
# Finished orders whose customer has not been told yet. The message is the last step, so this shows the whole chain.
behind() {
  local told
  # Counted first. The other way round, orders finishing in between would make this negative.
  told=$(sql notifications "SELECT count(DISTINCT order_id) FROM notification")
  echo $(($(sql checkout "SELECT count(*) FROM orders WHERE status IN ('CONFIRMED', 'CANCELLED', 'REFUNDED')") - told))
}
healthy() { [ "$(docker inspect "$(docker compose ps -aq "$1")" --format '{{.State.Health.Status}}')" = healthy ]; }

site=$(grep '^SITE_ADDRESS=' .env | cut -d= -f2-)
site=${site%%,*}
edge=$(docker compose ps -q edge)
network=$(docker inspect "$edge" --format '{{range $name, $_ := .NetworkSettings.Networks}}{{$name}}{{end}}')
address=$(docker inspect "$edge" --format '{{range .NetworkSettings.Networks}}{{.IPAddress}}{{end}}')
if [[ $site == :* ]]; then base="http://edge$site"; site=edge; else base="https://$site"; fi

buyers=
# Never leave the system broken, also when this is interrupted.
trap '[ -z "$buyers" ] || docker rm -f "$buyers" > /dev/null 2>&1; docker compose start "${victims[@]}" > /dev/null 2>&1' EXIT

before=$(orders)
buyers=$(docker run -d --network "$network" --add-host "$site:$address" -v "$PWD/load:/load:ro" -e BASE_URL="$base" \
  -e RATE="${RATE:-300}" -e BUYERS="${BUYERS:-20}" -e SECONDS=1800 -e STORES=200 -e UNITS=50 \
  grafana/k6:2.4.0 run --quiet --log-output=none /load/sale.js)
echo "Waiting for the first buyers"
until [ "$(orders)" -gt $((before + 50)) ]; do
  docker inspect "$buyers" --format '{{.State.Running}}' | grep -q true || { docker logs "$buyers" >&2; exit 1; }
  sleep 1
done

echo
echo "| Killed | Dead for | Healthy again after | New orders meanwhile | Customers waiting for news then | All told after |"
echo "| --- | --- | --- | --- | --- | --- |"
for victim in "${victims[@]}"; do
  old=$(orders)
  killed=$SECONDS
  docker compose kill -s SIGKILL "$victim" > /dev/null 2>&1
  sleep "$down"
  docker compose start "$victim" > /dev/null 2>&1
  started=$SECONDS
  until healthy "$victim"; do
    [ $((SECONDS - started)) -lt 120 ] || { echo "$victim does not come back" >&2; exit 1; }
    sleep 0.5
  done
  ready=$SECONDS
  new=$(($(orders) - old))
  waiting=$(behind)
  # Buyers keep coming, so a few orders are always on their way.
  until [ "$(behind)" -le 5 ]; do
    [ $((SECONDS - ready)) -lt 120 ] || break
    sleep 0.5
  done
  echo "| $victim | $((started - killed)) s | $((ready - started)) s | $new | $waiting | $([ "$(behind)" -le 20 ] && echo "$((SECONDS - ready)) s" || echo "not within 120 s") |"
  sleep 3
done

# k6 ends the sale and prints its report when asked to stop.
docker kill -s INT "$buyers" > /dev/null
docker wait "$buyers" > /dev/null
echo
echo "What buyers saw. \"Failed\" is what they got while something was down:"
docker logs "$buyers" 2> /dev/null | grep -v '^Target\|^Sent\|^Hot\|reserve hot'

scripts/check-consistency.sh
