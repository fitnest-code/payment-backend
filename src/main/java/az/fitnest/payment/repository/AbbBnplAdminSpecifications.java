package az.fitnest.payment.repository;

import az.fitnest.payment.model.entity.Payment;
import az.fitnest.payment.util.SearchFold;
import jakarta.persistence.criteria.Predicate;
import org.springframework.data.jpa.domain.Specification;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Filters of the ABB Böl ödə admin list. Date semantics are those of {@link PaymentAdminSpecifications}. */
public final class AbbBnplAdminSpecifications {
    private static final char ESC = '\\';
    public static final String PROVIDER = "ABB_BNPL";

    private AbbBnplAdminSpecifications() {}

    /** @param ownerIds user ids whose name matched {@code query} (resolved by user-backend) */
    public static Specification<Payment> of(String query, List<String> statuses, String from, String to,
                                            List<Long> ownerIds) {
        List<Specification<Payment>> parts = new ArrayList<>();
        parts.add((r, q, cb) -> cb.equal(r.get("provider"), PROVIDER));
        if (statuses != null && !statuses.isEmpty()) {
            List<String> codes = statuses.stream().filter(s -> s != null && !s.isBlank())
                    .map(s -> s.trim().toUpperCase(Locale.ROOT)).toList();
            if (!codes.isEmpty()) parts.add((r, q, cb) -> r.get("code").in(codes));
        }
        LocalDateTime f = PaymentAdminSpecifications.parseFrom(from);
        LocalDateTime t = PaymentAdminSpecifications.parseToExclusive(to);
        if (f != null) parts.add((r, q, cb) -> cb.greaterThanOrEqualTo(r.get("createdDate"), f));
        if (t != null) parts.add((r, q, cb) -> cb.lessThan(r.get("createdDate"), t));
        String s = SearchFold.normalize(query);
        if (s != null) parts.add(search(s, ownerIds));
        return Specification.allOf(parts);
    }

    /**
     * Reference / ABB order id (contains), customer (owner ids) and phone. The stored phone is masked
     * ("+994***578"), so a phone-like query (9+ digits or starting with "+") can only match its last 3 digits.
     */
    static Specification<Payment> search(String text, List<Long> ownerIds) {
        return (r, q, cb) -> {
            String like = "%" + SearchFold.escapeLike(text.toLowerCase(Locale.ROOT)) + "%";
            List<Predicate> or = new ArrayList<>();
            or.add(cb.like(cb.lower(r.get("transactionId")), like, ESC));
            or.add(cb.like(cb.lower(r.get("orderId")), like, ESC));
            if (ownerIds != null && !ownerIds.isEmpty()) or.add(r.get("userId").in(ownerIds));
            String digits = text.replaceAll("\\D", "");
            if (text.matches("[+\\d\\s()-]+") && (digits.length() >= 9 || (text.startsWith("+") && digits.length() >= 3))) {
                String last3 = digits.substring(digits.length() - 3);
                or.add(cb.like(r.get("bankResponse"), "%\"phone\":\"%" + last3 + "\"%", ESC));
            }
            return cb.or(or.toArray(new Predicate[0]));
        };
    }
}
