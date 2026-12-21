package az.fitnest.payment.service;

import az.fitnest.payment.client.SubscriptionPackageGrpcClient;
import az.fitnest.payment.client.UserGrpcClient;
import az.fitnest.payment.client.abb.bnpl.AbbBnplProperties;
import az.fitnest.payment.dto.abb.bnpl.AbbBnplAdminCounts;
import az.fitnest.payment.dto.abb.bnpl.AbbBnplAdminDetail;
import az.fitnest.payment.dto.abb.bnpl.AbbBnplAdminListItem;
import az.fitnest.payment.exception.BnplPaymentException;
import az.fitnest.payment.exception.ResourceNotFoundException;
import az.fitnest.payment.model.entity.AbbBnplStatusEvent;
import az.fitnest.payment.model.entity.Payment;
import az.fitnest.payment.model.enums.BnplOrderStatus;
import az.fitnest.payment.repository.AbbBnplAdminSpecifications;
import az.fitnest.payment.repository.AbbBnplStatusEventRepository;
import az.fitnest.payment.repository.PaymentRepository;
import az.fitnest.payment.service.bnpl.BnplPaymentStore;
import az.fitnest.payment.util.PaymentPackageRef;
import az.fitnest.payment.util.SearchFold;
import az.fitnest.user.grpc.UserResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/**
 * Admin back-office of ABB BNPL ("ABB Böl ödə") orders. Reads come from our own database only and are
 * not gated by ABB maintenance mode; only {@link #refresh} talks to ABB.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AbbBnplAdminService {

    static final String REFRESH_COOLDOWN_PREFIX = "bnpl:admin-refresh:";
    private static final Set<String> STATUS_EVENT_TYPES = Set.of(
            AbbBnplStatusEvent.CREATED, AbbBnplStatusEvent.STATUS_CHANGED, AbbBnplStatusEvent.MANUAL_REFRESH);

    private final PaymentRepository paymentRepository;
    private final AbbBnplStatusEventRepository eventRepository;
    private final BnplPaymentStore paymentStore;
    private final BnplIntegrationService integrationService;
    private final UserGrpcClient userGrpcClient;
    private final SubscriptionPackageGrpcClient subscriptionPackageGrpcClient;
    private final StringRedisTemplate redisTemplate;
    private final AbbBnplProperties properties;

    // ------------------------------------------------------------------- list

    public Page<AbbBnplAdminListItem> list(String query, List<String> statuses, String dateFrom, String dateTo,
                                           int page, int size) {
        String q = SearchFold.normalize(query);
        List<Long> ownerIds = new ArrayList<>();
        if (q != null) {
            ownerIds.addAll(userGrpcClient.searchUserIdsByName(q, 500));
            // A phone (any format: +994 50…, 050…, 50…) matches the customer's full mobile in identity.
            if (AbbBnplAdminSpecifications.looksLikePhone(q)) ownerIds.addAll(userGrpcClient.searchUserIdsByMobile(q));
        }
        var spec = AbbBnplAdminSpecifications.of(q, statuses, dateFrom, dateTo, ownerIds);
        PageRequest pageable = PageRequest.of(Math.max(0, page), Math.min(Math.max(1, size), 100),
                Sort.by(Sort.Direction.DESC, "createdDate").and(Sort.by(Sort.Direction.DESC, "id")));
        Page<Payment> result = paymentRepository.findAll(spec, pageable);

        Map<Long, UserResponse> users = lookupUsers(result.getContent().stream().map(Payment::getUserId).toList());
        Map<String, Integer> durations = new HashMap<>();
        boolean[] catalogDown = {false};
        return result.map(p -> {
            UserResponse user = users.get(p.getUserId());
            BnplPaymentStore.Meta meta = paymentStore.readMetaOf(p);
            return new AbbBnplAdminListItem(
                    p.getTransactionId(),
                    p.getOrderId(),
                    toInstant(p.getCreatedDate()),
                    p.getUserId(),
                    fullName(user),
                    displayPhone(user, meta.phone()),
                    meta.packageName(),
                    planDuration(p, durations, catalogDown),
                    money(p.getAmount()),
                    p.getCurrency(),
                    meta.term(),
                    p.getCode(),
                    p.getStatus(),
                    meta.partialReverseCount());
        });
    }

    public AbbBnplAdminCounts counts() {
        Map<String, Long> byStatus = new LinkedHashMap<>();
        for (BnplOrderStatus s : BnplOrderStatus.values()) {
            byStatus.put(s.name(), 0L);
        }
        long total = 0;
        for (Object[] row : paymentRepository.countByCode(BnplPaymentStore.PROVIDER)) {
            long n = ((Number) row[1]).longValue();
            total += n;
            BnplOrderStatus s = BnplOrderStatus.from((String) row[0]);
            if (s != null) {
                byStatus.merge(s.name(), n, Long::sum);
            }
        }
        return new AbbBnplAdminCounts(total, byStatus);
    }

    // ----------------------------------------------------------------- detail

    public AbbBnplAdminDetail detail(String referenceOrOrderId) {
        return toDetail(require(referenceOrOrderId));
    }

    /** Asks ABB about this order (30 s cooldown per order) and returns the fresh detail. */
    public AbbBnplAdminDetail refresh(String referenceOrOrderId, Long adminId) {
        Payment payment = require(referenceOrOrderId);
        if (payment.getOrderId() == null) {
            throw new BnplPaymentException("BNPL_INVALID_STATUS", "ABB sifariş ID-si yoxdur");
        }
        acquireCooldown(payment.getTransactionId());
        // The cooldown also stands after a failed ABB call, so a down ABB is not hammered.
        integrationService.adminRefresh(payment, adminId);
        return toDetail(require(payment.getTransactionId()));
    }

    private AbbBnplAdminDetail toDetail(Payment p) {
        List<AbbBnplStatusEvent> events = eventRepository.findByPaymentIdOrderByCreatedAtAscIdAsc(p.getId());
        List<Long> userIds = new ArrayList<>();
        userIds.add(p.getUserId());
        events.forEach(e -> userIds.add(e.getActorUserId()));
        Map<Long, UserResponse> users = lookupUsers(userIds);
        UserResponse customer = users.get(p.getUserId());

        BigDecimal total = money(p.getAmount());
        BnplPaymentStore.Meta meta = paymentStore.readMetaOf(p);
        BigDecimal reversed = meta.reversedAmount().setScale(2, RoundingMode.HALF_UP);
        BnplOrderStatus status = BnplOrderStatus.from(p.getCode());

        AbbBnplStatusEvent last = eventRepository
                .findFirstByPaymentIdAndActionTypeInOrderByCreatedAtDescIdDesc(p.getId(), STATUS_EVENT_TYPES)
                .orElse(null);
        Instant lastAt = last != null ? last.getCreatedAt() : toInstant(p.getLastModifiedDate());
        String lastSource = last == null || AbbBnplStatusEvent.SYSTEM.equals(last.getSource()) ? null : last.getSource();

        PaymentPackageRef.Ref ref = PaymentPackageRef.parse(p.getDescription());
        Integer planMonths = null;
        if (ref.isComplete()) {
            try {
                planMonths = subscriptionPackageGrpcClient.getOptionDurationMonths(ref.packageId(), ref.optionId());
            } catch (Exception e) {
                log.debug("[BNPL][Admin] plan duration unavailable for {}: {}", p.getTransactionId(), e.getMessage());
            }
        }

        List<AbbBnplAdminDetail.HistoryItem> history = events.stream().map(e -> new AbbBnplAdminDetail.HistoryItem(
                e.getId(), e.getActionType(), e.getSource(), e.getActorUserId(),
                e.getActorUserId() == null ? null : fullName(users.get(e.getActorUserId())),
                e.getFromAbbStatus(), e.getToAbbStatus(), e.getFromPaymentStatus(), e.getToPaymentStatus(),
                e.getAmount(), e.getMessage(), e.getCreatedAt())).toList();

        String mobile = customer != null && !isBlank(customer.getMobile()) ? customer.getMobile() : null;
        return new AbbBnplAdminDetail(
                p.getTransactionId(),
                p.getOrderId(),
                toInstant(p.getCreatedDate()),
                meta.packageName(),
                planMonths,
                meta.term(),
                total,
                p.getCurrency(),
                p.getCoinsUsed(),
                "ABB_BNPL",
                null, // shortcut: nothing stores the bank settlement date yet (SCRUM-240), add the field once it does
                p.getUserId(),
                fullName(customer),
                mobile != null ? mobile : meta.phone(),
                meta.partialReverseCount(),
                reversed,
                // Only a completed (paid) order can still be refunded.
                status == BnplOrderStatus.COMPLETED ? total.subtract(reversed).max(BigDecimal.ZERO) : BigDecimal.ZERO,
                p.getCode(),
                p.getStatus(),
                status != null ? status.toUserMessageAz() : p.getMessage(),
                lastAt,
                lastSource,
                refreshAvailableInSeconds(p.getTransactionId()),
                history);
    }

    // ---------------------------------------------------------------- cooldown

    private void acquireCooldown(String reference) {
        int seconds = properties.getAdminRefreshCooldownSeconds();
        if (seconds <= 0) {
            return;
        }
        String key = REFRESH_COOLDOWN_PREFIX + reference;
        try {
            if (Boolean.FALSE.equals(redisTemplate.opsForValue().setIfAbsent(key, "1", Duration.ofSeconds(seconds)))) {
                Long ttl = redisTemplate.getExpire(key, TimeUnit.SECONDS);
                throw BnplPaymentException.refreshCooldown(ttl != null && ttl > 0 ? ttl.intValue() : seconds);
            }
        } catch (BnplPaymentException e) {
            throw e;
        } catch (Exception e) {
            log.warn("[BNPL][Admin] Refresh cooldown unavailable ({}), allowing refresh", e.getMessage());
        }
    }

    private int refreshAvailableInSeconds(String reference) {
        try {
            Long ttl = redisTemplate.getExpire(REFRESH_COOLDOWN_PREFIX + reference, TimeUnit.SECONDS);
            return ttl != null && ttl > 0 ? ttl.intValue() : 0;
        } catch (Exception e) {
            return 0;
        }
    }

    // ----------------------------------------------------------------- helpers

    /** Reference or ABB order id; anything that is not an ABB BNPL payment is "not found". */
    private Payment require(String referenceOrOrderId) {
        if (isBlank(referenceOrOrderId)) {
            throw new ResourceNotFoundException("BNPL sifarişi tapılmadı");
        }
        return paymentRepository.findByTransactionId(referenceOrOrderId)
                .or(() -> paymentRepository.findByOrderId(referenceOrOrderId))
                .filter(p -> BnplPaymentStore.PROVIDER.equals(p.getProvider()))
                .orElseThrow(() -> new ResourceNotFoundException("BNPL sifarişi tapılmadı"));
    }

    /** One batched user-backend call; empty on failure so the page still renders. */
    private Map<Long, UserResponse> lookupUsers(Collection<Long> ids) {
        List<Long> unique = ids.stream().filter(Objects::nonNull).distinct().toList();
        if (unique.isEmpty()) {
            return Map.of();
        }
        try {
            return userGrpcClient.getUsersByIds(unique).stream()
                    .collect(Collectors.toMap(UserResponse::getUserId, u -> u, (a, b) -> a));
        } catch (Exception e) {
            log.warn("[BNPL][Admin] User lookup failed for {} ids: {}", unique.size(), e.getMessage());
            return Map.of();
        }
    }

    /** Distinct options per page only (gRPC answers are cached 5 min); gives up for the page on the first failure. */
    private Integer planDuration(Payment p, Map<String, Integer> cache, boolean[] catalogDown) {
        PaymentPackageRef.Ref ref = PaymentPackageRef.parse(p.getDescription());
        if (!ref.isComplete() || catalogDown[0]) {
            return null;
        }
        String key = ref.packageId() + ":" + ref.optionId();
        if (cache.containsKey(key)) {
            return cache.get(key);
        }
        try {
            Integer months = subscriptionPackageGrpcClient.getOptionDurationMonths(ref.packageId(), ref.optionId());
            cache.put(key, months);
            return months;
        } catch (Exception e) {
            catalogDown[0] = true;
            return null;
        }
    }

    /** The account mobile masked like the stored one, else the masked number kept with the order. */
    private static String displayPhone(UserResponse user, String storedPhone) {
        String mobile = user != null ? user.getMobile() : null;
        String digits = mobile == null ? "" : mobile.replaceAll("\\D", "");
        if (digits.length() == 12 && digits.startsWith("994")) {
            return "+994 " + digits.substring(3, 5) + " *** ** " + digits.substring(10);
        }
        return storedPhone;
    }

    private static String fullName(UserResponse u) {
        if (u == null) {
            return null;
        }
        String full = (u.getFirstName() + " " + u.getLastName()).trim();
        return full.isEmpty() ? null : full;
    }

    private static BigDecimal money(Double value) {
        return BigDecimal.valueOf(value != null ? value : 0d).setScale(2, RoundingMode.HALF_UP);
    }

    private static Instant toInstant(LocalDateTime value) {
        return value == null ? null : value.atZone(ZoneId.systemDefault()).toInstant();
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}
