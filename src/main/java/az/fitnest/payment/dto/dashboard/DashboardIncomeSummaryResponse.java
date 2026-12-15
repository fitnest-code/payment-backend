package az.fitnest.payment.dto.dashboard;

import java.util.List;
import java.util.Map;

/**
 * Parallel dashboard income DTO — does not replace {@code IncomeReportResponse}.
 */
public record DashboardIncomeSummaryResponse(
        double totalIncome,
        /** Income of the equally long period just before this one. */
        double previousIncome,
        Double incomeDeltaPct,
        boolean incomePositiveTrend,
        double refundAmount,
        double pendingBnplAmount,
        List<Double> sparkline,
        /** Plan id to income; payments that name no plan are left out. */
        Map<Long, Double> incomeByPackage,
        String dateFrom,
        String dateTo
) {}
