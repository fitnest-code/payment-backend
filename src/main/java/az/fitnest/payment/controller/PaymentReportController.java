package az.fitnest.payment.controller;

import az.fitnest.payment.model.entity.Payment;
import az.fitnest.payment.repository.PaymentRepository;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.stream.Collectors;

@RestController
@RequestMapping("/api/v1/admin/reports")
@RequiredArgsConstructor
@Slf4j
@Tag(name = "Payment Reports Admin", description = "Ödəniş üzrə hesabat ucluqları")
@SecurityRequirement(name = "bearerAuth")
public class PaymentReportController {

    private final PaymentRepository paymentRepository;
    private final az.fitnest.payment.service.PaymentIncomeReportService incomeReportService;

    @Operation(summary = "Ümumi gəlir və gəlir trendini gətir")
    @GetMapping("/income")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<az.fitnest.payment.service.PaymentIncomeReportService.IncomeReportResponse> getIncomeReport(
            @RequestParam(required = false) @org.springframework.format.annotation.DateTimeFormat(iso = org.springframework.format.annotation.DateTimeFormat.ISO.DATE_TIME) LocalDateTime startDate,
            @RequestParam(required = false) @org.springframework.format.annotation.DateTimeFormat(iso = org.springframework.format.annotation.DateTimeFormat.ISO.DATE_TIME) LocalDateTime endDate) {

        LocalDateTime end = endDate != null ? endDate : LocalDateTime.now();
        LocalDateTime start = startDate != null ? startDate : end.minusDays(30);

        return ResponseEntity.ok(incomeReportService.income(start, end));
    }

    public record AnalyticsOverviewResponse(
        double accumulatedAmount,
        double totalPaymentsAmount,
        long totalPaymentsCount,
        double paymentsTrendPct,
        boolean isPaymentsPositive,
        double totalTransfersAmount,
        long totalTransfersCount,
        double transfersTrendPct,
        boolean isTransfersPositive,
        long operationLogsCount,
        double operationLogsTrendPct,
        boolean isOperationLogsPositive,
        List<Double> paymentTrendPoints,
        List<Double> operationLogsTrendPoints
    ) {}

    @Operation(summary = "Ödənişlər səhifəsi üçün ümumi analitika göstəricilərini gətir")
    @GetMapping("/analytics")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<AnalyticsOverviewResponse> getPaymentsAnalytics(
            @RequestParam(required = false) @org.springframework.format.annotation.DateTimeFormat(iso = org.springframework.format.annotation.DateTimeFormat.ISO.DATE_TIME) LocalDateTime startDate,
            @RequestParam(required = false) @org.springframework.format.annotation.DateTimeFormat(iso = org.springframework.format.annotation.DateTimeFormat.ISO.DATE_TIME) LocalDateTime endDate) {

        LocalDateTime end = endDate != null ? endDate : LocalDateTime.now();
        LocalDateTime start = startDate != null ? startDate : end.minusDays(30);

        List<Payment> currentPayments = paymentRepository.findByStatusAndCreatedDateBetween("SUCCESS", start, end);
        double currentSum = currentPayments.stream().mapToDouble(p -> p.getAmount() != null ? p.getAmount() : 0.0).sum();

        long daysDiff = ChronoUnit.DAYS.between(start, end);
        if (daysDiff <= 0) daysDiff = 30;
        LocalDateTime prevStart = start.minusDays(daysDiff);
        List<Payment> prevPayments = paymentRepository.findByStatusAndCreatedDateBetween("SUCCESS", prevStart, start);
        double prevSum = prevPayments.stream().mapToDouble(p -> p.getAmount() != null ? p.getAmount() : 0.0).sum();

        double pctChange = 0.0;
        if (prevSum > 0) {
            pctChange = ((currentSum - prevSum) / prevSum) * 100.0;
        } else if (currentSum > 0) {
            pctChange = 100.0;
        }

        double accumulatedAmount = currentSum;
        long totalCount = currentPayments.size();

        // Generate 6 time buckets across the selected period for dynamic chart curves
        List<Double> paymentTrendPoints = new ArrayList<>();
        List<Double> operationLogsTrendPoints = new ArrayList<>();

        long totalNanos = java.time.Duration.between(start, end).toNanos();
        long stepNanos = totalNanos > 0 ? totalNanos / 6 : 1;

        for (int i = 0; i < 6; i++) {
            LocalDateTime bStart = start.plusNanos(i * stepNanos);
            LocalDateTime bEnd = (i == 5) ? end.plusNanos(1) : start.plusNanos((i + 1) * stepNanos);

            List<Payment> bucketPayments = currentPayments.stream()
                    .filter(p -> p.getCreatedDate() != null && !p.getCreatedDate().isBefore(bStart) && p.getCreatedDate().isBefore(bEnd))
                    .collect(Collectors.toList());

            double bucketSum = bucketPayments.stream().mapToDouble(p -> p.getAmount() != null ? p.getAmount() : 0.0).sum();
            paymentTrendPoints.add(bucketSum);
            operationLogsTrendPoints.add((double) bucketPayments.size());
        }

        return ResponseEntity.ok(new AnalyticsOverviewResponse(
            accumulatedAmount,
            currentSum,
            totalCount,
            pctChange,
            currentSum >= prevSum,
            0.0,
            0,
            0.0,
            false,
            totalCount,
            pctChange,
            currentSum >= prevSum,
            paymentTrendPoints,
            operationLogsTrendPoints
        ));
    }
}
