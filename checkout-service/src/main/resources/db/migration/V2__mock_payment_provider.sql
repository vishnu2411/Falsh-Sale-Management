-- The stand-in payment provider's own records. The order code must never read them, as with a real provider.
CREATE TABLE mock_payment (
    -- Also the provider's idempotency key: asking twice for one order charges once.
    order_id         uuid        PRIMARY KEY,
    event_id         uuid        NOT NULL,
    outcome          text        NOT NULL CHECK (outcome IN ('succeeded', 'failed')),
    correlation_id   text        NOT NULL,
    attempts         integer     NOT NULL DEFAULT 0,
    next_delivery_at timestamptz NOT NULL,
    delivered_at     timestamptz,
    refunded_at      timestamptz
);

CREATE INDEX mock_payment_undelivered ON mock_payment (next_delivery_at) WHERE delivered_at IS NULL;
