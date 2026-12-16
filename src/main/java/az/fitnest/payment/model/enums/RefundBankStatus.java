package az.fitnest.payment.model.enums;

public enum RefundBankStatus {
    SUCCESS,
    PENDING,
    FAILED,
    /** BNPL: how it is settled is still being agreed with the bank, so it counts in no total. */
    BANK_NEGOTIATION
}
