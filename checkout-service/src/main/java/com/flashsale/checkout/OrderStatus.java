package com.flashsale.checkout;

/** {@link Orders} explains how an order moves from one to the next. */
enum OrderStatus { PENDING_PAYMENT, PAID, CONFIRMED, CANCELLED, REFUNDING, REFUNDED }
