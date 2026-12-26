package com.flashsale.ops;

import com.flashsale.ops.InvestigationReport.Messages;
import com.flashsale.ops.MonitoringClient.Line;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/** Puts log lines that say the same into one, so that a flood of them can be read. */
@Component
class LogGroups {

    /**
     * What changes from one line to the next, so that lines saying the same thing can be counted together. The status
     * in "answered 503" stays, because it does not say the same as "answered 200".
     */
    private static final Pattern VARIABLE = Pattern.compile(
            "[0-9a-f]{8}-[0-9a-f-]{27}|@[0-9a-f]+|\\b[0-9a-f]{12,}\\b|(?<!answered )(?<!\\d)\\d+(\\.\\d+)*");
    private static final int LONGEST_MESSAGE = 300;

    private record Key(String service, String level, String text) {

        static Key of(Line line) {
            return new Key(line.service(), line.level(), VARIABLE.matcher(line.message()).replaceAll("#"));
        }
    }

    private final When when;

    LogGroups(When when) {
        this.when = when;
    }

    /** In the order in which they first appeared. */
    List<Messages> of(Collection<Line> lines) {
        var groups = new LinkedHashMap<Key, List<Line>>();
        lines.forEach(line -> groups.computeIfAbsent(Key.of(line), key -> new ArrayList<>()).add(line));
        return groups.values().stream().map(this::summary).toList();
    }

    private Messages summary(List<Line> same) {
        var first = same.getFirst();
        var message = first.message();
        var example = same.stream().map(Line::correlationId).filter(id -> !id.isEmpty()).findFirst();
        return new Messages(first.service(), first.level(),
                message.substring(0, Math.min(LONGEST_MESSAGE, message.length())), same.size(),
                when.show(first.at()), when.show(same.getLast().at()), example.orElse(null));
    }
}
