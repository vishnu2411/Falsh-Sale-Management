package com.flashsale.ops;

import com.flashsale.ops.InvestigationReport.Cause;
import com.flashsale.ops.InvestigationReport.Messages;
import com.flashsale.ops.MonitoringClient.Line;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/** Reads the warnings and errors of a period, and knows what some of them mean. */
@Component
class LogCheck {

    private static final int SLICES = 10;
    private static final int LINES_PER_SLICE = 500;
    private static final int MOST_MESSAGES = 25;
    private static final int MOST_INFRASTRUCTURE_LINES = 200;
    private static final List<String> INFRASTRUCTURE = List.of("postgres", "kafka", "redis");
    private static final String INFRASTRUCTURE_QUERY = "{service=~\"" + String.join("|", INFRASTRUCTURE) + "\"} |~ "
            + "\"(?i)shutdown|shutting down|terminat|shut down|fatal|panic|out of memory|no space|ready to accept"
            + "|server started\"";
    private static final Pattern STOPPED_OR_STARTED = Pattern.compile(
            "(?i)shutdown|shutting down|terminating|shut down|ready to accept|server started");
    /**
     * Caddy writes its level in small letters, and it is no label because it is not where our services put it.
     */
    private static final List<String> TROUBLE_QUERIES = List.of("{level=~\"WARN|ERROR\"}",
            "{service=\"edge\"} |= \"\\\"level\\\":\\\"error\\\"\"");

    /** What our own services say when something they need fails, and what that means. */
    private record Rule(String text, String cause) {
    }

    private static final List<Rule> RULES = List.of(
            new Rule("Inventory did not answer", "Checkout got no answer from the inventory service in time"),
            new Rule("Could not send events",
                    "Events could not be sent for a while. They wait in the outbox until it works"),
            new Rule("dead-letter topic", "A reader could not handle some events and set them aside"));

    /** @param complete false if there was more than could be read */
    record Trouble(List<Messages> messages, boolean complete) {
    }

    private final MonitoringClient monitoring;
    private final LogGroups groups;

    LogCheck(MonitoringClient monitoring, LogGroups groups) {
        this.monitoring = monitoring;
        this.groups = groups;
    }

    /**
     * Warnings and errors, the most frequent first. Reads the same number of lines from each part of the period. One
     * read from the start would show only the first moments of a big failure.
     */
    Trouble trouble(Period period) {
        var lines = new ArrayList<Line>();
        var slice = period.length().dividedBy(SLICES);
        boolean complete = true;
        for (int i = 0; i < SLICES; i++) {
            var start = period.from().plus(slice.multipliedBy(i));
            for (var query : TROUBLE_QUERIES) {
                var some = monitoring.logs(query, new Period(start, start.plus(slice)), LINES_PER_SLICE);
                complete &= some.size() < LINES_PER_SLICE;
                lines.addAll(some);
            }
        }
        var messages = groups.of(lines).stream().sorted(Comparator.comparingLong(Messages::count).reversed())
                .limit(MOST_MESSAGES).toList();
        return new Trouble(messages, complete);
    }

    List<Cause> knownCauses(List<Messages> messages) {
        return RULES.stream()
                .map(rule -> new Cause(rule.cause(), messages.stream()
                        .filter(group -> group.message().contains(rule.text())).limit(3)
                        .map(Messages::asEvidence).toList()))
                .filter(cause -> !cause.evidence().isEmpty())
                .toList();
    }

    /** What PostgreSQL, Kafka and Redis say about stopping, starting and dying. */
    List<Line> infrastructure(Period period) {
        return monitoring.logs(INFRASTRUCTURE_QUERY, period, MOST_INFRASTRUCTURE_LINES);
    }

    List<Cause> infrastructureStops(List<Line> infrastructure) {
        return INFRASTRUCTURE.stream()
                .map(service -> Map.entry(service, groups.of(infrastructure.stream()
                        .filter(line -> line.service().equals(service))
                        .filter(line -> STOPPED_OR_STARTED.matcher(line.text()).find()).toList())))
                .filter(stops -> !stops.getValue().isEmpty())
                .map(stops -> new Cause(stops.getKey() + " was stopped or restarted", stops.getValue().stream().limit(4)
                        .map(group -> group.first() + " " + group.message()).toList()))
                .toList();
    }

    List<String> summary(List<Line> infrastructure) {
        return groups.of(infrastructure).stream().limit(15)
                .map(group -> group.first() + " " + group.service() + ": " + group.message()
                        + (group.count() > 1 ? " (" + group.count() + " similar)" : ""))
                .toList();
    }
}
