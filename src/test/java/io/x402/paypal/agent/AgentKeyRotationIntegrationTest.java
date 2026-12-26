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
import java.util.List;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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
        "spring.datasource.url=jdbc:h2:mem:agent_key_rotation_test;DB_CLOSE_DELAY=-1",
        "x402.master-key=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=",
        "x402.vault-key=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="
})
@AutoConfigureMockMvc
class AgentKeyRotationIntegrationTest {

    private static final String AGT_1 = "agt_1";
    private static final String AGT_2 = "agt_2";
    private static final String KEY_1 = "key-for-agt-1";
    private static final String KEY_OTHER = "key-for-agt-2";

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
        jdbc.update("DELETE FROM enrollment");
        jdbc.update("DELETE FROM principal");
        insertAgent(AGT_1, KEY_1, "Agent agt_1", 10000L, 0L);
        insertAgent(AGT_2, KEY_OTHER, "Agent agt_2", 10000L, 0L);
    }

    @Test
    void a1_rotatesKeyAndReturnsAgentIdAndNewKey() throws Exception {
        MvcResult created = mockMvc.perform(post("/v1/agents")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"n1\",\"budgetCents\":1000}"))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode createBody = objectMapper.readTree(created.getResponse().getContentAsString());
        String agentId = createBody.get("agentId").asText();
        String originalKey = createBody.get("apiKey").asText();
        assertThat(originalKey).startsWith("x402_");

        MvcResult result = mockMvc.perform(post("/v1/agents/me/rotate-key")
                        .header("Authorization", "Bearer " + originalKey))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode body = objectMapper.readTree(result.getResponse().getContentAsString());
        assertThat(body.get("agentId").asText()).isEqualTo(agentId);
        String rotatedKey = body.get("apiKey").asText();
        assertThat(rotatedKey).isNotBlank();
        assertThat(rotatedKey).startsWith("x402_");
        assertThat(rotatedKey).isNotEqualTo(originalKey);
    }

    @Test
    void a2_preservesAgentFieldsAfterRotation() throws Exception {
        LocalDate periodStart = LocalDate.of(2026, 2, 1);
        jdbc.update("""
                UPDATE principal SET name = ?, budget_cents = ?, spent_cents = ?, period_start = ?, status = ?
                WHERE id = ?
                """, "n1", 5000L, 250L, periodStart, "ACTIVE", AGT_1);

        String newKey = rotate(KEY_1).get("apiKey").asText();

        mockMvc.perform(get("/v1/agents/me").header("Authorization", "Bearer " + newKey))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.agentId").value(AGT_1))
                .andExpect(jsonPath("$.name").value("n1"))
                .andExpect(jsonPath("$.budgetCents").value(5000))
                .andExpect(jsonPath("$.spentCents").value(250))
                .andExpect(jsonPath("$.status").value("ACTIVE"))
                .andExpect(jsonPath("$.periodStart").value(periodStart.toString()));
    }

    @Test
    void a3_oldKeyIsRejectedOnMe() throws Exception {
        String newKey = rotate(KEY_1).get("apiKey").asText();
        assertThat(newKey).isNotEqualTo(KEY_1);

        mockMvc.perform(get("/v1/agents/me").header("Authorization", "Bearer " + KEY_1))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.error").value("UNAUTHORIZED"))
                .andExpect(jsonPath("$.message").value("Invalid API key"));
    }

    @Test
    void a4_oldKeyRejectedAndNewKeyWorksOnEnrollments() throws Exception {
        String newKey = rotate(KEY_1).get("apiKey").asText();

        mockMvc.perform(get("/v1/enrollments").header("Authorization", "Bearer " + KEY_1))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error").value("UNAUTHORIZED"))
                .andExpect(jsonPath("$.message").value("Invalid API key"));

        mockMvc.perform(get("/v1/enrollments").header("Authorization", "Bearer " + newKey))
                .andExpect(status().isOk())
                .andExpect(content().json("[]", true));
    }

    @Test
    void a5_otherAgentIsUntouched() throws Exception {
        String newKey = rotate(KEY_1).get("apiKey").asText();

        mockMvc.perform(get("/v1/agents/me").header("Authorization", "Bearer " + KEY_OTHER))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.agentId").value(AGT_2));

        mockMvc.perform(get("/v1/agents/me").header("Authorization", "Bearer " + newKey))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.agentId").value(AGT_1));

        assertThat(storedHash(AGT_2)).isEqualTo(cryptoService.sha256Hex(KEY_OTHER));
    }

    @Test
    void a6_repeatedRotationInvalidatesAllPreviousKeys() throws Exception {
        MvcResult first = mockMvc.perform(post("/v1/agents/me/rotate-key")
                        .header("Authorization", "Bearer " + KEY_1))
                .andExpect(status().isOk())
                .andReturn();
        String key2 = objectMapper.readTree(first.getResponse().getContentAsString()).get("apiKey").asText();

        MvcResult second = mockMvc.perform(post("/v1/agents/me/rotate-key")
                        .header("Authorization", "Bearer " + key2))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode secondBody = objectMapper.readTree(second.getResponse().getContentAsString());
        String key3 = secondBody.get("apiKey").asText();

        assertThat(key2).startsWith("x402_");
        assertThat(key3).startsWith("x402_");
        assertThat(List.of(KEY_1, key2, key3)).doesNotHaveDuplicates();

        for (String oldKey : List.of(KEY_1, key2)) {
            mockMvc.perform(get("/v1/agents/me").header("Authorization", "Bearer " + oldKey))
                    .andExpect(status().isUnauthorized())
                    .andExpect(jsonPath("$.error").value("UNAUTHORIZED"))
                    .andExpect(jsonPath("$.message").value("Invalid API key"));
        }

        mockMvc.perform(get("/v1/agents/me").header("Authorization", "Bearer " + key3))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.agentId").value(AGT_1));
    }

    @Test
    void a7_missingBearerTokenDoesNotRotate() throws Exception {
        String hashBefore = storedHash(AGT_1);

        mockMvc.perform(post("/v1/agents/me/rotate-key"))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.error").value("UNAUTHORIZED"))
                .andExpect(jsonPath("$.message").value("Missing bearer token"));

        assertThat(storedHash(AGT_1)).isEqualTo(hashBefore);
    }

    @Test
    void a8_invalidBearerTokenDoesNotRotate() throws Exception {
        String hashBefore = storedHash(AGT_1);

        mockMvc.perform(post("/v1/agents/me/rotate-key")
                        .header("Authorization", "Bearer not-a-real-key"))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.error").value("UNAUTHORIZED"))
                .andExpect(jsonPath("$.message").value("Invalid API key"));

        assertThat(storedHash(AGT_1)).isEqualTo(hashBefore);
    }

    @Test
    void a9_responseHasExactKeysAndHashIsUpdated() throws Exception {
        String hashBefore = storedHash(AGT_1);
        assertThat(hashBefore).isEqualTo(cryptoService.sha256Hex(KEY_1));

        MvcResult result = mockMvc.perform(post("/v1/agents/me/rotate-key")
                        .header("Authorization", "Bearer " + KEY_1))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode body = objectMapper.readTree(result.getResponse().getContentAsString());
        List<String> fieldNames = new ArrayList<>();
        body.fieldNames().forEachRemaining(fieldNames::add);
        assertThat(fieldNames).containsExactlyInAnyOrder("agentId", "apiKey");
        assertThat(body.get("agentId").asText()).isEqualTo(AGT_1);

        String newKey = body.get("apiKey").asText();
        assertThat(storedHash(AGT_1)).isEqualTo(cryptoService.sha256Hex(newKey));
        assertThat(storedHash(AGT_1)).isNotEqualTo(hashBefore);
    }

    @Test
    void a10_bodyIgnoredAndCannotTargetAnotherAgent() throws Exception {
        MvcResult first = mockMvc.perform(post("/v1/agents/me/rotate-key")
                        .header("Authorization", "Bearer " + KEY_1))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.agentId").value(AGT_1))
                .andReturn();
        String key2 = objectMapper.readTree(first.getResponse().getContentAsString()).get("apiKey").asText();
        assertThat(key2).startsWith("x402_");

        MvcResult second = mockMvc.perform(post("/v1/agents/me/rotate-key")
                        .header("Authorization", "Bearer " + key2)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"agentId\":\"agt_2\",\"principalId\":\"agt_2\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.agentId").value(AGT_1))
                .andReturn();
        String key3 = objectMapper.readTree(second.getResponse().getContentAsString()).get("apiKey").asText();
        assertThat(key3).startsWith("x402_");
        assertThat(key3).isNotEqualTo(key2);

        mockMvc.perform(get("/v1/agents/me").header("Authorization", "Bearer " + KEY_OTHER))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.agentId").value(AGT_2));
    }

    private JsonNode rotate(String apiKey) throws Exception {
        MvcResult result = mockMvc.perform(post("/v1/agents/me/rotate-key")
                        .header("Authorization", "Bearer " + apiKey))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString());
    }

    private String storedHash(String agentId) {
        return jdbc.queryForObject("SELECT api_key_hash FROM principal WHERE id = ?", String.class, agentId);
    }

    private void insertAgent(String agentId, String apiKey, String name, long budgetCents, long spentCents) {
        jdbc.update("""
                INSERT INTO principal (id, name, api_key_hash, budget_cents, spent_cents, period_start, status, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """,
                agentId, name, cryptoService.sha256Hex(apiKey), budgetCents, spentCents,
                LocalDate.of(2026, 1, 1), "ACTIVE", LocalDateTime.of(2026, 1, 1, 0, 0));
    }
}
