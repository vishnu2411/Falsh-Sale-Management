# Requirements

A summary of the challenge brief. The exact API contract is in [CLAUDE.md](../CLAUDE.md).

## The problem

500 stores release 50,000 units of 20 products at 8 PM. Last year the system oversold 9%, checkout failed at 3,000 requests per second, and stock shown in the app was minutes old.

That averages 5 units per store and product, so real traffic is spread out. The automated tests do the opposite and hammer one product at one store. The design targets that case.

## Mandatory

| ID | Requirement | Phase |
| --- | --- | --- |
| M1 | OpenAPI and event schemas; authentication | 1 |
| M2 | Reserve, confirm and release with expiry; zero oversell under concurrency | 2 |
| M3 | Checkout saga with delayed, signed, sometimes failing payments; compensation; idempotency | 4 |
| M4 | Outbox, idempotent consumers, ordering per product, read model within seconds, replay | 3 |
| M5 | Rate limits, waiting room, backpressure, caching; catalog up when inventory is slow | 5 |
| M6 | Load test on the deployment: requests per second, p95, error rate, oversell of 0 | 6 |
| M7 | Correlated logs, request metrics, dashboard, AI ops copilot | 6 and 7 |

Good to have: a chaos test and a dead-letter queue with a replay tool (Phase 8). Bonus: restock suggestions from sales velocity (Phase 7).

## Gaps in the brief

These are our assumptions until the organisers say otherwise.

| Not stated | We assume |
| --- | --- |
| How tests send the user token | `Authorization: Bearer <token>` |
| The webhook's JSON body | `order_id` and `status`. We accept common words for success and failure |
| Who sends webhooks during tests | Both work: our mock provider pays automatically, and any correctly signed webhook is accepted |
| Whether `users` in setup is a count | It is a count |
| Calling setup twice for one product | Resets the stock and cancels old reservations |
| Whether reserve and checkout succeed with 200 or 201 | 201 |
| How long a reservation is held | 2 minutes. Starting checkout makes sure at least 90 seconds are left. `RESERVATION_TTL` changes the first |
| How long the deployment must stay up | Unknown |
