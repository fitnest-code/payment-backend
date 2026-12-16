package az.fitnest.payment.dto.kapital.bolode;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

@Data
@JsonIgnoreProperties(ignoreUnknown = true)
public class BolOdeCancelRequest {
    @Schema(description = "Ləğv səbəbi, boş ola bilməz", maxLength = 100, example = "Fikrimi dəyişdim",
            requiredMode = Schema.RequiredMode.REQUIRED)
    private String reason;
}
