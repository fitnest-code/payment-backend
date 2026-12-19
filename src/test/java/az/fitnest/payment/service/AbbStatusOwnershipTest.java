package az.fitnest.payment.service;

import az.fitnest.payment.model.entity.Payment;
import az.fitnest.payment.repository.PaymentRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AbbStatusOwnershipTest {

    @Mock private PaymentRepository paymentRepository;
    @InjectMocks private AbbIntegrationService service;

    @Test
    void customerSeesOnlyTheirOwnOrder() {
        Payment other = new Payment();
        other.setUserId(9L);
        other.setProvider("ABB");
        Payment mineButNotAbb = new Payment();
        mineButNotAbb.setUserId(7L);
        mineButNotAbb.setProvider("EPOINT");
        when(paymentRepository.findByOrderId("B")).thenReturn(Optional.of(mineButNotAbb));
        when(paymentRepository.findByOrderId("A")).thenReturn(Optional.of(other));
        when(paymentRepository.findByOrderId("missing")).thenReturn(Optional.empty());

        assertEquals("Ödəniş tapılmadı", service.getTransactionStatus("A", "1", 7L).message());
        assertEquals("Ödəniş tapılmadı", service.getTransactionStatus("missing", "1", 7L).message());
        assertEquals("Ödəniş tapılmadı", service.getTransactionStatus("B", "1", 7L).message());
    }
}
