package az.fitnest.payment.exception;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.Test;
import org.springframework.context.support.StaticMessageSource;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.ServletWebRequest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/** The admin refresh errors reach the client in the usual {"error": {...}} envelope. */
class BnplErrorBodyTest {

    private final GlobalExceptionHandler handler = new GlobalExceptionHandler(new StaticMessageSource());
    private final ObjectMapper json = new ObjectMapper().registerModule(new JavaTimeModule());

    @Test
    void cooldownCarriesRetryAfterSeconds() {
        var response = handler.handleBaseException(BnplPaymentException.refreshCooldown(12),
                new ServletWebRequest(new MockHttpServletRequest()));

        JsonNode error = json.valueToTree(response.getBody()).get("error");
        assertEquals(HttpStatus.TOO_MANY_REQUESTS, response.getStatusCode());
        assertEquals("BNPL_REFRESH_COOLDOWN", error.get("code").asText());
        assertEquals(12, error.get("retryAfterSeconds").asInt());
    }

    @Test
    void otherErrorsHaveNoRetryAfter() {
        var response = handler.handleBaseException(
                new BnplPaymentException("BNPL_BANK_UNAVAILABLE", "x", HttpStatus.BAD_GATEWAY, true, null),
                new ServletWebRequest(new MockHttpServletRequest()));

        assertEquals(HttpStatus.BAD_GATEWAY, response.getStatusCode());
        assertFalse(json.valueToTree(response.getBody()).get("error").has("retryAfterSeconds"));
    }
}
