package az.fitnest.payment.service;

import az.fitnest.payment.model.entity.Payment;
import az.fitnest.payment.model.entity.PaymentRefund;
import az.fitnest.payment.model.enums.RefundBankStatus;
import az.fitnest.payment.model.enums.RefundType;
import az.fitnest.payment.repository.PaymentRefundRepository;
import az.fitnest.payment.util.UserContext;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Set;

/** Keeps a row for every refund attempt, for the admin dashboard. */
@Slf4j
@Service
@RequiredArgsConstructor
public class PaymentRefundRecorder {

    public static final Set<String> BNPL_PROVIDERS = Set.of("ABB_BNPL", "KAPITAL_BOL_ODE");

    private final PaymentRefundRepository refundRepository;

    @org.springframework.beans.factory.annotation.Value("${payment.refunds.backfill-on-startup:true}")
    private boolean backfillOnStartup = true;

    /** @param amount null for all of the payment */
    @Transactional
    public void record(Payment payment, Double amount, boolean accepted) {
        double paid = payment.getAmount() == null ? 0 : payment.getAmount();
        double refunded = amount == null ? paid : amount;
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        RefundBankStatus status = !accepted ? RefundBankStatus.FAILED
                : BNPL_PROVIDERS.contains(payment.getProvider()) ? RefundBankStatus.BANK_NEGOTIATION
                : RefundBankStatus.SUCCESS;
        refundRepository.save(PaymentRefund.builder()
                .paymentId(payment.getId())
                .amount(refunded)
                .type(typeOf(payment, refunded < paid, now))
                .bankStatus(status)
                .initiatedAt(now)
                .bankConfirmedAt(status == RefundBankStatus.SUCCESS ? now : null)
                .initiatedBy(UserContext.getCurrentUserId())
                .build());
    }

    private static RefundType typeOf(Payment payment, boolean partial, LocalDateTime now) {
        if (partial) {
            return RefundType.PARTIAL;
        }
        boolean sameDay = payment.getCreatedDate() != null
                && toBaku(payment.getCreatedDate()).toLocalDate().equals(toBaku(now).toLocalDate());
        return sameDay ? RefundType.REVERSAL : RefundType.FULL;
    }

    public static LocalDateTime toBaku(LocalDateTime utc) {
        return utc.atOffset(ZoneOffset.UTC).atZoneSameInstant(ZoneId.of("Asia/Baku")).toLocalDateTime();
    }

    /**
     * One-off repair, idempotent. Turn off with {@code payment.refunds.backfill-on-startup=false}
     * once every environment has run it.
     */
    @EventListener(ApplicationReadyEvent.class)
    @Transactional
    public void fillInOldRefunds() {
        if (!backfillOnStartup) {
            return;
        }
        refundRepository.lockBackfill();
        int added = refundRepository.backfill();
        if (added > 0) {
            log.info("Recorded {} refund(s) made before refunds were tracked", added);
        }
    }
}
