package az.fitnest.payment.dto.kapital.bolode;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.Data;

/** Optional overrides of the application's package/duration. */
@Data
@JsonIgnoreProperties(ignoreUnknown = true)
public class BolOdeAssignRequest {
    private Long packageId;
    private Long optionId;
}
