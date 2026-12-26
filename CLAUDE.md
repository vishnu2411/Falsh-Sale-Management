# Flash Sale Management

Flash-sale backend: three Spring Boot services, a notification worker and an operations service on PostgreSQL, Kafka and Redis, run with Docker Compose on one server. The project is scored by automated tests and a walkthrough, so correct behaviour and explainable code both matter.

## How we work

- Work goes one phase at a time, in the order in `docs/phases/README.md`. Do not start a phase until the owner asks for it.
- A phase is finished only when its checks pass and `docs/phases/phase-N-<name>.md` is written. Use the `finish-phase` skill.
- Record every choice between real alternatives in `docs/decisions.md`, in the same commit as the code it affects.
- Keep `README.md` (feature status, AI usage log) and `ARCHITECTURE.md` (diagram, data model) true when a change affects them.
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
- One job per class. Controllers only translate HTTP. Rules are in classes such as `Orders` and `Reservations`, SQL in `...Table` and `ProductView`, and event payloads in `...Events`.
- `checkstyle.xml` holds the code style. `mvn verify` fails when a file does not follow it.
- Flyway for every schema change. Never edit a migration that has been merged.
- Test races against real PostgreSQL and Kafka with Testcontainers, not in-memory fakes.
- Comments explain why, especially around locking and retries.

## Secrets

This repository is public. Secrets, the webhook signing secret included, come from environment variables. Commit names to `.env.example`, never values. Do not commit server addresses or personal details.

## Commands

Java 25 and Docker are required. Tests start their own PostgreSQL, Kafka and Redis.

| Command | Does |
| --- | --- |
| `mvn verify` | Builds everything, runs all tests and checks the code style |
| `mvn checkstyle:check@code-style` | Checks only the code style, in seconds |
| `mvn -pl common,test-support,inventory-service verify` | One service and what it needs |
| `npx @redocly/cli@2 lint contracts/openapi.yaml` | Checks the API file |
| `scripts/make-env.sh` | Writes `.env` with random secrets, or adds new ones to an existing file. Never changes a value |
| `docker compose up -d --build --wait` | Starts the whole system on port 80 |
| `python3 scripts/smoke.py http://localhost` | Calls every endpoint. Update it whenever an endpoint changes |
| `scripts/rebuild-catalog.sh` | Rebuilds the product list from Kafka while the system runs |
| `scripts/load-test.sh` | Plays the 8 PM sale, then checks the databases for overselling. `RATE=1500 BUYERS=40` for a small machine |
| `scripts/chaos-test.sh` | Kills each part during a sale, then runs the check below. Never on the live site while others use it |
| `scripts/check-consistency.sh` | Compares the databases after a load or chaos test. Every number must be 0 |
| `scripts/dead-letters.py` | Lists set-aside events. `replay` gives them to their service again, `discard` hides them |

Load test for one popular product only: `load/hot-product.js`, with its command at the top of the file. The dashboard is at `/grafana`. `.mcp.json` connects Claude Code to the tools of the system at `FLASH_SALE_URL`, using `OPS_TOKEN`.

## Layout

| Path | Holds |
| --- | --- |
| `contracts/` | OpenAPI file and event schemas. Change these before the code |
| `ops-service/` | Restock suggestions, the public incident report, and the read-only MCP tools at `/mcp` for AI apps. No database |
| `common/` | Error bodies, correlation IDs, tokens, per-user limits, Redis guard, outbox and relay, topics, event names and keys, event failures. No business rules |
| `catalog-service/`, `inventory-service/`, `checkout-service/`, `notification-worker/` | One module per service |
| `test-support/` | HTTP client, PostgreSQL, Kafka and Redis containers, and schema checks for tests |
| `load/` | k6 load tests |
| `deploy/`, `scripts/` | Edge proxy, home page (`deploy/site`), database creation, monitoring, deployment, smoke test, load test |

The dashboard and alerts use metric names, so rename a metric in both places. `ops-service` also queries metrics and matches log messages by their text, so check its `...Check.java` classes, `HealthCheck.java`, `LogSearch.java` and `PromQl.java` when changing either. `deploy/Caddyfile` lists every public path. A new endpoint is unreachable until it is added there.

## Skills

| Skill | Use it when |
| --- | --- |
| `finish-phase` | Closing a phase: checks, write-up, decision log |
| `change-stock-code` | Touching reserve, confirm, release, expiry or stock tables |
| `change-events` | Adding or changing an event, producer or consumer |
| `change-api` | Adding or changing an endpoint |
