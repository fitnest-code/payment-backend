package az.fitnest.payment.dto.kapital.bolode;

import java.math.BigDecimal;
import java.time.Instant;

/** One row of the admin list; the FIN is masked, the full one is only on the detail. */
public record BolOdeAdminListItem(
        Long id,
        String displayId,
        Long userId,
        String maskedFin,
        String contactPhone,
        String packageName,
        Integer durationMonths,
        BigDecimal finalAmount,
        String status,
        Long assignedAdminUserId,
        long waitRemainingSeconds,
        Instant createdAt,
        Instant updatedAt,
        /** First and last name from user-backend; null when unknown or the lookup failed. */
        String customerName) {
}
