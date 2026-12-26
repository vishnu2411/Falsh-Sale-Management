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
 * Which services had trouble with the database. One without a connection has a problem of its own. Several at the same
 * time share only the database server.
 */
record DatabaseCheck(SortedSet<String> services, List<String> evidence) {

    static DatabaseCheck of(List<Messages> messages, List<Signal> signals) {
        var check = new DatabaseCheck(new TreeSet<>(), new ArrayList<>());
        for (var group : messages) {
            if (group.message().contains("The database is not available")) {
                check.services.add(group.service());
                check.evidence.add(group.asEvidence());
            }
        }
        for (var signal : signals) {
            if (signal.name().equals(SignalCheck.DATABASE_WAITING)) {
                check.services.add(signal.service().replace("-service", ""));
                check.evidence.add("%s requests in %s waited for a database connection at %s".formatted(signal.worst(),
                        signal.service(), signal.at()));
            }
        }
        return check;
    }

    Optional<Cause> serverDown() {
        return services.size() > 1
                ? Optional.of(new Cause("PostgreSQL did not answer. " + String.join(", ", services)
                        + " all lost it at the same time, and the database server is all they share", evidence))
                : Optional.empty();
    }

    Optional<Cause> oneServiceOverloaded() {
        return services.size() == 1
                ? Optional.of(new Cause(services.first() + " had more work than database connections", evidence))
                : Optional.empty();
    }
}
