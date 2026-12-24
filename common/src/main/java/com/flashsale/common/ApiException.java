package com.flashsale.common;

import org.springframework.http.HttpStatus;

/** An expected failure that maps straight to an error response. */
public class ApiException extends RuntimeException {

    private final HttpStatus status;
    private final String code;

    public ApiException(HttpStatus status, String code, String message) {
        // Sold-out answers are frequent during a sale, so skip the cost of a stack trace.
        super(message, null, false, false);
        this.status = status;
        this.code = code;
    }

    public static ApiException notFound(String what) {
        return new ApiException(HttpStatus.NOT_FOUND, "not_found", what + " not found");
    }

    public static ApiException notBuiltYet(String what, int phase) {
        return new ApiException(HttpStatus.NOT_IMPLEMENTED, "not_implemented",
                "The request is valid, but " + what + " arrives in phase " + phase);
    }

    /** Only for requests that changed nothing, because the caller is told to send the request again. */
    public static ApiException overloaded() {
        return new ApiException(HttpStatus.TOO_MANY_REQUESTS, "overloaded", "Too many requests right now. Try again shortly");
    }

    public HttpStatus status() {
        return status;
    }

    public String code() {
        return code;
    }
}
