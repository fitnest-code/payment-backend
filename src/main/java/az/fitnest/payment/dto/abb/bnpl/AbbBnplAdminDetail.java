package az.fitnest.payment.dto.abb.bnpl;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

/** Admin detail of one ABB BNPL order. lastStatusSource: CALLBACK | SCHEDULED_CHECK | MANUAL_REFRESH | null. */
public record AbbBnplAdminDetail(
        String reference,
        String abbOrderId,
        Instant createdAt,
        String packageName,
        Integer planDurationMonths,
        Integer term,
        BigDecimal amount,
        String currency,
        BigDecimal coinsUsed,
        String paymentMethod,
        Instant bankSettledAt,
        Long customerId,
        String customerName,
        String customerPhone,
        int partialReverseCount,
        BigDecimal reversedAmount,
        BigDecimal reversableAmount,
        String abbStatus,
        String paymentStatus,
        String statusMessage,
        Instant lastStatusUpdatedAt,
        String lastStatusSource,
        int refreshAvailableInSeconds,
        List<HistoryItem> history) {

    public record HistoryItem(
            Long id,
            String actionType,
            String source,
            Long actorUserId,
            String actorName,
            String fromAbbStatus,
            String toAbbStatus,
            String fromPaymentStatus,
            String toPaymentStatus,
            BigDecimal amount,
            String message,
            Instant createdAt) {
    }
}
