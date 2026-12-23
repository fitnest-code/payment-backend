package az.fitnest.payment.service;

import az.fitnest.payment.exception.ResourceNotFoundException;
import az.fitnest.payment.model.entity.Payment;
import az.fitnest.payment.repository.PaymentRepository;
import az.fitnest.payment.repository.UserCardRepository;
import az.fitnest.payment.util.EpointTransactionIds;
import java.util.ArrayList;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** Someone else's payment or card answers exactly like one that does not exist. */
@Component
@RequiredArgsConstructor
public class PaymentOwnerGuard {

    private final PaymentRepository paymentRepository;
    private final UserCardRepository userCardRepository;

    /** The id may be our order id, the transaction id or the bank's order id: every match must be the customer's. */
    public void requireOwnPayment(Long userId, String id) {
        List<Payment> matches = new ArrayList<>();
        paymentRepository.findByOrderId(id).ifPresent(matches::add);
        paymentRepository.findByProviderOrderId(id).ifPresent(matches::add);
        paymentRepository.findByTransactionId(id).ifPresent(matches::add);
        for (String candidate : EpointTransactionIds.lookupCandidates(id)) {
            paymentRepository.findByTransactionId(candidate).ifPresent(matches::add);
        }
        if (userId == null || matches.isEmpty() || !matches.stream().allMatch(p -> userId.equals(p.getUserId()))) {
            throw new ResourceNotFoundException("Ödəniş tapılmadı");
        }
    }

    public void requireOwnCard(Long userId, String cardId) {
        if (userId == null || userCardRepository.findByUserIdAndCardId(userId, cardId).isEmpty()) {
            throw new ResourceNotFoundException("Kart tapılmadı");
        }
    }
}
