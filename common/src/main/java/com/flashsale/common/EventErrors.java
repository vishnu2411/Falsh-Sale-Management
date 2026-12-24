package com.flashsale.common;

import io.micrometer.core.instrument.Metrics;
import org.apache.kafka.common.TopicPartition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.RecoverableDataAccessException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.kafka.KafkaException;
import org.springframework.kafka.core.KafkaOperations;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.transaction.TransactionException;
import org.springframework.util.backoff.ExponentialBackOff;
import org.springframework.util.backoff.FixedBackOff;

/**
 * What happens when a consumer fails.
 * <ul>
 *   <li>A bad event goes to the dead-letter topic at once, and the ones behind it carry on.
 *   <li>An outage is retried until it ends. Nothing else could be handled meanwhile, and giving up would send good
 *       events to the dead-letter topic.
 *   <li>Anything else is probably a bug that one event triggers. It gets three tries, then the dead-letter topic.
 * </ul>
 */
public final class EventErrors {

    private static final Logger log = LoggerFactory.getLogger(EventErrors.class);

    private EventErrors() {
    }

    public static boolean isOutage(Throwable error) {
        for (var cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof TransactionException || cause instanceof TransientDataAccessException
                    || cause instanceof DataAccessResourceFailureException
                    || cause instanceof RecoverableDataAccessException) {
                return true;
            }
        }
        return false;
    }

    static DefaultErrorHandler handler(KafkaOperations<?, ?> kafka, String group) {
        var deadLetters = new DeadLetterPublishingRecoverer(kafka, (message, error) -> {
            Metrics.counter("flashsale.dead.letters", "group", group).increment();
            log.error("Moved an event from {}-{}@{} to the dead-letter topic", message.topic(), message.partition(),
                    message.offset(), error);
            return new TopicPartition(Topics.deadLetters(group), 0);
        });
        var untilItWorks = new ExponentialBackOff(500, 2);
        untilItWorks.setMaxInterval(10_000);
        var handler = new DefaultErrorHandler(deadLetters, untilItWorks);
        handler.setBackOffFunction((message, error) -> isOutage(error) ? null : new FixedBackOff(500, 2));
        // Each retry is expected. Only an event that is set aside deserves an error in the log.
        handler.setLogLevel(KafkaException.Level.WARN);
        handler.addNotRetryableExceptions(BadEventException.class);
        return handler;
    }
}
