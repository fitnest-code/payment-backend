package az.fitnest.payment.service.dashboard;

import az.fitnest.payment.dto.dashboard.DashboardIncomeSummaryResponse;
import az.fitnest.payment.repository.PaymentRepository;
import az.fitnest.payment.repository.PaymentRepository.IncomeRow;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class DashboardIncomeServiceTest {

    private static final LocalDate FROM = LocalDate.of(2026, 11, 1);
    private static final LocalDate TO = LocalDate.of(2026, 11, 30);

    @Mock
    private PaymentRepository paymentRepository;

    @InjectMocks
    private DashboardIncomeService service;

    @Test
    void splitsIncomeByPeriodBakuDayAndPlan() {
        // Baku 2 Oct 2026 00:00 (inclusive) to 1 Dec 2026 00:00 (exclusive), in UTC.
        when(paymentRepository.findIncomeExcludingFitCoin(
                LocalDateTime.of(2026, 10, 1, 20, 0), LocalDateTime.of(2026, 11, 30, 20, 0)))
                .thenReturn(List.of(
                        row("2026-10-31T19:59:59", 100.0, "packageId:1,optionId:1"),
                        row("2026-10-31T20:00", 50.0, "packageId:1,optionId:1"),
                        row("2026-11-30T19:59", 70.0, "Gold,packageId:3,optionId:9,campaignId:x"),
                        row("2026-11-30T08:00", 30.0, "packageId:1,optionId:2"),
                        row("2026-11-15T08:00", 50.0, null)));
        when(paymentRepository.sumAmountByStatusAndCreatedDateBetween(eq("REFUNDED"), any(), any()))
                .thenReturn(10.0);
        when(paymentRepository.sumAmountByProvidersAndCreatedDateBetween(any(Collection.class), any(), any()))
                .thenReturn(40.0);

        DashboardIncomeSummaryResponse res = service.getIncomeSummary(FROM, TO);

        assertEquals(200.0, res.totalIncome());
        assertEquals(100.0, res.previousIncome());
        assertEquals(100.0, res.incomeDeltaPct());
        assertTrue(res.incomePositiveTrend());
        assertEquals(10.0, res.refundAmount());
        assertEquals(40.0, res.pendingBnplAmount());
        assertEquals(30, res.sparkline().size());
        assertEquals(50.0, res.sparkline().get(0));
        assertEquals(100.0, res.sparkline().get(29));
        assertEquals(res.totalIncome(), res.sparkline().stream().mapToDouble(Double::doubleValue).sum());
        assertEquals(Map.of(1L, 80.0, 3L, 70.0), res.incomeByPackage());
        assertEquals("2026-11-01", res.dateFrom());
        assertEquals("2026-11-30", res.dateTo());
    }

    @Test
    void noPreviousIncomeGivesNoPercentage() {
        when(paymentRepository.findIncomeExcludingFitCoin(any(), any()))
                .thenReturn(List.of(row("2026-11-15T08:00", 50.0, null)));

        DashboardIncomeSummaryResponse res = service.getIncomeSummary(FROM, TO);

        assertNull(res.incomeDeltaPct());
        assertTrue(res.incomePositiveTrend());
    }

    private static IncomeRow row(String createdUtc, double amount, String description) {
        return new IncomeRow() {
            @Override
            public LocalDateTime getCreatedDate() {
                return LocalDateTime.parse(createdUtc);
            }

            @Override
            public Double getAmount() {
                return amount;
            }

            @Override
            public String getDescription() {
                return description;
            }
        };
    }
}
