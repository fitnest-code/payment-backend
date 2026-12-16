package az.fitnest.payment.controller;

import az.fitnest.payment.dto.dashboard.DashboardIncomeSummaryResponse;
import az.fitnest.payment.dto.dashboard.DashboardPaymentRecord;
import az.fitnest.payment.dto.dashboard.DashboardRefundRecord;
import az.fitnest.payment.service.dashboard.DashboardIncomeService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.List;
import java.util.Set;

/**
 * Parallel dashboard income API. Leaves {@link PaymentReportController} unchanged.
 */
@RestController
@RequestMapping("/api/v1/admin/dashboard")
@RequiredArgsConstructor
@Tag(name = "Dashboard Income", description = "Admin dashboard income aggregates (non-breaking parallel API)")
@SecurityRequirement(name = "bearerAuth")
@PreAuthorize("hasAnyRole('ADMIN', 'SUPER_ADMIN', 'OWNER')")
public class DashboardIncomeController {

    private final DashboardIncomeService dashboardIncomeService;

    @Operation(summary = "Dashboard income summary: paid, refunded and net, without FitCoin")
    @GetMapping("/income-summary")
    public ResponseEntity<DashboardIncomeSummaryResponse> getIncomeSummary(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate dateFrom,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate dateTo,
            @RequestParam(defaultValue = "") Set<Long> excludedUserIds) {
        return ResponseEntity.ok(dashboardIncomeService.getIncomeSummary(dateFrom, dateTo, excludedUserIds));
    }

    @Operation(summary = "Payments of a period, for the lists user-backend builds")
    @GetMapping("/payment-records")
    public List<DashboardPaymentRecord> getPayments(
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate dateFrom,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate dateTo,
            @RequestParam(defaultValue = "") Set<Long> excludedUserIds) {
        return dashboardIncomeService.payments(dateFrom, dateTo, excludedUserIds);
    }

    @Operation(summary = "All payments of the given customers; POST because the list of ids can be long")
    @PostMapping("/payment-records/of-users")
    public List<DashboardPaymentRecord> getPaymentsOf(@RequestBody List<Long> userIds) {
        return dashboardIncomeService.paymentsOf(userIds);
    }

    @Operation(summary = "Refunds of a period with the payment they belong to")
    @GetMapping("/refund-records")
    public List<DashboardRefundRecord> getRefunds(
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate dateFrom,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate dateTo,
            @RequestParam(defaultValue = "") Set<Long> excludedUserIds) {
        return dashboardIncomeService.refunds(dateFrom, dateTo, excludedUserIds);
    }
}
