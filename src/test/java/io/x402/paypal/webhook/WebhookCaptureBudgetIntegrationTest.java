package io.x402.paypal.webhook;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;

import io.x402.paypal.security.CryptoService;
import io.x402.paypal.x402.PaymentPayloadCodec;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:webhook_capture_budget_test;DB_CLOSE_DELAY=-1",
        "x402.master-key=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=",
        "x402.vault-key=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="
})
@AutoConfigureMockMvc
class WebhookCaptureBudgetIntegrationTest {

    private static final String AGT_1 = "agt_1";
    private static final String KEY_1 = "key-for-agt-1";
    private static final String QUOTE_URL = "http://localhost/v1/premium/quote";
    private static final String Q = "{\"quote\":\"Q-premium-content\"}";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private CryptoService cryptoService;

    @Autowired
    private PaymentPayloadCodec codec;

    @BeforeEach
    void setUp() {
        jdbc.update("DELETE FROM webhook_event");
        jdbc.update("DELETE FROM payment_attempt");
        jdbc.update("DELETE FROM challenge");
        jdbc.update("DELETE FROM enrollment");
        jdbc.update("DELETE FROM principal");
        insertAgent(AGT_1, KEY_1, 1000L, 0L);
    }

    @Test
    void a1_failedAttemptReservesBudgetAndSettles() throws Exception {
        insertChallenge("ch_1", AGT_1, QUOTE_URL, "GET", 100, "USD", "nonce_1",
                LocalDateTime.now().plusMinutes(5), LocalDateTime.now());
        insertAttempt("pay_1", "ch_1", AGT_1, 100, "FAILED", "ord_1", null, "PAYMENT_FAILED", Q);
        setSpent(AGT_1, 0);

        postWebhook("evt_a1", "PAYMENT.CAPTURE.COMPLETED", "cap_1", "ord_1")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ok"));

        assertThat(attemptStatus("pay_1")).isEqualTo("SETTLED");
        assertThat(captureId("pay_1")).isEqualTo("cap_1");
        assertThat(spentCents(AGT_1)).isEqualTo(100);
        assertThat(attemptCount()).isEqualTo(1);
    }

    @Test
    void a2_failedAttemptWithoutBudgetStaysFailedAndReplayRejects() throws Exception {
        insertChallenge("ch_2", AGT_1, QUOTE_URL, "GET", 100, "USD", "nonce_2",
                LocalDateTime.now().plusMinutes(5), LocalDateTime.now());
        insertAttempt("pay_2", "ch_2", AGT_1, 100, "FAILED", "ord_2", null, "PAYMENT_FAILED", Q);
        setSpent(AGT_1, 950);
        String signature = signatureFor(AGT_1, "ch_2", "nonce_2");

        postWebhook("evt_a2", "PAYMENT.CAPTURE.COMPLETED", "cap_2", "ord_2")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ok"));

        assertThat(attemptStatus("pay_2")).isEqualTo("FAILED");
        assertThat(errorCode("pay_2")).isEqualTo("BUDGET_EXCEEDED");
        assertThat(spentCents(AGT_1)).isEqualTo(950);
        assertThat(attemptCount()).isEqualTo(1);

        MvcResult result = mockMvc.perform(get("/v1/premium/quote")
                        .header("Authorization", "Bearer " + KEY_1)
                        .header("PAYMENT-SIGNATURE", signature))
                .andExpect(status().isPaymentRequired())
                .andExpect(jsonPath("$.error").value("REPLAY_DETECTED"))
                .andExpect(jsonPath("$.message").value("Challenge was already used"))
                .andReturn();
        assertThat(result.getResponse().getContentAsString()).doesNotContain(Q);
        assertThat(attemptCount()).isEqualTo(1);
    }

    @Test
    void a3_failedAttemptAllowsExactRemainingBudget() throws Exception {
        insertAttempt("pay_3", "ch_3", AGT_1, 100, "FAILED", "ord_3", null, "PAYMENT_FAILED", Q);
        setSpent(AGT_1, 900);

        postWebhook("evt_a3", "PAYMENT.CAPTURE.COMPLETED", "cap_3", "ord_3")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ok"));

        assertThat(attemptStatus("pay_3")).isEqualTo("SETTLED");
        assertThat(captureId("pay_3")).isEqualTo("cap_3");
        assertThat(spentCents(AGT_1)).isEqualTo(1000);
    }

    @Test
    void a4_processingAttemptSettlesWithoutChargingAgain() throws Exception {
        insertAttempt("pay_4", "ch_4", AGT_1, 100, "PROCESSING", "ord_4", null, null, Q);
        setSpent(AGT_1, 100);

        postWebhook("evt_a4", "PAYMENT.CAPTURE.COMPLETED", "cap_4", "ord_4")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ok"));

        assertThat(attemptStatus("pay_4")).isEqualTo("SETTLED");
        assertThat(captureId("pay_4")).isEqualTo("cap_4");
        assertThat(spentCents(AGT_1)).isEqualTo(100);
    }

    @Test
    void a5_requiresActionResultAttemptSettlesWithoutChargingAgain() throws Exception {
        insertAttempt("pay_5", "ch_5", AGT_1, 100, "REQUIRES_ACTION", "ord_5", null, null, Q);
        setSpent(AGT_1, 100);

        postWebhook("evt_a5", "PAYMENT.CAPTURE.COMPLETED", "cap_5", "ord_5")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ok"));

        assertThat(attemptStatus("pay_5")).isEqualTo("SETTLED");
        assertThat(captureId("pay_5")).isEqualTo("cap_5");
        assertThat(spentCents(AGT_1)).isEqualTo(100);
    }

    @Test
    void a6_settledAttemptIsUnchanged() throws Exception {
        insertAttempt("pay_6", "ch_6", AGT_1, 100, "SETTLED", "ord_6", "cap_6", null, Q);
        setSpent(AGT_1, 100);

        postWebhook("evt_a6", "PAYMENT.CAPTURE.COMPLETED", "cap_6", "ord_6")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ok"));

        assertThat(attemptStatus("pay_6")).isEqualTo("SETTLED");
        assertThat(captureId("pay_6")).isEqualTo("cap_6");
        assertThat(spentCents(AGT_1)).isEqualTo(100);
        assertThat(attemptCount()).isEqualTo(1);
    }

    @Test
    void a7_captureCompletedThenReplayServesContentWithBudgetCharged() throws Exception {
        insertChallenge("ch_7", AGT_1, QUOTE_URL, "GET", 100, "USD", "nonce_7",
                LocalDateTime.now().plusMinutes(5), LocalDateTime.now());
        insertAttempt("pay_7", "ch_7", AGT_1, 100, "FAILED", "ord_7", null, "PAYMENT_FAILED", Q);
        setSpent(AGT_1, 0);
        String signature = signatureFor(AGT_1, "ch_7", "nonce_7");

        postWebhook("evt_a7", "PAYMENT.CAPTURE.COMPLETED", "cap_7", "ord_7")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ok"));

        MvcResult result = mockMvc.perform(get("/v1/premium/quote")
                        .header("Authorization", "Bearer " + KEY_1)
                        .header("PAYMENT-SIGNATURE", signature))
                .andExpect(status().isOk())
                .andExpect(header().string("X-X402-Replay", "true"))
                .andExpect(header().exists("PAYMENT-RESPONSE"))
                .andReturn();

        assertThat(result.getResponse().getContentAsString()).isEqualTo(Q);
        assertThat(spentCents(AGT_1)).isEqualTo(100);
        assertThat(attemptCount()).isEqualTo(1);
    }

    private org.springframework.test.web.servlet.ResultActions postWebhook(
            String eventId, String type, String captureId, String orderId) throws Exception {
        String body = """
                {
                  "id": "%s",
                  "event_type": "%s",
                  "resource": {
                    "id": "%s",
                    "supplementary_data": {
                      "related_ids": {
                        "order_id": "%s"
                      }
                    }
                  }
                }
                """.formatted(eventId, type, captureId, orderId);
        return mockMvc.perform(post("/webhooks/paypal")
                .contentType(MediaType.APPLICATION_JSON)
                .content(body));
    }

    private String signatureFor(String agentId, String challengeId, String nonce) {
        long timestamp = Instant.now().getEpochSecond();
        String canonical = codec.canonical(challengeId, "GET", QUOTE_URL, "100", "USD", nonce, timestamp);
        String signature = cryptoService.sign(canonical, cryptoService.agentHmacSecret(agentId));
        PaymentPayloadCodec.PaymentPayload payload = new PaymentPayloadCodec.PaymentPayload(
                2, null,
                new PaymentPayloadCodec.Payload(agentId, challengeId, nonce, timestamp, signature));
        return codec.encode(payload);
    }

    private void insertAgent(String agentId, String apiKey, long budgetCents, long spentCents) {
        jdbc.update("""
                INSERT INTO principal (id, name, api_key_hash, budget_cents, spent_cents, period_start, status, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """,
                agentId, "Agent " + agentId, cryptoService.sha256Hex(apiKey), budgetCents, spentCents,
                LocalDate.now(java.time.ZoneOffset.UTC).withDayOfMonth(1), "ACTIVE",
                LocalDateTime.of(2026, 1, 1, 0, 0));
        jdbc.update("""
                INSERT INTO enrollment (id, principal_id, paypal_customer_id, source_type, status, created_at)
                VALUES (?, ?, ?, ?, ?, ?)
                """,
                "enr_" + agentId, agentId, "cust_" + agentId, "PAYPAL_WALLET", "ACTIVE",
                LocalDateTime.of(2026, 1, 1, 0, 0));
    }

    private void insertChallenge(String id, String principalId, String resource, String method,
                                 long amountCents, String asset, String nonce,
                                 LocalDateTime expiresAt, LocalDateTime consumedAt) {
        jdbc.update("""
                INSERT INTO challenge (id, principal_id, resource, method, amount_cents, asset,
                                       nonce, expires_at, consumed_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                id, principalId, resource, method, amountCents, asset, nonce, expiresAt, consumedAt);
    }

    private void insertAttempt(String id, String challengeId, String principalId, long amountCents,
                               String status, String orderId, String captureId, String errorCode,
                               String contentJson) {
        LocalDateTime now = LocalDateTime.now();
        jdbc.update("""
                INSERT INTO payment_attempt (id, challenge_id, principal_id, enrollment_id, amount_cents,
                                             status, order_id, capture_id, error_code, content_json,
                                             content_type, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                id, challengeId, principalId, "enr_" + principalId, amountCents,
                status, orderId, captureId, errorCode, contentJson, "application/json", now, now);
    }

    private void setSpent(String agentId, long spentCents) {
        jdbc.update("UPDATE principal SET spent_cents = ? WHERE id = ?", spentCents, agentId);
    }

    private long spentCents(String agentId) {
        Long value = jdbc.queryForObject("SELECT spent_cents FROM principal WHERE id = ?",
                Long.class, agentId);
        return value == null ? 0L : value;
    }

    private String attemptStatus(String attemptId) {
        return jdbc.queryForObject("SELECT status FROM payment_attempt WHERE id = ?",
                String.class, attemptId);
    }

    private String captureId(String attemptId) {
        return jdbc.queryForObject("SELECT capture_id FROM payment_attempt WHERE id = ?",
                String.class, attemptId);
    }

    private String errorCode(String attemptId) {
        return jdbc.queryForObject("SELECT error_code FROM payment_attempt WHERE id = ?",
                String.class, attemptId);
    }

    private int attemptCount() {
        Integer value = jdbc.queryForObject("SELECT COUNT(*) FROM payment_attempt", Integer.class);
        return value == null ? 0 : value;
    }
}
