package az.fitnest.payment.service;

import az.fitnest.payment.client.SubscriptionPackageGrpcClient;
import az.fitnest.payment.repository.PaymentRepository;
import az.fitnest.payment.util.SubscriptionTier;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.*;

/** Admin income report: totals and per-tier monthly trend, aggregated in SQL (never loads payments into memory). */
@Slf4j
@Service
@RequiredArgsConstructor
public class PaymentIncomeReportService {

    private static final String[] AZ_MONTHS = {"Yan", "Fev", "Mar", "Apr", "May", "İyun", "İyul", "Avq", "Sen", "Okt", "Noy", "Dek"};

    public record IncomeTrendPoint(String periodLabel, Map<String, Double> tierValues) {}

    public record IncomeReportResponse(double totalIncome, double percentageChange, boolean isPositiveTrend,
                                       List<IncomeTrendPoint> trend) {}

    private final PaymentRepository paymentRepository;
    private final SubscriptionPackageGrpcClient subscriptionPackageGrpcClient;

    @Transactional(readOnly = true)
    public IncomeReportResponse income(LocalDateTime start, LocalDateTime end) {
        var rows = paymentRepository.sumSuccessByMonthAndPackage(start, end);
        double currentSum = rows.stream().mapToDouble(r -> r.getTotal() != null ? r.getTotal() : 0.0).sum();

        long daysDiff = ChronoUnit.DAYS.between(start, end);
        if (daysDiff <= 0) daysDiff = 30;
        double prevSum = paymentRepository.sumSuccessBetween(start.minusDays(daysDiff), start);

        double pctChange = 0.0;
        if (prevSum > 0) {
            pctChange = ((currentSum - prevSum) / prevSum) * 100.0;
        } else if (currentSum > 0) {
            pctChange = 100.0;
        }

        Set<Long> packageIds = new HashSet<>();
        rows.forEach(r -> { if (r.getPackageId() != null) packageIds.add(r.getPackageId()); });
        Map<Long, String> names = new HashMap<>();
        if (!packageIds.isEmpty()) {
            try {
                for (var info : subscriptionPackageGrpcClient.getPackageNamesByIds(new ArrayList<>(packageIds))) {
                    names.put(info.getPackageId(), info.getName());
                }
            } catch (Exception ex) {
                log.warn("Failed to resolve package names for income report: {}", ex.getMessage());
            }
        }

        // Months in range first, to keep chronological order (labels are month names, as before).
        Map<String, Map<String, Double>> monthly = new LinkedHashMap<>();
        LocalDateTime t = start;
        while (t.isBefore(end) || t.getMonth() == end.getMonth() && t.getYear() == end.getYear()) {
            monthly.putIfAbsent(AZ_MONTHS[t.getMonthValue() - 1], new HashMap<>());
            t = t.plusMonths(1);
        }
        for (var r : rows) {
            String tier = r.getPackageId() == null ? "bronze"
                    : SubscriptionTier.fromName(names.get(r.getPackageId())).map(SubscriptionTier::code).orElse("bronze");
            monthly.computeIfAbsent(AZ_MONTHS[r.getMonth() - 1], k -> new HashMap<>())
                    .merge(tier, r.getTotal() != null ? r.getTotal() : 0.0, Double::sum);
        }

        List<IncomeTrendPoint> trend = new ArrayList<>();
        monthly.forEach((label, values) -> {
            for (SubscriptionTier tier : SubscriptionTier.values()) values.putIfAbsent(tier.code(), 0.0);
            trend.add(new IncomeTrendPoint(label, values));
        });
        return new IncomeReportResponse(currentSum, pctChange, currentSum >= prevSum, trend);
    }
}
