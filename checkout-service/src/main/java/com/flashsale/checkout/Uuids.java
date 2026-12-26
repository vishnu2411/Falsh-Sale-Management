package com.flashsale.checkout;

import java.util.Optional;
import java.util.UUID;

/** Reads IDs that come from outside. */
final class Uuids {

    private Uuids() {
    }

    /** All our IDs are UUIDs, so empty means that nothing with this ID can exist. */
    static Optional<UUID> parse(String text) {
        try {
            return Optional.of(UUID.fromString(text));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }
}
