# Flash Sale Management

A flash-sale backend for a grocery company with 500 dark stores. At 8 PM it releases 50,000 units of 20 products. The system must never sell more than it has, stay up through the spike, and keep the app's stock figures within seconds of the truth.

**Stack:** Java 25, Spring Boot, Apache Kafka, PostgreSQL, Redis, Prometheus, Loki, Grafana, Docker Compose.

| Read this | For |
| --- | --- |
| [ARCHITECTURE.md](ARCHITECTURE.md) | Diagram, services, data model and trade-offs |
| [docs/walkthrough.md](docs/walkthrough.md) | The system in ten minutes, with a diagram and answers to likely questions |
| [docs/phases/README.md](docs/phases/README.md) | What was built in each phase, with measured results |
| [docs/decisions.md](docs/decisions.md) | What we chose, what we rejected and why |
| [docs/requirements.md](docs/requirements.md) | What the system has to do, and gaps in the brief |
| [contracts/openapi.yaml](contracts/openapi.yaml) | The HTTP API |
| [contracts/events](contracts/events/README.md) | The events services send each other |
| [CLAUDE.md](CLAUDE.md) | Working rules for anyone, human or AI, changing this repo |

## Feature status

Everything marked as done runs on the deployed server. The write-ups say what was tested where.

| Feature | Status | Where to look |
| --- | --- | --- |
| Documented API and events, user tokens | Done | [OpenAPI](contracts/openapi.yaml), [events](contracts/events/README.md) |
| Reserve, confirm and release with expiry, no overselling | Done | [Phase 2](docs/phases/phase-2-inventory.md) |
| Checkout saga with mock payments, refunds and signed webhooks | Done | [Phase 4](docs/phases/phase-4-checkout.md) |
| Outbox, idempotent consumers, order per product, replay | Done | [Phase 3](docs/phases/phase-3-events-and-read-model.md) |
| Rate limits, waiting room, load shedding, caching | Done | [Phase 5](docs/phases/phase-5-spike-protection.md) |
| Load test with an oversell count of 0 | Done | [Results](docs/phases/phase-6-observability-and-load-test.md#results) |
| Linked logs, metrics, dashboard, alerts | Done | [Phase 6](docs/phases/phase-6-observability-and-load-test.md) |
| AI ops: tools for AI apps, and a public page that explains incidents | Done. The tools themselves were tested on a development machine, the page also on the server | [Phase 7](docs/phases/phase-7-ai-helper-and-restock.md) |
| Good to have: chaos test, dead-letter replay | Done. Both were tried on a development machine only | [Phase 8](docs/phases/phase-8-resilience-and-walkthrough.md) |
| Bonus: restock suggestions from sales speed | Done | `GET /api/restock-suggestions` |
| Bonus: nearest store, Kubernetes manifests | Not built | |

Payments are simulated. No real money moves.

## Setup

You need Docker, and Python 3 for the checks.

```bash
scripts/make-env.sh                          # writes .env with random secrets
docker compose up -d --build --wait
python3 scripts/smoke.py http://localhost    # calls every endpoint
```

[.env.example](.env.example) lists every setting and what it does. `scripts/make-env.sh` fills in all that are required, so nothing has to be edited. To install it on an Ubuntu server, see [scripts/deploy.sh](scripts/deploy.sh).

| Command | Does |
| --- | --- |
| `mvn verify` | Runs all tests. Needs Java 25 and Docker |
| `scripts/load-test.sh` | Plays the whole 8 PM sale and checks that nothing was oversold |
| `scripts/chaos-test.sh` | Kills each part during a sale and checks that nothing was lost |

## Test logins

There are no fixed accounts and no passwords for buyers. This call creates test users with their tokens, and fills the stock of one product. It works while `EVAL_SETUP_ENABLED` is `true`.

```bash
SITE=http://localhost    # or the address of the deployed site
curl -s $SITE/api/eval/setup -H 'Content-Type: application/json' \
  -d '{"store_id":"demo","product_id":"mango","stock":10,"users":1}'
```

Send a returned token as `Authorization: Bearer <token>`, for example to buy one unit:

```bash
TOKEN=...          # from the answer above
curl -s $SITE/api/cart/reserve -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -d '{"store_id":"demo","product_id":"mango","qty":1}'
RESERVATION=...    # from the answer above
curl -s $SITE/api/checkout -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -H 'Idempotency-Key: demo-1' -d "{\"reservation_id\":\"$RESERVATION\"}"
ORDER=...          # the id from the answer above
curl -s $SITE/api/orders/$ORDER -H "Authorization: Bearer $TOKEN"
```

The order becomes `CONFIRMED` within a few seconds.

| Page | Login |
| --- | --- |
| `/`, `/what-went-wrong`, `/api/restock-suggestions` | None |
| `/grafana`, the dashboard | User `admin`, password `GRAFANA_PASSWORD` from `.env` |
| `/mcp`, the [tools for AI apps](docs/phases/phase-7-ai-helper-and-restock.md#how-to-check-it) | Token `OPS_TOKEN` from `.env` |

The passwords of the deployed site are not in this repository. Its owner shares them privately.

## AI usage log

Claude (Claude Code, model Claude Opus 5.6) wrote the code, tests, scripts and documents in this repository. The owner made the main choices, gave the go-ahead for each phase, merged every pull request, and ran the deployments and load tests on the server. Commits by Claude carry its name.

| When | What Claude did | What the owner decided or did |
| --- | --- | --- |
| 22 to 24 Dec 2026 | Compared languages, brokers, databases and free hosts. Wrote the plan, working rules and decision log | Chose Java, Spring Boot, Kafka and PostgreSQL, the restock bonus, and work in phases. Set up the server |
| 24 Dec, [PR 1](https://github.com/vishnu2411/Falsh-Sale-Management/pull/1) to [5](https://github.com/vishnu2411/Falsh-Sale-Management/pull/5) | Contracts, reservations, events, checkout and spike protection, with tests for the races | Started each phase, merged and deployed it |
| 25 Dec, [PR 6](https://github.com/vishnu2411/Falsh-Sale-Management/pull/6) to [10](https://github.com/vishnu2411/Falsh-Sale-Management/pull/10) | Monitoring, load test, AI helper, restock suggestions, chaos test, home page | Ran the load test on the server. Asked for the home page |
| 26 Dec, [PR 11](https://github.com/vishnu2411/Falsh-Sale-Management/pull/11) to [16](https://github.com/vishnu2411/Falsh-Sale-Management/pull/16) | Code clean-up, better incident causes, the public incident page | Asked for the clean-up. Chose the public page. Repeated the load test |

**How its work was checked:** automated tests against real PostgreSQL, Kafka and Redis, checks on every pull request, calls to every live endpoint after deployments, and a comparison of all databases after each load test. Mistakes found on the way are written down under "Problems found" in the [phase write-ups](docs/phases/README.md).

**AI inside the product:** the server uses no AI model and needs no AI key. Fixed rules find the causes of an incident. An AI app can connect to the read-only tools at `/mcp` and explain them in conversation.
