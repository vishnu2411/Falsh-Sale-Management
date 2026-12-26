package com.flashsale.ops;

import com.flashsale.ops.InvestigationReport.Cause;
import com.flashsale.ops.MonitoringClient.Line;
import com.flashsale.ops.MonitoringClient.Point;
import com.flashsale.ops.MonitoringClient.Series;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/** Finds services that did not answer or were restarted. The shape of the gap says a lot about what happened. */
@Component
class ServiceCheck {

    private static final int MOST_STOPS = 50;

    /** @param hints too weak to be named among the first causes */
    record Result(List<Cause> causes, List<Cause> hints) {
    }

    private final MonitoringClient monitoring;
    private final When when;

    ServiceCheck(MonitoringClient monitoring, When when) {
        this.monitoring = monitoring;
        this.when = when;
    }

    Result check(Period period) {
        var starts = processStarts(period);
        var orderlyStops = monitoring.logs("{level=\"INFO\"} |= \"Commencing graceful shutdown\"", period, MOST_STOPS);
        var result = new Result(new ArrayList<>(), new ArrayList<>());
        for (var series : monitoring.range("up", period, Period.SCRAPE)) {
            var name = series.instance();
            var evidence = new ArrayList<String>();
            var down = series.points().stream().filter(point -> point.value() == 0).toList();
            if (!down.isEmpty()) {
                evidence.add("Prometheus could not read it from %s to %s (%d tries, one every 5 seconds)".formatted(
                        when.show(down.getFirst().at()), when.show(down.getLast().at()), down.size()));
            }
            var started = starts.get(name);
            if (started != null && started.isAfter(period.from()) && started.isBefore(period.to())) {
                evidence.add("Its current process started at " + when.show(started));
                evidence.add(howItStopped(name, orderlyStops));
                result.causes().add(new Cause(name + " stopped and was started again", evidence));
            } else if (down.size() > 1) {
                evidence.add(whyItWasSilent(series, down));
                result.causes().add(new Cause(name + " did not answer", evidence));
            } else if (!down.isEmpty()) {
                result.hints().add(new Cause(
                        name + " missed a single reading. That alone may only mean that it was busy", evidence));
            }
        }
        return result;
    }

    private Map<String, Instant> processStarts(Period period) {
        var both = period.withBefore();
        var starts = new HashMap<String, Instant>();
        for (var series : monitoring.range("max by (instance) (process_start_time_seconds)", both, both.step())) {
            double seconds = series.points().getLast().value();
            starts.put(series.instance(), Instant.ofEpochMilli((long) (seconds * 1000)));
        }
        return starts;
    }

    private String howItStopped(String name, List<Line> orderlyStops) {
        return orderlyStops.stream().filter(line -> line.service().equals(name)).findFirst()
                .map(line -> "It was asked to stop at " + when.show(line.at()) + " and did so in good order")
                .orElse("It logged no orderly shutdown in this period, which fits a crash, a kill or running out of "
                        + "memory");
    }

    private static String whyItWasSilent(Series series, List<Point> down) {
        boolean stillDown = down.getLast() == series.points().getLast();
        return "Its process was not replaced, which fits a program that hung, was frozen or was cut off from the "
                + "network" + (stillDown ? ". It is still not answering" : "");
    }
}
