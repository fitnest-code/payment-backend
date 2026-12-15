package az.fitnest.payment.service.dashboard;

import az.fitnest.payment.dto.dashboard.DashboardIncomeSummaryResponse;
import az.fitnest.payment.repository.PaymentRepository;
import az.fitnest.payment.repository.PaymentRepository.IncomeRow;
import az.fitnest.payment.util.PaymentPackageRef;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Service
@RequiredArgsConstructor
public class DashboardIncomeService {

    private static final ZoneId BAKU = ZoneId.of("Asia/Baku");
    private static final List<String> BNPL_PROVIDERS = List.of("ABB_BNPL", "KAPITAL_BOL_ODE");

    private final PaymentRepository paymentRepository;

    public DashboardIncomeSummaryResponse getIncomeSummary(LocalDate dateFrom, LocalDate dateTo) {
        LocalDate[] range = resolveRange(dateFrom, dateTo);
        LocalDate from = range[0];
        LocalDate to = range[1];

        LocalDate prevFrom = from.minusDays(ChronoUnit.DAYS.between(from, to) + 1);
        LocalDateTime start = startOfDay(from);
        LocalDateTime end = startOfDay(to.plusDays(1));

        double current = 0;
        double previous = 0;
        Map<LocalDate, Double> byDay = new HashMap<>();
        Map<Long, Double> byPackage = new HashMap<>();
        for (IncomeRow row : paymentRepository.findIncomeExcludingFitCoin(startOfDay(prevFrom), end)) {
            if (row.getCreatedDate().isBefore(start)) {
                previous += row.getAmount();
                continue;
            }
            current += row.getAmount();
            byDay.merge(bakuDay(row.getCreatedDate()), row.getAmount(), Double::sum);
            Long packageId = PaymentPackageRef.parse(row.getDescription()).packageId();
            if (packageId != null) {
                byPackage.merge(packageId, row.getAmount(), Double::sum);
            }
        }
        List<Double> sparkline = new ArrayList<>();
        for (LocalDate day = from; !day.isAfter(to); day = day.plusDays(1)) {
            sparkline.add(byDay.getOrDefault(day, 0.0));
        }

        return new DashboardIncomeSummaryResponse(
                current,
                previous,
                previous > 0 ? (current - previous) / previous * 100.0 : null,
                current >= previous,
                nz(paymentRepository.sumAmountByStatusAndCreatedDateBetween("REFUNDED", start, end)),
                nz(paymentRepository.sumAmountByProvidersAndCreatedDateBetween(BNPL_PROVIDERS, start, end)),
                sparkline,
                byPackage,
                from.toString(),
                to.toString()
        );
    }

    /** Payments are stored in UTC, while the dashboard's days are Baku days. */
    private static LocalDateTime startOfDay(LocalDate day) {
        return day.atStartOfDay(BAKU).withZoneSameInstant(ZoneOffset.UTC).toLocalDateTime();
    }

    private static LocalDate bakuDay(LocalDateTime utc) {
        return utc.atOffset(ZoneOffset.UTC).atZoneSameInstant(BAKU).toLocalDate();
    }

    private static LocalDate[] resolveRange(LocalDate dateFrom, LocalDate dateTo) {
        LocalDate today = LocalDate.now(BAKU);
        LocalDate to = dateTo != null ? dateTo : today;
        LocalDate from = dateFrom != null ? dateFrom : to.minusDays(29);
        if (from.isAfter(to)) {
            LocalDate tmp = from;
            from = to;
            to = tmp;
        }
        return new LocalDate[]{from, to};
    }

    private static double nz(Double v) {
        return v == null ? 0.0 : v;
    }
}
