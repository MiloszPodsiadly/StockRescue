package com.stockrescue.saleshistory.domain;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;

/** Source-reported daily history is accepted only after the store-local business day closes. */
public final class HistoricalBusinessDatePolicy {
    private HistoricalBusinessDatePolicy() { }

    public static boolean isClosed(LocalDate businessDate, String storeTimezone, Instant now) {
        return businessDate.isBefore(now.atZone(ZoneId.of(storeTimezone)).toLocalDate());
    }
}
