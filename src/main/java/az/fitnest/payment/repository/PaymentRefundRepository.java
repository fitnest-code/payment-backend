package az.fitnest.payment.repository;

import az.fitnest.payment.model.entity.Payment;
import az.fitnest.payment.model.entity.PaymentRefund;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;

public interface PaymentRefundRepository extends JpaRepository<PaymentRefund, Long> {

    /** A refund belongs to the day the bank confirmed it, or to the day it was started until then. */
    @Query("""
            SELECT r AS refund, p AS payment FROM PaymentRefund r JOIN Payment p ON p.id = r.paymentId
            WHERE COALESCE(r.bankConfirmedAt, r.initiatedAt) >= :start
              AND COALESCE(r.bankConfirmedAt, r.initiatedAt) < :end
            """)
    List<RefundedPayment> findWithPayment(@Param("start") LocalDateTime start, @Param("end") LocalDateTime end);

    interface RefundedPayment {
        PaymentRefund getRefund();
        Payment getPayment();
    }

    /** Held until the transaction ends, so two starting pods cannot both fill in the same refunds. */
    @Query(value = "SELECT 1 FROM (SELECT pg_advisory_xact_lock(288)) AS locked", nativeQuery = true)
    Integer lockBackfill();

    /**
     * Refunds from before this table existed. Their date is that of the coin refund written with them,
     * or the payment's last change when it has none.
     */
    @Modifying
    @Query(value = """
            INSERT INTO payment_refunds (payment_id, amount, type, bank_status, initiated_at, bank_confirmed_at)
            SELECT p.id, p.amount,
                   CASE WHEN CAST(p.refunded_at + INTERVAL '4 hours' AS DATE)
                             = CAST(p.created_date + INTERVAL '4 hours' AS DATE) THEN 'REVERSAL' ELSE 'FULL' END,
                   CASE WHEN p.provider IN ('ABB_BNPL', 'KAPITAL_BOL_ODE') THEN 'BANK_NEGOTIATION' ELSE 'SUCCESS' END,
                   p.refunded_at,
                   CASE WHEN p.provider IN ('ABB_BNPL', 'KAPITAL_BOL_ODE') THEN NULL ELSE p.refunded_at END
            FROM (SELECT pay.*, COALESCE(
                         (SELECT MIN(t.created_date) FROM coin_transactions t
                          WHERE t.payment_id = pay.id AND t.type = 'REFUND'),
                         pay.last_modified_date, pay.created_date) AS refunded_at
                  FROM payments pay) p
            WHERE p.status IN ('REFUNDED', 'REVERSED', 'RETURNED')
              AND p.amount IS NOT NULL AND p.created_date IS NOT NULL
              AND p.provider <> 'COIN'
              AND NOT EXISTS (SELECT 1 FROM payment_refunds r WHERE r.payment_id = p.id)
            """, nativeQuery = true)
    int backfill();
}
