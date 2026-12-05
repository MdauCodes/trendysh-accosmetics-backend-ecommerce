package com.nbh.backend.analytics.traffic;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nbh.backend.common.security.JwtService;
import com.nbh.backend.staff.repository.StaffUserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * Which AI assistant sends the "direct" visits (owner, 5 Dec 2026): AI fetchers' reads are kept by bot and page, and a
 * DIRECT visit landing on a page a LIVE fetcher just read is reported as "probably" that assistant.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AiFetchIntegrationTest {

    private static final String BROWSER = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/131 Mobile Safari/537.36";
    private static final String CHATGPT = "Mozilla/5.0 AppleWebKit/537.36 (KHTML, like Gecko); compatible; ChatGPT-User/1.0; +https://openai.com/bot";
    private static final String GPTBOT = "Mozilla/5.0 AppleWebKit/537.36 (KHTML, like Gecko); compatible; GPTBot/1.2; +https://openai.com/gptbot";

    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper json;
    @Autowired private JwtService jwtService;
    @Autowired private StaffUserRepository staffUsers;
    @Autowired private JdbcTemplate jdbc;

    private String staffToken;

    @BeforeEach
    void setUp() {
        var admin = staffUsers.findAll().stream()
                .filter(u -> u.getStaffRole() != null && "SUPER_ADMIN".equals(u.getStaffRole().getName()))
                .findFirst().orElseThrow();
        staffToken = jwtService.generateAccessToken(admin);
    }

    private void fetch(String userAgent, String uri) throws Exception {
        int status = mvc.perform(post("/api/v1/public/ai-fetches").header("User-Agent", userAgent)
                .header("X-Original-URI", uri)).andReturn().getResponse().getStatus();
        assertThat(status).isEqualTo(204);
    }

    private String visit(String channel, String landing, String referrer) throws Exception {
        MvcResult r = mvc.perform(post("/api/v1/public/visits").header("User-Agent", BROWSER)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"visitor":"%s","channel":"%s","source":"","campaign":"","landing":"%s","device":"phone","referrer":"%s"}
                        """.formatted(UUID.randomUUID(), channel, landing, referrer))).andReturn();
        assertThat(r.getResponse().getStatus()).as(r.getResponse().getContentAsString()).isEqualTo(200);
        return json.readTree(r.getResponse().getContentAsString()).get("id").asText();
    }

    private JsonNode report() throws Exception {
        String today = LocalDate.now(ZoneId.of("Africa/Nairobi")).toString();
        MvcResult r = mvc.perform(get("/api/v1/admin/analytics/ai-reads").param("from", today).param("to", today)
                .header("Authorization", "Bearer " + staffToken)).andReturn();
        assertThat(r.getResponse().getStatus()).as(r.getResponse().getContentAsString()).isEqualTo(200);
        return json.readTree(r.getResponse().getContentAsString());
    }

    @Test
    void aDirectVisitRightAfterAChatGptReadIsProbablyChatGpt() throws Exception {
        String page = "/shop/ai-test-" + UUID.randomUUID().toString().substring(0, 8);
        String other = "/shop/ai-test-" + UUID.randomUUID().toString().substring(0, 8);
        fetch(CHATGPT, page + "/?utm_source=chatgpt.com");
        fetch(GPTBOT, other + "/");
        fetch(BROWSER, page + "/");             // a shopper: not kept
        fetch(CHATGPT, "/robots.txt");          // not a page: not kept

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_fetch WHERE path = ?", Long.class, page)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_fetch WHERE path = '/robots.txt'", Long.class)).isZero();

        String matched = visit("DIRECT", page + "/", "");
        String training = visit("DIRECT", other + "/", "");   // only a training crawler read it: no match
        String withRef = visit("AI_ASSISTANT", "/", "chatgpt.com");

        assertThat(jdbc.queryForObject("SELECT referrer_host FROM site_visit WHERE id = ?::uuid", String.class, withRef))
                .isEqualTo("chatgpt.com");

        JsonNode r = report();
        assertThat(r.get("fetchLogging").asBoolean()).isTrue();
        boolean matchedSeen = false, trainingSeen = false;
        for (JsonNode m : r.get("matches")) {
            if (m.get("landing").asText().equals(page + "/")) {
                matchedSeen = true;
                assertThat(m.get("assistant").asText()).isEqualTo("chatgpt");
                assertThat(m.get("bot").asText()).isEqualTo("ChatGPT-User");
            }
            if (m.get("landing").asText().equals(other + "/")) trainingSeen = true;
        }
        assertThat(matchedSeen).as("visit %s matched", matched).isTrue();
        assertThat(trainingSeen).as("visit %s must not match a training crawler", training).isFalse();

        boolean chatgptRow = false;
        for (JsonNode p : r.get("probable")) {
            if (p.get("assistant").asText().equals("chatgpt")) chatgptRow = p.get("visits").asLong() >= 1;
        }
        assertThat(chatgptRow).isTrue();
        boolean pageRow = false;
        for (JsonNode p : r.get("pages")) {
            if (p.get("path").asText().equals(page)) pageRow = p.get("liveReads").asLong() == 1;
        }
        assertThat(pageRow).isTrue();
    }

    @Test
    void aReadTooLongBeforeTheVisitIsNotAMatch() throws Exception {
        String page = "/shop/ai-test-" + UUID.randomUUID().toString().substring(0, 8);
        jdbc.update("INSERT INTO ai_fetch (bot, path, at) VALUES ('ChatGPT-User', ?, now() - interval '30 minutes')", page);
        visit("DIRECT", page, "");
        for (JsonNode m : report().get("matches")) {
            assertThat(m.get("landing").asText()).isNotEqualTo(page);
        }
    }
}
