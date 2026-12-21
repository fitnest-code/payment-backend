package az.fitnest.payment.dto.abb.bnpl;

import java.math.BigDecimal;
import java.time.Instant;

/** One row of the ABB Böl ödə admin list. */
public record AbbBnplAdminListItem(
        String reference,
        String abbOrderId,
        Instant createdAt,
        Long customerId,
        String customerName,
        String phone,
        String packageName,
        Integer planDurationMonths,
        BigDecimal amount,
        String currency,
        Integer term,
        String abbStatus,
        String paymentStatus,
        int partialReverseCount) {
}
