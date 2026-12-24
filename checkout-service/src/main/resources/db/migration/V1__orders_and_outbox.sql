CREATE TABLE orders (
    id                   uuid        PRIMARY KEY,
    -- One reservation can never become two orders, whatever keys the caller sends.
    reservation_id       uuid        NOT NULL UNIQUE,
    user_id              text        NOT NULL,
    store_id             text        NOT NULL,
    product_id           text        NOT NULL,
    qty                  integer     NOT NULL CHECK (qty > 0),
    status               text        NOT NULL DEFAULT 'PENDING_PAYMENT' CHECK (status IN
                         ('PENDING_PAYMENT', 'PAID', 'CONFIRMED', 'CANCELLED', 'REFUNDING', 'REFUNDED')),
    -- Why it did not become a sale.
    cancel_reason        text,
    -- Of the request that made the order. Later steps use it too, so one ID finds the whole story in the logs.
    correlation_id       text        NOT NULL,
    created_at           timestamptz NOT NULL DEFAULT now(),
    payment_requested_at timestamptz,
    updated_at           timestamptz NOT NULL DEFAULT now(),
    CHECK ((status IN ('CANCELLED', 'REFUNDING', 'REFUNDED')) = (cancel_reason IS NOT NULL))
);

-- The background jobs look for these every second. The indexes cover only orders that still need work.
CREATE INDEX orders_unpaid ON orders (created_at) WHERE status = 'PENDING_PAYMENT';
CREATE INDEX orders_refunding ON orders (updated_at) WHERE status = 'REFUNDING';

-- Which order each Idempotency-Key led to. Keys belong to a user, so two users can pick the same one.
CREATE TABLE checkout_key (
    user_id         text NOT NULL,
    idempotency_key text NOT NULL,
    order_id        uuid NOT NULL REFERENCES orders,
    PRIMARY KEY (user_id, idempotency_key)
);

-- Events waiting to be sent, saved in the same transaction as the change they describe.
CREATE TABLE outbox (
    id           bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    event_id     uuid        NOT NULL UNIQUE,
    topic        text        NOT NULL,
    event_key    text        NOT NULL,
    payload      jsonb       NOT NULL,
    created_at   timestamptz NOT NULL DEFAULT now(),
    published_at timestamptz
);

CREATE INDEX outbox_unpublished ON outbox (id) WHERE published_at IS NULL;
