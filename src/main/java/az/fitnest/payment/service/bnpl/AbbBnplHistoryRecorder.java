package az.fitnest.payment.service.bnpl;

import az.fitnest.payment.model.entity.AbbBnplStatusEvent;
import az.fitnest.payment.model.entity.Payment;
import az.fitnest.payment.repository.AbbBnplStatusEventRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;

/** Writes the admin-facing history of an ABB BNPL order. Never breaks the payment flow. */
@Slf4j
@Component
@RequiredArgsConstructor
public class AbbBnplHistoryRecorder {

    private final AbbBnplStatusEventRepository repository;

    public void record(Payment payment, String actionType, String source, Long actorUserId,
                       String fromAbbStatus, String toAbbStatus,
                       String fromPaymentStatus, String toPaymentStatus,
                       BigDecimal amount, String message) {
        try {
            AbbBnplStatusEvent event = new AbbBnplStatusEvent();
            event.setPaymentId(payment.getId());
            event.setReference(payment.getTransactionId());
            event.setActionType(actionType);
            event.setSource(source);
            event.setActorUserId(actorUserId);
            event.setFromAbbStatus(fromAbbStatus);
            event.setToAbbStatus(toAbbStatus);
            event.setFromPaymentStatus(fromPaymentStatus);
            event.setToPaymentStatus(toPaymentStatus);
            event.setAmount(amount);
            event.setMessage(message);
            repository.save(event);
        } catch (Exception e) {
            log.warn("[BNPL][History] Could not record {} for paymentId={}: {}",
                    actionType, payment != null ? payment.getId() : null, e.getMessage());
        }
    }

    /** Status moved because of {@code source} (CALLBACK or SCHEDULED_CHECK). */
    public void statusChanged(String source, String fromAbbStatus, String fromPaymentStatus, Payment after) {
        record(after, AbbBnplStatusEvent.STATUS_CHANGED, source, null,
                fromAbbStatus, after.getCode(), fromPaymentStatus, after.getStatus(), null, null);
    }
}
