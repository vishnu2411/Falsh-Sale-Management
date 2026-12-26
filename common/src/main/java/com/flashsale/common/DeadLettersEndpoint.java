package com.flashsale.common;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.actuate.endpoint.annotation.Endpoint;
import org.springframework.boot.actuate.endpoint.annotation.ReadOperation;
import org.springframework.boot.actuate.endpoint.annotation.Selector;
import org.springframework.boot.actuate.endpoint.annotation.WriteOperation;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.KafkaOperations;
import org.springframework.kafka.support.KafkaHeaders;

/**
 * Shows the events that this service set aside, and gives them to it again once the cause is fixed. The edge does not
 * expose this. scripts/dead-letters.py calls it.
 *
 * <p>The dead-letter topic itself never changes. Kafka remembers up to where it was dealt with, as the position of a
 * consumer group of its own.
 */
@Endpoint(id = "deadletters")
public class DeadLettersEndpoint {

    private static final Logger log = LoggerFactory.getLogger(DeadLettersEndpoint.class);
    private static final int SHOWN = 50;
    private static final int LONGEST_TEXT = 500;
    private static final Duration POLL = Duration.ofMillis(500);
    /** Where the event came from first, because after a second failure Spring's own headers name the replay topic. */
    private static final String ORIGIN = "flashsale-origin";
    private static final String REPLAYS = "flashsale-replays";

    public enum Action {
        /** Give them to the service again. Those that still fail are set aside again. */
        REPLAY,
        /** Stop showing them. For events that can never work. They stay in Kafka. */
        DISCARD
    }

    public record DeadLetter(long position, Instant failedAt, String origin, int replays, String key, String error,
                             String event) {
    }

    public record Waiting(long waiting, List<DeadLetter> events) {
    }

    private final ConsumerFactory<String, String> consumers;
    private final KafkaOperations<String, String> kafka;
    private final String group;
    private final TopicPartition letters;

    DeadLettersEndpoint(ConsumerFactory<String, String> consumers, KafkaOperations<String, String> kafka,
                        String group) {
        this.consumers = consumers;
        this.kafka = kafka;
        this.group = group;
        this.letters = new TopicPartition(Topics.deadLetters(group), 0);
    }

    @ReadOperation
    public synchronized Waiting list() {
        try (var consumer = open()) {
            long end = end(consumer);
            long waiting = end - consumer.position(letters);
            var events = new ArrayList<DeadLetter>();
            while (events.size() < SHOWN && consumer.position(letters) < end) {
                consumer.poll(POLL).forEach(message -> events.add(describe(message)));
            }
            return new Waiting(waiting, events.stream().limit(SHOWN).toList());
        }
    }

    @WriteOperation
    public synchronized Map<String, Long> run(@Selector Action action) throws Exception {
        long done = 0;
        try (var consumer = open()) {
            // Only what is there now. An event that fails again lands behind this, so this always ends.
            long end = end(consumer);
            while (consumer.position(letters) < end) {
                for (var message : consumer.poll(POLL)) {
                    if (message.offset() >= end) {
                        break;
                    }
                    if (action == Action.REPLAY) {
                        kafka.send(again(message)).get(15, TimeUnit.SECONDS);
                    }
                    // Remembered only after Kafka has the copy. A crash in between replays it twice, which is harmless.
                    consumer.commitSync(Map.of(letters, new OffsetAndMetadata(message.offset() + 1)));
                    done++;
                }
            }
        }
        log.info("{} set-aside events: {}", action == Action.REPLAY ? "Replayed" : "Discarded", done);
        return Map.of(action == Action.REPLAY ? "replayed" : "discarded", done);
    }

    private Consumer<String, String> open() {
        // By default Kafka would commit on closing, and merely looking at the events would count as having dealt with
        // them.
        var manual = new Properties();
        manual.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, "false");
        var consumer = consumers.createConsumer(group + ".dead-letters", null, "dead-letters", manual);
        consumer.assign(List.of(letters));
        return consumer;
    }

    private long end(Consumer<String, String> consumer) {
        return consumer.endOffsets(List.of(letters)).get(letters);
    }

    private ProducerRecord<String, String> again(ConsumerRecord<String, String> message) {
        var copy = new ProducerRecord<>(Topics.replays(group), message.key(), message.value());
        copy.headers().add(ORIGIN, origin(message).getBytes(StandardCharsets.UTF_8));
        copy.headers().add(REPLAYS, String.valueOf(replays(message) + 1).getBytes(StandardCharsets.UTF_8));
        return copy;
    }

    private static DeadLetter describe(ConsumerRecord<String, String> message) {
        var text = message.value();
        return new DeadLetter(message.offset(), Instant.ofEpochMilli(message.timestamp()), origin(message),
                replays(message), message.key(), header(message, KafkaHeaders.DLT_EXCEPTION_MESSAGE),
                text == null || text.length() <= LONGEST_TEXT ? text : text.substring(0, LONGEST_TEXT) + "...");
    }

    private static String origin(ConsumerRecord<String, String> message) {
        var known = header(message, ORIGIN);
        return known != null ? known : header(message, KafkaHeaders.DLT_ORIGINAL_TOPIC);
    }

    private static int replays(ConsumerRecord<String, String> message) {
        var count = header(message, REPLAYS);
        return count == null ? 0 : Integer.parseInt(count);
    }

    private static String header(ConsumerRecord<String, String> message, String name) {
        var header = message.headers().lastHeader(name);
        return header == null ? null : new String(header.value(), StandardCharsets.UTF_8);
    }
}
