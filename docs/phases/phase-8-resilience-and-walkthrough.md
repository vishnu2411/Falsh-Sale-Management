# Phase 8: resilience and walkthrough

**Finished:** 25 December 2026. **Requirements covered:** the two "good to have" items, G1 (chaos test) and G2 (dead-letter queue with a replay tool).

One command kills every part of the system in the middle of a sale and proves that nothing was lost. Another shows the events that a service could not handle and gives them to it again.

## What was done

- **Chaos test:** [scripts/chaos-test.sh](../../scripts/chaos-test.sh) lets buyers shop, kills one part after another without warning, starts each again and measures how long it takes to catch up.
- **Consistency check:** [scripts/check-consistency.sh](../../scripts/check-consistency.sh) compares the databases with each other. The load test had this built in. Now both tests share it, it also checks unsent events and customer messages, and it fails if any number is wrong.
- **Replay tool:** [scripts/dead-letters.py](../../scripts/dead-letters.py) lists, replays or discards set-aside events. Each service does the work itself, in [DeadLettersEndpoint.java](../../common/src/main/java/com/flashsale/common/DeadLettersEndpoint.java).
- **Walkthrough:** [docs/walkthrough.md](../walkthrough.md) explains the system and answers the brief's questions.

## Why it was done this way

**Killed, not stopped.** The parts get SIGKILL, like a crash. They have no chance to finish their work or save anything.

**The databases are the judges.** After the kills, every sale must match an order, every payment a confirmed order, the shown stock the real stock, and every finished order must have told its customer the right thing.

**Replays go only to the service that failed.** Sending an event back to its original topic is the obvious way, and it is wrong here. Kafka keeps only the newest stock event of each product after a day. An old event sent again would become "the newest", and a later rebuild of the product list would believe it. So each service has a small topic of its own, such as `catalog.replays.v1`.

**Replaying is safe at any time.** Consumers already ignore repeats and old versions. If newer stock has arrived meanwhile, the old event changes nothing. If the cause is not fixed yet, the event comes back to the list.

## Trade-offs

| We chose | Instead of | What we gain | What we give up | Change it when |
| --- | --- | --- | --- | --- |
| A script that kills containers | A chaos tool such as Chaos Mesh | Nothing to install, easy to read | Only crashes, no slow networks or full disks | The system runs on several machines |
| A replay topic for each service | Sending events back to the original topic | Others are not disturbed, and rebuilds stay correct | One more topic per service | Not planned |
| A person starts a replay | Automatic retries later | Nothing fails over and over unnoticed | Someone has to look. The `BadEvents` alert says when | Set-aside events become common |
| Replaying all of a service's events | Choosing single ones | A simple tool | Hopeless ones come back until they are discarded | The list gets long |

## Problems and races found

- **Looking at set-aside events made them disappear.** Kafka's reader saves its position when it closes, unless told not to. Listing the events therefore marked them as handled. The test for the tool caught it before it was ever used.
- **The consistency check sometimes reported thousands of errors that did not exist.** One command inside it read the input of another, but only now and then. We found it by damaging one row on purpose and getting 3,179 instead of 1. It then gave the right answer 30 times in a row.
- **The system itself needed no fix.** Both full chaos runs ended with every check at 0.

## How to check it

```bash
mvn verify
docker compose up -d --build --wait
scripts/chaos-test.sh                 # about 4 minutes. Or name the parts: scripts/chaos-test.sh notifications
scripts/dead-letters.py               # what is waiting, normally nothing
```

To see the replay tool work, send something unreadable and list it:

```bash
echo 'demo|not json' | docker compose exec -T kafka /opt/kafka/bin/kafka-console-producer.sh \
  --bootstrap-server localhost:9092 --topic checkout.orders.v1 --property parse.key=true --property 'key.separator=|'
scripts/dead-letters.py
scripts/dead-letters.py replay notifications     # it fails again and comes back
scripts/dead-letters.py discard notifications
```

## Results

Measured on 25 December 2026 on a 4-core, 15 GB cloud development machine, not on the deployed server. About 300 requests and 20 new buyers a second were asked for.

| Killed | Dead for | Healthy again after | New orders meanwhile | Customers waiting for news then | All told after |
| --- | --- | --- | --- | --- | --- |
| Notification worker | 9 s | 11 s | 381 | 380 | 8 s |
| Catalog | 8 s | 11 s | 395 | 2 | 5 s |
| Inventory | 9 s | 10 s | 3 | 0 | 3 s |
| Checkout | 9 s | 11 s | 2 | 3 | 3 s |
| Kafka | 9 s | 29 s | 291 | 5 | 3 s |
| Redis | 8 s | 5 s | 282 | 13 | 6 s |
| PostgreSQL | 9 s | 3 s | 197 | 37 | 4 s |

"All told" means at most 5 customers were still waiting, because new orders keep coming. A few seconds are used up by the measuring itself.

**The first row is the brief's test.** The notification worker died, buyers placed 381 more orders, and 8 seconds after it was back their messages had been sent, each once.

**Afterwards, all eight consistency checks were 0:** nothing oversold, no order without its sale, no payment without its order, no event unsent, no customer untold.

**Buyers did see errors.** 9.7% of requests failed over the whole run. By the edge proxy's count, none failed while the notification worker, Kafka or Redis was down. While inventory was down, only buying failed and the product lists kept working.

**Deployed server:** after the deployment on 25 December 2026, all 33 smoke checks that need no `OPS_TOKEN` passed on the live site. The chaos test has not been run there.

**Tests:** all 106 passed, 2 of them new. All 35 smoke checks passed. The load test, with 1,500 requests/s asked, had 0 failed requests out of 59,646 and every check at 0.

## Known limits

- **One copy of each part.** While a part is dead, whatever it does stops. Two copies would hide most of these crashes from buyers.
- **A lost disk is not covered.** The kills keep the disks. Kafka and PostgreSQL each have a single copy and no backup.
- **Restarts are slow for Java,** about 10 seconds here, and longer on a busy machine: 34 seconds for the notification worker in the first run.
- **The replay tool shows at most 50 events per service,** although it replays all of them.
- **The chaos test disturbs real buyers.** Do not run it on the live site during an evaluation.

## Walkthrough notes

The full list is in [docs/walkthrough.md](../walkthrough.md).

**What happens to messages when a consumer dies?** Its position in Kafka moves only after its work is saved. After a restart it continues from there. An event may be handled twice, and the second time changes nothing.

**Why was nothing lost when Kafka died?** Events wait in each service's outbox table, saved together with the change. The relay sends them once Kafka is back.

**Why did orders continue without Kafka?** Reserving and checking out need only PostgreSQL. The confirmation waits.

## What comes next

This was the last planned phase. Worth doing before a real sale: a second server, backups, and a real payment provider.
