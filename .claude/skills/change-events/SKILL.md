---
name: change-events
description: Rules for Kafka events, the outbox and consumers. Use before adding or changing an event, topic, producer, consumer, replay or dead-letter handling.
---

# Change events

## Publishing

- Insert the event into the service's outbox table in the same transaction as the state change. Only the relay sends to Kafka.
- Key stock events by store and product, so Kafka keeps them in order for each product.
- Only one relay may be active per outbox. Two relays can publish one product's events out of order.
- Mark a row as published after Kafka acknowledges it. A crash in between sends it again, and consumers must cope.

## Event shape

- Every event has a unique event ID, type, schema version, time, correlation ID and key.
- Stock events also carry a version that rises with every change to that store and product. One event may cover several changes, so versions can skip numbers.
- Update the event's JSON Schema in the same commit. Adding an optional field is safe. For anything else, create a new schema version and keep reading the old one, because replay will meet old events.

## Consuming

- Record the event ID in the same transaction as its effect, and skip IDs already seen.
- The read model needs no IDs. It ignores an event whose version is not higher than the stored one.
- Commit the Kafka offset after the database commit, never before.
- Use the shared handling in `EventErrors`. A bad event goes to the dead-letter topic at once, an outage is retried until it ends, and anything else gets three tries. A bad event must not block the partition forever.
- Every listener also reads `Topics.OWN_REPLAYS`. Never send a set-aside event back to its original topic: in the compacted stock topic it would become the newest.
- A replay must not repeat outside effects such as notifications.

## Tests that must pass

- Deliver the same event twice: one effect.
- Deliver an old event after a newer one: the newer state stays.
- Empty the read model and replay: the result matches inventory.
