# Phase 5: spike protection

**Finished:** 24 December 2026, deployed the same day. **Requirements covered:** M5.

The system now protects itself when far more people arrive than it can serve. It refuses extra work quickly and says when to come back, and the product list stays up when other parts are slow or down.

## What was done

A reservation passes these checks in order. Each one is cheaper than the next.

1. **Limit per user:** [UserRateLimit](../../common/src/main/java/com/flashsale/common/UserRateLimit.java). 100 requests at once, then 20 a second. It also covers checkout.
2. **Sold-out memory:** [SoldOut](../../inventory-service/src/main/java/com/flashsale/inventory/SoldOut.java). Once nothing is left, the answer comes from memory.
3. **Waiting room:** [WaitingRoom](../../inventory-service/src/main/java/com/flashsale/inventory/WaitingRoom.java). Opens when 2,000 requests for one product are waiting, and lets in 1,000 people a second.
4. **Queue limit:** the reservation queue from Phase 2 refuses work beyond 10,000 waiting requests.

Elsewhere:

- **Checkout:** [CheckoutLimit](../../checkout-service/src/main/java/com/flashsale/checkout/CheckoutLimit.java) works on 32 checkouts at a time. The rest wait up to 5 seconds, then get 429.
- **Product list:** [ProductCache](../../catalog-service/src/main/java/com/flashsale/catalog/ProductCache.java) keeps each store's list in Redis. The `X-Cache` header says `hit`, `miss` or `stale`.
- **Redis outages:** [RedisGuard](../../common/src/main/java/com/flashsale/common/RedisGuard.java) carries on without Redis when it fails.

Every 429 has `Retry-After`, and its `error` field says which limit was hit.

## Why it was done this way

**Nothing here can sell.** These checks can only refuse. PostgreSQL still decides every sale, so a wrong or missing value in Redis cannot oversell.

**Limits count users, not addresses.** Many shoppers can share one address, and so may the evaluators' tests. The limits are far above what a person does, so they stop scripts and not shoppers.

**The sold-out memory forgets quickly.** When units come back, it is cleared as soon as that is saved. It also ends by itself after one second, because another copy of the service would not hear about the return.

**The waiting room keeps places.** Everyone gets a ticket number, and the number being served rises steadily. Asking again early neither loses the place nor takes a second one. The answer shows the caller's `position`.

**Once someone holds stock, no waiting room stands in their way.** It is only in front of reserving. Checkout limits wait seconds, while a reservation lasts 2 minutes.

**Payment results are never limited.** Refusing one would delay an order that is already paid.

**An old product list cannot come back.** Deleting a cached list when stock changes is not enough, because a slow reader could save the old one again just after. Each store has a change number instead. A list is saved with the number that was current before the database was read, and is ignored once the number has moved on.

## Trade-offs

| We chose | Instead of | What we gain | What we give up | Change it when |
| --- | --- | --- | --- | --- |
| Working without Redis when it fails | Refusing requests | A Redis failure does not stop the sale | Per-user limits and the waiting room are off meanwhile. The queue limits still hold | Abuse becomes a bigger risk than an outage |
| Sold-out memory inside the service | Sharing it in Redis | No network call, and it works without Redis | With several copies, returned units may show as sold out for up to a second in the others | Not planned |
| A waiting room that opens by itself | A list of flash products | Nothing to set up, and quiet products pay nothing | It reacts after the crowd arrives | Marketing knows the products in advance |
| Clients ask again | Keeping connections open | Waiting people cost almost nothing | A place is reached up to a moment late | A live queue display is wanted |
| Change numbers per store | A short lifetime only | Stock changes show at once | A busy store's list is read again after each batch of changes | Not planned |
| Showing an old list when the database is down | An error | Shoppers can still browse | The stock shown may be up to 10 minutes old. Reserving still checks the real stock | Not planned |

## Problems and races found

- **The front door ran out of memory.** With 4,000 buyers, Caddy went over its 256 MB limit and was killed five times, which took the whole site down each time. It now has 1 GB and used about 420 MB in the same test.
- **A programming mistake looked like a Redis outage.** The guard caught every error, so a wrong type conversion was logged as "Redis is not available" and cached lists were never refreshed. A test found it. The guard now catches only errors from Redis itself.
- **Returned units could stay hidden.** One request sees zero, units come back and clear the memory, and then the first request marks the product as sold out again. A counter of returns now stops this, and a test covers it.
- **The waiting room opened and closed about once a second or two.** It now closes only when the crowd is half the size that opened it.

## How to check it

```bash
mvn verify
docker compose up -d --build --wait
python3 scripts/smoke.py http://localhost            # includes the cache and the per-user limit

docker compose pause inventory
curl -i http://localhost/api/stores/smoke-test/products    # still answers
docker compose unpause inventory
```

To see the waiting room with little traffic, set `WAITING_ROOM_OPENS_AT=50` in `.env` and run `load/hot-product.js`.

## Results

Measured on 24 December 2026 on a 4-core, 15 GB cloud development machine, not on the deployed server. All 71 tests and all 27 smoke checks passed. The load generator ran on the same machine and used about one core.

**One product, everyone at once.** No run oversold, and stock always added up.

| Run | Requests a second | Median | p95 | Reserved |
| --- | --- | --- | --- | --- |
| 500 buyers, 1,000 units (three runs) | 2,158 to 4,657 | 93 to 181 ms | 206 to 545 ms | 1,000 each time |
| 2,000 buyers, 1,000 units (two runs) | 2,836 and 3,541 | 461 and 284 ms | 1.5 and 2.2 s | 1,000 each time |
| 500 buyers, 20,000 units, Redis killed for 5 s | 4,196 | 98 ms | 250 ms | 20,000 |
| 4,000 buyers, 100,000 units, waiting room open | 2,136 | 374 ms | 2.6 s | 44,257 |

In the last run, 7,458 requests were sent to the waiting room. No request failed in any of these runs. The spread between repeated runs is large because all services and the load generator share four cores. In the 500-buyer runs PostgreSQL used at most 5% of one core once the stock was gone, so the time goes into handling requests, not into stock.

**Product list, 200 readers.**

| Run | Requests a second | Median | p95 | Failed |
| --- | --- | --- | --- | --- |
| Everything running | 1,473 | 115 ms | 313 ms | 0 |
| Inventory paused | 3,018 | 56 ms | 136 ms | 0 |

The first run came straight after a heavy load, while the machine was still catching up, so do not read the difference as a gain.

**Whole purchases, 800 buyers.** Every checkout was sent twice at the same moment.

| Checkouts at once | Confirmed a second | Median time to finish an order |
| --- | --- | --- |
| 32 (two runs) | 87 and 72 | 7.5 and 8.5 s |
| No limit (one run) | 64 | 10.4 s |

With the limit, orders finish sooner because payment results get their turn. This is a small sample.

With 200 buyers and Redis killed during the sale, 1,835 orders were confirmed, 1,835 units sold and 1,835 payments kept, with 0 mismatches.

On the deployed server, all 27 smoke checks passed on 24 December 2026, including the cache and the per-user limit. The load runs above have not been repeated there yet.

## Known limits

- **A freshly started service is slow.** In the first seconds after a restart, 4,000 buyers waited 10 seconds (p95). Warm the system up before a sale.
- **2,000 buyers still see a p95 of 1.5 to 2.2 seconds** on this machine. Phase 6 measures the real server.
- **When the catalog database is down, each stale answer takes about 3 seconds,** the time spent waiting for a connection.
- **If Redis is down when stock changes,** a cached list may be up to 10 seconds old once Redis returns.
- **The limits were chosen on this machine.** They are settings in `.env.example`, to be tuned in Phase 6.
- **One user can still reserve many units.** The brief sets no limit per person.
- **Requests without a valid token are not limited.** They are refused before any work is done.

## Walkthrough notes

**What happens at 8 PM?** Stock sells through the grouped queue. If too many wait, the waiting room opens. Once the product is gone, most answers come from memory and never reach PostgreSQL.

**What if Redis dies?** The sale carries on. We lose the per-user limits and the waiting room, and the product list comes from PostgreSQL.

**Why not count stock in Redis?** It would be faster, but Redis can lose recent writes when it fails, and a lost sale record is an oversell. We use it only to refuse work.

**How is the cache kept correct?** A change number per store, raised after each saved change. A list saved under an older number is never treated as fresh.

**Why 429 and not 503?** 429 means we chose to refuse, and the request was not started. 503 means something we need is broken.

## What the next phase needs to know

- Metrics worth showing: 429s by reason, waiting-room size, checkouts waiting, cache hits and Redis failures.
- One test user sending more than 20 requests a second gets 429. A load test should spread requests over many users, or set `RATE_LIMIT_BURST=0`.
- On a machine where Docker publishes ports through its own proxy, that proxy can crash under thousands of new connections. It happened here once. Run the load generator inside the Compose network, or against the real server.
