# Phases

Each phase leaves something that works and a write-up of what was done, why, and what we traded away. A phase starts when the owner asks for it.

| Phase | Delivers | Done when | Target | Status |
| --- | --- | --- | --- | --- |
| [0. Foundations](phase-0-foundations.md) | Working rules, skills, decision log, phase plan | The files are in the repo | Thu 24 Dec | Done |
| [1. Contracts and skeleton](phase-1-contracts-and-skeleton.md) | OpenAPI file, event schemas, tokens, setup hook, empty services, Compose file, automated checks, first deployment | Every endpoint answers as documented, locally and on the server. Parts built later return 501 | Thu 24 Dec | Done |
| [2. Inventory](phase-2-inventory.md) | Reserve, confirm, release, expiry, outbox rows | 1,000 simultaneous buyers of 100 units get exactly 100 reservations | Thu 24 Dec | Done |
| [3. Events and read model](phase-3-events-and-read-model.md) | Outbox relay, consumers, catalog read model, replay, dead-letter topic, notification worker | Duplicate and late events change nothing; an emptied read model rebuilds from Kafka | Fri 25 Dec | Done |
| [4. Checkout saga](phase-4-checkout.md) | Orders, idempotency, mock payments, signed webhooks, timeouts, compensation | Duplicates never charge or confirm twice; failed payments return the stock | Fri 25 Dec | Done |
| [5. Spike protection](phase-5-spike-protection.md) | Cache, rate limits, waiting room, load shedding | The catalog answers while inventory is paused; overload returns 429 with `Retry-After` | Fri 25 Dec | Done |
| [6. Observability and load test](phase-6-observability-and-load-test.md) | Correlated logs, metrics, dashboard, k6 script and report | A repeatable run on the deployment reports requests per second, p95, errors and 0 oversold | Fri 25 Dec | Done |
| [7. AI ops and restock bonus](phase-7-ai-helper-and-restock.md) | Ops copilot over logs and metrics, restock suggestions | The copilot explains a fault we injected, citing real data; suggestions work live | Sat 26 Dec | Done, not deployed yet |
| 8. Resilience and walkthrough | Chaos test, dead-letter replay tool, final docs, walkthrough answers | A killed consumer recovers with nothing lost; the docs match the system | Sat 26 Dec | Not started |

Events come before checkout because the saga uses them to confirm and release stock.

If time runs short, cut the chaos test first, then the dead-letter replay tool. Phases 1 to 7 cover every mandatory item and the bonus.

New write-ups start from [TEMPLATE.md](TEMPLATE.md).
