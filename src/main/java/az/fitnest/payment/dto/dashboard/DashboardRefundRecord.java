package az.fitnest.payment.dto.dashboard;

import az.fitnest.payment.model.enums.RefundBankStatus;
import az.fitnest.payment.model.enums.RefundType;

import java.time.LocalDateTime;

/** Dates are Baku local time. */
public record DashboardRefundRecord(
        Long refundId,
        LocalDateTime initiatedAt,
        LocalDateTime bankConfirmedAt,
        double amount,
        RefundType type,
        RefundBankStatus bankStatus,
        Long initiatedBy,
        boolean fitcoinReversed,
        DashboardPaymentRecord payment
) {}
