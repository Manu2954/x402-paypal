package io.x402.paypal.payments;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Base64;

import io.x402.paypal.security.CryptoService;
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
        "spring.datasource.url=jdbc:h2:mem:spend_history_test;DB_CLOSE_DELAY=-1",
        "x402.master-key=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=",
        "x402.vault-key=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="
})
@AutoConfigureMockMvc
class SpendHistoryIntegrationTest {

    private static final String AGT_1 = "agt_1";
    private static final String AGT_2 = "agt_2";
    private static final String KEY_1 = "key-for-agt-1";
    private static final String KEY_2 = "key-for-agt-2";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private CryptoService cryptoService;

    @BeforeEach
    void setUp() {
        jdbc.update("DELETE FROM payment_attempt");
        jdbc.update("DELETE FROM enrollment");
        jdbc.update("DELETE FROM principal");
        insertAgent(AGT_1, KEY_1);
        insertAgent(AGT_2, KEY_2);
    }

    @Test
    void a1_listsOwnAttemptsNewestFirst() throws Exception {
        insertAttempt("pay_1", AGT_1, "FAILED", 100, LocalDateTime.of(2026, 1, 1, 10, 0), null, "PAYMENT_FAILED");
        insertAttempt("pay_2", AGT_1, "SETTLED", 200, LocalDateTime.of(2026, 1, 1, 10, 5), "cap_2", null);
        insertAttempt("pay_3", AGT_1, "SETTLED", 100, LocalDateTime.of(2026, 1, 1, 10, 10), "cap_3", null);

        mockMvc.perform(get("/v1/agents/me/payments").header("Authorization", "Bearer " + KEY_1))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(3))
                .andExpect(jsonPath("$[0].attemptId").value("pay_3"))
                .andExpect(jsonPath("$[0].status").value("SETTLED"))
                .andExpect(jsonPath("$[0].amountCents").value(100))
                .andExpect(jsonPath("$[0].captureId").value("cap_3"))
                .andExpect(jsonPath("$[1].attemptId").value("pay_2"))
                .andExpect(jsonPath("$[2].attemptId").value("pay_1"))
                .andExpect(jsonPath("$[2].errorCode").value("PAYMENT_FAILED"));
    }

    @Test
    void a2_doesNotReturnOtherAgentsAttempts() throws Exception {
        insertAttempt("pay_a", AGT_1, "SETTLED", 100, LocalDateTime.of(2026, 1, 1, 10, 0), "cap_a", null);
        insertAttempt("pay_b", AGT_2, "SETTLED", 100, LocalDateTime.of(2026, 1, 1, 10, 1), "cap_b", null);
        insertAttempt("pay_c", AGT_2, "SETTLED", 100, LocalDateTime.of(2026, 1, 1, 10, 2), "cap_c", null);

        mockMvc.perform(get("/v1/agents/me/payments")
                        .header("Authorization", "Bearer " + KEY_1)
                        .param("principalId", AGT_2)
                        .param("agentId", AGT_2))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].attemptId").value("pay_a"));
    }

    @Test
    void a3_returnsEmptyArrayWhenNoAttempts() throws Exception {
        mockMvc.perform(get("/v1/agents/me/payments").header("Authorization", "Bearer " + KEY_1))
                .andExpect(status().isOk())
                .andExpect(content().json("[]", true));
    }

    @Test
    void a4_defaultsToTwentyNewest() throws Exception {
        for (int i = 1; i <= 25; i++) {
            String id = String.format("pay_%02d", i);
            insertAttempt(id, AGT_1, "SETTLED", 100, timestamp(i), null, null);
        }

        mockMvc.perform(get("/v1/agents/me/payments").header("Authorization", "Bearer " + KEY_1))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(20))
                .andExpect(jsonPath("$[0].attemptId").value("pay_25"))
                .andExpect(jsonPath("$[19].attemptId").value("pay_06"));
    }

    @Test
    void a5_filtersByExactStatus() throws Exception {
        insertAttempt("pay_1", AGT_1, "FAILED", 100, timestamp(1), null, "PAYMENT_FAILED");
        insertAttempt("pay_2", AGT_1, "SETTLED", 100, timestamp(2), "cap_2", null);
        insertAttempt("pay_3", AGT_1, "FAILED", 100, timestamp(3), null, "CAPTURE_NOT_COMPLETED");

        mockMvc.perform(get("/v1/agents/me/payments")
                        .header("Authorization", "Bearer " + KEY_1)
                        .param("status", "FAILED"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].attemptId").value("pay_3"))
                .andExpect(jsonPath("$[0].status").value("FAILED"))
                .andExpect(jsonPath("$[0].errorCode").value("CAPTURE_NOT_COMPLETED"))
                .andExpect(jsonPath("$[1].attemptId").value("pay_1"))
                .andExpect(jsonPath("$[1].status").value("FAILED"))
                .andExpect(jsonPath("$[1].errorCode").value("PAYMENT_FAILED"));
    }

    @Test
    void a6_filtersStatusAndAppliesLimit() throws Exception {
        insertAttempt("pay_1", AGT_1, "FAILED", 100, timestamp(1), null, null);
        insertAttempt("pay_2", AGT_1, "SETTLED", 100, timestamp(2), null, null);
        insertAttempt("pay_3", AGT_1, "FAILED", 100, timestamp(3), null, null);
        insertAttempt("pay_4", AGT_1, "SETTLED", 100, timestamp(4), null, null);
        insertAttempt("pay_5", AGT_1, "SETTLED", 100, timestamp(5), null, null);

        mockMvc.perform(get("/v1/agents/me/payments")
                        .header("Authorization", "Bearer " + KEY_1)
                        .param("status", "FAILED")
                        .param("limit", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].attemptId").value("pay_3"));
    }

    @Test
    void a7_appliesLimitBoundaries() throws Exception {
        for (int i = 1; i <= 5; i++) {
            insertAttempt("pay_" + i, AGT_1, "SETTLED", 100, timestamp(i), null, null);
        }

        mockMvc.perform(get("/v1/agents/me/payments")
                        .header("Authorization", "Bearer " + KEY_1)
                        .param("limit", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].attemptId").value("pay_5"));

        mockMvc.perform(get("/v1/agents/me/payments")
                        .header("Authorization", "Bearer " + KEY_1)
                        .param("limit", "100"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(5))
                .andExpect(jsonPath("$[0].attemptId").value("pay_5"))
                .andExpect(jsonPath("$[4].attemptId").value("pay_1"));
    }

    @Test
    void a8_rejectsOutOfRangeLimit() throws Exception {
        for (int i = 1; i <= 5; i++) {
            insertAttempt("pay_" + i, AGT_1, "SETTLED", 100, timestamp(i), null, null);
        }

        for (String limit : new String[] {"0", "101"}) {
            MvcResult result = mockMvc.perform(get("/v1/agents/me/payments")
                            .header("Authorization", "Bearer " + KEY_1)
                            .param("limit", limit))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error").value("BAD_REQUEST"))
                    .andExpect(jsonPath("$.message").isNotEmpty())
                    .andReturn();
            assertThat(result.getResponse().getContentAsString()).doesNotContain("pay_");
        }
    }

    @Test
    void a9_unknownStatusReturnsEmptyArray() throws Exception {
        insertAttempt("pay_1", AGT_1, "SETTLED", 100, timestamp(1), null, null);
        insertAttempt("pay_2", AGT_1, "FAILED", 100, timestamp(2), null, null);

        mockMvc.perform(get("/v1/agents/me/payments")
                        .header("Authorization", "Bearer " + KEY_1)
                        .param("status", "REFUNDED"))
                .andExpect(status().isOk())
                .andExpect(content().json("[]", true));
    }

    @Test
    void a10_requiresBearerToken() throws Exception {
        mockMvc.perform(get("/v1/agents/me/payments"))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.error").value("UNAUTHORIZED"))
                .andExpect(jsonPath("$.message").value("Missing bearer token"));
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
                "enr_" + agentId, agentId, "cust_" + agentId, "VAULT", "ACTIVE",
                LocalDateTime.of(2026, 1, 1, 0, 0));
    }

    private void insertAttempt(String id, String principalId, String status, long amountCents,
                               LocalDateTime createdAt, String captureId, String errorCode) {
        jdbc.update("""
                INSERT INTO payment_attempt (id, principal_id, enrollment_id, amount_cents, status,
                                             order_id, capture_id, error_code, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                id, principalId, "enr_" + principalId, amountCents, status,
                "ord_" + id, captureId, errorCode, createdAt, createdAt);
    }

    private static LocalDateTime timestamp(int minuteOffset) {
        return LocalDateTime.of(2026, 1, 1, 10, 0).plusMinutes(minuteOffset);
    }
}
