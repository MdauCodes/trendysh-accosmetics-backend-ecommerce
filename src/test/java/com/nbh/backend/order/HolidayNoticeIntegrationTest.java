package com.nbh.backend.order;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jayway.jsonpath.JsonPath;
import com.nbh.backend.common.email.EmailSender;
import com.nbh.backend.common.security.JwtService;
import com.nbh.backend.payment.repository.PaymentSettingsRepository;
import com.nbh.backend.staff.repository.StaffUserRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/** The "your order is safe" notice, with a closure around the real now. The mail provider is a mock. */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class HolidayNoticeIntegrationTest {

    private static final String BASE = "/api/v1/admin/orders/holiday-notice";

    @DynamicPropertySource
    static void closedNow(DynamicPropertyRegistry registry) {
        Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        registry.add("app.shop-closures",
                () -> now.minus(1, ChronoUnit.DAYS) + "|" + now.plus(2, ChronoUnit.DAYS) + "|Christmas");
    }

    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper json;
    @Autowired private JwtService jwtService;
    @Autowired private StaffUserRepository staffUsers;
    @Autowired private PaymentSettingsRepository paymentSettings;
    @Autowired private JdbcTemplate jdbc;
    @MockitoBean private EmailSender emailSender;

    private String staffToken;
    private String variantId;
    private String since;
    private String savedPaybill;
    private final List<String> placedOrders = new ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        var admin = staffUsers.findAll().stream()
                .filter(u -> u.getStaffRole() != null && "SUPER_ADMIN".equals(u.getStaffRole().getName()))
                .findFirst().orElseThrow();
        staffToken = jwtService.generateAccessToken(admin);
        var settings = paymentSettings.findFirstByOrderByCreatedAtAsc().orElseThrow();
        savedPaybill = settings.getPaybillNumber();
        settings.setPaybillNumber("400200");
        paymentSettings.save(settings);
        variantId = newVariantWithStock();
        // Only this test's own orders: the database is shared with the rest of the suite.
        since = Instant.now().minusMillis(5).toString();
    }

    @AfterEach
    void putTheSharedDatabaseBack() {
        // The tests force statuses and the demo flag by SQL, leaving stock holds behind: other tests check the whole
        // database for consistency and count demo orders.
        for (String orderNo : placedOrders) {
            jdbc.update("UPDATE customer_order SET status = 'PENDING_PAYMENT', is_mock_data = false WHERE order_no = ?",
                    orderNo);
        }
        placedOrders.clear();
        var settings = paymentSettings.findFirstByOrderByCreatedAtAsc().orElseThrow();
        settings.setPaybillNumber(savedPaybill);
        paymentSettings.save(settings);
    }

    private JsonNode okStaff(MockHttpServletRequestBuilder request) throws Exception {
        MvcResult result = mvc.perform(request.header("Authorization", "Bearer " + staffToken)).andReturn();
        assertThat(result.getResponse().getStatus()).as(result.getResponse().getContentAsString()).isEqualTo(200);
        String body = result.getResponse().getContentAsString();
        return body.isEmpty() ? null : json.readTree(body);
    }

    private String newVariantWithStock() throws Exception {
        String body = "{\"name\":\"Holiday Test " + UUID.randomUUID().toString().substring(0, 8) + "\",\"categoryIds\":[],"
                + "\"published\":false,\"variants\":[{\"variantName\":\"Default\",\"sellingPrice\":\"1000\",\"isActive\":true}]}";
        JsonNode product = okStaff(post("/api/v1/products/draft").contentType(MediaType.APPLICATION_JSON).content(body));
        String productId = product.get("id").asText();
        String variant = product.get("variants").get(0).get("id").asText();
        okStaff(put("/api/v1/products/" + productId + "/variants/" + variant + "/stock")
                .contentType(MediaType.APPLICATION_JSON).content("{\"quantity\":500,\"unitCost\":100}"));
        okStaff(post("/api/v1/products/" + productId + "/publish"));
        return variant;
    }

    private record Placed(String orderNo, String reference) {}

    private Placed placeOrder(String email) throws Exception {
        String session = UUID.randomUUID().toString();
        MvcResult added = mvc.perform(post("/api/v1/cart/items").header("X-Cart-Session", session)
                .contentType(MediaType.APPLICATION_JSON).content("{\"variantId\":\"" + variantId + "\",\"qty\":1}")).andReturn();
        assertThat(added.getResponse().getStatus()).isEqualTo(200);
        String body = """
                {"customerName":"Njeri Christine","guestEmail":"%s","guestPhone":"%s","fulfilmentType":"PICKUP",
                 "deliveryAddress":"Simara Mall"}
                """.formatted(email, TestContacts.phone());
        MvcResult placed = mvc.perform(post("/api/v1/checkout").header("X-Cart-Session", session)
                .contentType(MediaType.APPLICATION_JSON).content(body)).andReturn();
        assertThat(placed.getResponse().getStatus()).as(placed.getResponse().getContentAsString()).isEqualTo(200);
        String response = placed.getResponse().getContentAsString();
        Placed order = new Placed(JsonPath.read(response, "$.order.orderNo"),
                JsonPath.read(response, "$.paymentInstructions.reference"));
        placedOrders.add(order.orderNo());
        return order;
    }

    private void status(Placed order, String status) {
        jdbc.update("UPDATE customer_order SET status = ? WHERE order_no = ?", status, order.orderNo());
    }

    private String textSentTo(String email) {
        ArgumentCaptor<String> text = ArgumentCaptor.forClass(String.class);
        verify(emailSender).send(eq(email), eq(subject), text.capture(), anyString());
        return text.getValue();
    }

    private String subject;

    private JsonNode preview() throws Exception {
        JsonNode preview = okStaff(get(BASE + "/preview").param("since", since));
        subject = preview.get("sampleSubject").asText();
        return preview;
    }

    @Test
    void oneEmailPerAddressThatNeverAsksAPaidOrClaimedOrderToPayAndNeverGoesTwice() throws Exception {
        String unpaid = TestContacts.email();
        Placed first = placeOrder(unpaid);
        Placed second = placeOrder(unpaid.toUpperCase());

        String claimedEmail = TestContacts.email();
        Placed claimed = placeOrder(claimedEmail);
        MvcResult claim = mvc.perform(post("/api/v1/payments/pay/" + claimed.orderNo() + "/claim")
                .param("ref", claimed.reference()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"transactionCode\":\"QR" + UUID.randomUUID().toString().replace("-", "").substring(0, 9)
                        .toUpperCase() + "\",\"amount\":1000}")).andReturn();
        assertThat(claim.getResponse().getStatus()).isEqualTo(200);

        String paidEmail = TestContacts.email();
        status(placeOrder(paidEmail), "PAID");

        String delivered = TestContacts.email();
        status(placeOrder(delivered), "DELIVERED");
        String cancelled = TestContacts.email();
        status(placeOrder(cancelled), "CANCELLED");
        String mock = TestContacts.email();
        jdbc.update("UPDATE customer_order SET is_mock_data = true WHERE order_no = ?", placeOrder(mock).orderNo());
        Placed noEmail = placeOrder(TestContacts.email());
        jdbc.update("UPDATE customer_order SET guest_email = NULL WHERE order_no = ?", noEmail.orderNo());
        reset(emailSender);

        JsonNode preview = preview();
        assertThat(preview.get("customers").asInt()).isEqualTo(3);
        assertThat(preview.get("orders").asInt()).isEqualTo(4);
        assertThat(preview.get("unpaid").asInt()).isEqualTo(2);
        assertThat(preview.get("claimed").asInt()).isEqualTo(1);
        assertThat(preview.get("paid").asInt()).isEqualTo(1);
        assertThat(preview.get("ordersWithoutEmail").toString()).contains(noEmail.orderNo());
        assertThat(preview.get("sampleText").asText()).contains("Hi there,", "SO-TEST-1", "SO-TEST-2", "SO-TEST-3");
        assertThat(preview.toString()).doesNotContain("@");

        MvcResult wrong = mvc.perform(post(BASE + "/send").param("expectedCustomers", "2").param("since", since)
                .header("Authorization", "Bearer " + staffToken)).andReturn();
        assertThat(wrong.getResponse().getStatus()).isEqualTo(409);
        verifyNoInteractions(emailSender);

        JsonNode sent = okStaff(post(BASE + "/send").param("expectedCustomers", "3").param("since", since));
        assertThat(sent.get("customers").asInt()).isEqualTo(3);
        assertThat(textSentTo(unpaid)).contains("Hi Njeri,", first.orderNo(), second.orderNo(), "Paybill 400200",
                "&ref=" + first.reference(), "&ref=" + second.reference());
        assertThat(textSentTo(claimedEmail)).contains("no need to pay again").doesNotContain("Paybill");
        assertThat(textSentTo(paidEmail)).contains("Paid, thank you.").doesNotContain("Paybill");
        for (String skipped : new String[] {delivered, cancelled, mock}) {
            verify(emailSender, never()).send(eq(skipped), anyString(), anyString(), anyString());
        }

        reset(emailSender);
        JsonNode after = preview();
        assertThat(after.get("customers").asInt()).isZero();
        assertThat(after.get("alreadySent").asInt()).isEqualTo(3);
        assertThat(okStaff(post(BASE + "/send").param("expectedCustomers", "0").param("since", since))
                .get("customers").asInt()).isZero();
        verifyNoInteractions(emailSender);
    }

    /** After the hold the stock may be sold, and a rejected claim means money may already be with the shop. */
    @Test
    void aLapsedHoldOrARejectedClaimIsNeverGivenThePaybill() throws Exception {
        String lapsedEmail = TestContacts.email();
        Placed lapsed = placeOrder(lapsedEmail);
        jdbc.update("UPDATE payment_record SET expires_at = now() - interval '1 minute' WHERE payment_reference = ?",
                lapsed.reference());
        String rejectedEmail = TestContacts.email();
        Placed rejected = placeOrder(rejectedEmail);
        mvc.perform(post("/api/v1/payments/pay/" + rejected.orderNo() + "/claim")
                .param("ref", rejected.reference()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"transactionCode\":\"QR" + UUID.randomUUID().toString().replace("-", "").substring(0, 9)
                        .toUpperCase() + "\",\"amount\":1000}")).andReturn();
        assertThat(jdbc.update("UPDATE payment_claim SET status = 'REJECTED' WHERE payment_record_id = "
                + "(SELECT id FROM payment_record WHERE payment_reference = ?)", rejected.reference())).isEqualTo(1);
        reset(emailSender);

        JsonNode preview = preview();
        assertThat(preview.get("lapsed").asInt()).isEqualTo(1);
        assertThat(preview.get("rejected").asInt()).isEqualTo(1);
        assertThat(preview.get("unpaid").asInt()).isZero();
        okStaff(post(BASE + "/send").param("expectedCustomers", "2").param("since", since));

        assertThat(textSentTo(lapsedEmail)).contains("wait before paying").doesNotContain("Paybill");
        assertThat(textSentTo(rejectedEmail)).contains("check your payment with you").doesNotContain("Paybill", "Not paid");
    }

    @Test
    void theTestSendGoesToOneAddressAndRecordsNothing() throws Exception {
        int before = jdbc.queryForObject("SELECT count(*) FROM holiday_notice_sent", Integer.class);
        reset(emailSender);
        String to = TestContacts.email();

        okStaff(post(BASE + "/test").param("to", to));

        preview();
        assertThat(textSentTo(to)).contains("SO-TEST-1", "SO-TEST-2", "SO-TEST-3", "Paybill 400200");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM holiday_notice_sent", Integer.class)).isEqualTo(before);
    }
}
