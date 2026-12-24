package com.flashsale.common;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * The body of every error response.
 *
 * @param position the caller's place in the waiting room. Left out of every other error
 */
public record ApiError(String error, String message, String correlationId,
                       @JsonInclude(JsonInclude.Include.NON_NULL) Long position) {

    public static ApiError of(String error, String message) {
        return new ApiError(error, message, CorrelationId.current(), null);
    }
}
