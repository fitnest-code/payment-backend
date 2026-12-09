package az.fitnest.payment.dto.kapital.bolode;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.Builder;
import lombok.Data;

import java.time.Instant;

/** Checkout pre-check. Status values: NEW, PENDING, UNDER_REVIEW, APPROVED, REJECTED. Absent fields are omitted. */
@Data
@Builder
@JsonInclude(JsonInclude.Include.NON_NULL)
public class BolOdeStatusCheckResponse {
    private boolean hasBlockingApplication;
    private String applicationId;
    private String status;
    private Instant createdAt;
    private String subscriptionActiveUntil;
    private Instant decisionAt;
    private Long daysSinceRejection;
    private Instant eligibleForNewApplicationAt;
}
