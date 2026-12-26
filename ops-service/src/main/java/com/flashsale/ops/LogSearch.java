package com.flashsale.ops;

import com.flashsale.common.ValidId;
import com.flashsale.ops.MonitoringClient.Line;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/** Finds log lines by their text, or by what they are about. */
@Component
class LogSearch {

    /** @param more true if there may be further lines */
    record Logs(String from, String to, int lines, boolean more, List<LogLine> log) {
    }

    record LogLine(String at, String service, String level, String message, String error, String correlationId) {
    }

    private static final Pattern SUBJECT = Pattern.compile("(?i)\\b(?:order|reservation) ([0-9a-f-]{36})");
    private static final int SHORTEST_ID = 8;
    /** The ID, then what its lines mention, then what those mention: reserve, checkout, payment and notification. */
    private static final int TRACE_ROUNDS = 3;
    private static final int TRACE_LINES = 300;
    /** One background job may touch many orders. Following them all would bury the one asked about. */
    private static final int TRACE_IDS = 10;

    private final MonitoringClient monitoring;
    private final When when;
    private final JsonMapper json;

    LogSearch(MonitoringClient monitoring, When when, JsonMapper json) {
        this.monitoring = monitoring;
        this.when = when;
        this.json = json;
    }

    /** Every line about one correlation, order or reservation ID, and about the IDs that those lines mention. */
    Logs trace(String id, Period period) {
        // Checked, because it becomes part of a query.
        if (id.length() < SHORTEST_ID || !id.matches(ValidId.PATTERN)) {
            throw new IllegalArgumentException("Not an ID: give 8 to 64 letters, digits, dots, dashes or underscores");
        }
        var lines = new LinkedHashSet<Line>();
        var asked = new LinkedHashSet<String>();
        var next = new LinkedHashSet<>(List.of(id));
        for (int round = 0; round < TRACE_ROUNDS && !next.isEmpty(); round++) {
            asked.addAll(next);
            var anyId = String.join("|", next).replace(".", "[.]");
            var found = monitoring.logs("{service=~\".+\"} |~ \"" + anyId + "\"", period, TRACE_LINES);
            lines.addAll(found);
            next = mentionedIds(found, asked);
        }
        return logs(period, lines, TRACE_LINES);
    }

    private static LinkedHashSet<String> mentionedIds(List<Line> lines, Set<String> known) {
        var ids = new LinkedHashSet<String>();
        for (var line : lines) {
            if (line.correlationId().matches(ValidId.PATTERN)) {
                ids.add(line.correlationId());
            }
            SUBJECT.matcher(line.message()).results().forEach(subject -> ids.add(subject.group(1)));
        }
        ids.removeAll(known);
        while (ids.size() > TRACE_IDS) {
            ids.removeLast();
        }
        return ids;
    }

    /** @param text any of text, service and level may be null, which leaves it open */
    Logs search(String text, String service, String level, Period period, int most) {
        // Everything from the caller is cleaned or quoted, so that it cannot change the query.
        var labels = "service=~" + quote(service == null ? ".+" : service.replaceAll("[^a-z]", ""))
                + (level == null ? "" : ",level=" + quote(level.toUpperCase()));
        var filter = text == null || text.isBlank() ? ""
                : " |~ " + quote("(?i)" + text.replaceAll("[^\\p{L}\\p{N}\\s]", "\\\\$0"));
        return logs(period, monitoring.logs("{" + labels + "}" + filter, period, most), most);
    }

    private Logs logs(Period period, Collection<Line> lines, int most) {
        var shown = lines.stream().sorted(Comparator.comparing(Line::at)).limit(most).map(this::shown).toList();
        return new Logs(when.show(period.from()), when.show(period.to()), shown.size(), lines.size() >= most, shown);
    }

    private LogLine shown(Line line) {
        return new LogLine(when.show(line.at()), line.service(), line.level(), cut(line.message(), 500),
                cut(line.error(), 300), line.correlationId());
    }

    private static String cut(String text, int length) {
        return text == null || text.length() <= length ? text : text.substring(0, length) + "...";
    }

    /** Loki reads strings as Go does, which agrees with JSON. */
    private String quote(String text) {
        return json.writeValueAsString(text);
    }
}
