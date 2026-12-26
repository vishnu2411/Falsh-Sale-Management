package com.flashsale.common;

import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.Lifecycle;
import org.springframework.context.SmartLifecycle;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.core.KafkaAdmin;

/**
 * Creates the topics, then starts the listeners and the relay. It works in the background and keeps trying, so a
 * service starts and serves requests even while Kafka is down.
 */
class KafkaStartup implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(KafkaStartup.class);
    private static final Duration RETRY_AFTER = Duration.ofSeconds(2);
    private static final Duration STOP_WITHIN = Duration.ofSeconds(5);

    private final KafkaAdmin admin;
    private final KafkaListenerEndpointRegistry listeners;
    private final OutboxRelay relay;
    private volatile Thread thread;

    /** @param relay null in a service that sends no events */
    KafkaStartup(KafkaAdmin admin, KafkaListenerEndpointRegistry listeners, OutboxRelay relay) {
        this.admin = admin;
        this.listeners = listeners;
        this.relay = relay;
    }

    @Override
    public void start() {
        thread = Thread.ofVirtual().name("kafka-startup").start(this::run);
    }

    private void run() {
        try {
            while (!createTopics()) {
                Thread.sleep(RETRY_AFTER);
            }
            listeners.getListenerContainers().forEach(Lifecycle::start);
            if (relay != null) {
                relay.run();
            }
        } catch (InterruptedException e) {
            log.debug("Stopped");
        }
    }

    private boolean createTopics() {
        try {
            return admin.initialize();
        } catch (RuntimeException e) {
            log.warn("Could not create the Kafka topics. Trying again: {}", e.toString());
            return false;
        }
    }

    @Override
    public void stop() {
        var running = thread;
        thread = null;
        if (relay != null) {
            relay.stop();
        }
        try {
            // Let the relay record what it has just sent. Otherwise those events are sent again.
            if (!running.join(STOP_WITHIN)) {
                running.interrupt();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public boolean isRunning() {
        return thread != null;
    }
}
