# Flash Sale Management

Flash-sale backend: three Spring Boot services and a notification worker on PostgreSQL, Kafka and Redis, run with Docker Compose on one server. The project is scored by automated tests and a walkthrough, so correct behaviour and explainable code both matter.

## How we work

- Work goes one phase at a time, in the order in `docs/phases/README.md`. Do not start a phase until the owner asks for it.
- A phase is finished only when its checks pass and `docs/phases/phase-N-<name>.md` is written. Use the `finish-phase` skill.
- Record every choice between real alternatives in `docs/decisions.md`, in the same commit as the code it affects.
- Report results as they are. Never write a number in the docs that was not measured, and say where it was measured.

## Rules that must never break

1. **PostgreSQL alone decides stock.** Redis and Kafka may be stale, slow or down without causing an oversell.
2. **`available + held + sold = initial stock`** for every store and product, and `available` is never negative.
3. **No dual writes.** A state change and its event are saved in one database transaction through the outbox. Never publish to Kafka from a request handler.
4. **Everything can happen twice.** Checkouts, webhooks and event consumers must be idempotent.
5. **The catalog never calls inventory.** It serves its own read model, so it stays up when inventory is slow.
6. **Each service touches only its own database.**

## Fixed API contract

Automated tests call these exactly. Do not rename, move or add required fields.

| Call | Contract |
| --- | --- |
| `POST /api/eval/setup` | Body `{"store_id","product_id","stock","users"}`. Seeds the stock and returns `{"users":[{"id","token"}]}`. Works only when its environment flag is on |
| `GET /api/stores/:storeId/products` | Product list with stock, from the read model |
| `POST /api/cart/reserve` | Body `{"store_id","product_id","qty"}`. Returns `{"reservation_id"}`; 409 when sold out; 429 with `Retry-After` when shedding load |
| `POST /api/checkout` | Body `{"reservation_id"}` with an `Idempotency-Key` header. Returns the order with `id` and `status` |
| `GET /api/orders/:id` | Returns `status`, which is `CONFIRMED` once paid |
| `POST /api/payments/webhook` | Header `X-Signature: t=<unix seconds>,v1=<hex HMAC-SHA256(secret, "<t>.<raw body>")>` |

JSON fields are snake_case. Verify the webhook signature against the raw request bytes, before parsing the JSON.

## Code conventions

- Java 25, Spring Boot 4.2, Spring MVC with virtual threads, Maven multi-module.
- Spring JDBC with explicit SQL, not JPA. Stock updates and locks must be visible in the code.
- Flyway for every schema change. Never edit a migration that has been merged.
- Test races against real PostgreSQL and Kafka with Testcontainers, not in-memory fakes.
- Comments explain why, especially around locking and retries.

## Secrets

This repository is public. Secrets, the webhook signing secret included, come from environment variables. Commit names to `.env.example`, never values. Do not commit server addresses or personal details.

## Commands

None yet. Phase 1 adds the build, test and run commands here, once they have been run and work.

## Skills

| Skill | Use it when |
| --- | --- |
| `finish-phase` | Closing a phase: checks, write-up, decision log |
| `change-stock-code` | Touching reserve, confirm, release, expiry or stock tables |
| `change-events` | Adding or changing an event, producer or consumer |
| `change-api` | Adding or changing an endpoint |
