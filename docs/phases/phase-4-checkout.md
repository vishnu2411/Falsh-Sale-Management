# Phase 4: checkout and payments

**Finished:** 24 December 2026, deployed the same day. **Requirements covered:** M3.

A buyer can now buy. Checkout turns a reservation into an order, a mock provider charges for it, and the order becomes `CONFIRMED`. When a payment fails or never comes, the stock goes back on sale. When money arrives too late, it is refunded.

## What was done

- **Checkout:** [Checkout](../../checkout-service/src/main/java/com/flashsale/checkout/Checkout.java) starts orders and finishes any that a crash or a silent provider left open.
- **The order's life:** [Orders](../../checkout-service/src/main/java/com/flashsale/checkout/Orders.java) holds every rule about what happens next.
- **Mock payments:** [MockPaymentProvider](../../checkout-service/src/main/java/com/flashsale/checkout/MockPaymentProvider.java) answers 0.2 to 2 seconds late. It declines 5%, loses 10% of first webhooks and sends 10% twice.
- **Webhook:** signed results now change the order.
- **Inventory:** [CommandListener](../../inventory-service/src/main/java/com/flashsale/inventory/CommandListener.java) sells or releases stock when checkout asks through Kafka.
- **Notifications:** they now work from real orders.

## Why it was done this way

```
PENDING_PAYMENT --paid--> PAID --stock sold--> CONFIRMED
       |                    |
       | declined           | stock gone
       | or 60 s passed     v
       +--> CANCELLED --> REFUNDING --> REFUNDED
                paid late
```

**One set of rules for all news.** Payments, timeouts and stock answers can arrive twice, late or together. Each one locks the order, looks at its status and acts only if the news fits. A second "paid" finds the order already paid and does nothing.

**One order per reservation.** The database allows a reservation only once in the orders table. When identical checkouts arrive together, one creates the order and the rest return it. The `Idempotency-Key` also points to the order, and reusing a key for another reservation returns 422.

**One charge per order.** The order ID is the provider's own idempotency key, so asking twice charges once.

**Stock stays held while paying.** Starting checkout extends the hold to 90 seconds, longer than the 60 seconds an order waits. It works once per reservation, so nobody can hold stock forever.

**A paid order gets every chance.** If the hold ran out anyway, for example during a long Kafka outage, inventory sells from what is left. Only when nothing is left is the customer refunded.

**A crash leaves nothing behind.** Every step is saved first. A job runs each second and requests missing payments, cancels unpaid orders and sends refunds.

## Trade-offs

| We chose | Instead of | What we gain | What we give up | Change it when |
| --- | --- | --- | --- | --- |
| One direct call from checkout to inventory | Learning about reservations from events | A checkout right after reserving always works | Checkout returns 503 while inventory is down. Browsing still works | Not planned |
| Confirming stock through Kafka | A second direct call | A paid order survives an inventory outage | A short `PAID` step before `CONFIRMED` | Not planned |
| Recognising repeats by the order's status | Storing every webhook ID | Also handles two different webhooks with the same news | Every rule must consider every status | Steps appear that can happen more than once |
| Refunding a late payment | Trying to buy the stock again for a cancelled order | Simple, and the customer was already told it was cancelled | A few sales | Late payments become common |
| The mock provider inside checkout | A service of its own | One container fewer | Separation by discipline: order code must not read its table | A real provider replaces it |
| Declining 5% by default | Always succeeding | The failure path really runs on the live site | About 1 purchase in 20 ends `CANCELLED` | Set `PAYMENT_DECLINED_SHARE=0` |

## Problems and races found

- **Expiry could cancel a reservation that was being paid for.** The sweep picks overdue reservations, then waits for a lock. If a checkout extended one meanwhile, PostgreSQL rechecked only part of the condition and the sweep expired it anyway. The time is now checked in both places. A test recreates this, and fails without the fix.
- **Payment against timeout.** A test sends both at the same moment, 25 times. The money always ends as either a sale or a refund.
- **Too many buyers gave 500 errors.** With 800 buyers, 19 requests found no free database connection. They now get 503 with `Retry-After`, and it did not happen in the final run.
- **Idle connections could close at the wrong moment.** Tomcat closes them after 20 seconds, but the edge may reuse one for up to 2 minutes, which risks a rare 502. Tomcat now waits longer. This was found by comparing settings, not by a failure.
- **A refund after a cancellation told the customer nothing.** Notifications allowed one "cancelled" message per order. A refund is now its own message.

## How to check it

```bash
mvn verify                                   # all tests
docker compose up -d --build --wait
python3 scripts/smoke.py http://localhost    # buys something and waits for CONFIRMED
```

## Results

Measured on 24 December 2026 on a 4-core, 15 GB cloud development machine, not on the deployed server. All 59 tests and all 24 smoke checks passed.

Each simulated buyer reserved, sent every checkout twice at the same moment, and waited for the order to end. The load generator ran on the same machine.

| Run | Orders | Confirmed | Units sold | Payments kept | Orders without a matching sale |
| --- | --- | --- | --- | --- | --- |
| 200 buyers | 1,480 | 1,405 | 1,405 | 1,405 | 0 |
| 800 buyers | 1,636 | 1,554 | 1,554 | 1,554 | 0 |
| 500 buyers for 300 units of one product | 319 | 300 | 300 | 300 | 0 |
| Checkout and inventory killed, Kafka stopped, during the sale | 605 | 571 | 571 | 571 | 0 |

The rest of the orders were declined payments. Their stock returned, and in the third run it was sold again.

With 200 buyers, checkout answered in 115 ms (median) and 342 ms (p95), and an order took 2.1 seconds from start to end. About half of that is the mock provider's delay.

On the deployed server, all 24 smoke checks passed on 24 December 2026. A purchase was confirmed 1.0 second after checkout.

## Known limits

- **About 80 to 90 orders per second on this machine.** The processor was shared by the load generator and every service, and profiling showed no single slow spot. Phase 6 measures the real server and tunes it.
- **With 800 buyers, orders took 6.9 seconds (median).** Phase 5 limits how many are let in at once.
- **The webhook body is our own guess.** The brief does not define it. We accept several common words for success and failure.
- **A timed-out payment is not cancelled at the provider.** If it succeeds later, we refund it.
- **After a first-ever start,** the product list took about 6 seconds to show the first reservation. After that it was well under a second.

## Walkthrough notes

**How do you prevent a double charge?** Three layers: one order per reservation, one charge per order ID, and a status check that ignores repeated results.

**What is the compensation?** For a declined or missing payment, release the stock. For money without stock, refund it.

**Why orchestration?** One class shows every state and what leads to it. With services reacting to each other, that logic would be spread over three of them.

**What if inventory dies after the payment?** The order waits as `PAID` and the command waits in Kafka. When inventory returns, it sells the stock and the order is confirmed.

**What was the hardest race?** The sweep expiring a reservation that a checkout had just extended. PostgreSQL's recheck after a lock wait covers only the outer condition, which is easy to miss.

## What the next phase needs to know

- `/api/checkout` returns 503 when inventory or the database is not available, and never sheds load with 429 yet.
- Limits in Phase 5 must not apply to `/api/payments/webhook`. A refused webhook delays a paid order.
- Letting a user past the waiting room must cover both reserving and checking out, or they lose the stock they hold.
