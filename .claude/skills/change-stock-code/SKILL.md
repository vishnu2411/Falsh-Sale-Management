---
name: change-stock-code
description: Rules and required tests for stock and reservation code. Use before changing reserve, confirm, release, expiry, stock tables or their SQL.
---

# Change stock code

One mistake here oversells, so follow this every time.

## Rules

- Take stock with one conditional update that checks the quantity in its `WHERE` clause. Never read the stock and then write it back.
- Treat zero rows updated as "sold out" or "someone else got there first", never as an error to retry blindly.
- A reservation leaves `HELD` once: to `CONFIRMED`, `RELEASED` or `EXPIRED`. The one exception is a paid order, which may turn `EXPIRED` into `CONFIRMED` if it can take the units again. Every transition checks the current state in its `WHERE` clause and changes the stock counts in the same transaction.
- Write the outbox event in that same transaction.
- Lock rows in one fixed order (stock row, then reservation) so transactions cannot deadlock.
- An `UPDATE` that waited for a lock rechecks only its outer `WHERE`, not a subquery. Repeat every condition that matters in the outer one.
- Use the database clock for expiry, not each service's clock.
- Do no network calls while a transaction is open.
- Redis may reject a request early. It may never approve one.

## Tests that must pass

Run these against real PostgreSQL:

- Many more buyers than units, all at once: reservations equal the stock exactly.
- Confirm and expire the same reservation at the same time: exactly one wins and the counts still add up.
- Release or confirm the same reservation twice: the second call changes nothing.
- After every test: `available + held + sold = initial stock`, and `available >= 0`.

If you find a new race, add a test that fails without the fix and describe the race in the phase write-up.
