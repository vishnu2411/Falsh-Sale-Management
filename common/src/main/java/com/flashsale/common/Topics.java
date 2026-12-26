package com.flashsale.common;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.common.config.TopicConfig;
import org.springframework.kafka.config.TopicBuilder;

/** Every Kafka topic. contracts/events/README.md says who sends and reads each one. */
public final class Topics {

    public static final String STOCK = "inventory.stock.v1";
    public static final String RESERVATIONS = "inventory.reservations.v1";
    public static final String COMMANDS = "checkout.commands.v1";
    public static final String ORDERS = "checkout.orders.v1";

    /** For a listener's topics, next to the one it normally reads. Set-aside events come back to it here. */
    public static final String OWN_REPLAYS = "${spring.kafka.consumer.group-id}.replays.v1";

    private static final int PARTITIONS = 6;
    private static final String FOREVER = "-1";
    private static final String ONE_DAY = String.valueOf(Duration.ofDays(1).toMillis());

    private Topics() {
    }

    /** Where one consumer group puts events it cannot handle. Each group has its own, because others may have coped. */
    static String deadLetters(String group) {
        return group + ".dead-letters.v1";
    }

    /**
     * Where one consumer group gets its set-aside events again. Sending them to the topic they came from would be
     * wrong: every other group would get them too, and in the compacted stock topic an old event would become the
     * newest one, which a later rebuild would then believe.
     */
    static String replays(String group) {
        return group + ".replays.v1";
    }

    static List<NewTopic> all(String group) {
        var topics = new ArrayList<NewTopic>();
        // Compaction may drop old events but always keeps the newest for each product. Each holds full counts, so
        // the read model can be rebuilt at any time. The first day is kept whole, for looking into problems.
        topics.add(TopicBuilder.name(STOCK).partitions(PARTITIONS).compact()
                .config(TopicConfig.MIN_COMPACTION_LAG_MS_CONFIG, ONE_DAY).build());
        for (var name : List.of(RESERVATIONS, COMMANDS, ORDERS)) {
            topics.add(TopicBuilder.name(name).partitions(PARTITIONS)
                    .config(TopicConfig.RETENTION_MS_CONFIG, FOREVER).build());
        }
        if (group != null) {
            topics.add(TopicBuilder.name(deadLetters(group)).partitions(1)
                    .config(TopicConfig.RETENTION_MS_CONFIG, FOREVER).build());
            topics.add(TopicBuilder.name(replays(group)).partitions(1).build());
        }
        return topics;
    }
}
