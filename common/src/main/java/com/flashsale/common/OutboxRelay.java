package com.flashsale.common;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.kafka.core.KafkaOperations;
import org.springframework.transaction.support.TransactionOperations;

/**
 * Sends saved events to Kafka in the order they were saved, and marks each one once Kafka has it. A crash between the
 * two sends an event again, so consumers must accept repeats.
 *
 * <p>IDs are handed out before a transaction commits, so in general a lower ID can appear after a higher one. Events
 * with the same key cannot swap: whoever adds one holds a lock on that product or order until it commits.
 *
 * <p>It runs on its own thread. Spring runs fixed-delay jobs one at a time, so there it would hold up the expiry of
 * reservations whenever Kafka was slow.
 */
class OutboxRelay {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);
    private static final int BATCH = 500;
    // Any number works, as long as every copy of the service uses the same one. Locks are separate per database.
    private static final long LOCK = 7_061_001;
    private static final long IDLE_MILLIS = 100;
    private static final long FAILED_MILLIS = 1000;

    private record Row(long id, String topic, String eventKey, String payload) {
    }

    private final JdbcClient jdbc;
    private final KafkaOperations<String, String> kafka;
    private final TransactionOperations transactions;
    private volatile boolean stopped;
    private boolean failing;

    OutboxRelay(JdbcClient jdbc, KafkaOperations<String, String> kafka, TransactionOperations transactions) {
        this.jdbc = jdbc;
        this.kafka = kafka;
        this.transactions = transactions;
    }

    void stop() {
        stopped = true;
    }

    void run() throws InterruptedException {
        stopped = false;
        while (!stopped) {
            long pause;
            try {
                int sent = transactions.execute(status -> sendNext());
                pause = sent == BATCH ? 0 : IDLE_MILLIS;
                if (failing) {
                    failing = false;
                    log.info("Sending events again");
                }
            } catch (RuntimeException e) {
                pause = FAILED_MILLIS;
                // Once per outage, not once per try.
                if (!failing) {
                    failing = true;
                    log.warn("Could not send events. They stay in the outbox until this works", e);
                }
            }
            Thread.sleep(pause);
        }
    }

    /**
     * The transaction stays open while Kafka answers, which is safe here: it locks no stock, only the right to be the
     * relay. If this copy dies, PostgreSQL frees that right and another copy takes over.
     */
    private int sendNext() {
        if (!jdbc.sql("SELECT pg_try_advisory_xact_lock(?)").param(LOCK).query(Boolean.class).single()) {
            return 0;
        }
        var rows = jdbc.sql("""
                        SELECT id, topic, event_key, payload::text AS payload FROM outbox
                        WHERE published_at IS NULL ORDER BY id LIMIT ?
                        """)
                .param(BATCH).query(Row.class).list();
        if (rows.isEmpty()) {
            return 0;
        }
        var sent = send(rows);
        if (!sent.isEmpty()) {
            jdbc.sql("UPDATE outbox SET published_at = now() WHERE id = ANY (?)")
                    .param(new SqlArrayValue("bigint", sent.toArray())).update();
        }
        if (sent.size() < rows.size()) {
            // Not thrown, because that would forget the ones that did arrive.
            log.warn("Kafka accepted {} of {} events. Trying the rest again", sent.size(), rows.size());
        }
        return sent.size();
    }

    /** @return the IDs Kafka has, up to the first failure. Anything after it is sent again, to keep the order */
    private List<Long> send(List<Row> rows) {
        var results = new ArrayList<CompletableFuture<?>>();
        RuntimeException refused = null;
        for (var row : rows) {
            try {
                results.add(kafka.send(row.topic(), row.eventKey(), row.payload()));
            } catch (RuntimeException e) {
                // Kafka is unreachable. Stop at once, because each further try would wait just as long.
                refused = e;
                break;
            }
        }
        kafka.flush();
        var sent = new ArrayList<Long>();
        try {
            for (int i = 0; i < results.size(); i++) {
                results.get(i).get();
                sent.add(rows.get(i).id());
            }
        } catch (ExecutionException e) {
            refused = new IllegalStateException("Kafka did not confirm an event", e.getCause());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (sent.isEmpty() && refused != null) {
            throw refused;
        }
        return sent;
    }

    /** Sent events are kept for a day to help explain problems, then deleted so the table does not grow forever. */
    int deleteOld() {
        return jdbc.sql("DELETE FROM outbox WHERE published_at < now() - interval '1 day'").update();
    }
}
