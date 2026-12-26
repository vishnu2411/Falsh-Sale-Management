package com.flashsale.ops;

import java.util.List;

/** What an investigation found. The AI reads it as JSON, so the names of the fields explain themselves. */
record InvestigationReport(String from, String to, String comparedWithFrom, long requests, long requestsBefore,
                           List<Cause> likelyCauses, List<Errors> buyersSaw, List<Errors> serverErrors,
                           List<Errors> refusals, List<Slow> slowest, List<Signal> signals, List<Alert> alerts,
                           List<Messages> warningsAndErrors, List<String> infrastructureLog, List<String> notes) {

    record Cause(String cause, List<String> evidence) {
    }

    record Errors(String service, String endpoint, String status, long count, long before, String first, String last,
                  String worstMinute) {
    }

    record Slow(String service, String endpoint, double worstP95Seconds, String at, Double beforeP95Seconds) {
    }

    record Signal(String name, String service, double worst, String at, double before) {
    }

    record Alert(String name, String about, String from, String to) {
    }

    /** Log lines that say the same. */
    record Messages(String service, String level, String message, long count, String first, String last,
                    String exampleCorrelationId) {

        String asEvidence() {
            return "%s logged %d times from %s to %s: %s".formatted(service, count, first, last, message);
        }
    }
}
