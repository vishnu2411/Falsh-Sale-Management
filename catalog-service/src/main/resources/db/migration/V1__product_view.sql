-- The catalog's own copy of stock, filled from inventory's events. It can always be rebuilt by replaying them.
CREATE TABLE product_view (
    store_id   text        NOT NULL,
    product_id text        NOT NULL,
    stock      integer     NOT NULL CHECK (stock >= 0),
    -- From the event. An event is applied only when its version is higher than this one.
    version    bigint      NOT NULL,
    updated_at timestamptz NOT NULL,
    PRIMARY KEY (store_id, product_id)
);
