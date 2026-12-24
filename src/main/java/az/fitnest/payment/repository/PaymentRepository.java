package az.fitnest.payment.repository;

import az.fitnest.payment.model.entity.Payment;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import jakarta.persistence.LockModeType;
import java.util.List;
import java.util.Optional;

@Repository
public interface PaymentRepository extends JpaRepository<Payment, Long>,
        org.springframework.data.jpa.repository.JpaSpecificationExecutor<Payment> {
    Optional<Payment> findByOrderId(String orderId);

    Optional<Payment> findByTransactionId(String transactionId);

    Optional<Payment> findByTransactionIdAndUserIdAndProvider(String transactionId, Long userId, String provider);

    /**
     * The customer's ABB BNPL orders and Böl ödə applications as one list, newest first, in one round trip.
     * Columns: provider, id, created_at, status, amount, currency, bank_response, package_name, duration_months.
     * An order ABB refused at submit keeps code INIT with status FAILED: it is over, so it reads as FAILED.
     * Uses idx_payments_user_created and idx_bol_ode_user_status; a user has a handful of rows.
     */
    @Query(value = """
            SELECT provider, id, created_at, status, amount, currency, meta, package_name, months FROM (
                SELECT 'ABB_BNPL' AS provider, p.transaction_id AS id, p.created_date AS created_at,
                       CASE WHEN p.status = 'FAILED' AND p.code IN ('INIT', 'IN_PROGRESS') THEN 'FAILED' ELSE p.code END AS status,
                       p.amount AS amount, p.currency AS currency, p.bank_response AS meta,
                       CAST(NULL AS varchar) AS package_name, CAST(NULL AS integer) AS months, p.id AS sort_id
                FROM payments p
                WHERE p.user_id = :userId AND p.provider = 'ABB_BNPL'
                  AND p.created_date >= :fromAt AND p.created_date < :toAt
                  AND (:anyStatus OR CASE WHEN p.status = 'FAILED' AND p.code IN ('INIT', 'IN_PROGRESS') THEN 'FAILED' ELSE p.code END IN (:statuses))
                UNION ALL
                SELECT 'KAPITAL_BOL_ODE', CAST(b.id AS varchar), b.created_at, b.status,
                       CAST(b.final_amount AS double precision), 'AZN', CAST(NULL AS text),
                       b.package_name, b.duration_months, b.id
                FROM bol_ode_applications b
                WHERE b.user_id = :userId
                  AND b.created_at >= :fromAt AND b.created_at < :toAt
                  AND (:anyStatus OR b.status IN (:statuses))
            ) x
            ORDER BY created_at DESC, sort_id DESC
            LIMIT :limit OFFSET :offset
            """, nativeQuery = true)
    List<Object[]> findMyBnplApplications(@Param("userId") Long userId,
                                          @Param("fromAt") java.time.Instant fromAt,
                                          @Param("toAt") java.time.Instant toAt,
                                          @Param("anyStatus") boolean anyStatus,
                                          @Param("statuses") java.util.Collection<String> statuses,
                                          @Param("limit") int limit,
                                          @Param("offset") long offset);

    /** Kapital bank order id lookup (payments.order_id holds the FitNest id for KAPITAL). */
    Optional<Payment> findByProviderOrderId(String providerOrderId);

    /** Row lock so callback and reconciliation cannot finalize the same Kapital payment twice. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT p FROM Payment p WHERE p.providerOrderId = :providerOrderId")
    Optional<Payment> findByProviderOrderIdForUpdate(@Param("providerOrderId") String providerOrderId);

    /** Orders per provider status code (ABB BNPL admin counts): one GROUP BY. */
    @Query("SELECT p.code, COUNT(p) FROM Payment p WHERE p.provider = :provider GROUP BY p.code")
    List<Object[]> countByCode(@Param("provider") String provider);

    List<Payment> findByTransactionIdIn(java.util.Collection<String> transactionIds);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT p FROM Payment p WHERE p.transactionId = :transactionId")
    Optional<Payment> findByTransactionIdForUpdate(@Param("transactionId") String transactionId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT p FROM Payment p WHERE p.id = :id")
    Optional<Payment> findByIdForUpdate(@Param("id") Long id);

    /** Stale non-terminal payments for the reconciliation job. */
    List<Payment> findByProviderAndStatusInAndCreatedDateBefore(
            String provider, java.util.Collection<String> statuses, java.time.LocalDateTime before);

    /** Recent unfinished payments of one user — used for init idempotency/recovery. */
    List<Payment> findTop20ByProviderAndUserIdAndStatusInAndCreatedDateAfterOrderByCreatedDateDesc(
            String provider, Long userId, java.util.Collection<String> statuses, java.time.LocalDateTime after);

    List<Payment> findAllByUserId(Long userId);

    Optional<Payment> findFirstByUserIdAndProviderAndStatusAndAutoPaymentEnabledTrueAndCardIdIsNotNullOrderByCreatedDateDesc(
            Long userId, String provider, String status);

    /**
     * Admin payment history, newest first. Hides a WIDGET_PAYMENT row when the same user has a
     * provider-specific payment for the same amount within 5 minutes (same rule as
     * UserPaymentService.deduplicatePayments, which compares whole minutes, so < 6 min).
     */
    String ADMIN_HISTORY_FILTER = "p.user_id = :userId AND NOT (upper(coalesce(p.type, '')) = 'WIDGET_PAYMENT' " +
            "AND EXISTS (SELECT 1 FROM payments o WHERE o.user_id = p.user_id AND o.id <> p.id " +
            "AND upper(coalesce(o.type, '')) <> 'WIDGET_PAYMENT' AND o.amount = p.amount " +
            "AND o.created_date > p.created_date - interval '6 minutes' " +
            "AND o.created_date < p.created_date + interval '6 minutes'))";

    @Query(value = "SELECT p.* FROM payments p WHERE " + ADMIN_HISTORY_FILTER +
            " ORDER BY p.created_date DESC NULLS LAST, p.id DESC",
            countQuery = "SELECT count(*) FROM payments p WHERE " + ADMIN_HISTORY_FILTER,
            nativeQuery = true)
    org.springframework.data.domain.Page<Payment> findAdminHistory(@Param("userId") Long userId,
                                                                    org.springframework.data.domain.Pageable pageable);

    List<Payment> findByProviderAndUserIdOrderByCreatedDateDesc(String provider, Long userId);

    /** Admin customer list: latest successful payment per user (newest first). */
    List<Payment> findByUserIdInAndStatusOrderByCreatedDateDesc(java.util.Collection<Long> userIds, String status);

    /** One row of the income report: successful money per calendar month and package (packageId parsed from the description). */
    interface IncomeRow {
        Integer getYear();

        Integer getMonth();

        Long getPackageId();

        Double getTotal();
    }

    @Query(value = """
            SELECT CAST(EXTRACT(YEAR FROM created_date) AS int) AS year,
                   CAST(EXTRACT(MONTH FROM created_date) AS int) AS month,
                   CAST(substring(description from '(?:^|,)\\s*packageId:\\s*([0-9]{1,18})(?![0-9])') AS bigint) AS packageId,
                   COALESCE(SUM(amount), 0) AS total
            FROM payments
            WHERE status = 'SUCCESS' AND created_date >= :start AND created_date <= :end
            GROUP BY 1, 2, 3
            ORDER BY 1, 2
            """, nativeQuery = true)
    List<IncomeRow> sumSuccessByMonthAndPackage(@Param("start") java.time.LocalDateTime start,
                                                @Param("end") java.time.LocalDateTime end);

    @Query("SELECT COALESCE(SUM(p.amount), 0) FROM Payment p WHERE p.status = 'SUCCESS' AND p.createdDate >= :start AND p.createdDate <= :end")
    double sumSuccessBetween(@Param("start") java.time.LocalDateTime start, @Param("end") java.time.LocalDateTime end);

    List<Payment> findByStatusAndCreatedDateBetween(String status, java.time.LocalDateTime start, java.time.LocalDateTime end);

    /**
     * Dashboard: payments the bank took, refunded later or not (a full FitCoin checkout takes no money). One whose subscription is still waiting to be
     * assigned is left out; older payments have no such event any more and count as assigned.
     */
    @Query("""
            SELECT p FROM Payment p
            WHERE p.status IN ('SUCCESS', 'REFUNDED', 'REVERSED', 'RETURNED')
              AND p.amount IS NOT NULL
              AND (p.provider IS NULL OR p.provider <> 'COIN')
              AND (p.type IS NULL OR p.type <> 'FULL_COIN_PAYMENT')
              AND p.createdDate >= :start AND p.createdDate < :end
              AND NOT EXISTS (SELECT 1 FROM PaymentOutboxEvent e
                              WHERE e.aggregateId = p.orderId
                                AND e.eventType = 'SUBSCRIPTION_ASSIGNMENT_REQUESTED'
                                AND e.status <> 'PUBLISHED')
            """)
    List<Payment> findTaken(@Param("start") java.time.LocalDateTime start, @Param("end") java.time.LocalDateTime end);

    @Query("""
            SELECT p FROM Payment p
            WHERE p.userId IN :userIds AND p.status IN ('SUCCESS', 'REFUNDED', 'REVERSED', 'RETURNED')
            """)
    List<Payment> findTakenFrom(@Param("userIds") java.util.Collection<Long> userIds);

    /** Provider-ə görə ödənişlər (məs: "ABB", "EPOINT") */
    List<Payment> findAllByProvider(String provider);

    /** Provider + status kombinasiyasına görə ödənişlər */
    List<Payment> findAllByProviderAndStatus(String provider, String status);

    /** İstifadəçi + provider kombinasiyasına görə ödənişlər */
    List<Payment> findAllByUserIdAndProvider(Long userId, String provider);

    void deleteByUserId(Long userId);
}
