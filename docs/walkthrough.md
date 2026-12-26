# Walkthrough

The whole system in ten minutes, and answers to the questions the brief says will be asked. Details are in the [phase write-ups](phases/README.md) and the [decision log](decisions.md).

## The system

```mermaid
flowchart LR
  buyer([Buyers]) --> edge[Edge proxy]
  staff([Staff with an AI app]) --> edge
  edge -->|product lists| catalog[Catalog]
  edge -->|reserve| inventory[Inventory]
  edge -->|checkout, orders, webhook| checkout[Checkout]
  edge -->|restock advice, AI tools| ops[Operations]
  checkout -->|hold for payment| inventory
  catalog --- cdb[(catalog)]
  inventory --- idb[(inventory)]
  checkout --- odb[(checkout)]
  notifications[Notifications] --- ndb[(notifications)]
  inventory -->|stock changes, answers| kafka{{Kafka}}
  checkout -->|commands, finished orders| kafka
  kafka --> catalog
  kafka --> inventory
  kafka --> checkout
  kafka --> notifications
  kafka --> ops
  catalog -.-> redis[(Redis)]
  inventory -.-> redis
  checkout -.-> redis
```

Each service has its own PostgreSQL database. Redis only makes things faster. Prometheus, Loki and Grafana watch everything.

## One purchase

1. **Reserve.** Inventory moves units from `available` to `held` with one conditional update. PostgreSQL decides who gets the last one. The hold lasts 2 minutes.
2. **Checkout.** The checkout service asks inventory to keep the units while the payment runs, then saves the order. Repeating the call returns the same order.
3. **Payment.** The mock provider answers later with a signed webhook, and sometimes declines.
4. **Confirm.** Checkout sends a command through Kafka, inventory moves the units from `held` to `sold` and answers. The order is `CONFIRMED`.
5. **Tell the buyer.** The notification worker writes one message per outcome.

If the payment is declined or never comes, the units go back on sale. If money arrives and the stock is gone, it is refunded.

## What is your consistency model?

**Stock is exact. Everything shown is slightly behind.** One PostgreSQL row per store and product decides every sale, and `available + held + sold` always equals the initial stock. The product list follows through events, normally within about a second. A buyer may see stock that has just gone, and reserving then answers 409.

**Between services, the result is agreed step by step.** Each service saves its change and the event about it in one transaction (the outbox). Events can arrive twice, so every consumer makes repeats harmless.

## What was the hardest race?

**A reservation that expires while it is being paid for.** The expiry job picks overdue reservations and then waits for a lock. Meanwhile a checkout extends one of them. After such a wait, PostgreSQL checks the outer condition again, but not the inner query that did the picking. So the job expired a reservation that was no longer overdue. The time is now checked in both places. A test recreates the exact order of events and fails without the fix.

See [Phase 4](phases/phase-4-checkout.md) and `ReservationTable.java`.

## Why Kafka?

- **Order per product.** Events with the same key stay in order.
- **Replay.** Reading an event does not remove it, so the product list can be rebuilt, and the restock advice is rebuilt at every start.
- **Independent readers.** The catalog, the restock advice and the notifications each read at their own pace.

RabbitMQ is easier to run, but a message is gone once it is handled. Redis Streams would have to live in memory. The price of Kafka is memory and more things to learn. We run a single broker, so it is not highly available.

## What breaks first at 10 times the load?

1. **The processors.** At about 2,800 requests a second our 4-core machine was fully busy while the database still had room. Catalog, inventory and checkout keep nothing in memory that matters, so more copies on more machines are the first step.
2. **The one PostgreSQL server.** Each service already has its own database, so they can move to separate servers. After that, inventory can be split by store, because no reservation spans two stores.
3. **The row of one very popular product.** Reservations for one product are saved in groups, which helps a lot. Beyond that, its stock would have to be split into several rows.

The system does not fall over on the way there. It slows down, opens a waiting room and answers 429 with `Retry-After`.

## Other likely questions

**How do you know nothing was oversold?** A database constraint forbids it, the dashboard shows it, and [check-consistency.sh](../scripts/check-consistency.sh) compares the databases after each load and chaos test.

**Can a buyer be charged twice?** No. There is one order per reservation, one charge per order, and repeated webhooks change nothing.

**What happens when a part dies?** We killed each one during a sale. Nothing was lost. The table is in [Phase 8](phases/phase-8-resilience-and-walkthrough.md#results).

**Why not count stock in Redis?** It is faster, but a crash can lose its latest writes, and a lost sale becomes an oversell. PostgreSQL also saves the stock, the reservation and the event together.

**What if someone sends instructions to the AI helper through a log line?** Its tools only read, so nothing can be changed.

**What would you do next?** A second server with copies of each service, three Kafka brokers, a standby for PostgreSQL, and a real payment provider.

## Five-minute demo

```bash
python3 scripts/smoke.py http://localhost      # every endpoint
RATE=1500 BUYERS=40 scripts/load-test.sh       # the sale, with the dashboard open at /grafana
scripts/chaos-test.sh notifications inventory  # kill two parts in the middle of a sale
```

Then ask what happened, on the page `/what-went-wrong` or through the AI helper, and open `/api/restock-suggestions`. [Phase 7](phases/phase-7-ai-helper-and-restock.md#how-to-check-it) shows how to connect it.
