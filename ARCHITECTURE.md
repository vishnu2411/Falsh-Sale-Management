# Architecture

How the system is built and why. The [walkthrough](docs/walkthrough.md) tells the same story for a talk, and the [decision log](docs/decisions.md) has every choice in detail.

## Diagram

```mermaid
flowchart LR
  buyer([Buyers]) --> edge[Edge proxy]
  staff([Staff with an AI app]) --> edge
  edge -->|product lists| catalog[Catalog]
  edge -->|reserve| inventory[Inventory]
  edge -->|checkout, orders, webhook| checkout[Checkout]
  edge -->|restock advice, incident report, AI tools| ops[Operations]
  checkout -->|hold for payment| inventory
  catalog --- cdb[(catalog)]
  inventory --- idb[(inventory)]
  checkout --- odb[(checkout)]
  notifications[Notifications] --- ndb[(notifications)]
  inventory -->|stock changes, answers| kafka{{Kafka}}
  checkout -->|commands, finished orders| kafka
  kafka --> catalog
  kafka --> inventory
  kafka --> checkout
  kafka --> notifications
  kafka --> ops
  catalog -.-> redis[(Redis)]
  inventory -.-> redis
  checkout -.-> redis
```

Dotted lines are optional: Redis only makes things faster, and the system sells correctly without it. Prometheus, Loki and Grafana collect metrics and logs from every part, and the operations service reads them.

## Services

| Service | Does | Owns |
| --- | --- | --- |
| [Catalog](catalog-service) | Serves product lists from its own read model and cache. Never calls inventory | `product_view` |
| [Inventory](inventory-service) | Decides who gets a unit. Reserves, confirms, releases and expires | `stock`, `reservation` |
| [Checkout](checkout-service) | Runs an order from reservation to payment to confirmation, and undoes it when a step fails. Holds the mock payment provider | `orders`, `checkout_key`, `mock_payment` |
| [Notifications](notification-worker) | Tells each customer the outcome once | `notification` |
| [Operations](ops-service) | Suggests what to restock, explains incidents, offers read-only tools to AI apps | No database |

The HTTP API is in [contracts/openapi.yaml](contracts/openapi.yaml), and the events with their topics and keys are in [contracts/events](contracts/events/README.md).

## An order, step by step

```mermaid
stateDiagram-v2
  [*] --> PENDING_PAYMENT: checkout
  PENDING_PAYMENT --> PAID: payment succeeded
  PENDING_PAYMENT --> CANCELLED: declined or no payment in time
  PAID --> CONFIRMED: inventory sold the units
  PAID --> REFUNDING: units are gone
  CANCELLED --> REFUNDING: money came too late
  REFUNDING --> REFUNDED
  CONFIRMED --> [*]
  CANCELLED --> [*]
  REFUNDED --> [*]
```

Checkout leads this saga. It asks inventory through Kafka to confirm or release the units. Every step checks the current state first, so a repeated webhook or event changes nothing.

## Data model

Each service has its own PostgreSQL database and reads no other. IDs that cross a database border, such as `orders.reservation_id`, are plain values without a foreign key.

```mermaid
erDiagram
  stock ||--o{ reservation : "inventory database"
  orders ||--|{ checkout_key : "checkout database"
  stock {
    text store_id PK
    text product_id PK
    int initial
    int available "never negative"
    int held
    int sold
    bigint version "rises with each change"
  }
  reservation {
    uuid id PK
    text store_id FK
    text product_id FK
    text user_id
    int qty
    text status "HELD, CONFIRMED, RELEASED, EXPIRED"
    timestamptz expires_at
  }
  orders {
    uuid id PK
    uuid reservation_id UK "one order per reservation"
    text user_id
    int qty
    text status
    text cancel_reason
    text correlation_id
  }
  checkout_key {
    text user_id PK
    text idempotency_key PK
    uuid order_id FK
  }
  mock_payment {
    uuid order_id PK "one charge per order"
    text outcome
    timestamptz delivered_at
    timestamptz refunded_at
  }
  product_view {
    text store_id PK
    text product_id PK
    int stock
    bigint version "older events are ignored"
  }
  notification {
    text order_id PK
    text kind PK "one message of each kind"
    uuid event_id UK
  }
```

Inventory and checkout also have an `outbox` table: events waiting to be sent, saved in the same transaction as the change they describe. The full definitions are the migrations in each service's `src/main/resources/db/migration`.

**The database itself forbids an oversell.** `stock` has the constraints `available >= 0` and `available + held + sold = initial`. A bug that breaks the arithmetic fails there instead of selling a unit that does not exist.

## How the hard parts work

| Problem | Answer |
| --- | --- |
| Thousands want the last units | One conditional `UPDATE` takes stock only if enough is left. Simultaneous requests for one product are saved in groups |
| A buyer never pays | A reservation is held for 2 minutes. A job then returns the units, with a check that a checkout has not just extended it |
| A request is sent twice | `Idempotency-Key`, one order per reservation and one charge per order, all enforced by unique keys |
| A crash between saving and sending | The outbox. A relay sends what is saved, in order for each product |
| An event arrives twice or late | Consumers compare `version` or the current state, and ignore what is old |
| An event cannot be handled | It is set aside in a dead-letter topic, and [a tool](scripts/dead-letters.py) replays it |
| Too many buyers | Limits per user, a waiting room for a crowded product, and a cap on waiting requests. All answer 429 with `Retry-After` |
| Inventory is slow or down | Product lists still come from the catalog's own copy |

## Trade-offs

| We chose | Instead of | We gain | We give up |
| --- | --- | --- | --- |
| PostgreSQL decides stock | Counting in Redis | Stock, reservation and event are saved together, and a crash loses none | Speed for one very popular product, limited by its single row |
| Kafka | RabbitMQ or Redis Streams | Order per product, and replay after a mistake | Memory, and more to learn |
| A product list that follows events | Asking inventory for each list | It stays up and fast when inventory does not | A list can be about a second old. Reserving then answers 409 |
| Checkout leads the saga | Services reacting to each other's events | The whole flow is in one place | Checkout knows about inventory |
| One direct call, checkout to inventory | Events only | An expired reservation is refused at once | Checkout needs inventory to start an order |
| Explicit SQL | JPA | Locks and stock updates are visible in the code | More typing |
| Virtual threads | Reactive code | Simple code that still waits cheaply | Limits must be set by hand |
| One server with Docker Compose | Kubernetes, managed services | No cost, and one command to run it anywhere | No high availability. A deployment takes the site down for about 30 seconds |
| Fixed rules that find causes, explained by an AI app | Giving an AI raw logs | The same question gets the same numbers | A new kind of fault has no rule |

## What breaks first

At about 2,700 requests a second, on one server that also ran the load generator, the processors were the limit. Next steps, in order: more copies of the services on more machines, a PostgreSQL server for each service, and splitting the stock row of a very popular product. Details are in the [walkthrough](docs/walkthrough.md#what-breaks-first-at-10-times-the-load) and the [load test](docs/phases/phase-6-observability-and-load-test.md#results).
