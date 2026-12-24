package com.flashsale.common;

/** The body of every error response. */
public record ApiError(String error, String message, String correlationId) {

    public static ApiError of(String error, String message) {
        return new ApiError(error, message, CorrelationId.current());
    }
}
