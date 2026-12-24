package com.flashsale.common;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/** Turns Kafka records into events and rejects what it cannot understand. */
public class EventReader {

    private final JsonMapper json;

    EventReader(JsonMapper json) {
        this.json = json;
    }

    public ReceivedEvent read(ConsumerRecord<String, String> message) {
        if (message.value() == null) {
            throw new BadEventException("The message is empty", null);
        }
        try {
            var event = json.readValue(message.value(), ReceivedEvent.class);
            if (event == null) {
                throw new BadEventException("The message is null", null);
            }
            return event;
        } catch (JacksonException e) {
            throw new BadEventException("The message is not a valid event", e);
        }
    }

    /** @param schemaVersion the one version the caller understands */
    public <T> T data(ReceivedEvent event, int schemaVersion, Class<T> type) {
        if (event.schemaVersion() != schemaVersion) {
            throw new BadEventException("Unknown schema_version " + event.schemaVersion() + " of " + event.type(), null);
        }
        try {
            return json.treeToValue(event.data(), type);
        } catch (JacksonException e) {
            throw new BadEventException("The data of " + event.type() + " is not valid", e);
        }
    }
}
