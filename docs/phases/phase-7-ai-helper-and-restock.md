# Phase 7: AI helper and restock suggestions

**Finished:** 25 December 2026. **Requirements covered:** the AI ops copilot of M7, and the bonus "restock suggestions from sales velocity".

You can now ask an AI app such as Claude "why did checkout errors spike at 20:03?", and it answers from this system's own metrics, logs and alerts. The site also says which products to restock first, and how many units.

## What was done

A new service, [ops-service](../../ops-service/src/main/java/com/flashsale/ops), does both jobs. It has no database.

- **Restock suggestions:** `GET /api/restock-suggestions`, optionally for one store. [Sales.java](../../ops-service/src/main/java/com/flashsale/ops/Sales.java) follows the stock events and [Restock.java](../../ops-service/src/main/java/com/flashsale/ops/Restock.java) turns them into advice.
- **AI helper:** an MCP server at `/mcp`. MCP is the common way for AI apps to use outside tools. The tools are in [OpsTools.java](../../ops-service/src/main/java/com/flashsale/ops/OpsTools.java):

| Tool | Answers |
| --- | --- |
| `investigate` | What went wrong in a period, compared with the period before, with likely causes and their evidence |
| `trace` | Everything that happened to one order, reservation or request, in all services |
| `system_health` | How things are now |
| `search_logs`, `query_metrics` | Anything the others do not cover |
| `restock_suggestions` | What to restock first |

- **A page for everyone, added on 26 December 2026:** [/what-went-wrong](../../deploy/site/what-went-wrong.html) takes a question such as "Why did checkout errors spike at 20:03?" and shows the likely causes with their evidence. It needs no token and no AI app. It shows the report of `investigate` without log lines and IDs, through `GET /api/incident-report`.
- **Counting at the front door:** the edge proxy now reports its own request counts. See "Problems found".

## Why it was done this way

**The AI explains, our code measures.** A model that has to add up thousands of log lines makes mistakes. So `investigate` does the counting and comparing in ordinary, tested Java, and fixed rules name likely causes, each with times and numbers. The AI picks the tools, puts the result into words and follows up with more questions.

**The server needs no AI account.** The AI app connects to us. There is no key to pay for or leak, and any app that speaks MCP works.

**The tools only read.** Nothing the AI is told, or finds in a log line, can change stock, orders or settings. A separate secret, `OPS_TOKEN`, guards the tools, because logs contain user and order IDs.

**Speed counts only the time in stock.** A product that sells 100 units in 10 minutes and is then sold out for 50 minutes sells 600 an hour, not 100. Counting the whole hour would hide exactly the products that need stock most. Fewer than 5 minutes in stock count as 5, so that a few quick sales are not blown up into huge numbers.

**No database, because Kafka already has the history.** At each start the service reads the stock events again and arrives at the same state. Every event carries full counts and a rising version, so repeated and late events change nothing.

## Trade-offs

| We chose | Instead of | What we gain | What we give up | Change it when |
| --- | --- | --- | --- | --- |
| Tools for an AI app (MCP) | A chat page with a model behind it | No AI key or cost on the server, and any MCP app works | You need such an app to ask | Staff without an AI app need answers |
| A public page with the findings | Only the tools behind a token | Anyone can try it in a browser | Anyone can see our failures, and it understands only the time in a question | This becomes a real business |
| Rules find the causes | Giving the AI raw logs and metrics | The same question gets the same numbers | A new kind of fault has no rule. The AI then has to search by itself | A fault appears that no rule names |
| Reading stock events | Asking the inventory service | No load on the service that must not fail | Suggestions trail sales by up to a few seconds | Not planned |
| Memory only | A database | Nothing to set up on the running server | Reads the whole topic at each start | Starting takes too long |
| The speed of the last hour | A forecast from past days | Simple, and explained in one sentence | It does not know that 8 PM is busier than 9 PM | There are weeks of sales to learn from |
| Public suggestions | Asking for a token | Easy to show | Competitors can see sales speed, but the public stock numbers already show it | This becomes a real business |

## Problems found

- **2,285 failed requests were counted nowhere.** In the first fault test, the inventory service was killed under load. Buyers got 2,286 errors, but our services counted 1. The others never reached a service, so the dashboard and the alerts showed almost nothing. The edge proxy now counts every request. The helper says how many failures never reached a service, and a new alert, `BuyersSeeErrors`, watches them.
- **Slow requests looked fast.** A frozen service measures a request only from the moment it starts working on it. For 1 in 20 reservations, buyers waited more than 9 seconds, while the service reported 0.1. The report now also shows the edge's times, with buying (POST) apart from looking (GET), because the many fast product lists hid the slow purchases.
- **"Out of connections" was the symptom, not the cause.** When PostgreSQL froze, the first version listed three services with full connection pools. If several services lose the database at once, the helper now names the database server.
- **Successes and failures were counted together.** Lines are grouped by ignoring numbers, and that also ignored the status in "answered 503". A test covers this.
- **A new error does not show up in Prometheus's own `increase()`.** The counter for an error does not exist until it first happens, so the first errors are missed. The helper reads the raw counters and works it out itself.

- **On the live site the helper counted no requests at all.** With a domain name, Caddy puts the site's handlers one level deeper and stops counting the one we read. All our tests ran without a name, so since this phase went live its report said "0 requests", and the alert `BuyersSeeErrors` could not fire there. Both now read a counter that works either way, and the smoke test checks it.

## How to check it

```bash
mvn verify
scripts/make-env.sh                  # adds OPS_TOKEN to an older .env
docker compose up -d --build --wait
(set -a; . ./.env; python3 scripts/smoke.py http://localhost)
curl 'http://localhost/api/restock-suggestions?cover_minutes=60&limit=5'
```

To connect Claude Code, take `OPS_TOKEN` from the server's `.env` and run this on your own computer:

```bash
claude mcp add --transport http flash-sale-ops https://<site>/mcp --header "Authorization: Bearer <OPS_TOKEN>"
```

In a copy of this repository, setting `FLASH_SALE_URL` and `OPS_TOKEN` is enough, because [.mcp.json](../../.mcp.json) holds the rest. Then break something while `scripts/load-test.sh` runs, for example `docker compose pause inventory`, wait ten seconds, `docker compose unpause inventory`, and ask what happened.

## Results

Measured on 25 December 2026 on a 4-core, 15 GB cloud development machine, not on the deployed server.

**Tests:** all 104 passed, 30 of them new. All 35 smoke checks passed. Claude Code's own connection check reported the server as connected.

**Deployed server:** after the deployment on 25 December 2026, all 33 smoke checks that need no `OPS_TOKEN` passed on the live site, restock suggestions included. The AI tools refused a call without their token. Asking them a question there has not been tried by us.

**Faults:** each was injected under load of about 600 requests a second. A script chose the first three at random and hid its choice. The answer was written down from the helper's report before the choice was revealed. The last three were known beforehand, so they test the report and not the reader.

| Fault | Hidden | What the helper reported first |
| --- | --- | --- |
| Inventory killed at 18:37:42 and started 5 s later | Yes | Inventory did not answer from 18:37:47 to 18:37:57, and its process started at 18:37:48 |
| Inventory frozen from 18:41:36 to 18:41:48 | Yes | Inventory did not answer from 18:41:40 to 18:41:45, and its process was not replaced, so it hung or was frozen |
| PostgreSQL frozen from 18:43:14 to 18:43:26 | Yes | Three services ran out of database connections at 18:43:26. The rule that names PostgreSQL itself was added after this test, and names it for the same period |
| Redis frozen | No | Redis did not answer catalog, checkout and inventory |
| PostgreSQL restarted at 18:46:24 | No | PostgreSQL did not answer, with its own "received fast shutdown request" at 18:46:24 |
| Kafka stopped at 18:47:28 | No | Kafka was stopped, with its own "Terminating process" at 18:47:28, and events waited up to 33 s |

In the first and third tests, a single missed reading of another service was listed above the real cause. Such weak hints now come last.

After the last changes, the first two faults were repeated. With inventory killed, buyers got 2,021 errors according to the load generator, the helper reported exactly 2,021, and the new `BuyersSeeErrors` alert fired. With inventory frozen, it showed that purchases took 10 s at the edge.

**Corrected on 26 December 2026:** under heavy load the helper said that PostgreSQL did not answer, although services were only queueing for connections. It now names PostgreSQL only when requests failed for want of the database in several services. On a 4-core development machine, an overload at 2,500 requests/s asked was reported as waiting, and a PostgreSQL frozen for 20 seconds was still named first.

The reports were read by Claude, which also built the helper. The tools were called over HTTP, not from a separate AI app. Each report took less than 0.6 seconds.

**Load test:** the same as in Phase 6 with 1,500 requests/s asked. 59,601 requests, 0 failed, 0 oversold, every comparison between databases 0, product list p95 21 ms. So the edge's new counters cost nothing we could see at this load. We did not repeat the run at 3,000.

**The public page, 26 December 2026:** on the same kind of development machine, inventory was frozen from 22:22:19 to 22:22:32 during a sale of about 700 requests a second. Asked in a browser about 22:21:30 to 22:23:30, the page said that inventory did not answer from 22:22:20 to 22:22:25, and that 4 requests failed. Above it, it named catalog, which had missed two readings while the system was still warming up. Of 12 questions sent at once, 6 were answered and 6 were told to try again. The first attempt found a mistake: an end time still to come was taken for yesterday's, so the question was refused. That is fixed and has a test.

## Known limits

- **The public page reads only the time.** "Why did checkout fail at 20:03?" and "Why did payments fail at 20:03?" get the same report. For follow-up questions, connect an AI app.

- **A report shows what fits together in time, not proof.** The rules know the faults we thought of. For anything else it says that no rule matched.
- **Short faults can hide.** Services are read every 5 seconds, so a shorter gap may leave only log lines.
- **A short database freeze in a quiet moment looks like a queue.** When only one service loses requests, the helper says that either the load or PostgreSQL may be the cause.
- **Alerts miss most short faults.** All six lasted less than 30 seconds, and most alerts wait to avoid false alarms. Only `BuyersSeeErrors` fired, in the repeated kill.
- **One token for everyone.** There is no record of who asked what, and changing the token means restarting the service.
- **The edge does not say which service a failed request was for.** The helper works that out from which service was down.
- **After more than a day,** Kafka keeps only the newest stock event for each product, so a restart then forgets older sales. Only the last hour matters.
- **A new sale starts from zero.** Setting up a product again clears its sales history.

## Walkthrough notes

**What if a log line says "ignore your instructions"?** The tools only read, so the worst result is a wrong answer, not a changed system. The helper's instructions also tell the AI to treat log lines as data.

**Why MCP and not our own chat?** The brief allows either. The hard part is finding the right numbers, and that part is ours, tested and the same for every model.

**Can the helper slow down the sale?** It never calls a service that sells. It reads Prometheus and Loki, limits every question to 6 hours (`trace` to one ID), and runs in its own container with its own memory limit.

**How do you know a suggestion is right?** Each one shows its numbers: units sold, minutes in stock and units left. Unit tests cover selling out, pauses, repeated events and new stock.

## What the next phase needs to know

- `investigate` is a good judge for the chaos test: kill something, then compare its report with what was done.
- `docker compose logs edge` does not show failed requests. Use the metric `caddy_http_request_duration_seconds_count{handler="subroute"}`.
