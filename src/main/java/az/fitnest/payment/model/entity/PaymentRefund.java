package az.fitnest.payment.model.entity;

import az.fitnest.payment.model.enums.RefundBankStatus;
import az.fitnest.payment.model.enums.RefundType;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;

/** One refund attempt. {@link Payment} only keeps its last status, not when, how much or by whom. */
@Entity
@Table(name = "payment_refunds", indexes = {
        @Index(name = "idx_payment_refunds_payment_id", columnList = "payment_id"),
        @Index(name = "idx_payment_refunds_initiated_at", columnList = "initiated_at")
})
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class PaymentRefund extends BaseEntity {

    @Column(name = "payment_id", nullable = false)
    private Long paymentId;

    @Column(name = "amount", nullable = false)
    private Double amount;

    @Enumerated(EnumType.STRING)
    @Column(name = "type", nullable = false, length = 16)
    private RefundType type;

    @Enumerated(EnumType.STRING)
    @Column(name = "bank_status", nullable = false, length = 24)
    private RefundBankStatus bankStatus;

    /** UTC, like the dates of {@link Payment}. */
    @Column(name = "initiated_at", nullable = false)
    private LocalDateTime initiatedAt;

    /** Null until the bank confirms. */
    @Column(name = "bank_confirmed_at")
    private LocalDateTime bankConfirmedAt;

    /** Admin user id; null when the bank or an old record is the source. */
    @Column(name = "initiated_by")
    private Long initiatedBy;
}
