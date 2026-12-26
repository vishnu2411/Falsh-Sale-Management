package com.flashsale.ops;

import com.flashsale.ops.InvestigationReport.Alert;
import com.flashsale.ops.InvestigationReport.Cause;
import com.flashsale.ops.InvestigationReport.Errors;
import com.flashsale.ops.InvestigationReport.Signal;
import com.flashsale.ops.InvestigationReport.Slow;
import java.util.List;
import java.util.regex.Pattern;

/**
 * The part of an investigation that anyone may see. Log lines and correlation IDs are left out, because they lead to
 * single users and orders.
 */
record PublicReport(String from, String to, String comparedWithFrom, long requests, long requestsBefore,
                    List<Cause> likelyCauses, List<Errors> buyersSaw, List<Errors> serverErrors,
                    List<Errors> refusals, List<Slow> slowest, List<Signal> signals, List<Alert> alerts,
                    List<String> notes) {

    /** IDs and network addresses. The evidence for a cause may quote a log line. */
    private static final Pattern PRIVATE = Pattern.compile(
            "(?i)[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}|\\b\\d{1,3}(\\.\\d{1,3}){3}\\b");

    static PublicReport of(InvestigationReport report) {
        return new PublicReport(report.from(), report.to(), report.comparedWithFrom(), report.requests(),
                report.requestsBefore(), report.likelyCauses().stream().map(PublicReport::withoutIds).toList(),
                report.buyersSaw(), report.serverErrors(), report.refusals(), report.slowest(), report.signals(),
                report.alerts(), report.notes());
    }

    private static Cause withoutIds(Cause cause) {
        return new Cause(cause.cause(), cause.evidence().stream()
                .map(line -> PRIVATE.matcher(line).replaceAll("(hidden)")).toList());
    }
}
