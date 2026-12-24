-- What customers were told. An order gives at most one message of each kind, however often its event arrives.
CREATE TABLE notification (
    order_id   text        NOT NULL,
    kind       text        NOT NULL,
    event_id   uuid        NOT NULL UNIQUE,
    user_id    text        NOT NULL,
    message    text        NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (order_id, kind)
);
