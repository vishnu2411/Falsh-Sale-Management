package com.flashsale.common;

import java.util.UUID;
import org.slf4j.MDC;

/** The ID that ties together every log line and event caused by one request. */
public final class CorrelationId {

    public static final String HEADER = "X-Correlation-ID";
    static final String LOG_KEY = "correlation_id";

    private CorrelationId() {
    }

    /** The current ID, or a new one for work that no request started. */
    public static String current() {
        var id = MDC.get(LOG_KEY);
        return id != null ? id : UUID.randomUUID().toString();
    }

    /** Continues the work of an earlier request, such as one that an event came from. Close it when done. */
    public static Scope use(String id) {
        var before = MDC.get(LOG_KEY);
        MDC.put(LOG_KEY, id);
        // Put back what was there, because one piece of work can run inside another.
        return () -> {
            if (before == null) {
                MDC.remove(LOG_KEY);
            } else {
                MDC.put(LOG_KEY, before);
            }
        };
    }

    public interface Scope extends AutoCloseable {
        @Override
        void close();
    }
}
