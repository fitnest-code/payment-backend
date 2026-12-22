package az.fitnest.payment.model.enums;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

/** Why a customer cancelled (SCRUM-309). Ready choices carry the text shown to admins; OTHER has the customer's own. */
@Getter
@RequiredArgsConstructor
public enum BolOdeCancelReason {
    CHANGED_MIND("Fikrimi dəyişdim"),
    NO_LONGER_NEEDED("Artıq ehtiyac qalmadı"),
    PAYMENT_AMOUNT("Aylıq ödəniş məbləği mənə uyğun gəlmir"),
    OTHER_PAYMENT_METHOD("Başqa ödəniş üsulu seçmək istəyirəm"),
    OTHER(null);

    private final String text;
}
