package com.nbh.backend.analytics.traffic;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

public final class TrafficDtos {

    private TrafficDtos() {}

    /** One visit, as the website reports it on its first page. Nothing personal: the visitor id is random. */
    public record VisitRequest(
            @NotNull UUID visitor,
            @NotNull @Size(max = 24) String channel,
            @Size(max = 200) String source,
            @Size(max = 200) String campaign,
            @Size(max = 1000) String landing,
            @Size(max = 10) String device,
            @Size(max = 200) String referrer) {}

    /** The id is null when the visit was not kept (a bot, or too many from one address). */
    public record VisitResponse(UUID id) {}

    public record EventRequest(@NotNull @Size(max = 24) String kind, @PositiveOrZero BigDecimal value,
                               @Size(max = 24) String detail) {}

    /** A row of the report: a channel, or one source inside it. Money is KES; revenue counts paid orders' products only. */
    public record SourceRow(
            String channel,
            String source,
            long visits,
            long addToCarts,
            long checkoutsStarted,
            long whatsappBaskets,
            BigDecimal whatsappBasketValue,
            long whatsappChats,
            long orders,
            long paidOrders,
            BigDecimal revenue,
            BigDecimal spend,
            long detailsDone,
            long placeTapped,
            long placeFailed,
            long payPageSeen,
            long paidClaimsSent) {}

    public record DayRow(LocalDate day, long visits, long paidOrders, BigDecimal revenue,
                         BigDecimal adsRevenue, BigDecimal spend) {}

    public record SourcesReport(LocalDate from, LocalDate to, String touch,
                                List<SourceRow> channels, List<SourceRow> sources, List<DayRow> days) {}

    public record SpendRow(LocalDate day, String channel, BigDecimal amountKes, String note, String updatedBy) {}

    public record SpendRequest(@NotNull LocalDate day, @NotNull @Size(max = 24) String channel,
                               @NotNull @PositiveOrZero BigDecimal amountKes, @Size(max = 200) String note) {}

    public record ExitReasonRequest(@NotNull @Size(max = 24) String step, @NotNull @Size(max = 32) String reason,
                                    @Size(max = 5000) String note) {}

    public record DropoffFunnelRow(String channel, long checkoutStarted, long reviewReached, long placeTapped,
                                   long placeFailed, long ordered, long paidClaimSent) {}

    public record DropoffReasonRow(String channel, String step, String reason, long count) {}

    public record DropoffNote(Instant at, String channel, String step, String reason, String note) {}

    /** Admin > Analytics > Sources, "AI assistants": what AI fetchers read, and DIRECT visits that probably followed. */
    public record AiReport(LocalDate from, LocalDate to, boolean fetchLogging, List<AiBotRow> bots, List<AiPageRow> pages,
                           long directVisits, List<AiProbableRow> probable, List<AiMatch> matches,
                           List<ReferrerRow> referrers) {}

    public record AiBotRow(String bot, String assistant, String kind, long reads, long pages, Instant lastAt) {}

    public record AiPageRow(String path, String assistant, long liveReads, long otherReads, Instant lastAt) {}

    /** DIRECT visits that landed on a page this assistant had read for someone just before: likely, not certain. */
    public record AiProbableRow(String assistant, long visits, long orders) {}

    public record AiMatch(Instant visitAt, String landing, String assistant, String bot, long minutesAfter) {}

    public record ReferrerRow(String channel, String host, long visits) {}

    public record DropoffReport(List<DropoffFunnelRow> funnel, List<DropoffReasonRow> reasons, List<DropoffNote> notes) {}
}
