package az.fitnest.payment.service.dashboard;

import az.fitnest.payment.dto.dashboard.DashboardIncomeSummaryResponse;
import az.fitnest.payment.dto.dashboard.DashboardPaymentRecord;
import az.fitnest.payment.dto.dashboard.DashboardRefundRecord;
import az.fitnest.payment.model.entity.Payment;
import az.fitnest.payment.model.enums.RefundBankStatus;
import az.fitnest.payment.repository.CoinTransactionRepository;
import az.fitnest.payment.repository.PaymentRefundRepository;
import az.fitnest.payment.repository.PaymentRepository;
import az.fitnest.payment.service.PaymentRefundRecorder;
import az.fitnest.payment.util.PaymentPackageRef;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * {@code excludedUserIds} are the team's own accounts.
 * shortcut: payments of the period are summed in memory, move to SQL when a year holds far over 100 000 of them.
 */
@Service
@RequiredArgsConstructor
public class DashboardIncomeService {

    private static final ZoneId BAKU = ZoneId.of("Asia/Baku");

    private final PaymentRepository paymentRepository;
    private final PaymentRefundRepository refundRepository;
    private final CoinTransactionRepository coinTransactionRepository;

    public DashboardIncomeSummaryResponse getIncomeSummary(
            LocalDate dateFrom, LocalDate dateTo, Set<Long> excludedUserIds) {
        LocalDate[] range = resolveRange(dateFrom, dateTo);
        LocalDate from = range[0];
        LocalDate to = range[1];
        LocalDate prevFrom = from.minusDays(ChronoUnit.DAYS.between(from, to) + 1);

        Totals now = new Totals();
        Totals before = new Totals();
        for (DashboardPaymentRecord payment : payments(prevFrom, to, excludedUserIds)) {
            (payment.paidAt().toLocalDate().isBefore(from) ? before : now).add(payment);
        }
        for (DashboardRefundRecord refund : refunds(prevFrom, to, excludedUserIds)) {
            (refundDay(refund).isBefore(from) ? before : now).add(refund);
        }

        double current = now.paid - now.refunded;
        double previous = before.paid - before.refunded;
        return new DashboardIncomeSummaryResponse(
                current,
                previous,
                previous > 0 ? (current - previous) / previous * 100.0 : null,
                current >= previous,
                now.paid,
                now.refunded,
                now.refunds,
                before.refunds,
                now.pendingRefunds,
                now.pendingRefunded,
                now.pendingBnpl,
                perDay(now.incomeByDay, from, to),
                perDay(now.refundsByDay, from, to),
                now.incomeByPackage,
                from.toString(),
                to.toString()
        );
    }

    private static class Totals {
        double paid;
        double refunded;
        double pendingRefunded;
        double pendingBnpl;
        long refunds;
        long pendingRefunds;
        final Map<LocalDate, Double> incomeByDay = new HashMap<>();
        final Map<LocalDate, Double> refundsByDay = new HashMap<>();
        final Map<Long, Double> incomeByPackage = new HashMap<>();

        void add(DashboardPaymentRecord payment) {
            if (payment.transferPending()) {
                pendingBnpl += payment.amount();
                return;
            }
            paid += payment.amount();
            addIncome(payment.paidAt().toLocalDate(), payment.packageId(), payment.amount());
        }

        void add(DashboardRefundRecord refund) {
            if (refund.bankStatus() == RefundBankStatus.SUCCESS) {
                refunds++;
                refunded += refund.amount();
                refundsByDay.merge(refundDay(refund), refund.amount(), Double::sum);
                addIncome(refundDay(refund), refund.payment().packageId(), -refund.amount());
            } else if (refund.bankStatus() != RefundBankStatus.FAILED) {
                pendingRefunds++;
                pendingRefunded += refund.amount();
            }
        }

        private void addIncome(LocalDate day, Long packageId, double amount) {
            incomeByDay.merge(day, amount, Double::sum);
            if (packageId != null) {
                incomeByPackage.merge(packageId, amount, Double::sum);
            }
        }
    }

    public List<DashboardPaymentRecord> payments(LocalDate from, LocalDate to, Set<Long> excludedUserIds) {
        return paymentRepository.findTaken(startOfDay(from), startOfDay(to.plusDays(1))).stream()
                .filter(payment -> !excludedUserIds.contains(payment.getUserId()))
                .map(DashboardIncomeService::toRecord)
                .toList();
    }

    /** Every payment of these customers that went through, full FitCoin checkouts included. */
    public List<DashboardPaymentRecord> paymentsOf(Collection<Long> userIds) {
        return userIds.isEmpty() ? List.of() : paymentRepository.findTakenFrom(userIds).stream()
                .filter(payment -> payment.getCreatedDate() != null)
                .map(DashboardIncomeService::toRecord)
                .toList();
    }

    public List<DashboardRefundRecord> refunds(LocalDate from, LocalDate to, Set<Long> excludedUserIds) {
        var rows = refundRepository.findWithPayment(startOfDay(from), startOfDay(to.plusDays(1))).stream()
                .filter(row -> !excludedUserIds.contains(row.getPayment().getUserId()))
                .filter(row -> row.getPayment().getCreatedDate() != null)
                .toList();
        if (rows.isEmpty()) {
            return List.of();
        }
        Set<Long> coinsReversed = new HashSet<>(coinTransactionRepository.findPaymentIdsWithReversedCoins(
                rows.stream().map(row -> row.getPayment().getId()).toList()));
        return rows.stream()
                .map(row -> new DashboardRefundRecord(
                        row.getRefund().getId(),
                        PaymentRefundRecorder.toBaku(row.getRefund().getInitiatedAt()),
                        row.getRefund().getBankConfirmedAt() == null
                                ? null : PaymentRefundRecorder.toBaku(row.getRefund().getBankConfirmedAt()),
                        row.getRefund().getAmount(),
                        row.getRefund().getType(),
                        row.getRefund().getBankStatus(),
                        row.getRefund().getInitiatedBy(),
                        coinsReversed.contains(row.getPayment().getId()),
                        toRecord(row.getPayment())))
                .toList();
    }

    private static DashboardPaymentRecord toRecord(Payment payment) {
        PaymentPackageRef.Ref plan = PaymentPackageRef.parse(payment.getDescription());
        boolean coinsOnly = "COIN".equals(payment.getProvider()) || "FULL_COIN_PAYMENT".equals(payment.getType());
        return new DashboardPaymentRecord(
                payment.getId(),
                payment.getOrderId(),
                PaymentRefundRecorder.toBaku(payment.getCreatedDate()),
                payment.getUserId(),
                plan.packageId(),
                plan.optionId(),
                coinsOnly ? "COIN" : payment.getProvider(),
                coinsOnly || payment.getAmount() == null ? 0 : payment.getAmount(),
                payment.getCoinsUsed() == null ? 0 : payment.getCoinsUsed().doubleValue(),
                plan.campaignId() != null,
                // shortcut: the bank's transfer date is stored nowhere yet, so every instalment payment waits for it.
                payment.getProvider() != null && PaymentRefundRecorder.BNPL_PROVIDERS.contains(payment.getProvider()),
                plan.campaignId(),
                payment.getType());
    }

    /** The day a refund counts on: the bank's confirmation, or its start until then. */
    private static LocalDate refundDay(DashboardRefundRecord refund) {
        return (refund.bankConfirmedAt() != null ? refund.bankConfirmedAt() : refund.initiatedAt()).toLocalDate();
    }

    private static List<Double> perDay(Map<LocalDate, Double> byDay, LocalDate from, LocalDate to) {
        return from.datesUntil(to.plusDays(1)).map(day -> byDay.getOrDefault(day, 0.0)).toList();
    }

    /** Payments are stored in UTC, while the dashboard's days are Baku days. */
    private static LocalDateTime startOfDay(LocalDate day) {
        return day.atStartOfDay(BAKU).withZoneSameInstant(ZoneOffset.UTC).toLocalDateTime();
    }

    private static LocalDate[] resolveRange(LocalDate dateFrom, LocalDate dateTo) {
        LocalDate today = LocalDate.now(BAKU);
        LocalDate to = dateTo != null ? dateTo : today;
        LocalDate from = dateFrom != null ? dateFrom : to.minusDays(29);
        return from.isAfter(to) ? new LocalDate[]{to, from} : new LocalDate[]{from, to};
    }
}
