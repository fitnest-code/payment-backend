package az.fitnest.payment.service;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import az.fitnest.payment.exception.ResourceNotFoundException;
import az.fitnest.payment.model.entity.Payment;
import az.fitnest.payment.model.entity.UserCard;
import az.fitnest.payment.repository.PaymentRepository;
import az.fitnest.payment.repository.UserCardRepository;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class PaymentOwnerGuardTest {

    private final PaymentRepository payments = mock(PaymentRepository.class);
    private final UserCardRepository cards = mock(UserCardRepository.class);
    private final PaymentOwnerGuard guard = new PaymentOwnerGuard(payments, cards);

    @Test
    void ownerIsAcceptedByEveryKindOfId() {
        when(payments.findByOrderId("order")).thenReturn(Optional.of(paymentOf(7L)));
        when(payments.findByProviderOrderId("bank")).thenReturn(Optional.of(paymentOf(7L)));
        when(payments.findByTransactionId("tx")).thenReturn(Optional.of(paymentOf(7L)));

        assertDoesNotThrow(() -> guard.requireOwnPayment(7L, "order"));
        assertDoesNotThrow(() -> guard.requireOwnPayment(7L, "bank"));
        assertDoesNotThrow(() -> guard.requireOwnPayment(7L, "tx"));
    }

    @Test
    void anotherCustomerAnonymousAndUnknownIdGetNotFound() {
        when(payments.findByOrderId("order")).thenReturn(Optional.of(paymentOf(7L)));

        assertThrows(ResourceNotFoundException.class, () -> guard.requireOwnPayment(8L, "order"));
        assertThrows(ResourceNotFoundException.class, () -> guard.requireOwnPayment(null, "order"));
        assertThrows(ResourceNotFoundException.class, () -> guard.requireOwnPayment(7L, "missing"));
    }

    @Test
    void oneForeignMatchIsEnoughToRefuse() {
        when(payments.findByOrderId("55")).thenReturn(Optional.of(paymentOf(7L)));
        when(payments.findByProviderOrderId("55")).thenReturn(Optional.of(paymentOf(8L)));

        assertThrows(ResourceNotFoundException.class, () -> guard.requireOwnPayment(7L, "55"));
    }

    @Test
    void onlyTheCustomersOwnCardMayBeCharged() {
        when(cards.findByUserIdAndCardId(7L, "card")).thenReturn(Optional.of(new UserCard()));

        assertDoesNotThrow(() -> guard.requireOwnCard(7L, "card"));
        assertThrows(ResourceNotFoundException.class, () -> guard.requireOwnCard(8L, "card"));
        assertThrows(ResourceNotFoundException.class, () -> guard.requireOwnCard(null, "card"));
    }

    private static Payment paymentOf(Long userId) {
        Payment payment = new Payment();
        payment.setUserId(userId);
        return payment;
    }
}
