package com.nbh.backend.order.service;

import com.nbh.backend.common.event.CustomerEmailRequestedEvent;
import com.nbh.backend.common.hours.ShopClosures;
import com.nbh.backend.order.entity.CustomerOrder;
import com.nbh.backend.order.entity.FulfilmentType;
import com.nbh.backend.order.repository.CustomerOrderRepository;
import com.nbh.backend.payment.dto.PaymentInstructionsDto;
import com.nbh.backend.payment.entity.PaymentRecord;
import com.nbh.backend.payment.repository.PaymentRecordRepository;
import com.nbh.backend.payment.service.PaymentInstructionsService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The three order emails, during a closure and outside one. */
class OrderEmailClosureWordingTest {

    private static final String CHRISTMAS = "2026-12-24T18:00:00+03:00|2026-12-28T07:00:00+03:00|Christmas";

    private final UUID orderId = UUID.randomUUID();
    private final CustomerOrder order = new CustomerOrder();
    private final PaymentRecord payment = new PaymentRecord();
    private final CustomerOrderRepository orders = mock(CustomerOrderRepository.class);
    private final PaymentRecordRepository payments = mock(PaymentRecordRepository.class);
    private final PaymentInstructionsService instructions = mock(PaymentInstructionsService.class);

    @BeforeEach
    void setUp() {
        order.setOrderNo("SO-1");
        order.setCustomerName("Njeri");
        order.setGuestEmail("njeri@example.com");
        order.setFulfilmentType(FulfilmentType.PICKUP);
        order.setDeliveryAddress("Simara Mall");
        order.setGrandTotal(new BigDecimal("1000"));
        payment.setStatus(PaymentRecord.PaymentStatus.PENDING);
        payment.setPaymentReference("REF1");
        when(orders.findById(orderId)).thenReturn(Optional.of(order));
        when(payments.findByOrderId(orderId)).thenReturn(List.of(payment));
        when(instructions.build(any())).thenReturn(new PaymentInstructionsDto("SO-1", "REF1", new BigDecimal("1000"),
                "KES", "PENDING", null, null, null, "0700", false, "NONE", null, "Njeri", true));
    }

    private enum Email { PLACED, REMINDER, RECEIVED }

    private CustomerEmailRequestedEvent sent(Email email, String now) {
        ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);
        OrderEmailService service = new OrderEmailService(orders, payments, instructions, events,
                new ShopClosures(CHRISTMAS, Clock.fixed(Instant.parse(now), ZoneOffset.UTC)), "http://shop.test");
        switch (email) {
            case PLACED -> service.orderPlaced(orderId);
            case REMINDER -> service.paymentReminder(order, payment);
            case RECEIVED -> service.paymentReceived(orderId);
        }
        ArgumentCaptor<CustomerEmailRequestedEvent> event = ArgumentCaptor.forClass(CustomerEmailRequestedEvent.class);
        verify(events).publishEvent(event.capture());
        return event.getValue();
    }

    private static final String CLOSED = "2026-12-26T09:00:00Z";
    private static final String OPEN = "2026-12-29T09:00:00Z";

    @Test
    void placed() {
        CustomerEmailRequestedEvent closed = sent(Email.PLACED, CLOSED);
        assertThat(closed.subject()).isEqualTo("Order SO-1 received: we'll attend to it on Monday 28 December");
        assertThat(closed.textBody()).contains("Our shops are closed for Christmas, and we will attend to your order on "
                + "Monday 28 December. You can still pay now with M-PESA Paybill using the details below.")
                .doesNotContain("already preparing");

        CustomerEmailRequestedEvent open = sent(Email.PLACED, OPEN);
        assertThat(open.subject()).isEqualTo("Order SO-1 received: pay with M-PESA to get it prepared");
        assertThat(open.textBody()).contains("already preparing").doesNotContain("closed");
    }

    @Test
    void reminder() {
        CustomerEmailRequestedEvent closed = sent(Email.REMINDER, CLOSED);
        assertThat(closed.textBody()).contains("We've received your order SO-1. Our shops are closed for Christmas, and we "
                + "will attend to it on Monday 28 December. You can still pay now").doesNotContain("We're preparing");
        assertThat(sent(Email.REMINDER, OPEN).textBody()).contains("We're preparing your order SO-1")
                .doesNotContain("closed");
    }

    @Test
    void received() {
        CustomerEmailRequestedEvent closed = sent(Email.RECEIVED, CLOSED);
        assertThat(closed.textBody()).contains("Our shops are closed for Christmas, so we will attend to your order on "
                + "Monday 28 December. We'll update your order page when it can be collected at Simara Mall.")
                .doesNotContain("getting it ready");
        assertThat(sent(Email.RECEIVED, OPEN).textBody()).contains("We're getting it ready").doesNotContain("closed");

        order.setFulfilmentType(FulfilmentType.DELIVERY_COURIER);
        assertThat(sent(Email.RECEIVED, CLOSED).textBody()).contains("We'll call you then to arrange the delivery.");
    }
}
