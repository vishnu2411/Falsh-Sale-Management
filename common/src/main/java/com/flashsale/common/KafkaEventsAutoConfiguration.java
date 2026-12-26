package com.flashsale.common;

import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.kafka.autoconfigure.KafkaAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.KafkaAdmin;
import org.springframework.kafka.core.KafkaOperations;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.support.TransactionOperations;
import tools.jackson.databind.json.JsonMapper;

/** Sending and receiving events, for services that include spring-boot-starter-kafka. */
@AutoConfiguration(after = {OutboxAutoConfiguration.class, KafkaAutoConfiguration.class})
@ConditionalOnClass(KafkaTemplate.class)
public class KafkaEventsAutoConfiguration {

    @Bean
    KafkaAdmin.NewTopics topics(@Value("${spring.kafka.consumer.group-id:#{null}}") String group) {
        return new KafkaAdmin.NewTopics(Topics.all(group).toArray(NewTopic[]::new));
    }

    @Bean
    KafkaStartup kafkaStartup(KafkaAdmin admin, KafkaListenerEndpointRegistry listeners,
                              ObjectProvider<OutboxRelay> relay) {
        return new KafkaStartup(admin, listeners, relay.getIfAvailable());
    }

    @Bean
    EventReader eventReader(JsonMapper json) {
        return new EventReader(json);
    }

    @Bean
    @ConditionalOnProperty("spring.kafka.consumer.group-id")
    DefaultErrorHandler eventErrorHandler(KafkaOperations<?, ?> kafka,
                                          @Value("${spring.kafka.consumer.group-id}") String group) {
        return EventErrors.handler(kafka, group);
    }

    @Bean
    @ConditionalOnProperty("spring.kafka.consumer.group-id")
    DeadLettersEndpoint deadLettersEndpoint(ConsumerFactory<String, String> consumers,
                                            KafkaOperations<String, String> kafka,
                                            @Value("${spring.kafka.consumer.group-id}") String group) {
        return new DeadLettersEndpoint(consumers, kafka, group);
    }

    /** Only for services that say they have an outbox table. */
    @Configuration(proxyBeanMethods = false)
    @EnableScheduling
    @ConditionalOnClass(JdbcClient.class)
    @ConditionalOnBean(Outbox.class)
    @ConditionalOnProperty("flashsale.outbox.enabled")
    static class Relay {

        @Bean
        OutboxRelay outboxRelay(JdbcClient jdbc, KafkaTemplate<String, String> kafka,
                                TransactionOperations transactions) {
            return new OutboxRelay(jdbc, kafka, transactions);
        }

        @Bean
        OutboxMonitor outboxMonitor(JdbcClient jdbc) {
            return new OutboxMonitor(jdbc);
        }

        @Bean
        Cleanup outboxCleanup(OutboxRelay relay) {
            return new Cleanup(relay);
        }
    }

    record Cleanup(OutboxRelay relay) {

        @Scheduled(fixedDelay = 1, initialDelay = 1, timeUnit = TimeUnit.HOURS)
        void run() {
            relay.deleteOld();
        }
    }
}
