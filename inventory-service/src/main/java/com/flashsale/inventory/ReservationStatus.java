package com.flashsale.inventory;

/** HELD ends once, as one of the others. Those never change again, except that a paid EXPIRED one can be CONFIRMED. */
enum ReservationStatus { HELD, CONFIRMED, RELEASED, EXPIRED }
