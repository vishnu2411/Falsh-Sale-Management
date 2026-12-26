# Flash Sale Management

A flash-sale backend for a grocery company with 500 dark stores. At 8 PM it releases 50,000 units of 20 products. The system must never sell more than it has, stay up through the spike, and keep the app's stock figures within seconds of the truth.

**Status:** all planned phases are done. Buying works from reservation to confirmed order, the system refuses extra work instead of falling over, and every part can be killed in the middle of a sale without losing an order. An AI app can ask the running system what went wrong, and the site suggests what to restock.

| Read this | For |
| --- | --- |
| [docs/walkthrough.md](docs/walkthrough.md) | The system in ten minutes, with a diagram and answers to likely questions |
| [docs/phases/README.md](docs/phases/README.md) | The phases, what each delivers and where we are |
| [docs/decisions.md](docs/decisions.md) | What we chose, what we rejected and why |
| [docs/requirements.md](docs/requirements.md) | What the system has to do, and gaps in the brief |
| [contracts/openapi.yaml](contracts/openapi.yaml) | The HTTP API |
| [contracts/events](contracts/events/README.md) | The events services send each other |
| [CLAUDE.md](CLAUDE.md) | Working rules for anyone, human or AI, changing this repo |

## Run it

You need Docker.

```bash
scripts/make-env.sh                          # writes .env with random secrets
docker compose up -d --build --wait
python3 scripts/smoke.py http://localhost    # calls every endpoint
```

The dashboard is at `/grafana` for the user `admin`, with `GRAFANA_PASSWORD` from `.env`. `scripts/load-test.sh` plays the whole 8 PM sale and checks that nothing was oversold. `scripts/chaos-test.sh` kills each part during a sale and checks that nothing was lost.

`/api/restock-suggestions` says what to restock first. `/what-went-wrong` explains what failed at a given time. To let Claude look into the running system, see [Phase 7](docs/phases/phase-7-ai-helper-and-restock.md#how-to-check-it).

To install it on an Ubuntu server, see [scripts/deploy.sh](scripts/deploy.sh).

**Stack:** Java 25, Spring Boot, Apache Kafka, PostgreSQL, Redis, Prometheus, Loki, Grafana, Docker Compose.
