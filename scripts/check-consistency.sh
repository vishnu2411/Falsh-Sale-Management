#!/usr/bin/env bash
# Waits for open orders to finish, then compares the databases with each other. Only they can prove that nothing was
# oversold or lost. Fails if any number is not 0. load-test.sh and chaos-test.sh end with this.
set -euo pipefail
cd "$(dirname "$0")/.."

# Without an input of its own, it would read the data of a pipe around it.
sql() { docker compose exec -T postgres psql -U postgres "$1" -Atc "$2" < /dev/null; }
sales="store_id LIKE 'sale-%'"

open_orders() { sql checkout "SELECT count(*) FROM orders WHERE status NOT IN ('CONFIRMED', 'CANCELLED', 'REFUNDED')"; }
unsent() { echo $(($(sql checkout "SELECT count(*) FROM outbox WHERE published_at IS NULL") + $(sql inventory "SELECT count(*) FROM outbox WHERE published_at IS NULL"))); }
stock_differences() {
  diff <(sql inventory "SELECT store_id, product_id, available FROM stock ORDER BY 1, 2") \
    <(sql catalog "SELECT store_id, product_id, stock FROM product_view ORDER BY 1, 2") | grep -c '^[<>]' || true
}
# A cancelled order can also bring a refund message, so compare which orders have news, not how many messages.
untold() {
  diff <(sql checkout "SELECT id || ' ' || (status = 'CONFIRMED') FROM orders WHERE $sales AND status IN ('CONFIRMED', 'CANCELLED', 'REFUNDED') ORDER BY 1") \
    <(sql notifications "SELECT DISTINCT order_id || ' ' || (kind = 'confirmed') FROM notification n ORDER BY 1" |
      grep -F -f <(sql checkout "SELECT id FROM orders WHERE $sales")) | grep -c '^[<>]' || true
}

echo
echo "Waiting for open orders and events to finish"
for _ in $(seq 150); do
  [ "$(open_orders)" = 0 ] && [ "$(unsent)" = 0 ] && [ "$(stock_differences)" = 0 ] && [ "$(untold)" = 0 ] && break
  sleep 1
done

bad=0
check() {
  echo "| $1 | $2 | 0 |"
  [ "$2" = 0 ] || bad=1
}
echo
echo "| Check | Result | Must be |"
echo "| --- | --- | --- |"
check "Units oversold" "$(sql inventory "SELECT coalesce(sum(greatest(held + sold - initial, 0)), 0) FROM stock")"
check "Products whose reservations do not add up to their stock" "$(sql inventory "
  SELECT count(*) FROM stock s WHERE available + held + sold <> initial
    OR held <> (SELECT coalesce(sum(qty), 0) FROM reservation r WHERE r.store_id = s.store_id AND r.product_id = s.product_id AND status = 'HELD')")"
check "Confirmed orders without a sale, or sales without a confirmed order" "$(diff \
  <(sql checkout "SELECT id || ' ' || reservation_id FROM orders WHERE status = 'CONFIRMED' AND $sales ORDER BY 1") \
  <(sql inventory "SELECT order_id || ' ' || id FROM reservation WHERE status = 'CONFIRMED' AND $sales ORDER BY 1") | grep -c '^[<>]' || true)"
check "Payments kept without a confirmed order, or the reverse" "$(sql checkout "
  SELECT count(*) FROM orders o LEFT JOIN mock_payment p ON p.order_id = o.id
  WHERE (o.status = 'CONFIRMED') <> coalesce(p.outcome = 'succeeded' AND p.refunded_at IS NULL, false)")"
check "Orders still open" "$(open_orders)"
check "Events not sent" "$(unsent)"
check "Products whose shown stock differs from the real one" "$(stock_differences)"
check "Finished orders whose customer was not told, or told something wrong" "$(untold)"
echo
echo "Server: $(nproc) processors, $(free -g | awk '/^Mem/ {print $2}') GB, $(git rev-parse --short HEAD), $(date -u '+%Y-%m-%d %H:%M UTC')"
[ "$bad" = 0 ] || { echo "Something is wrong. See the numbers that are not 0" >&2; exit 1; }
