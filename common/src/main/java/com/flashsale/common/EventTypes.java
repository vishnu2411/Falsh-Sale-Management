package com.flashsale.common;

/** The type of every event and command. The schema of each one is in contracts/events. */
public final class EventTypes {

    public static final String STOCK_CHANGED = "StockChanged";

    public static final String RESERVATION_CONFIRMED = "ReservationConfirmed";
    public static final String RESERVATION_CONFIRM_REJECTED = "ReservationConfirmRejected";
    public static final String RESERVATION_RELEASED = "ReservationReleased";

    public static final String CONFIRM_RESERVATION = "ConfirmReservation";
    public static final String RELEASE_RESERVATION = "ReleaseReservation";

    public static final String ORDER_CONFIRMED = "OrderConfirmed";
    public static final String ORDER_CANCELLED = "OrderCancelled";

    private EventTypes() {
    }
}
