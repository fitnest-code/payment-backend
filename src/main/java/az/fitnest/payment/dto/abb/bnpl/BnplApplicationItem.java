package az.fitnest.payment.dto.abb.bnpl;

import java.math.BigDecimal;
import java.time.Instant;

/**
 * A row of "Hissəli alış müraciətlərim". provider: ABB_BNPL (id = reference) or KAPITAL_BOL_ODE (id = application id).
 * status: abbStatus for ABB, Böl ödə status otherwise. Reversal fields only for ABB.
 */
public record BnplApplicationItem(
        String provider,
        String id,
        Instant createdAt,
        String packageName,
        Integer planDurationMonths,
        Double amount,
        String currency,
        String status,
        boolean terminal,
        Integer partialReverseCount,
        BigDecimal reversedAmount) {
}
