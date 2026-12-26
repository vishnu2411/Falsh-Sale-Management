package com.flashsale.ops;

import com.flashsale.ops.InvestigationReport.Cause;
import com.flashsale.ops.InvestigationReport.Messages;
import com.flashsale.ops.InvestigationReport.Signal;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.SortedSet;
import java.util.TreeSet;

/**
 * Which services had trouble with the database.
 *
 * <p>Waiting for a connection does not mean that the database is down: in a busy sale every service queues for a
 * moment. Only requests that failed for want of the database, in several services at once, point to the server they
 * share.
 *
 * @param failed  services that gave up on some requests
 * @param waiting services that had requests in the queue for a connection
 */
record DatabaseCheck(SortedSet<String> failed, SortedSet<String> waiting, List<String> evidence) {

    static DatabaseCheck of(List<Messages> messages, List<Signal> signals) {
        var check = new DatabaseCheck(new TreeSet<>(), new TreeSet<>(), new ArrayList<>());
        for (var group : messages) {
            if (group.message().contains("The database is not available")) {
                check.failed.add(group.service());
                check.evidence.add(group.asEvidence());
            }
        }
        for (var signal : signals) {
            if (signal.name().equals(SignalCheck.DATABASE_WAITING)) {
                check.waiting.add(signal.service().replace("-service", ""));
                check.evidence.add("%s requests in %s waited for a database connection at %s".formatted(signal.worst(),
                        signal.service(), signal.at()));
            }
        }
        return check;
    }

    Optional<Cause> serverDown() {
        return failed.size() > 1
                ? Optional.of(new Cause("PostgreSQL did not answer. " + String.join(", ", failed)
                        + " all lost it at the same time, and the database server is all they share", evidence))
                : Optional.empty();
    }

    /** From this alone we cannot tell a crowd from a slow database, so it names both. */
    Optional<Cause> connectionsShort() {
        var services = new TreeSet<>(failed);
        services.addAll(waiting);
        if (services.isEmpty() || failed.size() > 1) {
            return Optional.empty();
        }
        return Optional.of(new Cause(String.join(", ", services) + " had to wait for database connections. Either "
                + "there was more work than connections, or PostgreSQL was slow", evidence));
    }
}
