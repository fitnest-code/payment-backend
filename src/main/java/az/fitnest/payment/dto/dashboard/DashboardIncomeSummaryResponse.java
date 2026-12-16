package az.fitnest.payment.dto.dashboard;

import java.util.List;
import java.util.Map;

/**
 * Parallel dashboard income DTO — does not replace {@code IncomeReportResponse}.
 * Income is what was paid minus the refunds the bank confirmed, each on its own day.
 */
public record DashboardIncomeSummaryResponse(
        double totalIncome,
        /** Income of the equally long period just before this one. */
        double previousIncome,
        Double incomeDeltaPct,
        boolean incomePositiveTrend,
        /** Before refunds. */
        double paidAmount,
        double refundAmount,
        long refundCount,
        long previousRefundCount,
        /** Not in {@code refundAmount}: the bank has not confirmed them yet. */
        long pendingRefundCount,
        double pendingRefundAmount,
        /** Not in the income: bank instalments whose transfer is not recorded. */
        double pendingBnplAmount,
        List<Double> sparkline,
        List<Double> refundSparkline,
        /** Plan id to income; payments that name no plan are left out. */
        Map<Long, Double> incomeByPackage,
        String dateFrom,
        String dateTo
) {}
