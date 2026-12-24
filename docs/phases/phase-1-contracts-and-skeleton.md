# Phase 1: contracts and skeleton

**Finished:** 24 December 2026, deployed the same day. **Requirements covered:** M1.

The whole system now starts with one command and every endpoint in the brief answers. Setting up a test, checking tokens and checking webhook signatures work for real. Reserving and checking out do not: they validate the request, then return 501.

## What was done

- **API contract:** [openapi.yaml](../../contracts/openapi.yaml) describes every endpoint, including the parts later phases build.
- **Event contracts:** eight [event schemas](../../contracts/events/README.md) with their topics, keys and rules.
- **Four services:** `catalog-service`, `inventory-service`, `checkout-service` and `notification-worker`. Shared behaviour lives in `common`: error bodies, correlation IDs, tokens and the outbox.
- **Stock table:** inventory owns it. Setup writes the stock and its `StockChanged` event in one transaction.
- **User tokens:** setup returns signed tokens, and any service can check them alone.
- **Webhook signatures:** checked against the raw bytes, with a 5-minute limit on age.
- **One front door:** [Caddy](../../deploy/Caddyfile) handles HTTPS and lets in only the paths in the contract.
- **Running it:** [compose.yaml](../../compose.yaml) starts everything, and [deploy.sh](../../scripts/deploy.sh) installs it on an Ubuntu server.
- **Automated checks:** [CI](../../.github/workflows/ci.yml) runs the tests, then builds the real images and calls them through the front door.

| Endpoint | Now | Still to come |
| --- | --- | --- |
| `POST /api/eval/setup` | Works | Cancelling old reservations, Phase 2 |
| `GET /api/stores/:id/products` | Works, but the list is empty | Filled from events, Phase 3 |
| `POST /api/cart/reserve` | Checks token and body, then 501 | Phase 2 |
| `POST /api/checkout` | Checks token, key and body, then 501 | Phase 4 |
| `GET /api/orders/:id` | 404, because no orders exist | Phase 4 |
| `POST /api/payments/webhook` | Checks signature and body, then 501 | Phase 4 |

## Why it was done this way

- **Contracts first.** The automated tests depend on exact paths and fields, so those are fixed before any logic exists.
- **501, not made-up answers.** A fake reservation ID would make the skeleton look finished and could hide a missing piece later.
- **The outbox from day one.** Setup already changes stock. Without an outbox row, that change would never reach the catalog. `Outbox.add` refuses to run outside a transaction, so a dual write fails immediately.
- **Stock rules in the database.** The table itself rejects negative stock and counts that do not add up. A bug in our code then causes an error, not an oversell.
- **Separate databases on one server.** Each service has its own login and cannot open another's database, so the boundaries are enforced and not only agreed.

## Trade-offs

| We chose | Instead of | What we gain | What we give up | Change it when |
| --- | --- | --- | --- | --- |
| Signed tokens (JWT) | Sessions in a database | No lookup or network call on any request | A token cannot be cancelled before it expires after 24 hours | Real customers use it |
| One shared signing key | A private key in one service and public keys elsewhere | Simple, and quick to check | Any service that can check tokens could also create them | A service is run by someone we trust less |
| Full counts in `StockChanged` | Sending only the difference | A lost or repeated event cannot make the catalog drift | Slightly larger events | Not planned |
| Building images on the server | Publishing them from CI | Nothing extra to set up | Slower deployments that use the server's CPU | Deployments get in the way of testing |
| Returning 501 for unbuilt parts | Example data | Nobody mistakes the skeleton for the product | The shape of a successful reserve or checkout is documented but not yet tested | Phases 2 and 4 replace them |
| Kafka and Redis running but unused | Adding them later | Problems with memory or start-up show now | Memory used for nothing yet | Phases 3 and 5 use them |

## Problems and races found

- **The front door answered 404 to everything.** Caddy runs its catch-all block before plain proxy rules, whatever their order in the file. The smoke test caught it. Each route now has its own block.
- **A signed webhook with an empty body returned 500.** A test caught it, and it now returns 400.
- **Services without a database would not start.** The shared library brought in database set-up everywhere. It is now optional.
- **Port 443 was taken on the CI machine,** so the system would not start there. The ports can now be changed with `HTTP_PORT` and `HTTPS_PORT`.
- **Seeding the same product twice.** Restarting the version at 1 would make the catalog ignore the new stock as old news. The version now keeps rising. A test runs 20 setups at once and expects version 20 and 20 events.

## How to check it

You need Docker, Java 25, Maven and Python 3.

```bash
mvn verify                                   # all tests, using a real PostgreSQL in Docker
scripts/make-env.sh                          # writes .env with random secrets
docker compose up -d --build --wait          # starts everything
python3 scripts/smoke.py http://localhost    # calls every endpoint
```

Expect `BUILD SUCCESS` and `All checks passed`.

## Results

Measured on 24 December 2026 on a 4-core, 15 GB cloud development machine, except where the deployed server is named.

- 23 of 23 tests passed.
- 15 of 15 smoke checks passed through the front door.
- With inventory stopped, the catalog still answered 200 and setup returned 502.
- The catalog's database login was refused by the inventory database.
- One setup call creating 50,000 users took 1.1 seconds.
- All 15 smoke checks also passed against the deployed server over public HTTPS, called from the development machine.
- HTTPS and the redirect from HTTP worked, using a local test certificate.

| Container | Memory when idle | Limit |
| --- | --- | --- |
| Each Java service | 174 to 196 MB | 768 MB |
| Kafka | 435 MB | 1 GB |
| PostgreSQL | 163 MB | 2 GB |
| Caddy and Redis together | 19 MB | 512 MB |

On that machine the images were built from ready-made jar files. The full image build runs in CI.

## Known limits

- **Nothing has been measured under load.** The first load figures come from Phase 2 locally and Phase 6 on the server.
- **Setup is open to anyone** while its flag is on. It must be turned off after evaluation.
- **Setup is on by default** in the `.env` that `make-env.sh` writes. The service itself defaults to off.
- **No rate limits.** They arrive in Phase 5.
- **Success codes are a guess.** The brief does not say whether reserve and checkout return 200 or 201. The contract says 201.
- **The contract and the code can drift apart.** Tests check them, but neither is generated from the other. Someone can still change one and forget the other.

## Walkthrough notes

**How do services trust each other?** Users carry a signed token that each service checks itself. Services do not call each other yet. Later they mostly talk through Kafka, which is reachable only inside the private Docker network.

**How do you avoid dual writes?** The change and its event are rows in the same database, saved in one transaction. A relay sends the event later. If the relay crashes, the event is sent late or twice, never lost.

**Why does the webhook check use raw bytes?** The signature covers the exact text that was sent. Reading the JSON and writing it again can change spaces or field order, and the signature would no longer match.

**Why is there a database per service on one server?** It keeps ownership clear at little cost. The weakness is that one PostgreSQL failure affects every service.

## What the next phase needs to know

- Phase 2 adds the reservation table and replaces the 501 in `ReserveController`. Follow the `change-stock-code` skill.
- `StockSeeder` must cancel a product's open reservations when it seeds again.
- Use the existing `StockChanged` event for every stock change, and raise `version` by one each time.
- `spring.datasource.hikari.maximum-pool-size` is 20. It limits how many reservations run at once, so test it under load.
