CREATE TABLE reservation (
    id         uuid        PRIMARY KEY,
    store_id   text        NOT NULL,
    product_id text        NOT NULL,
    user_id    text        NOT NULL,
    qty        integer     NOT NULL CHECK (qty > 0),
    -- HELD ends once, as CONFIRMED, RELEASED or EXPIRED. The ended states never change again.
    status     text        NOT NULL DEFAULT 'HELD'
               CHECK (status IN ('HELD', 'CONFIRMED', 'RELEASED', 'EXPIRED')),
    -- The order that confirmed or released it, if there was one.
    order_id   text,
    created_at timestamptz NOT NULL DEFAULT now(),
    expires_at timestamptz NOT NULL,
    ended_at   timestamptz,
    CHECK ((status = 'HELD') = (ended_at IS NULL)),
    FOREIGN KEY (store_id, product_id) REFERENCES stock
);

-- Finds what is due to expire. Covers only open reservations, so it stays small as sales pile up.
CREATE INDEX reservation_open ON reservation (store_id, product_id, expires_at) WHERE status = 'HELD';
