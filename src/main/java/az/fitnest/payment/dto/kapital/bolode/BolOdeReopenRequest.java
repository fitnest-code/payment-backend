package az.fitnest.payment.dto.kapital.bolode;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.Data;

@Data
@JsonIgnoreProperties(ignoreUnknown = true)
public class BolOdeReopenRequest {
    private String reason;
}
