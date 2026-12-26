package com.flashsale.common;

import org.springframework.http.HttpStatus;

/** Sheds load. Thrown only before anything has changed, because the caller is told to send the request again. */
public class BusyException extends ApiException {

    private final long retryAfterSeconds;
    private final Long position;

    private BusyException(String code, String message, long retryAfterSeconds, Long position) {
        super(HttpStatus.TOO_MANY_REQUESTS, code, message);
        this.retryAfterSeconds = retryAfterSeconds;
        this.position = position;
    }

    public static BusyException overloaded() {
        return new BusyException("overloaded", "Too many requests right now. Try again shortly", 1, null);
    }

    static BusyException tooFast(long retryAfterSeconds) {
        return new BusyException("rate_limited", "You are sending requests too fast", retryAfterSeconds, null);
    }

    public static BusyException waitingRoom(long position, long retryAfterSeconds) {
        return new BusyException("waiting_room",
                "Many people want this. Your place is kept, so try again after the given time",
                retryAfterSeconds, position);
    }

    long retryAfterSeconds() {
        return retryAfterSeconds;
    }

    public Long position() {
        return position;
    }
}
