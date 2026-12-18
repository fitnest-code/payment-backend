package az.fitnest.payment.service;

import az.fitnest.payment.client.SubscriptionPackageGrpcClient;
import az.fitnest.payment.repository.PaymentRepository;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class PaymentIncomeReportServiceTest {

    private static PaymentRepository.IncomeRow row(int y, int m, Long pkg, double total) {
        return new PaymentRepository.IncomeRow() {
            public Integer getYear() { return y; }
            public Integer getMonth() { return m; }
            public Long getPackageId() { return pkg; }
            public Double getTotal() { return total; }
        };
    }

    @Test
    void groupsSqlRowsByTierRegardlessOfNameLanguage() {
        PaymentRepository repo = mock(PaymentRepository.class);
        SubscriptionPackageGrpcClient grpc = mock(SubscriptionPackageGrpcClient.class);
        LocalDateTime start = LocalDateTime.of(2026, 12, 1, 0, 0);
        LocalDateTime end = LocalDateTime.of(2026, 12, 20, 0, 0);
        when(repo.sumSuccessByMonthAndPackage(start, end)).thenReturn(List.of(
                row(2026, 12, 1L, 100), row(2026, 12, 2L, 50), row(2026, 12, 3L, 25), row(2026, 12, null, 5)));
        when(repo.sumSuccessBetween(any(), any())).thenReturn(90.0);
        when(grpc.getPackageNamesByIds(any())).thenReturn(List.of(
                info(1L, "Qızıl"), info(2L, "ЗОЛОТО"), info(3L, "Silver")));

        var r = new PaymentIncomeReportService(repo, grpc).income(start, end);

        assertEquals(180.0, r.totalIncome());
        assertEquals(100.0, r.percentageChange());
        var dec = r.trend().get(0).tierValues();
        assertEquals(150.0, dec.get("gold"));
        assertEquals(25.0, dec.get("silver"));
        assertEquals(5.0, dec.get("bronze"));
        assertEquals(0.0, dec.get("platinum"));
    }

    private static az.fitnest.order.grpc.PackageNameInfo info(long id, String name) {
        return az.fitnest.order.grpc.PackageNameInfo.newBuilder().setPackageId(id).setName(name).build();
    }
}
