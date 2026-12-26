# Phase 6: observability and load test

**Finished:** 25 December 2026, with the run on the deployed server. **Requirements covered:** M6 and the logs, metrics and dashboard of M7.

We can now see what the system is doing, follow one purchase through every service, and replay the whole 8 PM sale with one command that also proves nothing was oversold.

![The dashboard during load tests on the development machine](../images/dashboard.png)

## What was done

- **Metrics:** each service counts its requests, errors and response times, and also what matters to the sale: units held and sold, orders by status, refusals by reason, events waiting, and how old the shown stock is. [Prometheus](../../deploy/monitoring/prometheus.yml) collects them every 5 seconds.
- **Logs:** each step of a purchase writes one line with its correlation ID. [Alloy](../../deploy/monitoring/alloy.config) sends all logs to [Loki](../../deploy/monitoring/loki.yml), which keeps them for 3 days.
- **Dashboard:** [Grafana](../../deploy/monitoring/grafana/dashboards/flash-sale.json), at `/grafana`. The top row answers "is the sale going well?".
- **Alerts:** [seven rules](../../deploy/monitoring/alerts.yml), such as overselling, a dead service or events that are not being sent. They show on the dashboard.
- **Load test:** [load/sale.js](../../load/sale.js) plays the sale, and [scripts/load-test.sh](../../scripts/load-test.sh) runs it and checks the databases.

## Why it was done this way

**One ID finds the story.** Paste a correlation, order or reservation ID in the box on the dashboard. An order's correlation ID travels through Kafka and the payment webhook, so it shows every step after checkout. Reserving is a separate request with its own ID, and the reservation ID links the two.

**Success is logged only where it is limited.** There can never be more reservations than units, so each one gets a log line. Refusals can come thousands a second, so they are only counted. Slow requests (3 seconds) and errors are always logged.

**Counts happen after the commit.** An order that is rolled back is never counted.

**The load test looks like the brief.** 500 stores, 20 products and 50,000 units, with three crowds at once: 70% open product lists, 30% hammer one product at one store, and a steady flow of buyers go all the way to a confirmed order.

**Only the databases can prove it.** The script compares stock with reservations, orders with sales, payments with orders, and the shown stock with the real stock. Each difference must be 0.

## Trade-offs

| We chose | Instead of | What we gain | What we give up | Change it when |
| --- | --- | --- | --- | --- |
| Prometheus, Loki and Grafana on the same server | A hosted service | No cost, no account, and the same setup everywhere | About 0.5 GB of memory in use, and monitoring stops if the server stops | The system gets a second server |
| Following IDs in logs | Tracing with timings for every step | Far less to run, and easy to explain | No picture of where time went inside one request | Slow requests cannot be explained by the metrics |
| Reading Docker's log files | Giving Alloy Docker's socket | The log collector cannot control the server | It depends on where Docker keeps its files | Not planned |
| A password on the dashboard | Open to everyone | Logs with user and order IDs stay private | One more step to show it. `GRAFANA_PUBLIC=true` opens it | You want to share the link |
| Load from the same server | A second machine | One command, no extra cost | The load generator takes processor time, so real limits are higher | Exact limits matter |
| Warming up before measuring | Measuring from a cold start | Numbers that describe normal running | It hides how slow a fresh start is. See Known limits | Not planned |

## Problems and races found

The load test and the dashboard found these within the first runs.

- **The product list nearly stopped.** With 500 stores busy, 5% of product lists took more than 19 seconds and 398 failed. The catalog had too little memory, only 768 MB, and had also just been started. It now has 2 GB.
- **Marking lists as changed opened a new Redis connection each time.** That was slow, timed out, and looked like a Redis outage, which turned the cache off for a second. One Redis command now does it. At the same load, p95 fell from 1,579 ms to 274 ms.
- **A short Redis pause sent everyone to the database at once.** It ran out of connections, and 333 lists failed. Requests for the same store now share one read, and the last known list is shown if the database cannot answer. A test covers this, and fails without the fix.
- **Work inside other work lost its correlation ID.** Handling an order cleared the ID of the request around it. It is now put back.

## How to check it

```bash
mvn verify
docker compose up -d --build --wait
python3 scripts/smoke.py http://localhost
scripts/load-test.sh                 # RATE=1500 BUYERS=40 for a small machine
grep GRAFANA_PASSWORD .env           # user "admin" at http://localhost/grafana
```

To see an alert, run `docker compose stop kafka` and buy something. "EventsNotSent" appears within a minute and clears after `docker compose start kafka`.

## Results

### Deployed server

Measured on 26 December 2026 at commit 86838a7, the version with every phase and the code clean-up, on a Google Cloud server with 8 processors and 31 GB, which also ran the load generator. The command was `scripts/load-test.sh` with its default settings: 3,000 requests and 50 new buyers a second for 60 seconds, after a warm-up.

| Request | Answered | Sold out | Slow down | Failed | Median | p95 | p99 |
| --- | --- | --- | --- | --- | --- | --- | --- |
| Product list | 107,632 | 0 | 0 | 0 | 403 ms | 1,283 ms | 1,770 ms |
| Reserve the popular product | 500 | 54,917 | 0 | 0 | 469 ms | 1,354 ms | 1,797 ms |
| Reserve | 3,037 | 0 | 0 | 0 | 397 ms | 1,269 ms | 1,716 ms |
| Checkout | 3,037 | 0 | 0 | 0 | 313 ms | 881 ms | 1,352 ms |
| Order status | 7,191 | 0 | 0 | 0 | 231 ms | 861 ms | 1,477 ms |

- **Speed:** about 2,713 requests a second at the peak, 176,314 in total. Another 32,118 could not be sent in time, so this is close to the limit with the load generator on the same server.
- **Errors:** 0.
- **Oversold:** 0. The popular product sold exactly 500 of 500 units.
- **Orders:** 2,881 confirmed, 156 cancelled, 0 left open. Checkout to confirmed took 2.3 s (median) and 3.8 s (p95).
- **Databases:** every comparison between stock, reservations, orders, payments, customer messages and the shown stock found 0 differences.

The same test gave nearly the same numbers on 25 December 2026, at commit 31cc717:

| | 25 December | 26 December |
| --- | --- | --- |
| Requests a second at the peak | 2,742 | 2,713 |
| Product list, median and p95 | 379 and 1,272 ms | 403 and 1,283 ms |
| Checkout, median and p95 | 287 and 838 ms | 313 and 881 ms |
| Checkout to confirmed, median and p95 | 2.3 and 3.7 s | 2.3 and 3.8 s |
| Failed | 0 of 178,214 | 0 of 176,314 |
| Units oversold | 0 | 0 |

### Development machine

Measured on 24 December 2026 on a 4-core, 15 GB cloud machine that also ran the load generator. All 74 tests and all 29 smoke checks passed.

| | 1,500 requests/s asked | 3,000 requests/s asked |
| --- | --- | --- |
| Sent at the peak | about 1,700 | about 2,800 |
| Failed | 0 of 59,648 | 0 of 140,971 |
| Product list, median and p95 | 8 and 60 ms | 417 and 1,271 ms |
| Reserve the popular product, median and p95 | 8 and 59 ms | 421 and 1,174 ms |
| Checkout, median and p95 | 30 and 100 ms | 378 and 1,027 ms |
| Checkout to confirmed, median and p95 | 1.6 and 2.7 s | 2.4 and 4.2 s |
| Orders confirmed | 1,287 | 2,166 |
| Popular product reserved | 500 of 500 | 500 of 500 |
| Units oversold | 0 | 0 |
| Any other difference between databases | 0 | 0 |

"Sent" includes the buyers' own requests, which come on top of the number asked for. In the second run all four cores were fully busy, and 19,227 further requests could not be sent in time. So about 2,800 a second is the limit of this machine with the load generator on it.

Stopping Kafka and the notification worker raised the right alerts, and they cleared after both were back.

## Known limits

- **The server was no faster than the 4-core development machine,** although it has 8 processors. We have not found out why. Cloud processors are often half a physical core each, but that is a guess until the dashboard of such a run is studied.
- **A freshly started system is slow.** Right after a restart, the same 3,000 requests/s gave a p95 of 3 seconds for the product list and 2 failed checkouts out of 1,047. Java needs a few minutes of traffic to reach full speed. Run the load test once after each deployment to warm it up.
- **Under overload, a few checkouts can get 503** when inventory takes longer than 3 seconds. They are safe to send again.
- **The load generator shares the server,** so the numbers are lower than the system could reach.
- **PostgreSQL, Kafka and Redis have no metrics of their own.** We see them through the services: open connections, waiting events and Redis failures.
- **Alerts are only shown,** not sent to anyone.
- **After a rebuild of the product list,** "age of the stock shown" is wrong for a few minutes, because it counts old events.

## Walkthrough notes

**How do you know nothing was oversold?** PostgreSQL refuses it by constraint, the dashboard shows it live, and the load test compares the stock with every single reservation.

**What breaks first at 10 times the load?** Most likely the processors. On the development machine, at the limit, all cores were busy, while the database pool had room. The first step is to run more copies of the catalog and inventory services on more machines. After that, one very popular product is limited by its single stock row.

**How do you follow one failed order?** Paste its ID in the dashboard. Each status change is there, with the reason and the time.

**Why not 100% of requests in the logs?** At 3,000 a second they would bury the useful lines and slow the system down. Metrics count them all.

## What the next phase needs to know

- Inside Docker's network, Prometheus answers at `http://prometheus:9090` and Loki at `http://loki:3100`. The copilot can query both.
- Metric names start with `flashsale_`. The alert rules are a good list of known problems.
- Sales speed for restock suggestions can come from orders in the checkout database, or from `OrderConfirmed` events, which are kept in full.
