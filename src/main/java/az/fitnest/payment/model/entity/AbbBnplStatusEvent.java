package az.fitnest.payment.model.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Index;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.math.BigDecimal;
import java.time.Instant;

/**
 * Append-only history of an ABB BNPL order, shown in the admin detail.
 * actionType: CREATED | STATUS_CHANGED | MANUAL_REFRESH | FULL_REVERSE | PARTIAL_REVERSE.
 * source: SYSTEM | CALLBACK | SCHEDULED_CHECK | MANUAL_REFRESH | ADMIN.
 */
@Entity
@Table(name = "abb_bnpl_status_events", indexes = {
        @Index(name = "idx_abb_bnpl_events_payment", columnList = "payment_id, created_at")
})
@Getter
@Setter
@NoArgsConstructor
public class AbbBnplStatusEvent extends BaseEntity {

    public static final String CREATED = "CREATED";
    public static final String STATUS_CHANGED = "STATUS_CHANGED";
    public static final String MANUAL_REFRESH = "MANUAL_REFRESH";
    public static final String FULL_REVERSE = "FULL_REVERSE";
    public static final String PARTIAL_REVERSE = "PARTIAL_REVERSE";

    public static final String SYSTEM = "SYSTEM";
    public static final String CALLBACK = "CALLBACK";
    public static final String SCHEDULED_CHECK = "SCHEDULED_CHECK";
    public static final String ADMIN = "ADMIN";

    @Column(name = "payment_id", nullable = false)
    private Long paymentId;

    @Column(name = "reference", length = 128)
    private String reference;

    @Column(name = "action_type", nullable = false, length = 32)
    private String actionType;

    @Column(name = "source", nullable = false, length = 32)
    private String source;

    @Column(name = "actor_user_id")
    private Long actorUserId;

    @Column(name = "from_abb_status", length = 32)
    private String fromAbbStatus;

    @Column(name = "to_abb_status", length = 32)
    private String toAbbStatus;

    @Column(name = "from_payment_status", length = 32)
    private String fromPaymentStatus;

    @Column(name = "to_payment_status", length = 32)
    private String toPaymentStatus;

    @Column(name = "amount", precision = 12, scale = 2)
    private BigDecimal amount;

    @Column(name = "message", columnDefinition = "TEXT")
    private String message;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @PrePersist
    void onCreate() {
        if (createdAt == null) {
            createdAt = Instant.now();
        }
    }
}
