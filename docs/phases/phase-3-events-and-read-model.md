# Phase 3: events and read model

**Finished:** 24 December 2026, deployed the same day. **Requirements covered:** M4.

The product list now shows real stock and follows every reservation within about half a second. Events travel through Kafka, nothing is lost when a part fails, and the list can be rebuilt from Kafka at any time.

## What was done

- **Outbox relay:** [OutboxRelay](../../common/src/main/java/com/flashsale/common/OutboxRelay.java) sends saved events to Kafka in order and marks each one once Kafka has it.
- **Product list:** [StockListener](../../catalog-service/src/main/java/com/flashsale/catalog/StockListener.java) reads stock events and [ProductView](../../catalog-service/src/main/java/com/flashsale/catalog/ProductView.java) saves them.
- **Failures:** [EventErrors](../../common/src/main/java/com/flashsale/common/EventErrors.java) decides whether to retry an event or set it aside.
- **Rebuild:** `scripts/rebuild-catalog.sh` reads every stock event again while shoppers keep using the list.
- **Notifications:** [OrderListener](../../notification-worker/src/main/java/com/flashsale/notification/OrderListener.java) records one message per order result. Sending is only a log line, and order events start in Phase 4.
- **Topics:** [Topics](../../common/src/main/java/com/flashsale/common/Topics.java) lists them all. Services create them in the background.

## Why it was done this way

**A relay, not a direct send.** Saving stock and then calling Kafka could fail in between, leaving a sale that nobody hears about. The event is saved with the sale, and the relay sends it afterwards.

**Only one relay works at a time.** Two could send one product's events out of order. Each copy asks PostgreSQL for a lock, and the lock frees itself if its owner dies.

**Newest version wins.** Each stock event has full counts and a rising version. The catalog saves an event only if its version is higher, so repeated and late events change nothing.

**Three kinds of failure.**

| Failure | What happens |
| --- | --- |
| The event is unreadable | It goes to the dead-letter topic at once, and the next ones carry on |
| The database is down | Retry until it is back. Giving up would set good events aside |
| Anything else | Three tries, then the dead-letter topic |

**A rebuild without a gap.** The rebuild sets every row's version to 0 and reads the topic from the start. Rows stay visible, and any event can correct them.

## Trade-offs

| We chose | Instead of | What we gain | What we give up | Change it when |
| --- | --- | --- | --- | --- |
| Checking the outbox every 100 ms | Debezium, or a signal from PostgreSQL | Nothing extra to run | Up to 100 ms of delay, and constant small queries | The delay matters |
| Events may arrive twice | Kafka transactions for exactly once | Simple, and Kafka transactions would not cover our databases anyway | Every consumer must cope with repeats | Not planned |
| Comparing versions in the catalog | Storing every event ID seen | No extra table, and a rebuild just works | Fits only events that carry the full state | Not planned |
| Compacting the stock topic | Keeping every event forever, or deleting after a week | The newest event per product is always there, so a rebuild always works | Older stock history disappears after a day or more | Someone needs the history. Order events are kept in full |
| Saving events in groups | One at a time | Far fewer database transactions | Extra code to find the one bad event in a group | Not planned |
| Retrying forever during an outage | Setting events aside after a few tries | Good events are never set aside | The list is stale until the database returns | Not planned |
| One dead-letter topic per consumer | One per topic | Replaying repairs only the consumer that failed | More topics | Not planned |

## Problems and races found

- **The product list was stale for 40 seconds after a crash.** Kafka waits 45 seconds before giving a dead reader's work to its replacement. That is now 10 seconds, and the same test took 11.
- **The relay could have stopped reservations from expiring.** Spring runs fixed-delay jobs one at a time, so a relay waiting for Kafka would have held up expiry. The relay has its own thread. This was found by reading how Spring works, not by a failure.
- **Services would have waited for Kafka at start-up.** Spring normally creates topics before a service starts. That now happens in the background, and inventory starts and sells with Kafka stopped.
- **Row numbers do not follow commit order.** PostgreSQL gives out an outbox ID before the transaction commits, so ID 6 can appear before ID 5. For one product this cannot happen, because the seller holds that product's lock until it commits.
- **A service could not override shared settings.** Spring gives an imported file priority. A failing test showed it, and the shared file now says so.

## How to check it

```bash
mvn verify                                   # all tests, with real Kafka and PostgreSQL
docker compose up -d --build --wait
python3 scripts/smoke.py http://localhost    # includes waiting for the product list to change
scripts/rebuild-catalog.sh
```

## Results

Measured on 24 December 2026 on a 4-core, 15 GB cloud development machine, not on the deployed server. All 45 tests and all 18 smoke checks passed.

The runs below used 200 buyers spread over 200 products, with the load generator on the same machine. After each one, every row of the product list was compared with inventory.

| What we did | Result | Rows that differed at the end |
| --- | --- | --- |
| Normal load, 686 reservations per second | Half the events were in Kafka within 107 ms, 99% within 383 ms | 0 |
| Stopped Kafka during the sale | 21,608 reservations, no failures. 9,161 events waited, and were sent within 5 seconds of Kafka returning | 0 |
| Killed the catalog during the sale | Correct again 11 seconds after the load ended | 0 |
| Restarted PostgreSQL during the sale | 37 requests failed and 10,540 succeeded. No events were set aside | 0 |
| Emptied the product list and rebuilt it | 201 products back in 4.5 seconds | 0 |
| Started the services with Kafka stopped | Reservations worked. Events were sent after Kafka started | 0 |

On the deployed server, all 18 smoke checks passed on 24 December 2026. The product list showed a new reservation after 1.0 second, measured from outside over the internet.

## Known limits

- **A rebuild shows older stock for a moment,** because it passes through past events before reaching the newest. Reserving is not affected.
- **A rebuild covers only one copy of the catalog.** With several copies, each would need the call.
- **One Kafka broker.** If its disk is lost, events already sent are gone and the list cannot be rebuilt from Kafka. Inventory still has the true stock.
- **Nobody is alerted about dead letters.** They are logged as errors. Phase 6 adds a metric and Phase 8 the replay tool.
- **Notifications are not really sent,** and have only been tested with made-up events until Phase 4.
- **Outbox rows are deleted a day after sending.** That clean-up has not been tested.

## Walkthrough notes

**Why Kafka?** We need order per product and replay. Events with the same key stay in order in one partition, and reading them does not remove them.

**What is the consistency model?** Inventory is exact. The product list is eventually consistent: normally well under a second behind, and longer during an outage. A shopper may see stock that has just gone, and reserving then returns 409.

**Is anything delivered exactly once?** No. Events arrive at least once, and consumers make repeats harmless. The result is the same as exactly once.

**What if the relay crashes after sending but before marking?** The events are sent again and ignored as repeats.

**What happens to one bad event?** It moves to the dead-letter topic with its error and original position, and the rest of the partition carries on.

## What the next phase needs to know

- Checkout needs `spring-boot-starter-kafka`, a database with an `outbox` table, `flashsale.outbox.enabled: true` and a consumer group ID. The relay, topics and failure handling then work by themselves.
- Versions suit stock only. Consumers of commands and reservation results must check the current state or record `event_id`, in the same transaction as their change.
- Whoever adds an order event must hold a lock on that order's row until it commits, or its events could swap.
