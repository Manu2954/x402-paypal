package io.x402.paypal.premium;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Base64;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.x402.paypal.security.CryptoService;
import io.x402.paypal.x402.PaymentPayloadCodec;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:replay_resource_binding_test;DB_CLOSE_DELAY=-1",
        "x402.master-key=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=",
        "x402.vault-key=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="
})
@AutoConfigureMockMvc
class ReplayResourceBindingIntegrationTest {

    private static final String AGT_1 = "agt_1";
    private static final String AGT_2 = "agt_2";
    private static final String KEY_1 = "key-for-agt-1";
    private static final String KEY_2 = "key-for-agt-2";
    private static final String QUOTE_URL = "http://localhost/v1/premium/quote";
    private static final String REPORT_URL = "http://localhost/v1/premium/report";
    private static final String Q = "{\"quote\":\"Q-premium-content\"}";
    private static final String R = "{\"report\":\"R-premium-content\"}";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private CryptoService cryptoService;

    @Autowired
    private PaymentPayloadCodec codec;

    @Autowired
    private ObjectMapper objectMapper;

    @BeforeEach
    void setUp() {
        jdbc.update("DELETE FROM payment_attempt");
        jdbc.update("DELETE FROM challenge");
        jdbc.update("DELETE FROM enrollment");
        jdbc.update("DELETE FROM principal");
        insertAgent(AGT_1, KEY_1);
        insertAgent(AGT_2, KEY_2);
    }

    @Test
    void a1_sameResourceReplayReturnsCachedContent() throws Exception {
        insertChallenge("ch_q", AGT_1, QUOTE_URL, "GET", 100, "USD", "nonce_q",
                LocalDateTime.now().plusMinutes(5), LocalDateTime.now());
        insertSettledAttempt("pay_q", "ch_q", AGT_1, 100, Q);
        setSpent(AGT_1, 100);

        String signature = signatureFor("ch_q", "ch_q", "nonce_q", "GET", QUOTE_URL, 100, "USD", AGT_1);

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

    @Test
    void a2_quoteSignatureRejectedOnReport() throws Exception {
        insertChallenge("ch_q", AGT_1, QUOTE_URL, "GET", 100, "USD", "nonce_q",
                LocalDateTime.now().plusMinutes(5), LocalDateTime.now());
        insertSettledAttempt("pay_q", "ch_q", AGT_1, 100, Q);
        setSpent(AGT_1, 100);

        String signature = signatureFor("ch_q", "ch_q", "nonce_q", "GET", QUOTE_URL, 100, "USD", AGT_1);

        MvcResult result = mockMvc.perform(get("/v1/premium/report")
                        .header("Authorization", "Bearer " + KEY_1)
                        .header("PAYMENT-SIGNATURE", signature))
                .andExpect(status().isPaymentRequired())
                .andExpect(jsonPath("$.error").value("REPLAY_DETECTED"))
                .andExpect(jsonPath("$.message").value("Challenge was already used"))
                .andExpect(header().exists("PAYMENT-REQUIRED"))
                .andExpect(header().doesNotExist("PAYMENT-RESPONSE"))
                .andExpect(header().doesNotExist("X-X402-Replay"))
                .andReturn();

        assertThat(result.getResponse().getContentAsString()).doesNotContain(Q);
        assertThat(spentCents(AGT_1)).isEqualTo(100);
        assertThat(attemptCount()).isEqualTo(1);
    }

    @Test
    void a3_reportSignatureRejectedOnQuote() throws Exception {
        insertChallenge("ch_r", AGT_1, REPORT_URL, "GET", 200, "USD", "nonce_r",
                LocalDateTime.now().plusMinutes(5), LocalDateTime.now());
        insertSettledAttempt("pay_r", "ch_r", AGT_1, 200, R);
        setSpent(AGT_1, 200);

        String signature = signatureFor("ch_r", "ch_r", "nonce_r", "GET", REPORT_URL, 200, "USD", AGT_1);

        MvcResult result = mockMvc.perform(get("/v1/premium/quote")
                        .header("Authorization", "Bearer " + KEY_1)
                        .header("PAYMENT-SIGNATURE", signature))
                .andExpect(status().isPaymentRequired())
                .andExpect(jsonPath("$.error").value("REPLAY_DETECTED"))
                .andExpect(jsonPath("$.message").value("Challenge was already used"))
                .andExpect(header().exists("PAYMENT-REQUIRED"))
                .andExpect(header().doesNotExist("X-X402-Replay"))
                .andReturn();

        assertThat(result.getResponse().getContentAsString()).doesNotContain(R);
        assertThat(spentCents(AGT_1)).isEqualTo(200);
        assertThat(attemptCount()).isEqualTo(1);
    }

    @Test
    void a4_crossEndpointRejectionDoesNotBreakOriginalReplay() throws Exception {
        insertChallenge("ch_q", AGT_1, QUOTE_URL, "GET", 100, "USD", "nonce_q",
                LocalDateTime.now().plusMinutes(5), LocalDateTime.now());
        insertSettledAttempt("pay_q", "ch_q", AGT_1, 100, Q);
        setSpent(AGT_1, 100);

        String signature = signatureFor("ch_q", "ch_q", "nonce_q", "GET", QUOTE_URL, 100, "USD", AGT_1);

        mockMvc.perform(get("/v1/premium/report")
                        .header("Authorization", "Bearer " + KEY_1)
                        .header("PAYMENT-SIGNATURE", signature))
                .andExpect(status().isPaymentRequired())
                .andExpect(jsonPath("$.error").value("REPLAY_DETECTED"));

        MvcResult replay = mockMvc.perform(get("/v1/premium/quote")
                        .header("Authorization", "Bearer " + KEY_1)
                        .header("PAYMENT-SIGNATURE", signature))
                .andExpect(status().isOk())
                .andExpect(header().string("X-X402-Replay", "true"))
                .andReturn();

        assertThat(replay.getResponse().getContentAsString()).isEqualTo(Q);
        assertThat(spentCents(AGT_1)).isEqualTo(100);
        assertThat(attemptCount()).isEqualTo(1);
    }

    @Test
    void a5_crossEndpointRejectionReturnsFreshReportChallenge() throws Exception {
        insertChallenge("ch_q", AGT_1, QUOTE_URL, "GET", 100, "USD", "nonce_q",
                LocalDateTime.now().plusMinutes(5), LocalDateTime.now());
        insertSettledAttempt("pay_q", "ch_q", AGT_1, 100, Q);
        setSpent(AGT_1, 100);

        String signature = signatureFor("ch_q", "ch_q", "nonce_q", "GET", QUOTE_URL, 100, "USD", AGT_1);

        MvcResult result = mockMvc.perform(get("/v1/premium/report")
                        .header("Authorization", "Bearer " + KEY_1)
                        .header("PAYMENT-SIGNATURE", signature))
                .andExpect(status().isPaymentRequired())
                .andExpect(header().exists("PAYMENT-REQUIRED"))
                .andReturn();

        String required = result.getResponse().getHeader("PAYMENT-REQUIRED");
        JsonNode payload = objectMapper.readTree(decodeBase64(required));
        assertThat(payload.get("x402Version").asInt()).isEqualTo(2);
        assertThat(payload.get("resource").get("url").asText()).isEqualTo(REPORT_URL);
        assertThat(payload.get("accepts").size()).isEqualTo(1);
        JsonNode accept = payload.get("accepts").get(0);
        assertThat(accept.get("amount").asText()).isEqualTo("200");
        assertThat(accept.get("asset").asText()).isEqualTo("USD");
        assertThat(accept.get("extra").get("enrolled").asBoolean()).isTrue();
        String newChallengeId = accept.get("extra").get("challengeId").asText();
        assertThat(newChallengeId).isNotBlank().isNotEqualTo("ch_q");

        Integer unconsumed = jdbc.queryForObject("""
                SELECT COUNT(*) FROM challenge
                 WHERE principal_id = ? AND method = 'GET' AND resource = ?
                   AND amount_cents = 200 AND asset = 'USD' AND consumed_at IS NULL
                """, Integer.class, AGT_1, REPORT_URL);
        assertThat(unconsumed).isEqualTo(1);
        assertThat(spentCents(AGT_1)).isEqualTo(100);
    }

    @Test
    void a6_otherAgentSignatureStillRejectedWithInvalidChallenge() throws Exception {
        insertChallenge("ch_q", AGT_1, QUOTE_URL, "GET", 100, "USD", "nonce_q",
                LocalDateTime.now().plusMinutes(5), LocalDateTime.now());
        insertSettledAttempt("pay_q", "ch_q", AGT_1, 100, Q);
        setSpent(AGT_1, 100);

        String signature = signatureFor("ch_q", "ch_q", "nonce_q", "GET", QUOTE_URL, 100, "USD", AGT_1);

        MvcResult result = mockMvc.perform(get("/v1/premium/quote")
                        .header("Authorization", "Bearer " + KEY_2)
                        .header("PAYMENT-SIGNATURE", signature))
                .andExpect(status().isPaymentRequired())
                .andExpect(jsonPath("$.error").value("INVALID_CHALLENGE"))
                .andExpect(jsonPath("$.message").value("Challenge belongs to another agent"))
                .andExpect(header().doesNotExist("X-X402-Replay"))
                .andReturn();

        assertThat(result.getResponse().getContentAsString()).doesNotContain(Q);
        assertThat(spentCents(AGT_2)).isEqualTo(0);
        assertThat(spentCents(AGT_1)).isEqualTo(100);
    }

    private String signatureFor(String payloadAgentId, String challengeId, String nonce,
                                String method, String resource, long amountCents, String asset,
                                String signerAgentId) {
        long timestamp = Instant.now().getEpochSecond();
        String canonical = codec.canonical(challengeId, method, resource, Long.toString(amountCents),
                asset, nonce, timestamp);
        String signature = cryptoService.sign(canonical, cryptoService.agentHmacSecret(signerAgentId));
        PaymentPayloadCodec.PaymentPayload payload = new PaymentPayloadCodec.PaymentPayload(
                2, null,
                new PaymentPayloadCodec.Payload(payloadAgentId, challengeId, nonce, timestamp, signature));
        return codec.encode(payload);
    }

    private static String decodeBase64(String value) {
        try {
            return new String(Base64.getDecoder().decode(value.trim()), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException exception) {
            return new String(Base64.getUrlDecoder().decode(value.trim()), StandardCharsets.UTF_8);
        }
    }

    private void insertAgent(String agentId, String apiKey) {
        jdbc.update("""
                INSERT INTO principal (id, name, api_key_hash, budget_cents, spent_cents, period_start, status, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """,
                agentId, "Agent " + agentId, cryptoService.sha256Hex(apiKey), 10000L, 0L,
                LocalDate.of(2026, 1, 1), "ACTIVE", LocalDateTime.of(2026, 1, 1, 0, 0));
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

    private void insertSettledAttempt(String id, String challengeId, String principalId,
                                      long amountCents, String contentJson) {
        LocalDateTime now = LocalDateTime.now();
        jdbc.update("""
                INSERT INTO payment_attempt (id, challenge_id, principal_id, enrollment_id, amount_cents,
                                             status, order_id, capture_id, content_json, content_type,
                                             created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                id, challengeId, principalId, "enr_" + principalId, amountCents,
                "SETTLED", "ord_" + id, "cap_" + id, contentJson, "application/json", now, now);
    }

    private void setSpent(String agentId, long spentCents) {
        jdbc.update("UPDATE principal SET spent_cents = ? WHERE id = ?", spentCents, agentId);
    }

    private long spentCents(String agentId) {
        Long value = jdbc.queryForObject("SELECT spent_cents FROM principal WHERE id = ?",
                Long.class, agentId);
        return value == null ? 0L : value;
    }

    private int attemptCount() {
        Integer value = jdbc.queryForObject("SELECT COUNT(*) FROM payment_attempt", Integer.class);
        return value == null ? 0 : value;
    }
}
