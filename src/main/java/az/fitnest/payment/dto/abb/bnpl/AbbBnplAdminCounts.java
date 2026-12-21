package az.fitnest.payment.dto.abb.bnpl;

import java.util.Map;

/** Orders per ABB status (all statuses present, zero-filled). */
public record AbbBnplAdminCounts(long total, Map<String, Long> byStatus) {
}
