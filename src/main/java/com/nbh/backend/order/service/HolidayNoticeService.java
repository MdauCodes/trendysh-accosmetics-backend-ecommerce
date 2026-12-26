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
import com.nbh.backend.payment.entity.PaymentClaim;
import com.nbh.backend.payment.entity.PaymentRecord;
import com.nbh.backend.payment.repository.PaymentClaimRepository;
import com.nbh.backend.payment.repository.PaymentRecordRepository;
import com.nbh.backend.payment.service.BankPaymentSettings;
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
 * Everyone gets the same words (owner, 26 Dec 2026): the order is prepared when the shops reopen, someone will reach out,
 * and they can reach us too. It never mentions payment. Only counts and order numbers are logged.
 */
@Slf4j
@Service
public class HolidayNoticeService {

    private static final List<OrderStatus> WAITING =
            List.of(OrderStatus.PENDING_PAYMENT, OrderStatus.PAID, OrderStatus.PICKING, OrderStatus.READY);
    private static final Duration DEFAULT_LOOK_BACK = Duration.ofDays(5);
    private static final String HEADLINE = "We have your order";

    /** For the staff's counts only. LAPSED is unpaid with the stock hold over; REJECTED said they paid, not matched. */
    private enum Kind { UNPAID, LAPSED, REJECTED, CLAIMED, PAID }

    private record Waiting(String orderNo, BigDecimal total, Kind kind) {}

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
        return new Waiting(order.getOrderNo(), order.getGrandTotal(), kind(order));
    }

    private Kind kind(CustomerOrder order) {
        List<PaymentRecord> payments = paymentRecordRepository.findByOrderId(order.getId());
        if (order.getStatus() != OrderStatus.PENDING_PAYMENT
                || payments.stream().anyMatch(p -> p.getStatus() == PaymentRecord.PaymentStatus.SUCCESS)) {
            return Kind.PAID;
        }
        List<PaymentClaim> claims = claimRepository.findByOrderIdNewestFirst(order.getId());
        if (!claims.isEmpty()) {
            return claims.stream().anyMatch(c -> c.getStatus() == PaymentClaim.ClaimStatus.PENDING)
                    ? Kind.CLAIMED : Kind.REJECTED;
        }
        Instant now = Instant.now(clock);
        return payments.stream().anyMatch(p -> p.getExpiresAt() != null && p.getExpiresAt().isAfter(now))
                ? Kind.UNPAID : Kind.LAPSED;
    }

    // ---- words

    private Message sample(Closure closure) {
        return message(closure, "there", List.of(new Waiting("SO-TEST-1", new BigDecimal("1000"), Kind.LAPSED)));
    }

    private Message message(Closure closure, String firstName, List<Waiting> orders) {
        boolean one = orders.size() == 1;
        String subject = "Your Trendysh order: we're back on " + closure.reopenDay();
        String intro = "Thank you for ordering from Trendysh. Our shops are closed for " + closure.reason()
                + ". We will prepare your " + (one ? "order" : "orders") + " on " + closure.reopenDay()
                + ", and someone from our team will reach out to you.";
        String note = "You can also reach us: call or WhatsApp " + settings.supportWhatsapp() + ".";

        List<Line> lines = new ArrayList<>();
        StringBuilder text = new StringBuilder("Hi ").append(firstName).append(",\n\n").append(intro).append("\n\n");
        for (Waiting order : orders) {
            String line = "Order " + order.orderNo();
            String total = OrderEmailService.ksh(order.total());
            lines.add(new Line(line, total));
            text.append(line).append("  ").append(total).append("\n");
        }
        String link = frontendUrl + "/track?order=" + orders.get(0).orderNo();
        text.append("\nSee your order:\n").append(link).append("\n\n").append(note).append("\n\nTrendysh Accosmetic");

        String html = EmailTemplates.orderMessage(frontendUrl + "/trendysh-logo.png", firstName,
                one ? HEADLINE : "We have your orders", intro, List.of(), lines, null, null, "See my order", link, note);
        return new Message(subject, text.toString(), html);
    }

    private void publish(String to, Message message) {
        events.publishEvent(new CustomerEmailRequestedEvent(to, message.subject(), message.text(), message.html()));
    }
}
