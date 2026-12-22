package az.fitnest.payment.dto.abb.bnpl;

import java.math.BigDecimal;
import java.time.Instant;

/**
 * One step of an ABB BNPL order as the customer sees it.
 * status: an ABB status (INIT, IN_PROGRESS, COMPLETED, ...) or PARTIAL_REVERSE; amount only on reversals.
 */
public record BnplHistoryItem(String status, Instant occurredAt, BigDecimal amount) {
}
