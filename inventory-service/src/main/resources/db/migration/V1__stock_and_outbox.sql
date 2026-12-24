-- The source of truth for stock. The checks are the last line of defence against overselling:
-- a bug that breaks the arithmetic fails here instead of selling a unit that does not exist.
CREATE TABLE stock (
    store_id   text    NOT NULL,
    product_id text    NOT NULL,
    initial    integer NOT NULL,
    available  integer NOT NULL CHECK (available >= 0),
    held       integer NOT NULL CHECK (held >= 0),
    sold       integer NOT NULL CHECK (sold >= 0),
    -- Rises by one with every change. Readers use it to ignore old events.
    version    bigint  NOT NULL CHECK (version > 0),
    PRIMARY KEY (store_id, product_id),
    CHECK (available + held + sold = initial)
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

-- Keeps the relay's search fast however many sent events pile up.
CREATE INDEX outbox_unpublished ON outbox (id) WHERE published_at IS NULL;
