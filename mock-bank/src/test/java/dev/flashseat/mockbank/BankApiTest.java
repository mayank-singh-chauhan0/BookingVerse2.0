package dev.flashseat.mockbank;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

/** The bank's contract, as payment-service relies on it. No Docker needed. */
@SpringBootTest(properties = "mock-bank.slow-card-delay=100ms")
@AutoConfigureMockMvc
class BankApiTest {

    private static final String APPROVE = "4111 1111 1111 1111";

    @Autowired
    MockMvc mvc;

    @Test
    void theSameKeyNeverChargesTwice() throws Exception {
        String key = UUID.randomUUID().toString();
        String first = charge(key, APPROVE, 50_000).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCEEDED"))
                .andExpect(jsonPath("$.cardLast4").value("1111"))
                .andReturn().getResponse().getContentAsString();
        String id = first.replaceAll(".*\"id\":\"([^\"]+)\".*", "$1");

        charge(key, APPROVE, 50_000).andExpect(status().isOk()).andExpect(jsonPath("$.id").value(id));
        // Same key, different request: a client bug, refused
        charge(key, APPROVE, 99_000).andExpect(status().isUnprocessableContent());
    }

    @Test
    void declinedCardIs402AndRemembered() throws Exception {
        String key = UUID.randomUUID().toString();
        charge(key, "4000000000000002", 1_000).andExpect(status().isPaymentRequired())
                .andExpect(jsonPath("$.status").value("DECLINED"))
                .andExpect(jsonPath("$.declineCode").value("card_declined"));
        mvc.perform(get("/v1/charges/by-key/{key}", key)).andExpect(jsonPath("$.status").value("DECLINED"));
    }

    /** The trap: the client gets a 500, but the money WAS taken. Only a lookup tells the truth. */
    @Test
    void lostResponseCardChargesButAnswers500() throws Exception {
        String key = UUID.randomUUID().toString();
        charge(key, "4000000000000341", 1_000).andExpect(status().isInternalServerError());

        mvc.perform(get("/v1/charges/by-key/{key}", key))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCEEDED"));
    }

    @Test
    void unknownKeyIs404() throws Exception {
        mvc.perform(get("/v1/charges/by-key/{key}", "nope")).andExpect(status().isNotFound());
    }

    @Test
    void refundIsIdempotentAndOnlyOncePerCharge() throws Exception {
        String body = charge(UUID.randomUUID().toString(), APPROVE, 2_000).andReturn().getResponse()
                .getContentAsString();
        String chargeId = body.replaceAll(".*\"id\":\"([^\"]+)\".*", "$1");
        String refundKey = UUID.randomUUID().toString();

        refund(refundKey, chargeId, 2_000).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("SUCCEEDED"));
        refund(refundKey, chargeId, 2_000).andExpect(status().isOk());              // replay
        refund(UUID.randomUUID().toString(), chargeId, 2_000)                         // a second refund
                .andExpect(status().isUnprocessableContent());
        refund(UUID.randomUUID().toString(), "ch_unknown", 2_000).andExpect(status().isUnprocessableContent());
    }

    @Test
    void missingKeyOrBadCardIs400() throws Exception {
        mvc.perform(post("/v1/charges").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"cardNumber\":\"4111111111111111\",\"amountPaise\":100}"))
                .andExpect(status().isBadRequest());
        charge(UUID.randomUUID().toString(), "1234", 100).andExpect(status().isBadRequest());
    }

    private ResultActions charge(String key, String card, long amount) throws Exception {
        return mvc.perform(post("/v1/charges").header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON)
                .content("{\"cardNumber\":\"" + card + "\",\"amountPaise\":" + amount + "}"));
    }

    private ResultActions refund(String key, String chargeId, long amount) throws Exception {
        return mvc.perform(post("/v1/refunds").header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON)
                .content("{\"chargeId\":\"" + chargeId + "\",\"amountPaise\":" + amount + "}"));
    }
}
