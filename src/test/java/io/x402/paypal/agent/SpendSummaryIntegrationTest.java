package io.x402.paypal.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.x402.paypal.security.CryptoService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:spend_summary_test;DB_CLOSE_DELAY=-1",
        "x402.master-key=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=",
        "x402.vault-key=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="
})
@AutoConfigureMockMvc
class SpendSummaryIntegrationTest {

    private static final String AGT_1 = "agt_1";
    private static final String AGT_2 = "agt_2";
    private static final String KEY_1 = "key-for-agt-1";
    private static final String KEY_2 = "key-for-agt-2";

    private static final String PATH = "/v1/agents/me/spend-summary";

    private static final List<String> SUMMARY_FIELDS = List.of(
            "attempts", "settledCount", "settledAmountCents",
            "failedCount", "failedAmountCents", "otherCount",
            "budgetCents", "spentCents", "remainingCents");

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private CryptoService cryptoService;

    @Autowired
    private ObjectMapper objectMapper;

    @BeforeEach
    void setUp() {
        jdbc.update("DELETE FROM payment_attempt");
        jdbc.update("DELETE FROM challenge");
        jdbc.update("DELETE FROM enrollment");
        jdbc.update("DELETE FROM principal");
    }

    @Test
    void test_a1_returnsTotalsAndBudgetForAllStatuses() throws Exception {
        insertAgent(AGT_1, KEY_1, 1000, 300, "ACTIVE");
        insertAttempt("pay_1", AGT_1, "SETTLED", 200);
        insertAttempt("pay_2", AGT_1, "FAILED", 50);
        insertAttempt("pay_3", AGT_1, "PROCESSING", 100);
        insertAttempt("pay_4", AGT_1, "REQUIRES_ACTION", 400);
        insertAttempt("pay_5", AGT_1, "REFUNDED", 75);
        insertAttempt("pay_6", AGT_1, "CANCELLED", 25);

        MvcResult result = mockMvc.perform(get(PATH)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + KEY_1))
                .andExpect(status().isOk())
                .andReturn();

        assertSummary(result, summary(6, 1, 200, 1, 50, 4, 1000, 300, 700));
    }

    @Test
    void test_a2_returnsZerosForEmptyHistory() throws Exception {
        insertAgent(AGT_1, KEY_1, 500, 0, "ACTIVE");

        MvcResult result = mockMvc.perform(get(PATH)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + KEY_1))
                .andExpect(status().isOk())
                .andReturn();

        assertSummary(result, summary(0, 0, 0, 0, 0, 0, 500, 0, 500));
    }

    @Test
    void test_a3_usesStoredBudgetValuesWithoutAttempts() throws Exception {
        insertAgent(AGT_1, KEY_1, 1000, 250, "ACTIVE");

        MvcResult result = mockMvc.perform(get(PATH)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + KEY_1))
                .andExpect(status().isOk())
                .andReturn();

        assertSummary(result, summary(0, 0, 0, 0, 0, 0, 1000, 250, 750));
    }

    @Test
    void test_a4_isolatesCallerFromOtherAgentsAttempts() throws Exception {
        insertAgent(AGT_1, KEY_1, 1000, 100, "ACTIVE");
        insertAgent(AGT_2, KEY_2, 5000, 1800, "ACTIVE");
        insertAttempt("pay_1", AGT_1, "SETTLED", 100);
        insertAttempt("pay_2", AGT_2, "SETTLED", 900);
        insertAttempt("pay_3", AGT_2, "FAILED", 900);

        MvcResult result = mockMvc.perform(get(PATH)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + KEY_1))
                .andExpect(status().isOk())
                .andReturn();

        assertSummary(result, summary(1, 1, 100, 0, 0, 0, 1000, 100, 900));
    }

    @Test
    void test_a5_ignoresPrincipalAndAgentIdQueryParameters() throws Exception {
        insertAgent(AGT_1, KEY_1, 1000, 100, "ACTIVE");
        insertAgent(AGT_2, KEY_2, 5000, 1800, "ACTIVE");
        insertAttempt("pay_1", AGT_1, "SETTLED", 100);
        insertAttempt("pay_2", AGT_2, "SETTLED", 900);

        MvcResult result = mockMvc.perform(get(PATH)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + KEY_1)
                        .param("principalId", AGT_2)
                        .param("agentId", AGT_2))
                .andExpect(status().isOk())
                .andReturn();

        assertSummary(result, summary(1, 1, 100, 0, 0, 0, 1000, 100, 900));
    }

    @Test
    void test_a6_ignoresUnknownQueryParametersWithoutBadRequest() throws Exception {
        insertAgent(AGT_1, KEY_1, 1000, 100, "ACTIVE");
        insertAttempt("pay_1", AGT_1, "SETTLED", 100);

        MvcResult result = mockMvc.perform(get(PATH)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + KEY_1)
                        .param("limit", "notanumber")
                        .param("status", "FAILED")
                        .param("foo", "bar"))
                .andExpect(status().isOk())
                .andReturn();

        assertSummary(result, summary(1, 1, 100, 0, 0, 0, 1000, 100, 900));
    }

    @Test
    void test_a7_reportsZeroRemainingWhenBudgetEqualsSpent() throws Exception {
        insertAgent(AGT_1, KEY_1, 500, 500, "ACTIVE");
        insertAttempt("pay_1", AGT_1, "SETTLED", 100);

        MvcResult result = mockMvc.perform(get(PATH)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + KEY_1))
                .andExpect(status().isOk())
                .andReturn();

        assertSummary(result, summary(1, 1, 100, 0, 0, 0, 500, 500, 0));
    }

    @Test
    void test_a8_clampsRemainingToZeroWhenSpentExceedsBudget() throws Exception {
        insertAgent(AGT_1, KEY_1, 500, 700, "ACTIVE");
        insertAttempt("pay_1", AGT_1, "SETTLED", 100);

        MvcResult result = mockMvc.perform(get(PATH)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + KEY_1))
                .andExpect(status().isOk())
                .andReturn();

        assertSummary(result, summary(1, 1, 100, 0, 0, 0, 500, 700, 0));
    }

    @Test
    void test_a9_countsOnlyExactStatusValues() throws Exception {
        insertAgent(AGT_1, KEY_1, 100000, 0, "ACTIVE");
        insertAttempt("pay_1", AGT_1, "settled", 111);
        insertAttempt("pay_2", AGT_1, "SETTLED", 222);
        insertAttempt("pay_3", AGT_1, "UNKNOWN", 333);

        MvcResult result = mockMvc.perform(get(PATH)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + KEY_1))
                .andExpect(status().isOk())
                .andReturn();

        assertSummary(result, summary(3, 1, 222, 0, 0, 2, 100000, 0, 100000));
    }

    @Test
    void test_a10_rejectsMissingBearerToken() throws Exception {
        insertAgent(AGT_1, KEY_1, 1000, 0, "ACTIVE");

        MvcResult unauthorized = mockMvc.perform(get(PATH))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.error").value("UNAUTHORIZED"))
                .andExpect(jsonPath("$.message").value("Missing bearer token"))
                .andReturn();
        assertThat(unauthorized.getResponse().getContentAsString()).doesNotContain("attempts");

        // Positive control: the route must exist and serve an authenticated caller.
        mockMvc.perform(get(PATH).header(HttpHeaders.AUTHORIZATION, "Bearer " + KEY_1))
                .andExpect(status().isOk());
    }

    @Test
    void test_a11_rejectsInvalidApiKey() throws Exception {
        insertAgent(AGT_1, KEY_1, 1000, 0, "ACTIVE");

        MvcResult unauthorized = mockMvc.perform(get(PATH)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer wrong-key"))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.error").value("UNAUTHORIZED"))
                .andExpect(jsonPath("$.message").value("Invalid API key"))
                .andReturn();
        assertThat(unauthorized.getResponse().getContentAsString()).doesNotContain("attempts");

        // Positive control: the route must exist and serve the valid key.
        mockMvc.perform(get(PATH).header(HttpHeaders.AUTHORIZATION, "Bearer " + KEY_1))
                .andExpect(status().isOk());
    }

    @Test
    void test_a12_rejectsInactivePrincipal() throws Exception {
        insertAgent(AGT_1, KEY_1, 1000, 100, "INACTIVE");
        insertAttempt("pay_1", AGT_1, "SETTLED", 100);
        insertAgent(AGT_2, KEY_2, 1000, 0, "ACTIVE");

        MvcResult unauthorized = mockMvc.perform(get(PATH)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + KEY_1))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.error").value("UNAUTHORIZED"))
                .andExpect(jsonPath("$.message").value("Invalid API key"))
                .andReturn();
        assertThat(unauthorized.getResponse().getContentAsString()).doesNotContain("attempts");

        // Positive control: the route must exist and serve an active caller.
        mockMvc.perform(get(PATH).header(HttpHeaders.AUTHORIZATION, "Bearer " + KEY_2))
                .andExpect(status().isOk());
    }

    @Test
    void test_a13_isReadOnly() throws Exception {
        insertAgent(AGT_1, KEY_1, 1000, 100, "ACTIVE");
        insertChallenge("ch_1", AGT_1, 125);
        insertAttempt("pay_1", AGT_1, "SETTLED", 100);
        insertAttempt("pay_2", AGT_1, "FAILED", 50);

        List<String> principalBefore = snapshot("principal");
        List<String> attemptsBefore = snapshot("payment_attempt");
        List<String> challengesBefore = snapshot("challenge");
        List<String> enrollmentsBefore = snapshot("enrollment");

        mockMvc.perform(get(PATH)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + KEY_1))
                .andExpect(status().isOk());

        assertThat(snapshot("principal")).isEqualTo(principalBefore);
        assertThat(snapshot("payment_attempt")).isEqualTo(attemptsBefore);
        assertThat(snapshot("challenge")).isEqualTo(challengesBefore);
        assertThat(snapshot("enrollment")).isEqualTo(enrollmentsBefore);
    }

    @Test
    void test_a14_ignoresExtraPrincipalHeaderAndRequestBody() throws Exception {
        insertAgent(AGT_1, KEY_1, 1000, 100, "ACTIVE");
        insertAgent(AGT_2, KEY_2, 5000, 1800, "ACTIVE");
        insertAttempt("pay_1", AGT_1, "SETTLED", 100);
        insertAttempt("pay_2", AGT_2, "SETTLED", 900);

        MvcResult extraHeader = mockMvc.perform(get(PATH)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + KEY_1)
                        .header("X-Principal-Id", AGT_2))
                .andExpect(status().isOk())
                .andReturn();
        assertSummary(extraHeader, summary(1, 1, 100, 0, 0, 0, 1000, 100, 900));

        MvcResult withBody = mockMvc.perform(get(PATH)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + KEY_1)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"principalId\":\"" + AGT_2 + "\"}"))
                .andExpect(status().isOk())
                .andReturn();
        assertSummary(withBody, summary(1, 1, 100, 0, 0, 0, 1000, 100, 900));
    }

    @Test
    void test_a15_rejectsPostWithoutChangingData() throws Exception {
        insertAgent(AGT_1, KEY_1, 1000, 0, "ACTIVE");
        insertAttempt("pay_1", AGT_1, "SETTLED", 100);

        List<String> principalBefore = snapshot("principal");
        List<String> attemptsBefore = snapshot("payment_attempt");

        MvcResult result = mockMvc.perform(post(PATH)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + KEY_1))
                .andExpect(status().isMethodNotAllowed())
                .andReturn();
        assertThat(result.getResponse().getContentAsString()).doesNotContain("settledCount");

        assertThat(snapshot("principal")).isEqualTo(principalBefore);
        assertThat(snapshot("payment_attempt")).isEqualTo(attemptsBefore);
    }

    @Test
    void test_a16_ignoresAcceptTextCsv() throws Exception {
        insertAgent(AGT_1, KEY_1, 1000, 0, "ACTIVE");
        insertAttempt("pay_1", AGT_1, "SETTLED", 100);
        insertAttempt("pay_2", AGT_1, "FAILED", 50);

        MvcResult asJson = mockMvc.perform(get(PATH)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + KEY_1)
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andReturn();

        MvcResult asCsv = mockMvc.perform(get(PATH)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + KEY_1)
                        .accept("text/csv"))
                .andExpect(status().isOk())
                .andReturn();

        assertSummary(asCsv, summary(2, 1, 100, 1, 50, 0, 1000, 0, 1000));
        assertThat(asCsv.getResponse().getContentAsString())
                .isEqualTo(asJson.getResponse().getContentAsString());
    }

    private void assertSummary(MvcResult result, Map<String, Long> expected) throws Exception {
        JsonNode node = objectMapper.readTree(result.getResponse().getContentAsString());
        assertThat(node.isObject()).as("response must be a JSON object").isTrue();

        List<String> fields = new ArrayList<>();
        node.fieldNames().forEachRemaining(fields::add);
        assertThat(fields)
                .as("response must contain exactly the summary fields")
                .containsExactlyInAnyOrderElementsOf(SUMMARY_FIELDS);

        for (Map.Entry<String, Long> entry : expected.entrySet()) {
            JsonNode value = node.get(entry.getKey());
            assertThat(value).as("field %s must be present", entry.getKey()).isNotNull();
            assertThat(value.isIntegralNumber())
                    .as("field %s must be an integer", entry.getKey())
                    .isTrue();
            assertThat(value.longValue())
                    .as("field %s", entry.getKey())
                    .isEqualTo(entry.getValue());
        }
    }

    private static Map<String, Long> summary(long attempts, long settledCount, long settledAmountCents,
                                             long failedCount, long failedAmountCents, long otherCount,
                                             long budgetCents, long spentCents, long remainingCents) {
        Map<String, Long> values = new LinkedHashMap<>();
        values.put("attempts", attempts);
        values.put("settledCount", settledCount);
        values.put("settledAmountCents", settledAmountCents);
        values.put("failedCount", failedCount);
        values.put("failedAmountCents", failedAmountCents);
        values.put("otherCount", otherCount);
        values.put("budgetCents", budgetCents);
        values.put("spentCents", spentCents);
        values.put("remainingCents", remainingCents);
        return values;
    }

    private void insertAgent(String agentId, String apiKey, long budgetCents, long spentCents, String status) {
        jdbc.update("""
                INSERT INTO principal (id, name, api_key_hash, budget_cents, spent_cents, period_start, status, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """,
                agentId, "Agent " + agentId, cryptoService.sha256Hex(apiKey), budgetCents, spentCents,
                LocalDate.of(2026, 1, 1), status, LocalDateTime.of(2026, 1, 1, 0, 0));
        jdbc.update("""
                INSERT INTO enrollment (id, principal_id, paypal_customer_id, source_type, status, created_at)
                VALUES (?, ?, ?, ?, ?, ?)
                """,
                "enr_" + agentId, agentId, "cust_" + agentId, "VAULT", "ACTIVE",
                LocalDateTime.of(2026, 1, 1, 0, 0));
    }

    private void insertAttempt(String id, String principalId, String status, long amountCents) {
        LocalDateTime createdAt = LocalDateTime.of(2026, 1, 1, 10, 0);
        jdbc.update("""
                INSERT INTO payment_attempt (id, principal_id, enrollment_id, amount_cents, status,
                                             order_id, capture_id, error_code, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                id, principalId, "enr_" + principalId, amountCents, status,
                "ord_" + id, null, null, createdAt, createdAt);
    }

    private void insertChallenge(String id, String principalId, long amountCents) {
        jdbc.update("""
                INSERT INTO challenge (id, principal_id, resource, amount_cents, nonce, expires_at)
                VALUES (?, ?, ?, ?, ?, ?)
                """,
                id, principalId, "/v1/premium/report", amountCents, "nonce_" + id,
                LocalDateTime.of(2026, 1, 1, 12, 0));
    }

    private List<String> snapshot(String table) {
        return jdbc.queryForList("SELECT * FROM " + table + " ORDER BY id")
                .stream()
                .map(String::valueOf)
                .toList();
    }
}
