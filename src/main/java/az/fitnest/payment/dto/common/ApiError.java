package az.fitnest.payment.dto.common;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.Builder;
import java.time.OffsetDateTime;

@Builder
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ApiError(
    String code,
    String message,
    Integer status,
    String path,
    OffsetDateTime timestamp,
    Object details,
    /** Only set for rate-limited answers (BNPL admin refresh cooldown). */
    Integer retryAfterSeconds
) {}
