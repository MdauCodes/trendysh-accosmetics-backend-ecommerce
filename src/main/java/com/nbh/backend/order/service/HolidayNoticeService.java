package com.nbh.backend.order.service;

import com.nbh.backend.common.email.EmailTemplates;
import com.nbh.backend.common.email.EmailTemplates.Line;
import com.nbh.backend.common.event.CustomerEmailRequestedEvent;
import com.nbh.backend.common.exception.ConflictException;
import com.nbh.backend.common.exception.UnprocessableException;
import com.nbh.backend.common.hours.ShopClosures;
import com.nbh.backend.common.hours.ShopClosures.Closure;
import com.nbh.backend.order.dto.HolidayNoticeDtos.Preview;
import com.nbh.backend.order.dto.HolidayNoticeDtos.SendResult;
import com.nbh.backend.order.entity.CustomerOrder;
import com.nbh.backend.order.entity.OrderStatus;
import com.nbh.backend.order.repository.CustomerOrderRepository;
import com.nbh.backend.payment.dto.PaymentInstructionsDto;
import com.nbh.backend.payment.entity.PaymentClaim;
import com.nbh.backend.payment.entity.PaymentRecord;
import com.nbh.backend.payment.repository.PaymentClaimRepository;
import com.nbh.backend.payment.repository.PaymentRecordRepository;
import com.nbh.backend.payment.service.BankPaymentSettings;
import com.nbh.backend.payment.service.PaymentInstructionsService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * The one-off "your order is safe" notice, sent by staff during a shop closure to customers whose orders are still
 * waiting: one email per address, and never twice for the same closure ({@code holiday_notice_sent}).
 * Only counts and order numbers are logged.
 */
@Slf4j
@Service
public class HolidayNoticeService {

    private static final List<OrderStatus> WAITING =
            List.of(OrderStatus.PENDING_PAYMENT, OrderStatus.PAID, OrderStatus.PICKING, OrderStatus.READY);
    private static final Duration DEFAULT_LOOK_BACK = Duration.ofDays(5);
    private static final String HEADLINE = "We have your order";

    /**
     * UNPAID still has its stock held and may be asked to pay. LAPSED is unpaid with the hold over: its stock may have
     * been sold, so it is never given the Paybill. REJECTED said they paid and staff could not match it.
     */
    private enum Kind { UNPAID, LAPSED, REJECTED, CLAIMED, PAID }

    /** One order as it appears in the email. Paybill, account and reference are only set for an unpaid one. */
    private record Waiting(String orderNo, BigDecimal total, Kind kind, String paybill, String account,
                           BigDecimal amount, String reference) {}

    private record Customer(String email, String firstName, List<Waiting> orders) {}

    private record Audience(List<Customer> unsent, int alreadySent, List<String> withoutEmail) {
        long count(Kind kind) {
            return unsent.stream().flatMap(c -> c.orders().stream()).filter(o -> o.kind() == kind).count();
        }

        int orders() {
            return unsent.stream().mapToInt(c -> c.orders().size()).sum();
        }
    }

    private record Message(String subject, String text, String html) {}

    private final CustomerOrderRepository orderRepository;
    private final PaymentRecordRepository paymentRecordRepository;
    private final PaymentClaimRepository claimRepository;
    private final PaymentInstructionsService instructionsService;
    private final BankPaymentSettings settings;
    private final ShopClosures closures;
    private final ApplicationEventPublisher events;
    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final TransactionTemplate transaction;
    private final TransactionTemplate readOnly;
    private final String frontendUrl;

    public HolidayNoticeService(CustomerOrderRepository orderRepository,
                                PaymentRecordRepository paymentRecordRepository,
                                PaymentClaimRepository claimRepository,
                                PaymentInstructionsService instructionsService,
                                BankPaymentSettings settings,
                                ShopClosures closures,
                                ApplicationEventPublisher events,
                                JdbcTemplate jdbc,
                                Clock clock,
                                PlatformTransactionManager transactionManager,
                                @Value("${app.frontend-url:http://localhost:5250}") String frontendUrl) {
        this.orderRepository = orderRepository;
        this.paymentRecordRepository = paymentRecordRepository;
        this.claimRepository = claimRepository;
        this.instructionsService = instructionsService;
        this.settings = settings;
        this.closures = closures;
        this.events = events;
        this.jdbc = jdbc;
        this.clock = clock;
        this.transaction = new TransactionTemplate(transactionManager);
        this.readOnly = new TransactionTemplate(transactionManager);
        this.readOnly.setReadOnly(true);
        this.frontendUrl = frontendUrl.replaceAll("/+$", "");
    }

    /** Counts only: no names, addresses or phone numbers leave here. */
    public Preview preview(Instant since) {
        Closure closure = requireClosure();
        Audience audience = audience(closure, since);
        Message sample = sample(closure);
        return new Preview(noticeKey(closure), closure.reopenDay(), audience.unsent().size(), audience.orders(),
                audience.count(Kind.UNPAID), audience.count(Kind.LAPSED),
                audience.count(Kind.REJECTED), audience.count(Kind.CLAIMED), audience.count(Kind.PAID),
                audience.alreadySent(), audience.withoutEmail(), sample.subject(), sample.text());
    }

    /** The sample, to one address only. Records nothing. */
    public void sendTest(String to) {
        Closure closure = requireClosure();
        String address = to == null ? "" : to.trim();
        if (!address.matches("[^@\\s,;]+@[^@\\s,;]+")) {
            throw new UnprocessableException("Enter one email address");
        }
        Message sample = sample(closure);
        transaction.executeWithoutResult(status -> publish(address, sample));
        log.info("Holiday notice: test sent");
    }

    /** Sends to everyone not yet told, provided there are exactly as many as the caller saw in the preview. */
    public SendResult send(int expectedCustomers, Instant since) {
        Closure closure = requireClosure();
        Audience audience = audience(closure, since);
        if (audience.unsent().size() != expectedCustomers) {
            throw new ConflictException("There are now " + audience.unsent().size()
                    + " customers to tell, not " + expectedCustomers + ". Check the preview again.");
        }
        String key = noticeKey(closure);
        int sent = 0;
        int orders = 0;
        int alreadySent = audience.alreadySent();
        for (Customer customer : audience.unsent()) {
            Message message = message(closure, customer.firstName(), customer.orders());
            // The record and the send request commit together; the email goes out only after that commit.
            boolean claimed = Boolean.TRUE.equals(transaction.execute(status -> {
                int inserted = jdbc.update("INSERT INTO holiday_notice_sent (notice_key, email) VALUES (?, ?) "
                        + "ON CONFLICT DO NOTHING", key, customer.email());
                if (inserted == 1) {
                    publish(customer.email(), message);
                }
                return inserted == 1;
            }));
            if (claimed) {
                sent++;
                orders += customer.orders().size();
                log.info("Holiday notice sent for orders {}", customer.orders().stream().map(Waiting::orderNo).toList());
            } else {
                alreadySent++;
            }
        }
        log.info("Holiday notice {}: {} customers, {} orders, {} already sent", key, sent, orders, alreadySent);
        return new SendResult(key, sent, orders, alreadySent);
    }

    // ---- who

    private Closure requireClosure() {
        return closures.current().orElseThrow(() -> new ConflictException("no closure"));
    }

    private static String noticeKey(Closure closure) {
        return "closure-" + closure.from();
    }

    private Audience audience(Closure closure, Instant since) {
        Instant from = since != null ? since : closure.from().minus(DEFAULT_LOOK_BACK);
        return readOnly.execute(status -> {
            Map<String, List<CustomerOrder>> byEmail = new LinkedHashMap<>();
            List<String> withoutEmail = new ArrayList<>();
            for (CustomerOrder order : orderRepository.findWaitingSince(WAITING, from)) {
                String email = order.getGuestEmail() == null ? "" : order.getGuestEmail().trim().toLowerCase(Locale.ROOT);
                if (email.isEmpty()) {
                    withoutEmail.add(order.getOrderNo());
                } else {
                    byEmail.computeIfAbsent(email, k -> new ArrayList<>()).add(order);
                }
            }
            Set<String> told = new HashSet<>(jdbc.queryForList(
                    "SELECT email FROM holiday_notice_sent WHERE notice_key = ?", String.class, noticeKey(closure)));
            List<Customer> unsent = new ArrayList<>();
            int alreadySent = 0;
            for (Map.Entry<String, List<CustomerOrder>> entry : byEmail.entrySet()) {
                if (told.contains(entry.getKey())) {
                    alreadySent++;
                    continue;
                }
                String firstName = entry.getValue().stream()
                        .map(o -> OrderEmailService.firstNameOf(o.getCustomerName()))
                        .filter(Objects::nonNull).findFirst().orElse("there");
                unsent.add(new Customer(entry.getKey(), firstName,
                        entry.getValue().stream().map(this::waiting).toList()));
            }
            return new Audience(unsent, alreadySent, withoutEmail);
        });
    }

    private Waiting waiting(CustomerOrder order) {
        String orderNo = order.getOrderNo();
        BigDecimal total = order.getGrandTotal();
        if (order.getStatus() != OrderStatus.PENDING_PAYMENT) {
            return new Waiting(orderNo, total, Kind.PAID, null, null, null, null);
        }
        List<PaymentRecord> payments = paymentRecordRepository.findByOrderId(order.getId());
        if (payments.stream().anyMatch(p -> p.getStatus() == PaymentRecord.PaymentStatus.SUCCESS)) {
            return new Waiting(orderNo, total, Kind.PAID, null, null, null, null);
        }
        List<PaymentClaim> claims = claimRepository.findByOrderIdNewestFirst(order.getId());
        if (claims.stream().anyMatch(c -> c.getStatus() == PaymentClaim.ClaimStatus.PENDING)) {
            return new Waiting(orderNo, total, Kind.CLAIMED, null, null, null, null);
        }
        if (!claims.isEmpty()) {
            return new Waiting(orderNo, total, Kind.REJECTED, null, null, null, null);
        }
        PaymentRecord payment = payments.stream()
                .filter(p -> p.getPaymentReference() != null
                        && (p.getStatus() == PaymentRecord.PaymentStatus.INITIATED
                            || p.getStatus() == PaymentRecord.PaymentStatus.PENDING))
                .findFirst().orElse(null);
        if (payment == null || payment.getExpiresAt() == null || !payment.getExpiresAt().isAfter(Instant.now(clock))) {
            return new Waiting(orderNo, total, Kind.LAPSED, null, null, null, null);
        }
        PaymentInstructionsDto instructions = instructionsService.build(payment);
        PaymentInstructionsDto.Paybill paybill = instructions.paybill();
        return new Waiting(orderNo, total, Kind.UNPAID,
                paybill == null ? null : paybill.paybillNumber(), paybill == null ? null : paybill.accountNumber(),
                instructions.amount(), payment.getPaymentReference());
    }

    // ---- words

    private Message sample(Closure closure) {
        BigDecimal amount = new BigDecimal("1000");
        String paybill = settings.paybillNumber().isBlank() ? null : settings.paybillNumber();
        String account = paybill == null ? null
                : settings.paybillAccountFor("Test Customer", "0700000000", "SO-TEST-1", "TEST");
        return message(closure, "there", List.of(
                new Waiting("SO-TEST-1", amount, Kind.UNPAID, paybill, account, amount, "TEST"),
                new Waiting("SO-TEST-2", amount, Kind.CLAIMED, null, null, null, null),
                new Waiting("SO-TEST-3", amount, Kind.PAID, null, null, null, null),
                new Waiting("SO-TEST-4", amount, Kind.LAPSED, null, null, null, null),
                new Waiting("SO-TEST-5", amount, Kind.REJECTED, null, null, null, null)));
    }

    private Message message(Closure closure, String firstName, List<Waiting> orders) {
        String subject = "Your Trendysh order: we're back on " + closure.reopenDay();
        String intro = "Thank you for ordering from Trendysh over the holidays. Our shops are closed for " + closure.reason()
                + ", and we have your order. We will attend to it on " + closure.reopenDay() + ".";
        String note = "Questions? Call or WhatsApp us on " + settings.supportWhatsapp() + ".";

        List<Line> lines = new ArrayList<>();
        StringBuilder text = new StringBuilder("Hi ").append(firstName).append(",\n\n")
                .append(HEADLINE).append("\n\n").append(intro).append("\n\n");
        for (Waiting order : orders) {
            String line = order.orderNo() + ": " + statusLine(closure, order);
            lines.add(new Line(line, OrderEmailService.ksh(order.total())));
            text.append(line);
            // A bare web address reads badly in the designed email, which has its button; the plain text needs it.
            if (order.kind() == Kind.UNPAID) {
                text.append(" ").append(trackLink(order));
            }
            text.append("\n  Total ").append(OrderEmailService.ksh(order.total())).append("\n\n");
        }
        // One button: the first order still to be paid, otherwise the first order.
        Waiting first = orders.stream().filter(o -> o.kind() == Kind.UNPAID).findFirst().orElse(orders.get(0));
        String link = trackLink(first);
        text.append("See your order:\n").append(link).append("\n\n").append(note).append("\n\nTrendysh Accosmetic");

        String html = EmailTemplates.orderMessage(frontendUrl + "/trendysh-logo.png", firstName, HEADLINE, intro,
                List.of(), lines, null, null, "See my order", link, note);
        return new Message(subject, text.toString(), html);
    }

    private String statusLine(Closure closure, Waiting order) {
        return switch (order.kind()) {
            case PAID -> "Paid, thank you.";
            case CLAIMED -> "We have your note that you paid. We'll confirm it on " + closure.reopenDay()
                    + ", no need to pay again.";
            case LAPSED -> "Not paid yet. Please wait before paying: on " + closure.reopenDay()
                    + " we'll check your items are still in stock and tell you how to pay. Already paid? Call or WhatsApp us, "
                    + "and don't pay again.";
            case REJECTED -> "We need to check your payment with you. Please call or WhatsApp us, and don't pay again.";
            case UNPAID -> (order.paybill() == null
                    ? "Not paid yet: amount " + OrderEmailService.ksh(order.amount())
                    : "Not paid yet: Paybill " + order.paybill() + ", account " + order.account()
                            + ", amount " + OrderEmailService.ksh(order.amount()))
                    + ". Already paid? Open your order and press \"I have paid\". Don't pay again.";
        };
    }

    private String trackLink(Waiting order) {
        return frontendUrl + "/track?order=" + order.orderNo()
                + (order.reference() == null ? "" : "&ref=" + order.reference());
    }

    private void publish(String to, Message message) {
        events.publishEvent(new CustomerEmailRequestedEvent(to, message.subject(), message.text(), message.html()));
    }
}
