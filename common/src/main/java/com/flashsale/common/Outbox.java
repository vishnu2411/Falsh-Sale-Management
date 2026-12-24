package com.flashsale.common;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

/**
 * Saves events in the same transaction as the change they describe. A relay sends them to Kafka later, so a
 * crash can delay an event but never lose it or announce a change that was rolled back.
 */
public class Outbox {

    private final JdbcClient jdbc;
    private final JsonMapper json;
    private final Clock clock;

    Outbox(JdbcClient jdbc, JsonMapper json, Clock clock) {
        this.jdbc = jdbc;
        this.json = json;
        this.clock = clock;
    }

    /** What travels on Kafka. The schemas are in contracts/events. */
    public record Event(UUID eventId, String type, int schemaVersion, Instant occurredAt, String correlationId,
                        String key, Object data) {
    }

    /** MANDATORY makes a call outside a transaction fail, because that would be a dual write. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void add(String topic, String key, String type, int schemaVersion, Object data) {
        var event = new Event(UUID.randomUUID(), type, schemaVersion,
                clock.instant().truncatedTo(ChronoUnit.MILLIS), CorrelationId.current(), key, data);
        jdbc.sql("""
                        INSERT INTO outbox (event_id, topic, event_key, payload)
                        VALUES (:eventId, :topic, :key, :payload::jsonb)
                        """)
                .param("eventId", event.eventId())
                .param("topic", topic)
                .param("key", key)
                .param("payload", json.writeValueAsString(event))
                .update();
    }
}
