# Events

Services tell each other what happened through Kafka. Each event is saved in the sender's outbox in the same database transaction as the change it describes, then sent by a relay.

Each consumer also has its own dead-letter topic, such as `catalog.dead-letters.v1`, for events it cannot handle. `scripts/dead-letters.py` gives them to that consumer again, through a topic such as `catalog.replays.v1` that nobody else reads.

| Topic | Key | Events | Sent by | Read by |
| --- | --- | --- | --- | --- |
| `inventory.stock.v1` | `store_id:product_id` | [StockChanged](stock-changed.schema.json) | Inventory | Catalog, restock suggestions |
| `checkout.commands.v1` | `store_id:product_id` | [ConfirmReservation](confirm-reservation.schema.json), [ReleaseReservation](release-reservation.schema.json) | Checkout | Inventory |
| `inventory.reservations.v1` | `store_id:product_id` | [ReservationConfirmed](reservation-confirmed.schema.json), [ReservationConfirmRejected](reservation-confirm-rejected.schema.json), [ReservationReleased](reservation-released.schema.json) | Inventory | Checkout |
| `checkout.orders.v1` | `order_id` | [OrderConfirmed](order-confirmed.schema.json), [OrderCancelled](order-cancelled.schema.json) | Checkout | Notification worker |

## Rules every event follows

- **At least once.** An event can arrive twice. Consumers must make repeats harmless: the catalog compares `version`, and others record `event_id`.
- **Ordered per key.** Kafka keeps events with the same key in order. There is no order between keys.
- **`StockChanged` carries full counts, not a difference.** Missing or repeating one cannot make the read model drift, and `version` stops an old event from replacing a newer one.
- **One `StockChanged` can cover many reservations.** Inventory saves a group of them in one transaction and announces the result once.
- **Adding an optional field is safe.** Any other change needs a new `schema_version`, and consumers keep reading the old one because replay will meet it.

## Example

```json
{
  "event_id": "0b0f2b1e-6a55-4a0e-9a53-0f5a1c1f7f10",
  "type": "StockChanged",
  "schema_version": 1,
  "occurred_at": "2026-12-24T14:30:00Z",
  "correlation_id": "demo-1",
  "key": "store-1:product-1",
  "data": {
    "store_id": "store-1",
    "product_id": "product-1",
    "initial": 100,
    "available": 99,
    "held": 1,
    "sold": 0,
    "version": 2,
    "reason": "reserved"
  }
}
```
