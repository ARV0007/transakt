package com.transakt.transakt;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.transakt.transakt.ledger.LedgerEntryRepository;
import com.transakt.transakt.outbox.OutboxEventRepository;
import com.transakt.transakt.payment.PaymentService;
import com.transakt.transakt.payment.PaymentStatus;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** One test per hole found in the December 2026 security audit. Each failed before its fix. */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Transactional
class SecurityRegressionTest {

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ObjectMapper objectMapper;
    @Autowired
    private OutboxEventRepository outbox;
    @Autowired
    private LedgerEntryRepository ledger;
    @Autowired
    private PaymentService payments;

    private String json(Object o) throws Exception {
        return objectMapper.writeValueAsString(o);
    }

    private String apiKeyFor(String email) throws Exception {
        String body = mockMvc.perform(post("/api/v1/merchants").contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("name", "Shop", "email", email, "password", "hunter2"))))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        return objectMapper.readTree(body).get("apiKey").asText();
    }

    private JsonNode pay(String key) throws Exception {
        String body = mockMvc.perform(post("/api/v1/payments").header("X-API-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("amountPaise", 50000, "currency", "INR"))))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        return objectMapper.readTree(body);
    }

    /**
     * currency used to be pasted into the event JSON as text, so a quote in it could
     * close the string and add a second merchantId. Jackson keeps the last duplicate,
     * so the forged event went to another merchant's webhook.
     */
    @Test
    void currencyCannotSmuggleFieldsIntoTheSettlementEvent() throws Exception {
        String key = apiKeyFor("forger@shop.com");
        String forged = "INR\",\"merchantId\":\"victim\",\"amountPaise\":99999900,\"x\":\"";
        mockMvc.perform(post("/api/v1/payments").header("X-API-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("amountPaise", 100, "currency", forged))))
                .andExpect(status().isBadRequest());
        assertThat(outbox.findAll()).noneMatch(e -> e.getPayload().contains("victim"));
    }

    @Test
    void anAbsurdAmountIsRefused() throws Exception {
        String key = apiKeyFor("huge@shop.com");
        mockMvc.perform(post("/api/v1/payments").header("X-API-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("amountPaise", Long.MAX_VALUE, "currency", "INR"))))
                .andExpect(status().isBadRequest());
    }

    /** The request thread and the reconciler can both try to settle one payment. */
    @Test
    void settlingTwiceMovesTheMoneyOnce() throws Exception {
        String id = pay(apiKeyFor("twice@shop.com")).get("id").asText();
        long before = ledger.findByPaymentId(id).size();
        payments.settle(id, true);
        assertThat(ledger.findByPaymentId(id)).hasSize((int) before);
        assertThat(payments.settle(id, false).getStatus()).isEqualTo(PaymentStatus.CAPTURED);
    }

    @Test
    void aDuplicateEmailIsAConflictNotAServerError() throws Exception {
        apiKeyFor("dup@shop.com");
        mockMvc.perform(post("/api/v1/merchants").contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("name", "Shop", "email", "dup@shop.com", "password", "hunter2"))))
                .andExpect(status().isConflict());
    }

    @Test
    void malformedInputIsAClientErrorNotAServerError() throws Exception {
        String key = apiKeyFor("odd@shop.com");
        mockMvc.perform(get("/api/v1/payments?sort=noSuchField").header("X-API-Key", key))
                .andExpect(status().isBadRequest());
        mockMvc.perform(post("/api/v1/payments").header("X-API-Key", key).header("Idempotency-Key", "k".repeat(300))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("amountPaise", 100, "currency", "INR"))))
                .andExpect(status().isBadRequest());
    }
}
