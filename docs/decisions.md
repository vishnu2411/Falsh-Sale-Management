# Decision log

Each entry says what we chose, what we gave up and when we would change our mind. **Decided** means the project owner chose it. **Working choice** means it follows from the plan and can still be changed cheaply.

Performance statements here are expectations unless they link to a measurement.

| # | Decision | Status |
| --- | --- | --- |
| 1 | Java and Spring Boot | Decided |
| 2 | Apache Kafka | Decided |
| 3 | PostgreSQL | Decided |
| 4 | PostgreSQL decides stock, not Redis | Working choice |
| 5 | Redis for caching, limits and the waiting room | Working choice |
| 6 | Spring MVC with virtual threads | Working choice |
| 7 | Spring JDBC, not JPA | Working choice |
| 8 | Checkout orchestrates the saga | Working choice |
| 9 | A polling outbox relay | Working choice |
| 10 | One server with Docker Compose | Decided: free hosting only |
| 11 | Restock suggestions as the bonus | Decided |
| 12 | One repository, one write-up per phase | Decided: write-ups |
| 13 | Signed user tokens, checked by each service | Working choice |
| 14 | Stock events carry full counts | Working choice |
| 15 | One edge proxy with a list of public paths | Working choice |
| 16 | Group simultaneous reservations of one product | Working choice |
| 17 | Hold stock for 2 minutes and sweep every second | Working choice |
| 18 | At-least-once events, made harmless by consumers | Working choice |
| 19 | Compact the stock topic | Working choice |
| 20 | Retry outages forever, set bad events aside | Working choice |
| 21 | One direct call between services | Working choice |
| 22 | Late money is refunded, paid orders may retake stock | Working choice |
| 23 | The mock payment provider lives inside checkout | Working choice |

## 1. Java and Spring Boot

**Instead of:** Go, TypeScript, Python, Rust.
**Why:** The most mature Kafka and transaction libraries, and it is the owner's choice for a project they must explain.
**We give up:** Memory and startup time. Go would run the same services in much less memory, which matters on one server.

## 2. Apache Kafka

**Instead of:** Redpanda, RabbitMQ, Redis Streams, Amazon SQS.
**Why:** The brief needs ordering per product and replay. Kafka gives both: events with the same key stay in order, and consumed events remain in the log.
**We give up:** RabbitMQ's simpler retries and routing, and Redpanda's smaller footprint. We run one broker, so Kafka itself is not highly available. While it is down, events wait in the outbox.

## 3. PostgreSQL

**Why:** Stock, reservation and event can be saved in one transaction.
**We give up:** Easy horizontal scaling. One server holds a separate database per service, so a PostgreSQL failure affects them all.
**Change it when:** One server cannot keep up. Inventory can then be split by store, because no reservation spans two stores.

## 4. PostgreSQL decides stock, not Redis

**Instead of:** A Redis script as the source of truth, or a distributed lock.
**Why:** With its usual once-a-second disk sync, Redis can lose about a second of writes in a crash. Lost reservations mean overselling. Redis also cannot share a transaction with the outbox.
**We give up:** Speed on one very popular product, because buyers queue for one database row. Decision 16 reduces that cost.

## 5. Redis for caching, limits and the waiting room

**Instead of:** Memory inside each service.
**Why:** Several instances can share it, and losing it costs speed, not correctness.
**We give up:** One more system to run, and rules for when it is down.

## 6. Spring MVC with virtual threads

**Instead of:** Spring WebFlux.
**Why:** It handles many waiting requests with ordinary code that is easier to debug and explain.
**We give up:** WebFlux's built-in backpressure. Virtual threads make waiting cheap, so we must limit work in progress ourselves or the database is overwhelmed.

## 7. Spring JDBC, not JPA

**Why:** The SQL that protects stock stays visible. JPA's cached objects make it easy to write back an old value.
**We give up:** Generated queries and some convenience, so more SQL by hand.

## 8. Checkout orchestrates the saga

**Instead of:** Services reacting to each other's events, or a workflow engine such as Temporal.
**Why:** One table shows where every order is and when it times out.
**We give up:** Looser coupling. Checkout has to know every step.

## 9. A polling outbox relay

**Instead of:** Debezium reading the database log.
**Why:** One less heavy system on a small server.
**We give up:** A short delay before each event is sent, and some constant database polling.

## 10. One server with Docker Compose

**Instead of:** Kubernetes or managed cloud services.
**Why:** Hosting has to be free, and the brief gives no extra marks for more servers.
**We give up:** High availability. If the server fails, everything fails.

## 11. Restock suggestions as the bonus

**Instead of:** Fulfilling from the nearest store, or Kubernetes manifests.
**Why:** It only reads events, so it cannot damage the purchase path.
**We give up:** Nearest-store fulfilment, which customers would notice more.

## 12. One repository, one write-up per phase

**Why:** One command can build and run everything, and each phase's reasoning is written while it is fresh.
**We give up:** Separate release cycles per service. Service boundaries depend on discipline and separate databases.

## 13. Signed user tokens, checked by each service

**Instead of:** Sessions in a database, or a separate login service.
**Why:** Checking a token needs no lookup and no call to another service, which matters most during the spike.
**We give up:** Cancelling a token early. All services also share one signing key, so a leak from any of them exposes them all.
**Change it when:** Real customers use the system. Then a login service should hold a private key, and the others only a public one.

## 14. Stock events carry full counts

**Instead of:** Events that say only what changed, such as "minus one".
**Why:** The newest event alone gives the right answer, so a repeated or missed event cannot make the catalog drift.
**We give up:** Slightly larger events. Sales velocity has to come from order events.

## 15. One edge proxy with a list of public paths

**Instead of:** Exposing each service, or a gateway written in Spring.
**Why:** HTTPS is automatic, and anything not listed stays private, health and metrics pages included.
**We give up:** A new endpoint needs a second change, in `deploy/Caddyfile`. Rate limits per user have to live in the services.

## 16. Group simultaneous reservations of one product

**Instead of:** One transaction per buyer.
**Why:** Buyers of a popular product all need the same row, and each transaction holds it while the disk confirms the write. On the development machine, grouping raised one product from about 540–620 to about 4,000–4,200 reservations per second. See the [Phase 2 results](phases/phase-2-inventory.md#results).
**We give up:** Simplicity. A database error also fails everyone in the group, up to 200 buyers. When 10,000 requests are waiting, new ones get 429.
**Change it when:** The simple version is fast enough. `RESERVATION_MAX_BATCH=1` turns grouping off.

## 17. Hold stock for 2 minutes and sweep every second

**Instead of:** A longer hold, or a timer per reservation in Redis or Kafka.
**Why:** Abandoned units return while the sale is still on. A sweep in the database survives restarts and changes the stock in the same transaction.
**We give up:** Units return up to about a second late, and a slow payer can lose theirs.
**Change it when:** Real payments regularly take longer than 2 minutes.

## 18. At-least-once events, made harmless by consumers

**Instead of:** Kafka transactions for exactly-once delivery.
**Why:** Kafka transactions do not include our PostgreSQL databases, so consumers would need protection anyway. The catalog compares versions, and notifications rely on a unique row per order.
**We give up:** Simplicity in consumers. Each new one needs its own answer to "what if this arrives twice?".

## 19. Compact the stock topic

**Instead of:** Keeping every stock event forever, or deleting them after a set time.
**Why:** Compaction keeps the newest event for each product, and each one holds full counts. The read model can be rebuilt however old the data is.
**We give up:** Detailed stock history after a day. Order and reservation events are kept in full, and sales velocity comes from those.

## 20. Retry outages forever, set bad events aside

**Instead of:** The same number of tries for every failure.
**Why:** During a database outage every event fails. A fixed limit would push good events into the dead-letter topic. An unreadable event will never succeed, so retrying it only delays the others.
**We give up:** Progress during an outage. The product list stays available but gets older.
**Change it when:** Consumers depend on something that fails for only some events.

## 21. One direct call between services

**Instead of:** Only events, or direct calls for every step.
**Why:** Checkout must know at once whether a reservation is open and belongs to the caller. It passes on the user's own token, so inventory checks the owner itself. Every later step goes through Kafka and survives an outage.
**We give up:** Checkout does not work while inventory is down. It answers 503, and browsing carries on.

## 22. Late money is refunded, paid orders may retake stock

**Instead of:** Always refunding, or always trying to sell again.
**Why:** While an order is still open, the customer expects the goods, so inventory sells from what is left even if the hold ran out. Once an order is cancelled, the customer has been told, so a late payment is returned.
**We give up:** Sales from late payments. An expired reservation can also become confirmed, which is one more rule to remember.

## 23. The mock payment provider lives inside checkout

**Instead of:** A separate service.
**Why:** It needs little code, and it still calls the public webhook over HTTP with a signature. Checkout knows it only through a small interface.
**We give up:** Real separation. It shares checkout's database and stops when checkout stops.
**Change it when:** A real provider is connected.

## 24. Carry on when Redis fails

**Instead of:** Refusing requests until it is back.
**Why:** Redis only saves work. PostgreSQL decides stock, and the queue limits inside each service still protect it.
**We give up:** Per-user limits and the waiting room during the outage.
**Change it when:** Abuse becomes a bigger risk than an outage.

## 25. Limit by user, generously

**Instead of:** Limiting by network address, or setting tight limits.
**Why:** Many shoppers, and all of a test's traffic, can come from one address. 100 requests at once and then 20 a second is far more than a person sends, and still stops a script.
**We give up:** Protection against someone with many accounts.
**Change it when:** Phase 6 shows what the real server can take.

## 26. The waiting room opens by itself, and clients ask again

**Instead of:** Marking flash products by hand, or holding a connection open for everyone waiting.
**Why:** Any product can become the popular one. A waiting person costs one small entry in Redis. The answer is an ordinary 429 with `Retry-After`, which fits the fixed API.
**We give up:** A reaction before the crowd arrives, and a live queue display.

## 27. Cached lists carry a change number

**Instead of:** Deleting the cached list on each change, or only letting it expire.
**Why:** After a delete, a slow reader can put the old list back. With a number, an old list is recognised and ignored.
**We give up:** One more small value per store, and a new read after each batch of changes.

## 28. Prometheus, Loki and Grafana on the same server

**Instead of:** A hosted monitoring service, or Elasticsearch and Kibana.
**Why:** It is free, needs no account and starts with the rest of the system. Loki uses far less memory than Elasticsearch.
**We give up:** Monitoring when the server itself is down.
**Change it when:** There is a second server to put it on.

## 29. Correlated logs without tracing

**Instead of:** OpenTelemetry traces.
**Why:** One ID already follows an order through HTTP, Kafka and the webhook. Metrics show which step is slow.
**We give up:** The timing of each step inside a single request.
**Change it when:** Metrics cannot explain a slow request.

## 30. The dashboard needs a password

**Instead of:** Opening it to everyone.
**Why:** The logs hold user and order IDs, and anyone could send heavy queries during a sale. `GRAFANA_PUBLIC=true` opens it when wanted.
**We give up:** A link that anyone can open.

## 31. One database read per store at a time

**Instead of:** Every request reading for itself when the cache has no fresh list.
**Why:** Under load, a short Redis pause sent everyone to the database and used up its connections. Waiting for the read that is already running costs almost nothing.
**We give up:** A few milliseconds of freshness for those who waited.

## 32. The AI helper is a set of tools, not a chat

**Instead of:** A chat page that sends logs to a paid model.
**Why:** An AI app connects to our MCP server and brings its own model. The server needs no AI key, and it costs nothing.
**We give up:** Answers for someone without an AI app.

## 33. Our code finds the causes, the AI explains them

**Instead of:** Letting the AI read raw logs and metrics.
**Why:** Counting and comparing in code gives the same numbers every time and can be tested. The raw tools are still there for follow-up questions.
**We give up:** Naming a kind of fault that no rule describes.
**Change it when:** A real fault is reported as "no rule matched".

## 34. The helper only reads, and has its own token

**Instead of:** Letting it restart services or replay events, or reusing shoppers' tokens.
**Why:** Text in a log could try to steer the AI. Without any tool that changes something, that can do no harm. Logs hold user IDs, so a shopper's token must not open them.
**We give up:** Fixing a problem from the same conversation.

## 35. Restock advice from stock events, kept in memory

**Instead of:** Asking inventory, or a new database fed by order events.
**Why:** Stock events hold both the sales and the times when a product was sold out. The speed counts only the time in stock, otherwise the products that sell out fastest would look slow. Kafka holds the history, so a restart rebuilds it.
**We give up:** A long history, and a fast start once the topic is very large.
**Change it when:** Advice should learn from earlier days.

## 36. The edge proxy counts requests

**Instead of:** Trusting only what services count.
**Why:** When a service is down, its failures are counted by nobody else. In a test, buyers got 2,286 errors and our services had counted 1.
**We give up:** A little work for each request.

## 37. Set-aside events go back only to the service that failed

**Instead of:** Sending them to the topic they came from.
**Why:** Other services have already handled them. In the compacted stock topic, an old event sent again would become the newest one, and a later rebuild would show wrong stock.
**We give up:** One more small topic per service.

## 38. The chaos test kills, and the databases judge

**Instead of:** Stopping parts politely, or trusting logs and metrics.
**Why:** A kill leaves no time to tidy up, like a real crash. Metrics can miss what was lost, but a comparison of all databases cannot.
**We give up:** Slow networks and full disks are not tested.

## 39. Rules, SQL and events in separate classes

**Instead of:** One class for each subject that holds all three, as in the first eight phases.
**Why:** The rules of an order or a reservation can now be read without the SQL around them. Each table has one class with every statement that touches it, so locks are easy to review.
**We give up:** Following one request means opening more files.

## 40. The build checks the code style

**Instead of:** Relying on reviews, or a formatter that rewrites every file.
**Why:** `mvn verify` refuses long lines, unused imports, unclear names and methods that are too long or have too many branches. The rules are few and in `checkstyle.xml`.
**We give up:** A few seconds for each build. Checkstyle does not judge the design.

## 41. The findings of the AI helper are public, the logs are not

**Instead of:** Only the tools behind `OPS_TOKEN`, or a chat page with a model behind it.
**Why:** People without an AI app or our token could not try the helper at all. The page `/what-went-wrong` shows the same report, worked out by the same rules. It leaves out log lines, IDs and network addresses. At most two reports are made at once, so visitors cannot slow down the sale.
**We give up:** Privacy about our failures, and real conversation: the page understands only the time in a question.
