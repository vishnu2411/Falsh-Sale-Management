package com.flashsale.common;

/** This event can never be handled, so trying again is pointless. It goes straight to the dead-letter topic. */
public class BadEventException extends RuntimeException {

    public BadEventException(String message) {
        super(message);
    }

    public BadEventException(String message, Throwable cause) {
        super(message, cause);
    }
}
