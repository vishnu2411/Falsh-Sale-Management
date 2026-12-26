package com.flashsale.ops;

import com.flashsale.ops.InvestigationReport.Alert;
import com.flashsale.ops.InvestigationReport.Cause;
import com.flashsale.ops.InvestigationReport.Messages;
import com.flashsale.ops.MonitoringClient.Line;
import java.util.ArrayList;
import java.util.List;
import org.springframework.stereotype.Component;

/**
 * Gathers what the metrics, logs and alerts say about one period and compares it with the period before. Simple rules
 * then name possible causes. Everything is worked out here instead of by the AI, so the same question always gets the
 * same numbers.
 *
 * <p>Each kind of evidence has a class of its own. This one asks them all and puts the causes in order.
 */
@Component
class Investigator {

    private final MonitoringClient monitoring;
    private final RequestCheck requestCheck;
    private final ServiceCheck serviceCheck;
    private final SignalCheck signalCheck;
    private final LogCheck logCheck;
    private final When when;

    Investigator(MonitoringClient monitoring, RequestCheck requestCheck, ServiceCheck serviceCheck,
                 SignalCheck signalCheck, LogCheck logCheck, When when) {
        this.monitoring = monitoring;
        this.requestCheck = requestCheck;
        this.serviceCheck = serviceCheck;
        this.signalCheck = signalCheck;
        this.logCheck = logCheck;
        this.when = when;
    }

    InvestigationReport investigate(Period period) {
        var requests = requestCheck.check(period);
        var trouble = logCheck.trouble(period);
        var infrastructure = logCheck.infrastructure(period);
        var signals = signalCheck.check(period);
        var causes = causes(serviceCheck.check(period), infrastructure, signals, trouble.messages());
        return new InvestigationReport(when.show(period.from()), when.show(period.to()),
                when.show(period.before().from()), requests.total(), requests.totalBefore(), causes,
                requests.buyersSaw(), requests.serverErrors(), requests.refusals(), requestCheck.slowest(period),
                signals.signals(), alerts(period), trouble.messages(), logCheck.summary(infrastructure),
                notes(requests, trouble, causes));
    }

    /** The surest first. A database server that is down explains all the others, and a hint explains little. */
    private List<Cause> causes(ServiceCheck.Result services, List<Line> infrastructure, SignalCheck.Result signals,
                               List<Messages> messages) {
        var database = DatabaseCheck.of(messages, signals.signals());
        var causes = new ArrayList<Cause>();
        database.serverDown().ifPresent(causes::add);
        causes.addAll(services.causes());
        causes.addAll(logCheck.infrastructureStops(infrastructure));
        causes.addAll(signals.causes());
        database.oneServiceOverloaded().ifPresent(causes::add);
        causes.addAll(logCheck.knownCauses(messages));
        causes.addAll(services.hints());
        return causes;
    }

    private static List<String> notes(RequestCheck.Result requests, LogCheck.Trouble trouble, List<Cause> causes) {
        var notes = new ArrayList<String>();
        if (requests.unanswered() > 0) {
            notes.add(requests.unanswered() + " failed requests are in no service's own numbers or logs, because the "
                    + "edge proxy could not get an answer from the service");
        }
        if (requests.total() == 0) {
            notes.add("The site got no requests in this period");
        }
        if (requests.totalBefore() == 0) {
            notes.add("There were no requests in the period before, so there is nothing normal to compare with");
        }
        if (!trouble.complete()) {
            notes.add("There were more warnings and errors than were read, so their counts are too low");
        }
        if (causes.isEmpty()) {
            notes.add("No rule matched. Look at the messages and signals, or search further");
        }
        return notes;
    }

    private List<Alert> alerts(Period period) {
        return monitoring.range(PromQl.FIRING_ALERTS, period, period.step()).stream()
                .map(series -> new Alert(series.label("alertname", null), series.alertSubject(),
                        when.show(series.points().getFirst().at()), when.show(series.points().getLast().at())))
                .toList();
    }
}
