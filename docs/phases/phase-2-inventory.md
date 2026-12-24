# Phase 2: inventory

**Finished:** 24 December 2026, deployed the same day. **Requirements covered:** M2.

Buyers can now reserve stock. A reservation holds the units for 2 minutes, then puts them back on sale if nobody pays. 1,000 simultaneous buyers of 100 units get exactly 100 reservations.

## What was done

- **Reserve:** `POST /api/cart/reserve` returns 201 with a `reservation_id`, 409 when sold out, 404 for an unknown product and 429 when too many requests are waiting.
- **Confirm and release:** written and tested in [Reservations](../../inventory-service/src/main/java/com/flashsale/inventory/Reservations.java), but nothing calls them until checkout exists in Phase 4.
- **Expiry:** [ReservationExpiry](../../inventory-service/src/main/java/com/flashsale/inventory/ReservationExpiry.java) looks for overdue reservations every second.
- **Grouping:** [ReservationQueue](../../inventory-service/src/main/java/com/flashsale/inventory/ReservationQueue.java) saves simultaneous reservations of one product in one transaction.
- **Events:** every change writes its event to the outbox in the same transaction. Nothing sends them yet.
- **Setup:** seeding a product again cancels its open reservations.
- **Load test:** [hot-product.js](../../load/hot-product.js) sends many buyers to one product.
- **Connection limits:** the edge and the services now cope with a sudden rush of connections.

## Why it was done this way

**One statement takes the stock.** [StockTable](../../inventory-service/src/main/java/com/flashsale/inventory/StockTable.java) runs `UPDATE stock SET available = available - n ... WHERE available >= n`. PostgreSQL locks the row, so a second buyer waits and then checks the new count. Reading first and writing later would let two buyers take the same last unit.

**A reservation ends once.** It leaves `HELD` as `CONFIRMED`, `RELEASED` or `EXPIRED`, and each change checks that it is still `HELD`. If payment and expiry arrive together, one wins and the other changes nothing.

**Locks are always taken in the same order.** Stock row first, then reservation. Two transactions locking in opposite orders would block each other forever.

**Grouping removes the queue for one row.** Every buyer of a popular product needs the same database row, and each transaction keeps it locked while the disk confirms the write. Saving up to 200 buyers together pays that cost once. If the whole group does not fit, buyers are tried one by one in order of arrival. Grouping only adds speed: PostgreSQL still decides every sale.

**The database's clock decides expiry,** so clocks that differ between servers cannot matter.

## Trade-offs

| We chose | Instead of | What we gain | What we give up | Change it when |
| --- | --- | --- | --- | --- |
| Grouping reservations of one product | One transaction per buyer | About 7 times more reservations per second on one product | More code to explain, and one database error fails the whole group | `RESERVATION_MAX_BATCH=1` turns it off |
| A conditional update in PostgreSQL | A Redis counter or a distributed lock | Stock, reservation and event are saved together or not at all | The top speed a memory store could reach | One PostgreSQL server is too slow. Then split by store |
| Checking for expiry every second | A timer per reservation | Survives restarts, and needs no extra system | Units return up to about a second late | Buyers notice the delay |
| Holding stock for 2 minutes | 5 or 10 minutes | Abandoned units return while the sale is still on | Slow payers can lose their units | Real payments take longer |
| One stock event per group | One per buyer | Far fewer events in a spike | Event versions can skip numbers. Each event has full counts, so nothing is lost | Not planned |
| 429 when 10,000 requests are waiting | Letting them all wait | Memory stays bounded | A blunt limit that ignores who is asking | Phase 5 adds limits per user |
| 2 GB of memory for inventory | 1 GB or less | Java uses its parallel garbage collector | Memory on the one server | Not planned |

## Problems and races found

- **Requests failed with 502 under load.** In one run with 1,000 buyers, 957 of 6,862 requests failed. Tomcat queues only 100 new connections by default, and Linux had counted 2,392 dropped ones. The edge made it worse: it keeps only 32 idle connections per service, so it kept opening new ones. Both limits are now higher, and later runs had no failures and no drops. The load test covers this, not a unit test.
- **A new Caddyfile would not have reached the server.** Compose does not notice when that file changes. `deploy.sh` now restarts the edge every time.
- **Payment against expiry.** A test confirms, releases and expires the same reservations at the same moment, many times over. Each has one winner and the counts always add up.
- **Several copies of the service.** Each copy groups its own requests, so a test runs several against one database. They never oversell.
- **Sold-out requests ran an extra query each,** to tell "sold out" from "no such product". That check now runs once per group.

## How to check it

```bash
mvn verify                                   # all tests
docker compose up -d --build --wait
python3 scripts/smoke.py http://localhost    # calls every endpoint
docker run --rm --network host -v "$PWD/load:/load" grafana/k6 run /load/hot-product.js -e STOCK=1000 -e BUYERS=2000
```

The load test fails if more units are reserved than exist, or if any answer is not 201, 409 or 429.

## Results

Measured on 24 December 2026 on a 4-core, 15 GB cloud development machine. The load generator ran on the same machine and took part of its CPU. **These are not figures for the deployed server.** Phase 6 measures that.

- All 36 tests passed, 27 of them for inventory. The API file is valid and all 17 smoke checks passed.
- With a 5-second hold, all 1,000 unpaid reservations expired, each at most 1.04 seconds late, and all 1,000 units were on sale again.

500 buyers reserving one product that does not sell out, 12 seconds per run:

| Setting | Run | Reservations per second | Median | p95 | Failures |
| --- | --- | --- | --- | --- | --- |
| Grouped | 1 | 4,024 | 105 ms | 233 ms | 0 |
| Grouped | 2 | 4,194 | 100 ms | 214 ms | 0 |
| One by one | 1 | 541 | 845 ms | 1,120 ms | 0 |
| One by one | 2 | 618 | 773 ms | 882 ms | 0 |

Selling out:

| Test | Requests per second | Reserved | Told sold out | p95 | Failures |
| --- | --- | --- | --- | --- | --- |
| 1,000 units, 2,000 buyers | 1,764 | 1,000 | 21,151 | 2,060 ms | 0 |
| 0 units, 1,000 buyers | 2,317 | 0 | 28,595 | 928 ms | 0 |

After every run where we checked the database, `available + held + sold` equalled the initial stock.

## Known limits

- **Slow answers with thousands of buyers at once.** With 2,000 buyers, p95 was about 2 seconds on this machine. Phase 5 should answer "sold out" from Redis before the request reaches the database.
- **Speeds vary between runs.** Each figure is one short run on a shared machine. Trust the gap between grouped and one by one more than the exact numbers.
- **Each buyer here had one request at a time.** The 429 limit of 10,000 waiting requests is covered by a unit test, not by a load test.
- **No limit per user.** One user can reserve many times until Phase 5.
- **Reserving twice holds twice.** The brief gives reserve no idempotency key. If a reply is lost and the buyer retries, the first hold expires after 2 minutes.
- **The outbox only grows** until Phase 3 sends and clears it.

## Walkthrough notes

**What was the hardest race?** Payment arriving as the reservation expires. Both lock the stock row first, then try to move the reservation out of `HELD`. Only one can, and the other sees that it lost.

**How strong is the consistency?** Stock is strongly consistent, because one PostgreSQL row decides it. The catalog will lag slightly, because it follows events.

**Why not Redis for stock?** It cannot save the stock, the reservation and the event in one transaction, and a crash can lose its latest writes.

**What if the service crashes mid-group?** The transaction rolls back, so nobody in that group has a reservation. If it had already committed, the holds expire by themselves.

**What breaks first at 10 times the load?** For one product, its database row. Across many products, the single PostgreSQL server. Splitting inventory by store comes next, because no reservation spans two stores.

## What the next phase needs to know

- Unsent events are in inventory's `outbox` table: `StockChanged`, `ReservationConfirmed` and `ReservationReleased`.
- `StockChanged` versions always rise but can skip numbers. Apply an event if its version is higher than the stored one, and never wait for a missing one.
- For Phase 4: a reservation past its expiry can still be confirmed until the sweep reaches it. After that, confirm returns `REJECTED`, and checkout must refund or take stock again.
