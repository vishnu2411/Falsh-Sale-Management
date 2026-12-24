package com.flashsale.common;

import java.time.Instant;
import java.util.UUID;
import tools.jackson.databind.JsonNode;

/** An event as a consumer reads it. The fields are described in contracts/events. */
public record ReceivedEvent(UUID eventId, String type, int schemaVersion, Instant occurredAt, String correlationId,
                            String key, JsonNode data) {

    public ReceivedEvent {
        if (eventId == null || type == null || occurredAt == null || correlationId == null || data == null) {
            throw new IllegalArgumentException("event_id, type, occurred_at, correlation_id and data are required");
        }
    }
}
