package com.salonplatform.domain.enums;

/** Which date the bookings list's from/to range applies to. */
public enum BookingDateBasis {
    /** When the visit was created (default). */
    VISIT,
    /** When the payment was recorded — the rule Payment Mix uses, so the two reconcile. */
    PAID
}
