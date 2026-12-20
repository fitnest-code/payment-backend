package az.fitnest.payment.dto.kapital.bolode;

import az.fitnest.payment.model.enums.BolOdeApplicationStatus;

import java.util.Map;

/** Applications per status for the admin list's cards; every status is present, zero when it has none. */
public record BolOdeAdminCounts(long total, Map<BolOdeApplicationStatus, Long> byStatus) {
}
