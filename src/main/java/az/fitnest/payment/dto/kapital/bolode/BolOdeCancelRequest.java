package az.fitnest.payment.dto.kapital.bolode;

import az.fitnest.payment.model.enums.BolOdeCancelReason;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

@Data
@JsonIgnoreProperties(ignoreUnknown = true)
public class BolOdeCancelRequest {
    @Schema(description = "Seçilmiş səbəb. Göndərilməsə, reason məcburidir")
    private BolOdeCancelReason reasonCode;

    @Schema(description = "Sərbəst mətn. OTHER üçün məcburidir, hazır səbəblərdə nəzərə alınmır", maxLength = 100,
            example = "Başqa bankdan kredit götürdüm")
    private String reason;
}
