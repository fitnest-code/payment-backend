package az.fitnest.payment.model.entity;

import jakarta.persistence.*;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

@Entity
@Table(name = "payments", indexes = {
        @Index(name = "idx_payments_status", columnList = "status"),
        @Index(name = "idx_payments_transaction_id", columnList = "transaction_id", unique = true),
        @Index(name = "idx_payments_order_id", columnList = "order_id"),
        @Index(name = "idx_payments_provider_order_id", columnList = "provider_order_id"),
        // Customer payment history: filter by user, newest first (created by ddl-auto=update; no Flyway here).
        @Index(name = "idx_payments_user_created", columnList = "user_id, created_date DESC"),
        // Admin lists per provider (ABB Böl ödə): filter by provider, newest first.
        @Index(name = "idx_payments_provider_created", columnList = "provider, created_date DESC")
})
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
public class Payment extends BaseAuditableEntity {

    @Column(name = "provider", nullable = false)
    private String provider;

    @Column(name = "payment_method_id")
    private String paymentMethodId;

    @Column(name = "payment_intent_client_secret")
    private String paymentIntentClientSecret;

    @Column(name = "status", nullable = false)
    private String status;

    @Column(name = "order_id", unique = true)
    private String orderId;

    @Column(name = "transaction_id", unique = true)
    private String transactionId;

    @Column(name = "amount")
    private Double amount;

    @Column(name = "currency")
    private String currency;

    @Column(name = "rrn")
    private String rrn;

    @Column(name = "card_mask")
    private String cardMask;

    @Column(name = "card_name")
    private String cardName;

    @Column(name = "message")
    private String message;

    // TEXT like the live column: bank payloads exceed 255, and ddl-auto=update must never try to shrink it.
    @Column(name = "bank_transaction", columnDefinition = "TEXT")
    private String bankTransaction;

    @Column(name = "user_id")
    private Long userId;

    @Column(name = "description")
    private String description;

    @Column(name = "redirect_url")
    private String redirectUrl;

    @Column(name = "code")
    private String code;

    @Column(name = "bank_response", columnDefinition = "TEXT")
    private String bankResponse;

    @Column(name = "operation_code")
    private String operationCode;

    @Column(name = "callback_processed")
    private Boolean callbackProcessed = false;

    @Version
    @Column(name = "version")
    private Long version;

    @Column(name = "card_id")
    private String cardId;

    @Column(name = "type")
    private String type;

    @Column(name = "auto_payment_enabled")
    private Boolean autoPaymentEnabled = false;

    @Column(name = "coins_used")
    private java.math.BigDecimal coinsUsed = java.math.BigDecimal.ZERO;

    /** Kapital Bank order id (FitNest id stays in orderId/transactionId). */
    @Column(name = "provider_order_id", length = 64)
    private String providerOrderId;

    /** Kapital HPP order password, AES-GCM encrypted (PaymentSecretEncryption). Never log or expose. */
    @Column(name = "encrypted_order_password", columnDefinition = "TEXT")
    private String encryptedOrderPassword;

    /** Kapital TAKSIT=N months; null for card payments. */
    @Column(name = "installment_months")
    private Integer installmentMonths;

    @Column(name = "pmo_result_code", length = 32)
    private String pmoResultCode;

    public void setCardId(String cardId) {
        this.cardId = cardId;
    }

    @PrePersist
    void ensureRequiredDefaults() {
        if (status == null || status.isBlank()) {
            status = "PENDING";
        }
        if (callbackProcessed == null) {
            callbackProcessed = false;
        }
        if (autoPaymentEnabled == null) {
            autoPaymentEnabled = false;
        }
        if (coinsUsed == null) {
            coinsUsed = java.math.BigDecimal.ZERO;
        }
    }
}
