package az.fitnest.payment.service;

import az.fitnest.payment.model.entity.Payment;
import az.fitnest.payment.repository.PaymentRepository;
import az.fitnest.payment.service.bnpl.BnplPaymentStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;

class BnplPaymentStoreMetaTest {

    private final BnplPaymentStore store = new BnplPaymentStore(mock(PaymentRepository.class), null, new ObjectMapper(), null, null);

    private static Payment withMeta(String json) {
        Payment p = new Payment();
        p.setBankResponse(json);
        return p;
    }

    @Test
    void readsEveryFieldFromOneParse() {
        var meta = store.readMetaOf(withMeta("""
                {"phone":"+994***578","term":6,"productName":"Silver - option 7","partialReverseCount":2,"reversedAmount":"12.50"}"""));
        assertEquals("Silver", meta.packageName());
        assertEquals(6, meta.term());
        assertEquals("+994***578", meta.phone());
        assertEquals(2, meta.partialReverseCount());
        assertEquals(0, meta.reversedAmount().compareTo(new BigDecimal("12.50")));
    }

    @Test
    void emptyOrBrokenJsonGivesDefaults() {
        for (String json : new String[]{null, "", "not json"}) {
            var meta = store.readMetaOf(withMeta(json));
            assertNull(meta.packageName());
            assertNull(meta.term());
            assertNull(meta.phone());
            assertEquals(0, meta.partialReverseCount());
            assertEquals(0, meta.reversedAmount().signum());
        }
    }
}
