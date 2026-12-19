package az.fitnest.payment.repository;

import az.fitnest.payment.exception.BadRequestException;
import az.fitnest.payment.model.entity.Payment;
import az.fitnest.payment.util.SearchFold;
import jakarta.persistence.criteria.CriteriaBuilder;
import jakarta.persistence.criteria.Expression;
import jakarta.persistence.criteria.Predicate;
import org.springframework.data.jpa.domain.Specification;

import java.time.*;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Admin payments list filters; mirrors the display rules in UserPaymentService.mapToPaymentResponse. */
public final class PaymentAdminSpecifications {
    private static final char ESC = '\\';
    /** Non-terminal statuses shown as FAILED once older than 30 minutes. */
    private static final Set<String> STALE_SET = Set.of("PENDING", "PENDING_USER_ACTION", "PENDING_3DS", "NEW");
    private static final String[] MASTERCARD = {"51", "52", "53", "54", "55", "2221", "2222", "2223", "2224", "2225",
            "2226", "2227", "2228", "2229", "223", "224", "225", "226", "227", "228", "229", "23", "24", "25", "26",
            "270", "271", "2720"};

    private PaymentAdminSpecifications() {}

    public static Specification<Payment> of(String search, String status, String cardBrand, String from, String to) {
        return of(search, status, cardBrand, from, to, List.of());
    }

    public static Specification<Payment> of(String search, String status, String cardBrand, String from, String to,
                                            List<Long> ownerIds) {
        List<Specification<Payment>> parts = new ArrayList<>();
        String s = SearchFold.normalize(search);
        if (s != null) parts.add(search(SearchFold.fold(s), ownerIds));
        if (status != null && !status.isBlank()) parts.add(status(status));
        if (cardBrand != null && !cardBrand.isBlank()) parts.add(cardBrand(cardBrand));
        LocalDateTime f = parseFrom(from);
        LocalDateTime t = parseToExclusive(to);
        if (f != null) parts.add((r, q, cb) -> cb.greaterThanOrEqualTo(r.get("createdDate"), f));
        if (t != null) parts.add((r, q, cb) -> cb.lessThan(r.get("createdDate"), t));
        return Specification.allOf(parts);
    }

    // Owner: user-backend resolves the name to ids (ownerIds), matched via user_id IN.
    // IDs/rrn: lowercase prefix match (no leading wildcard); description: folded contains; last4: suffix.
    static Specification<Payment> search(String folded, List<Long> ownerIds) {
        return (r, q, cb) -> {
            String esc = SearchFold.escapeLike(folded);
            List<Predicate> or = new ArrayList<>();
            for (String col : new String[]{"transactionId", "orderId", "rrn"}) {
                or.add(cb.like(cb.lower(r.get(col)), esc + "%", ESC));
            }
            Expression<String> desc = cb.function("translate", String.class, cb.lower(r.get("description")),
                    cb.literal("ıəöüşçğİ"), cb.literal("ieouscgi"));
            or.add(cb.like(desc, "%" + esc + "%", ESC));
            if (folded.matches("\\d{1,4}")) or.add(cb.like(r.get("cardMask"), "%" + esc, ESC));
            if (ownerIds != null && !ownerIds.isEmpty()) or.add(r.get("userId").in(ownerIds));
            return cb.or(or.toArray(new Predicate[0]));
        };
    }

    static Specification<Payment> status(String input) {
        String key = SearchFold.fold(input.trim());
        return (r, q, cb) -> {
            Expression<String> st = cb.upper(r.get("status"));
            Predicate stale = cb.and(st.in(STALE_SET),
                    cb.lessThan(r.get("createdDate"), LocalDateTime.now().minusMinutes(30)));
            List<String> raw = switch (key) {
                case "success", "uğurlu", "ugurlu", "paid", "approved", "успешно" -> List.of("SUCCESS", "PAID", "APPROVED");
                case "failed", "uğursuz", "ugursuz", "rejected", "declined", "неуспешно" -> List.of("FAILED", "REJECTED", "DECLINED");
                case "pending", "gozlemede", "в ожидании" -> List.of("PENDING");
                case "pending_user_action", "natamam odenis", "incomplete payment", "незавершенная оплата" -> List.of("PENDING_USER_ACTION");
                case "cancelled", "canceled", "legv edildi", "отменено" -> List.of("CANCELLED", "CANCELED");
                case "refunded", "reversed", "geri qaytarildi", "возвращено" -> List.of("REFUNDED", "REVERSED");
                case "expired", "muddeti bitdi", "истекло" -> List.of("EXPIRED");
                default -> List.of(input.trim().toUpperCase(Locale.ROOT));
            };
            Predicate isRaw = st.in(raw);
            boolean failedGroup = raw.contains("FAILED");
            if (failedGroup) return cb.or(isRaw, stale);
            boolean staleCapable = raw.stream().anyMatch(STALE_SET::contains);
            return staleCapable ? cb.and(isRaw, cb.not(stale)) : isRaw;
        };
    }

    static Specification<Payment> cardBrand(String input) {
        String k = input.trim().toLowerCase(Locale.ROOT);
        return (r, q, cb) -> {
            Expression<String> type = cb.upper(cb.coalesce(r.get("type"), ""));
            Expression<String> prov = cb.upper(cb.coalesce(r.get("provider"), ""));
            Predicate gpay = cb.or(cb.equal(type, "GOOGLE_PAY"), cb.equal(prov, "GOOGLE_PAY"));
            Predicate apay = cb.or(cb.equal(type, "APPLE_PAY"), cb.equal(prov, "APPLE_PAY"));
            if (k.contains("google")) return gpay;
            if (k.contains("apple")) return apay;
            Expression<String> digits = cb.function("regexp_replace", String.class, r.get("cardMask"),
                    cb.literal("[^0-9]"), cb.literal(""), cb.literal("g"));
            List<String> prefixes;
            if (k.contains("visa")) prefixes = List.of("4");
            else if (k.contains("master")) prefixes = List.of(MASTERCARD);
            else if (k.contains("amex") || k.contains("american")) prefixes = List.of("34", "37");
            else if (k.contains("discover")) prefixes = List.of("6011", "644", "65");
            else return cb.disjunction();
            Predicate[] likes = prefixes.stream().map(p -> cb.like(digits, p + "%")).toArray(Predicate[]::new);
            return cb.and(cb.not(gpay), cb.not(apay), cb.or(likes));
        };
    }

    static LocalDateTime parseFrom(String v) {
        return parse(v, false);
    }

    /** Exclusive upper bound: date-only "to" includes that whole day. */
    static LocalDateTime parseToExclusive(String v) {
        return parse(v, true);
    }

    private static LocalDateTime parse(String v, boolean upper) {
        if (v == null || v.isBlank()) return null;
        String s = v.trim();
        try {
            if (s.length() <= 10) {
                LocalDate d = LocalDate.parse(s);
                return (upper ? d.plusDays(1) : d).atStartOfDay();
            }
            LocalDateTime ldt;
            try {
                ldt = OffsetDateTime.parse(s).atZoneSameInstant(ZoneId.systemDefault()).toLocalDateTime();
            } catch (java.time.format.DateTimeParseException e) {
                ldt = LocalDateTime.parse(s);
            }
            return upper ? ldt.plusNanos(1000) : ldt; // inclusive to-bound, microsecond precision
        } catch (java.time.format.DateTimeParseException e) {
            throw new BadRequestException("Invalid date: " + v);
        }
    }
}
