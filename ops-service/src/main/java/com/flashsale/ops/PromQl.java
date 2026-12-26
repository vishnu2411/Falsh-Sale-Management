package com.flashsale.ops;

/** Pieces of queries and answers that several classes need. */
final class PromQl {

    /**
     * Every request to the site, as buyers see it. Not closed, so that more labels can follow. This handler is counted
     * once for each request, whether the site answers to a domain name or to any address. "request_body" is counted
     * only without a name, because Caddy then puts the site's handlers one level higher.
     */
    static final String EDGE_REQUESTS = "caddy_http_request_duration_seconds_count{handler=\"subroute\"";
    static final String EDGE_BUCKETS = EDGE_REQUESTS.replace("_count", "_bucket");
    /** Leaves out health checks and paths that do not exist. */
    static final String REAL_ENDPOINTS = "{uri!~\"/actuator.*|UNKNOWN\"}";
    static final String FIRING_ALERTS = "ALERTS{alertstate=\"firing\"}";

    private PromQl() {
    }

    /** Three decimals are plenty for a reader. */
    static double round(double value) {
        return Math.round(value * 1000) / 1000.0;
    }
}
