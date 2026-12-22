package az.fitnest.payment.service;

import az.fitnest.payment.dto.abb.bnpl.BnplApplicationItem;
import az.fitnest.payment.dto.abb.bnpl.BnplApplicationsPage;
import az.fitnest.payment.dto.abb.bnpl.BnplHistoryItem;
import az.fitnest.payment.dto.abb.bnpl.BnplStatusResponse;
import az.fitnest.payment.exception.BnplPaymentException;
import az.fitnest.payment.model.entity.AbbBnplStatusEvent;
import az.fitnest.payment.model.entity.Payment;
import az.fitnest.payment.model.enums.BnplOrderStatus;
import az.fitnest.payment.model.enums.BolOdeApplicationStatus;
import az.fitnest.payment.repository.AbbBnplStatusEventRepository;
import az.fitnest.payment.repository.PaymentRepository;
import az.fitnest.payment.service.bnpl.BnplPaymentStore;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** "Hissəli alış müraciətlərim": the customer's ABB BNPL orders and Böl ödə applications. Reads only our DB. */
@Service
@RequiredArgsConstructor
public class BnplMyApplicationsService {

    public static final String ABB = BnplPaymentStore.PROVIDER;
    public static final String BOL_ODE = "KAPITAL_BOL_ODE";
    static final int MAX_SIZE = 50;
    static final String PARTIAL_REVERSE = "PARTIAL_REVERSE";

    private static final ZoneId BAKU = ZoneId.of("Asia/Baku");
    private static final Instant NO_UPPER_BOUND = Instant.parse("3000-01-01T00:00:00Z");
    private static final Set<String> KNOWN_STATUSES = Stream.concat(
                    Arrays.stream(BnplOrderStatus.values()).map(Enum::name),
                    Arrays.stream(BolOdeApplicationStatus.values()).map(Enum::name))
            .collect(Collectors.toUnmodifiableSet());

    private final PaymentRepository paymentRepository;
    private final AbbBnplStatusEventRepository eventRepository;
    private final BnplPaymentStore paymentStore;
    private final BnplIntegrationService bnplIntegrationService;

    /** dateFrom/dateTo are Baku calendar days, both inclusive. status matches either provider's statuses. */
    @Transactional(readOnly = true)
    public BnplApplicationsPage list(Long userId, int page, int size, Collection<String> statuses,
                                     LocalDate dateFrom, LocalDate dateTo) {
        if (page < 0 || size < 1 || size > MAX_SIZE) {
            throw invalid("page 0 və ya böyük, size 1-" + MAX_SIZE + " olmalıdır");
        }
        if (dateFrom != null && dateTo != null && dateFrom.isAfter(dateTo)) {
            throw invalid("dateFrom dateTo-dan sonra ola bilməz");
        }
        Set<String> wanted = normalizeStatuses(statuses);
        Instant fromAt = dateFrom == null ? Instant.EPOCH : dateFrom.atStartOfDay(BAKU).toInstant();
        Instant toAt = dateTo == null ? NO_UPPER_BOUND : dateTo.plusDays(1).atStartOfDay(BAKU).toInstant();

        // One row more than asked tells whether there is a next page without a count query.
        List<Object[]> rows = paymentRepository.findMyBnplApplications(userId, fromAt, toAt,
                wanted.isEmpty(), wanted.isEmpty() ? List.of("") : wanted, size + 1, (long) page * size);
        List<BnplApplicationItem> items = rows.stream().limit(size).map(this::toItem).toList();
        return new BnplApplicationsPage(items, page, size, rows.size() > size);
    }

    /** Own orders only: someone else's reference answers 404, the same as a missing one. */
    @Transactional(readOnly = true)
    public BnplStatusResponse abbDetail(Long userId, String reference) {
        Payment payment = (reference == null || reference.length() > 128 ? null
                : paymentRepository.findByTransactionIdAndUserIdAndProvider(reference, userId, ABB).orElse(null));
        if (payment == null) {
            throw new BnplPaymentException("BNPL_ORDER_NOT_FOUND", "BNPL sifarişi tapılmadı",
                    HttpStatus.NOT_FOUND, false, null);
        }
        // Refused by ABB at submit: code stays INIT, but nothing is waiting in ABB Mobile (same rule as the list).
        BnplOrderStatus status = BnplOrderStatus.from(payment.getCode());
        boolean refused = BnplPaymentStore.STATUS_FAILED.equals(payment.getStatus())
                && status != null && !status.isTerminal();
        BnplStatusResponse response = bnplIntegrationService.toStatusResponse(payment,
                refused ? BnplOrderStatus.FAILED : status);
        if (response.isTerminal()) {
            response.setBankAppUrl(null);
        }
        List<BnplHistoryItem> history = toHistory(
                eventRepository.findByPaymentIdOrderByCreatedAtAscIdAsc(payment.getId()));
        if (refused && !history.isEmpty()) {
            // The refusal is the reply to the submit call, so it has no event of its own.
            history.add(new BnplHistoryItem(BnplOrderStatus.FAILED.name(), history.getLast().occurredAt(), null));
        }
        response.setHistory(history);
        return response;
    }

    /**
     * Customer view of the admin history: a status appears once (repeated callbacks and admin refreshes
     * that found nothing new are dropped), reversals carry their amount, no source or admin data.
     */
    static List<BnplHistoryItem> toHistory(List<AbbBnplStatusEvent> events) {
        List<BnplHistoryItem> out = new ArrayList<>();
        String last = null;
        for (AbbBnplStatusEvent e : events) {
            String to = e.getToAbbStatus();
            switch (e.getActionType()) {
                case AbbBnplStatusEvent.PARTIAL_REVERSE -> {
                    out.add(new BnplHistoryItem(PARTIAL_REVERSE, e.getCreatedAt(), e.getAmount()));
                    // The partial that reaches the full amount also reverses the order.
                    if (BnplOrderStatus.REVERSED.name().equals(to) && !to.equals(last)) {
                        out.add(new BnplHistoryItem(to, e.getCreatedAt(), null));
                        last = to;
                    }
                }
                case AbbBnplStatusEvent.FULL_REVERSE -> {
                    if (!BnplOrderStatus.REVERSED.name().equals(last)) {
                        out.add(new BnplHistoryItem(BnplOrderStatus.REVERSED.name(), e.getCreatedAt(), e.getAmount()));
                        last = BnplOrderStatus.REVERSED.name();
                    }
                }
                default -> {
                    if (to != null && !to.equals(last)) {
                        out.add(new BnplHistoryItem(to, e.getCreatedAt(), null));
                        last = to;
                    }
                }
            }
        }
        return out;
    }

    private BnplApplicationItem toItem(Object[] r) {
        String provider = (String) r[0];
        String status = (String) r[3];
        Double amount = r[4] == null ? null : ((Number) r[4]).doubleValue();
        if (ABB.equals(provider)) {
            BnplPaymentStore.Meta meta = paymentStore.parseMeta((String) r[6]);
            BnplOrderStatus abbStatus = BnplOrderStatus.from(status);
            return new BnplApplicationItem(provider, (String) r[1], toInstant(r[2]), meta.packageName(),
                    meta.planMonths(), amount, (String) r[5], status, abbStatus != null && abbStatus.isTerminal(),
                    meta.partialReverseCount(), meta.reversedAmount().setScale(2, RoundingMode.HALF_UP));
        }
        return new BnplApplicationItem(provider, (String) r[1], toInstant(r[2]), (String) r[7],
                r[8] == null ? null : ((Number) r[8]).intValue(), amount, (String) r[5], status,
                bolOdeTerminal(status), null, null);
    }

    private static boolean bolOdeTerminal(String status) {
        try {
            return BolOdeApplicationStatus.valueOf(status).isTerminal();
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static Set<String> normalizeStatuses(Collection<String> statuses) {
        Set<String> out = new TreeSet<>();
        if (statuses == null) {
            return out;
        }
        for (String s : statuses) {
            if (s == null || s.isBlank()) {
                continue;
            }
            String v = s.trim().toUpperCase(Locale.ROOT);
            if (!KNOWN_STATUSES.contains(v)) {
                throw invalid("Naməlum status: " + v);
            }
            out.add(v);
        }
        return out;
    }

    private static Instant toInstant(Object value) {
        return switch (value) {
            case null -> null;
            case Instant i -> i;
            case OffsetDateTime o -> o.toInstant();
            case Timestamp t -> t.toInstant();
            case java.time.LocalDateTime l -> l.atZone(ZoneId.systemDefault()).toInstant();
            default -> throw new IllegalStateException("Unexpected timestamp type " + value.getClass());
        };
    }

    private static BnplPaymentException invalid(String message) {
        return new BnplPaymentException("BNPL_INVALID_FILTER", message, HttpStatus.BAD_REQUEST, false, null);
    }
}
