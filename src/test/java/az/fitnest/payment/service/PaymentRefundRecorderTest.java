package az.fitnest.payment.service;

import az.fitnest.payment.model.entity.Payment;
import az.fitnest.payment.model.entity.PaymentRefund;
import az.fitnest.payment.model.enums.RefundBankStatus;
import az.fitnest.payment.model.enums.RefundType;
import az.fitnest.payment.repository.PaymentRefundRepository;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.LocalDateTime;
import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

class PaymentRefundRecorderTest {

    private static final LocalDateTime NOW = LocalDateTime.now(ZoneOffset.UTC);

    @Test
    void typeFollowsAmountAndDay() {
        assertEquals(RefundType.REVERSAL, recorded("EPOINT", NOW, null, true).getType());
        assertEquals(RefundType.FULL, recorded("EPOINT", NOW.minusDays(2), 100.0, true).getType());
        assertEquals(RefundType.PARTIAL, recorded("EPOINT", NOW, 40.0, true).getType());
    }

    @Test
    void onlyAConfirmedRefundHasAConfirmationDate() {
        assertNotNull(recorded("KAPITAL", NOW, null, true).getBankConfirmedAt());

        PaymentRefund rejected = recorded("KAPITAL", NOW, null, false);
        assertEquals(RefundBankStatus.FAILED, rejected.getBankStatus());
        assertNull(rejected.getBankConfirmedAt());

        PaymentRefund instalment = recorded("ABB_BNPL", NOW, null, true);
        assertEquals(RefundBankStatus.BANK_NEGOTIATION, instalment.getBankStatus());
        assertNull(instalment.getBankConfirmedAt());
    }

    private static PaymentRefund recorded(String provider, LocalDateTime paidAt, Double amount, boolean accepted) {
        Payment payment = new Payment();
        payment.setId(1L);
        payment.setProvider(provider);
        payment.setAmount(100.0);
        payment.setCreatedDate(paidAt);
        PaymentRefundRepository repository = mock(PaymentRefundRepository.class);
        new PaymentRefundRecorder(repository).record(payment, amount, accepted);
        ArgumentCaptor<PaymentRefund> saved = ArgumentCaptor.forClass(PaymentRefund.class);
        verify(repository).save(saved.capture());
        return saved.getValue();
    }
}
