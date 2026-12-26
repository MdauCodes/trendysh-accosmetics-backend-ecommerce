package com.nbh.backend.order.dto;

import java.util.List;

/** What staff see about the holiday notice: counts and order numbers, never a customer's details. */
public final class HolidayNoticeDtos {

    private HolidayNoticeDtos() {}

    /** The counts are of those still to be told; {@code alreadySent} counts addresses that have had it. */
    public record Preview(String noticeKey, String reopenDay, int customers, int orders, long unpaid, long lapsed, long rejected,
                          long claimed,
                          long paid, int alreadySent, List<String> ordersWithoutEmail, String sampleSubject,
                          String sampleText) {}

    public record SendResult(String noticeKey, int customers, int orders, int alreadySent) {}
}
