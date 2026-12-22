package az.fitnest.payment.service.kapital.bolode;

import az.fitnest.payment.client.SubscriptionPackageGrpcClient;
import az.fitnest.payment.client.UserSubscriptionGrpcClient;
import az.fitnest.payment.service.coin.CoinNotificationPublisher;
import az.fitnest.payment.dto.kapital.bolode.*;
import az.fitnest.payment.exception.BadRequestException;
import az.fitnest.payment.exception.BolOdeActiveApplicationException;
import az.fitnest.payment.exception.ConflictException;
import az.fitnest.payment.exception.ForbiddenException;
import az.fitnest.payment.exception.ResourceNotFoundException;
import az.fitnest.payment.model.entity.BolOdeApplication;
import az.fitnest.payment.model.entity.BolOdeApplicationEvent;
import az.fitnest.payment.model.entity.Payment;
import az.fitnest.payment.model.enums.BolOdeApplicationStatus;
import az.fitnest.payment.model.enums.BolOdeCancelReason;
import az.fitnest.payment.repository.BolOdeApplicationEventRepository;
import az.fitnest.payment.repository.BolOdeApplicationRepository;
import az.fitnest.payment.repository.PaymentRepository;
import az.fitnest.payment.security.pii.FinCodeConverter;
import az.fitnest.payment.security.pii.PiiCipher;
import az.fitnest.payment.service.checkout.SubscriptionCheckoutService;
import jakarta.persistence.criteria.Predicate;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.Period;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Manual Kapital "Böl ödə" application workflow (provider KAPITAL_BOL_ODE).
 *
 * <p>Why separate: the bank has no API yet, so FitNest admins relay applications by hand.
 * This must not touch ABB BNPL or Kapital HPP/Taksit flows. PII (FIN/DOB) is never logged;
 * log lines carry only displayId / ids.</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class BolOdeApplicationService {

    public static final String PROVIDER = "KAPITAL_BOL_ODE";
    public static final String DISPLAY_PREFIX = "BÖ-";
    /** Customer-facing promise: bank/admin answers within 15 minutes. */
    public static final Duration WAIT_SLA = Duration.ofMinutes(15);

    private static final Pattern FIN_PATTERN = Pattern.compile("^[A-Z0-9]{7}$");
    private static final int MIN_AGE_YEARS = 18;
    private static final int MAX_CANCEL_REASON = 100;
    private static final java.util.Set<BolOdeApplicationStatus> REOPENABLE = java.util.EnumSet.of(
            BolOdeApplicationStatus.PENDING, BolOdeApplicationStatus.IN_REVIEW,
            BolOdeApplicationStatus.APPROVED, BolOdeApplicationStatus.CANCELLED);

    private final BolOdeApplicationRepository applicationRepository;
    private final BolOdeApplicationEventRepository eventRepository;
    private final PaymentRepository paymentRepository;
    private final SubscriptionCheckoutService checkoutService;
    private final SubscriptionPackageGrpcClient packageClient;
    private final UserSubscriptionGrpcClient subscriptionClient;
    private final CoinNotificationPublisher notifier;
    private final az.fitnest.payment.client.UserGrpcClient userClient;
    private final PiiCipher piiCipher;
    private final az.fitnest.payment.service.UserDisplayNameResolver nameResolver;

    // ------------------------------------------------------------------ user

    @Transactional
    public BolOdeInitResponse init(Long userId, BolOdeInitRequest request) {
        requireUser(userId);
        requireActiveAbsent(userId);

        String fin = normalizeFin(request.getFinCode());
        validateBirthDate(request.getBirthDate());
        String contactPhone = normalizePhone(request.getContactPhone(), "contactPhone", true);
        String extra1 = normalizePhone(request.getExtraPhone1(), "extraPhone1", false);
        String extra2 = normalizePhone(request.getExtraPhone2(), "extraPhone2", false);
        if (!Boolean.TRUE.equals(request.getBirbankConsentAccepted())
                || !Boolean.TRUE.equals(request.getMygovConsentAccepted())) {
            throw new BadRequestException("Birbank və mygov razılıqları məcburidir");
        }

        // Price always comes from the server quote; coins are not applied to manual applications.
        SubscriptionCheckoutService.CheckoutQuote quote = checkoutService.quote(
                userId, request.getPackageId(), request.getOptionId(), false);
        if (request.getDurationMonths() != null && request.getDurationMonths() != quote.durationMonths()) {
            throw new BadRequestException("durationMonths seçilmiş paketə uyğun deyil");
        }

        long seq = applicationRepository.nextDisplaySeq();
        String displayId = DISPLAY_PREFIX + seq;
        String reference = "BOLODE-" + seq;
        BigDecimal amount = BigDecimal.valueOf(quote.chargeAmountAzn()).setScale(2, RoundingMode.HALF_UP);

        // Payment row keeps the application visible in the common payments table; it stays
        // PENDING until the bank decision (no activation/outbox here: that is a later phase).
        Payment payment = new Payment();
        payment.setUserId(userId);
        payment.setProvider(PROVIDER);
        payment.setType(PROVIDER);
        payment.setTransactionId(reference);
        payment.setOrderId(reference);
        payment.setAmount(amount.doubleValue());
        payment.setCurrency(quote.currency());
        payment.setStatus("PENDING");
        payment.setDescription(quote.packageRefDescription());
        payment.setCallbackProcessed(false);
        payment.setAutoPaymentEnabled(false);
        payment.setInstallmentMonths(quote.durationMonths());
        Payment savedPayment = paymentRepository.save(payment);

        BolOdeApplication app = new BolOdeApplication();
        app.setDisplayId(displayId);
        app.setPaymentId(savedPayment.getId());
        app.setPaymentReference(reference);
        app.setUserId(userId);
        app.setFinCode(fin);
        app.setFinHash(finSearchHash(piiCipher, fin));
        app.setBirthDate(request.getBirthDate());
        app.setContactPhone(contactPhone);
        app.setExtraPhone1(extra1);
        app.setExtraPhone2(extra2);
        app.setBirbankConsentAccepted(true);
        app.setMygovConsentAccepted(true);
        app.setPackageName(resolvePackageName(quote.packageId(), request.getPackageName()));
        app.setDurationMonths(quote.durationMonths());
        app.setFinalAmount(amount);
        app.setOptionId(quote.optionId());
        app.setPackageId(quote.packageId());
        app.setStatus(BolOdeApplicationStatus.NEW);

        BolOdeApplication saved;
        try {
            saved = applicationRepository.saveAndFlush(app);
        } catch (DataIntegrityViolationException e) {
            // Lost the race against a concurrent init: the partial unique index fired.
            BolOdeApplication existing = applicationRepository
                    .findFirstByUserIdAndStatusInOrderByCreatedAtDesc(userId, BolOdeApplicationStatus.ACTIVE)
                    .orElseThrow(() -> e);
            throw new BolOdeActiveApplicationException(existing.getId(), existing.getDisplayId());
        }
        recordEvent(saved.getId(), BolOdeApplicationEvent.ACTOR_SYSTEM, null,
                null, BolOdeApplicationStatus.NEW, "Müraciət yaradıldı", null, "CREATED", null);

        notifyAdmins("Yeni Böl ödə müraciəti", displayId + " · "
                + (saved.getPackageName() == null ? "" : saved.getPackageName() + ", ")
                + saved.getDurationMonths() + " ay", saved.getId());
        log.info("[BOL_ODE] created displayId={} appId={} userId={}", displayId, saved.getId(), userId);
        return BolOdeInitResponse.builder()
                .id(saved.getId())
                .displayId(displayId)
                .status(saved.getStatus().name())
                .paymentReference(reference)
                .finalAmount(amount)
                .durationMonths(saved.getDurationMonths())
                .createdAt(saved.getCreatedAt())
                .waitRemainingSeconds(waitRemainingSeconds(saved))
                .build();
    }

    /**
     * Checkout pre-check. Blocking: any NEW/PENDING/IN_REVIEW; APPROVED only while the user's
     * subscription is still ACTIVE/FROZEN with limit left in order-backend. DECLINED never blocks.
     */
    @Transactional(readOnly = true)
    public BolOdeStatusCheckResponse statusCheck(Long userId) {
        requireUser(userId);
        List<BolOdeApplication> apps = applicationRepository.findByUserIdOrderByCreatedAtDesc(userId);

        for (BolOdeApplication a : apps) {
            if (BolOdeApplicationStatus.AWAITING_DECISION.contains(a.getStatus())) {
                return BolOdeStatusCheckResponse.builder().hasBlockingApplication(true)
                        .applicationId(String.valueOf(a.getId()))
                        .status(a.getStatus() == BolOdeApplicationStatus.IN_REVIEW ? "UNDER_REVIEW" : a.getStatus().name())
                        .createdAt(a.getCreatedAt()).build();
            }
        }
        Optional<BolOdeApplication> approved = apps.stream()
                .filter(a -> a.getStatus() == BolOdeApplicationStatus.APPROVED).findFirst();
        if (approved.isPresent()) {
            var sub = subscriptionClient.getActiveSubscription(userId);
            if (UserSubscriptionGrpcClient.blocksNewPurchase(sub)) {
                return BolOdeStatusCheckResponse.builder().hasBlockingApplication(true)
                        .applicationId(String.valueOf(approved.get().getId())).status("APPROVED")
                        .createdAt(approved.get().getCreatedAt())
                        .subscriptionActiveUntil(sub.getExpiresAt().isBlank() ? null : sub.getExpiresAt()).build();
            }
        }
        return BolOdeStatusCheckResponse.builder().hasBlockingApplication(false).build();
    }

    /** Latest application of the user (any status) so a decline reason stays visible after DECLINED. */
    @Transactional(readOnly = true)
    public Optional<BolOdeApplicationResponse> findMine(Long userId) {
        requireUser(userId);
        return applicationRepository.findFirstByUserIdOrderByCreatedAtDesc(userId).map(this::toUserResponse);
    }

    /** All applications for "BNPL müraciətlərim" (newest first). */
    @Transactional(readOnly = true)
    public java.util.List<BolOdeApplicationResponse> listMine(Long userId) {
        requireUser(userId);
        return applicationRepository.findByUserIdOrderByCreatedAtDesc(userId).stream()
                .map(this::toUserResponse)
                .toList();
    }

    @Transactional(readOnly = true)
    public BolOdeApplicationResponse getMine(Long userId, Long id) {
        return toUserResponse(loadOwned(userId, id));
    }

    /** Polling lookup by numeric id, displayId ("BÖ-1001") or payment reference. */
    @Transactional(readOnly = true)
    public BolOdeApplicationSummary getStatus(Long userId, String idOrRef) {
        requireUser(userId);
        BolOdeApplication app = resolve(idOrRef)
                .filter(a -> userId.equals(a.getUserId()))
                .orElseThrow(() -> new ResourceNotFoundException("Böl ödə müraciəti tapılmadı"));
        return BolOdeApplicationSummary.builder()
                .id(app.getId())
                .displayId(app.getDisplayId())
                .status(app.getStatus().name())
                .declineReason(customerVisibleReason(app))
                .waitRemainingSeconds(waitRemainingSeconds(app))
                .build();
    }

    @Transactional
    public BolOdeApplicationResponse cancel(Long userId, Long id, BolOdeCancelReason reasonCode, String rawReason) {
        requireUser(userId);
        String reason = resolveCancelReason(reasonCode, rawReason);
        BolOdeApplication app = applicationRepository.findByIdForUpdate(id)
                .orElseThrow(() -> new ResourceNotFoundException("Böl ödə müraciəti tapılmadı"));
        if (!userId.equals(app.getUserId())) {
            throw new ForbiddenException("Bu müraciət sizə aid deyil");
        }
        if (!BolOdeApplicationStatus.CANCELLABLE.contains(app.getStatus())) {
            throw new ConflictException("Müraciət statusu " + app.getStatus() + " olduğu üçün ləğv edilə bilməz");
        }
        // Reopened for editing, but the bank already approved it: still not cancellable.
        if (reopenedFromApproved(id)) {
            throw new ConflictException("Təsdiqlənmiş müraciət ləğv edilə bilməz");
        }
        BolOdeApplicationStatus from = app.getStatus();
        app.setStatus(BolOdeApplicationStatus.CANCELLED);
        // Same field as an admin cancel, so both sides read the reason from one place.
        app.setDeclineReason(reason);
        app.setDeclineReasonVisibleToCustomer(Boolean.TRUE);
        BolOdeApplication saved = applicationRepository.save(app);
        syncPayment(saved);
        recordEvent(saved.getId(), BolOdeApplicationEvent.ACTOR_USER, userId,
                from, BolOdeApplicationStatus.CANCELLED, "Müştəri tərəfindən ləğv edildi", null, "CUSTOMER_CANCEL", reason,
                reasonCode == null ? null : reasonCode.name());
        notifyAdmins("Müştəri Böl ödə müraciətini ləğv etdi", saved.getDisplayId() + " · Səbəb: " + reason, saved.getId());
        log.info("[BOL_ODE] cancelled displayId={} userId={}", saved.getDisplayId(), userId);
        return toUserResponse(saved);
    }

    // ----------------------------------------------------------------- admin

    /** A LIKE pattern for "contains", lower case; the admin's %, _ and \\ are matched as typed (escape \\). */
    public static String containsPattern(String query) {
        return "%" + query.trim().toLowerCase(java.util.Locale.ROOT)
                .replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
    }

    @Transactional(readOnly = true)
    public BolOdeAdminCounts adminCounts() {
        java.util.Map<BolOdeApplicationStatus, Long> byStatus = new java.util.EnumMap<>(BolOdeApplicationStatus.class);
        for (BolOdeApplicationStatus status : BolOdeApplicationStatus.values()) {
            byStatus.put(status, 0L);
        }
        for (Object[] row : applicationRepository.countPerStatus()) {
            if (row[0] instanceof BolOdeApplicationStatus status) {
                byStatus.put(status, ((Number) row[1]).longValue());
            }
        }
        return new BolOdeAdminCounts(byStatus.values().stream().mapToLong(Long::longValue).sum(), byStatus);
    }

    // No transaction: the page query runs in its own, so no DB connection is held during the name lookup.
    public Page<BolOdeAdminListItem> adminList(BolOdeApplicationStatus status,
                                               String query,
                                               Long userId,
                                               Long assignedAdminUserId,
                                               int page,
                                               int size) {
        Specification<BolOdeApplication> spec = (root, cq, cb) -> {
            List<Predicate> p = new ArrayList<>();
            if (status != null) {
                p.add(cb.equal(root.get("status"), status));
            }
            if (userId != null) {
                p.add(cb.equal(root.get("userId"), userId));
            }
            if (assignedAdminUserId != null) {
                p.add(cb.equal(root.get("assignedAdminUserId"), assignedAdminUserId));
            }
            if (query != null && !query.isBlank()) {
                String like = containsPattern(query);
                // FIN is matched exactly (never partially) so search cannot be used to enumerate PII.
                p.add(cb.or(
                        cb.like(cb.lower(root.get("displayId")), like, '\\'),
                        cb.like(cb.lower(root.get("paymentReference")), like, '\\'),
                        cb.like(cb.lower(root.get("contactPhone")), like, '\\'),
                        cb.equal(root.get("finHash"), finSearchHash(piiCipher, query.trim().toUpperCase(java.util.Locale.ROOT)))));
            }
            return cb.and(p.toArray(new Predicate[0]));
        };
        PageRequest pageable = PageRequest.of(Math.max(0, page), Math.min(Math.max(1, size), 100),
                Sort.by(Sort.Direction.DESC, "createdAt"));
        Page<BolOdeApplication> result = applicationRepository.findAll(spec, pageable);
        // One batched user-backend call per page; a failure only leaves the names out.
        Map<Long, String> names = nameResolver.buildNameCache(result.getContent().stream().map(BolOdeApplication::getUserId).toList());
        return result.map(app -> toAdminListItem(app, names.get(app.getUserId())));
    }

    @Transactional(readOnly = true)
    public BolOdeAdminDetail adminDetail(Long id) {
        return toAdminDetail(loadById(id));
    }

    @Transactional
    public BolOdeAdminDetail adminUpdate(Long id, Long adminUserId, BolOdeAdminUpdateRequest req) {
        BolOdeApplication app = applicationRepository.findByIdForUpdate(id)
                .orElseThrow(() -> new ResourceNotFoundException("Böl ödə müraciəti tapılmadı"));

        BolOdeApplicationStatus from = app.getStatus();
        BolOdeApplicationStatus target = req.getStatus() != null ? req.getStatus() : from;
        boolean statusChanged = target != from;

        // Terminal states are final: a cancelled/declined application must be re-submitted by the user.
        if (statusChanged && from.isTerminal()) {
            throw new ConflictException("Status " + from + " olan müraciət dəyişdirilə bilməz");
        }

        // PO: an approved application is never cancelled or declined (there is no bank refund flow),
        // so a reopened one can only go back to APPROVED.
        boolean reopenedApproved = statusChanged && from == BolOdeApplicationStatus.IN_REVIEW
                && reopenedFromApproved(app.getId());
        if (reopenedApproved && target != BolOdeApplicationStatus.APPROVED) {
            throw new ConflictException("Təsdiqlənmiş müraciət ləğv və ya rədd edilə bilməz");
        }

        String reason = req.getDeclineReason() != null ? req.getDeclineReason() : app.getDeclineReason();
        if ((target == BolOdeApplicationStatus.DECLINED || (statusChanged && target == BolOdeApplicationStatus.CANCELLED))
                && (reason == null || reason.isBlank())) {
            throw new BadRequestException(target + " statusu üçün declineReason (səbəb) məcburidir");
        }

        List<String> changes = new ArrayList<>();
        if (statusChanged) {
            app.setStatus(target);
            if (target == BolOdeApplicationStatus.DECLINED) {
                app.setDecisionAt(Instant.now());
            }
            changes.add("status");
        }
        if (req.getDeclineReason() != null && !req.getDeclineReason().equals(app.getDeclineReason())) {
            app.setDeclineReason(req.getDeclineReason().isBlank() ? null : req.getDeclineReason().trim());
            changes.add("səbəb");
        }
        if (req.getDeclineReasonVisibleToCustomer() != null
                && !req.getDeclineReasonVisibleToCustomer().equals(app.getDeclineReasonVisibleToCustomer())) {
            app.setDeclineReasonVisibleToCustomer(req.getDeclineReasonVisibleToCustomer());
            changes.add("səbəbin müştəriyə görünməsi");
        }
        if (req.getInternalNote() != null && !req.getInternalNote().equals(app.getInternalNote())) {
            app.setInternalNote(req.getInternalNote());
            changes.add("daxili qeyd");
        }

        if (changes.isEmpty()) {
            return toAdminDetail(app);
        }
        // PO: the responsible admin is whoever last acted on the application, never picked by hand.
        app.setAssignedAdminUserId(adminUserId);
        BolOdeApplication saved = applicationRepository.save(app);
        if (statusChanged) {
            syncPayment(saved);
        }
        // The note text itself is not copied into the audit message (only that it changed).
        recordEvent(saved.getId(), BolOdeApplicationEvent.ACTOR_ADMIN, adminUserId, from, saved.getStatus(),
                statusChanged ? "Müraciət yadda saxlanıldı"
                        : "Admin yeniləməsi: " + String.join(", ", changes),
                (target == BolOdeApplicationStatus.DECLINED || target == BolOdeApplicationStatus.CANCELLED)
                        ? saved.getDeclineReason() : null,
                !statusChanged ? "ADMIN_UPDATE"
                        : target == BolOdeApplicationStatus.CANCELLED ? "ADMIN_CANCEL" : "STATUS_CHANGED", null);
        // Idempotent by construction: unchanged saves return early above, so no repeat push.
        // Returning a reopened application to APPROVED must not announce the approval twice.
        String pushKind = !statusChanged || reopenedApproved ? null : switch (target) {
            case APPROVED -> "approve";
            case DECLINED -> "decline";
            case CANCELLED -> "cancel";
            default -> null;
        };
        if (pushKind != null) {
            notifyQuietly(saved.getUserId(), pushKind, saved.getDisplayId());
        }
        log.info("[BOL_ODE] admin update displayId={} adminId={} changes={}",
                saved.getDisplayId(), adminUserId, changes);
        return toAdminDetail(saved);
    }

    /** Reopened applications sit in IN_REVIEW as the interim status; the operator then sets the final one. */
    @Transactional
    public BolOdeAdminDetail adminReopen(Long id, Long adminUserId, String reason) {
        BolOdeApplication app = applicationRepository.findByIdForUpdate(id)
                .orElseThrow(() -> new ResourceNotFoundException("Böl ödə müraciəti tapılmadı"));
        BolOdeApplicationStatus from = app.getStatus();
        if (!REOPENABLE.contains(from)) {
            throw new ConflictException("Status " + from + " olan müraciət yenidən açıla bilməz");
        }
        // PO: pending / in-review applications reopen without a reason; closed ones need it.
        String note = reason == null || reason.isBlank() ? null : reason.trim();
        if (note == null && from != BolOdeApplicationStatus.PENDING && from != BolOdeApplicationStatus.IN_REVIEW) {
            throw new BadRequestException("Yenidən açmaq üçün səbəb məcburidir");
        }
        // Checked here as well: the partial unique index exists only where the SQL was applied by hand (no Flyway).
        if (applicationRepository.findFirstByUserIdAndStatusInOrderByCreatedAtDesc(app.getUserId(), BolOdeApplicationStatus.ACTIVE)
                .filter(other -> !other.getId().equals(app.getId())).isPresent()) {
            throw new ConflictException("İstifadəçinin başqa aktiv müraciəti var, bu müraciət açıla bilməz");
        }
        app.setStatus(BolOdeApplicationStatus.IN_REVIEW);
        // The old cancel reason stays in the history only, so it cannot be sent again as a decline reason.
        app.setDeclineReason(null);
        app.setAssignedAdminUserId(adminUserId);
        BolOdeApplication saved;
        try {
            saved = applicationRepository.saveAndFlush(app);
        } catch (DataIntegrityViolationException e) {
            // The customer already has another active application (partial unique index).
            throw new ConflictException("İstifadəçinin başqa aktiv müraciəti var, bu müraciət açıla bilməz");
        }
        if (from == BolOdeApplicationStatus.CANCELLED && saved.getPaymentId() != null) {
            paymentRepository.findById(saved.getPaymentId()).ifPresent(p -> {
                p.setStatus("PENDING");
                p.setCallbackProcessed(false);
                paymentRepository.save(p);
            });
        }
        recordEvent(saved.getId(), BolOdeApplicationEvent.ACTOR_ADMIN, adminUserId, from, from,
                "Müraciət yenidən açıldı" + (note == null ? "" : ". Səbəb: \"" + note + "\""), null, "REOPENED", note);
        if (from != saved.getStatus()) {
            recordEvent(saved.getId(), BolOdeApplicationEvent.ACTOR_ADMIN, adminUserId, from, saved.getStatus(),
                    "Status avtomatik “Baxışda” oldu", null, "AUTO_REVIEW_ON_REOPEN", null);
        }
        log.info("[BOL_ODE] reopened displayId={} adminId={} from={}", saved.getDisplayId(), adminUserId, from);
        return toAdminDetail(saved);
    }

    @Transactional
    public BolOdeAdminDetail adminAssignSubscription(Long id, Long adminUserId, Long packageIdOverride, Long optionIdOverride) {
        BolOdeApplication app = applicationRepository.findByIdForUpdate(id)
                .orElseThrow(() -> new ResourceNotFoundException("Böl ödə müraciəti tapılmadı"));
        if (app.getStatus() != BolOdeApplicationStatus.APPROVED) {
            throw new ConflictException("Abunəlik yalnız APPROVED statuslu müraciət üçün təyin edilə bilər");
        }
        // PO: the operator may override package/duration in the modal; the payment method stays fixed.
        boolean override = packageIdOverride != null || optionIdOverride != null;
        Long packageId = packageIdOverride != null ? packageIdOverride : app.getPackageId();
        Long optionId = optionIdOverride != null ? optionIdOverride : app.getOptionId();
        if (packageId == null || optionId == null) {
            throw new BadRequestException("Müraciətdə paket/müddət məlumatı yoxdur");
        }
        if (override && !packageClient.checkOptionInPackageExists(packageId, optionId)) {
            throw new BadRequestException("Seçilmiş müddət bu paketə aid deyil");
        }
        String packageName = override ? resolvePackageName(packageId, app.getPackageName()) : app.getPackageName();
        Integer months = override ? Integer.valueOf(packageClient.getOptionDurationMonths(packageId, optionId))
                : app.getDurationMonths();
        if (hasAssignedSubscription(id)) {
            throw new ConflictException("Bu müraciət üçün abunəlik artıq təyin edilib");
        }
        // shortcut: gRPC call is not rolled back with the DB tx; a failed event insert after
        // a successful assign would allow a retry to double-assign. Upgrade to an outbox if it bites.
        subscriptionClient.assignBolOdeSubscription(app.getUserId(), packageId, optionId, app.getPaymentReference());
        app.setAssignedAdminUserId(adminUserId);
        recordEvent(id, BolOdeApplicationEvent.ACTOR_ADMIN, adminUserId, app.getStatus(), app.getStatus(),
                "Abunəlik təyin edildi · " + packageName + " · " + months + " ay · Birbank — Böl ödə",
                null, "SUBSCRIPTION_ASSIGNED", null);
        notifyQuietly(app.getUserId(), "assign", packageName);
        log.info("[BOL_ODE] subscription assigned displayId={} adminId={}", app.getDisplayId(), adminUserId);
        return toAdminDetail(app);
    }

    /** The admin panel's bell; a failure must never stop the customer. */
    private void notifyAdmins(String title, String body, Long applicationId) {
        try {
            notifier.sendAdminPush(title, body,
                    java.util.Map.of("targetType", "BOL_ODE", "targetId", String.valueOf(applicationId)));
        } catch (RuntimeException e) {
            log.warn("[BOL_ODE] admin notification failed appId={}: {}", applicationId, e.getMessage());
        }
    }

    /** Localized (az/en/ru) push; a failure must never roll back the admin action. */
    private void notifyQuietly(Long userId, String kind, String arg) {
        try {
            String lang = "az";
            try {
                lang = userClient.getUserLanguage(userId);
            } catch (RuntimeException ignored) {
                // default az
            }
            String[] m = pushText(kind, lang, arg);
            notifier.sendPush(userId, m[0], m[1]);
        } catch (RuntimeException e) {
            log.warn("[BOL_ODE] push failed userId={}: {}", userId, e.getMessage());
        }
    }

    public static String[] pushText(String kind, String lang, String arg) {
        boolean cancel = "cancel".equals(kind);
        String language = lang == null ? "az" : lang;
        // The decline reason is left out on purpose: the operator may hide it from the customer.
        if ("approve".equals(kind)) {
            return switch (language) {
                case "en" -> new String[]{"Your application was approved",
                        "Your Böl ödə application " + arg + " was approved."};
                case "ru" -> new String[]{"Ваша заявка одобрена", "Ваша заявка Böl ödə " + arg + " одобрена."};
                default -> new String[]{"Müraciətin təsdiqləndi", arg + " nömrəli Böl ödə müraciətin təsdiqləndi."};
            };
        }
        if ("decline".equals(kind)) {
            return switch (language) {
                case "en" -> new String[]{"Your application was declined",
                        "Your Böl ödə application " + arg + " was declined. See the app for details."};
                case "ru" -> new String[]{"Ваша заявка отклонена",
                        "Ваша заявка Böl ödə " + arg + " отклонена. Подробности в приложении."};
                default -> new String[]{"Müraciətin təsdiqlənmədi",
                        arg + " nömrəli Böl ödə müraciətin təsdiqlənmədi. Ətraflı məlumat tətbiqdədir."};
            };
        }
        return switch (language) {
            case "en" -> cancel
                    ? new String[]{"Your application was cancelled", "Contact us for more details."}
                    : new String[]{"Your subscription is active", "Your " + arg
                        + " subscription is now active. You can now use all of FitNest's features."};
            case "ru" -> cancel
                    ? new String[]{"Ваша заявка отменена", "Ваша заявка Böl ödə " + arg
                        + " была отменена. Вы можете связаться с колл-центром банка."}
                    : new String[]{"Ваша подписка активирована", "Ваша подписка " + arg
                        + " активирована. Теперь вам доступны все возможности FitNest."};
            default -> cancel
                    ? new String[]{"Müraciətin ləğv edildi", arg + " nömrəli Böl ödə müraciətin FitNest tərəfindən ləğv edildi. "
                        + "Ətraflı məlumat üçün bizimlə əlaqə saxlaya bilərsən."}
                    : new String[]{"Abunəliyin aktivləşdi", arg
                        + " abunəliyin aktivləşdi. İndi FitNest-in bütün imkanlarından istifadə edə bilərsən."};
        };
    }

    /** The latest assign/remove event wins: a removed subscription can be assigned again. */
    private boolean hasAssignedSubscription(Long appId) {
        return eventRepository.findByApplicationIdOrderByCreatedAtAscIdAsc(appId).stream()
                .map(BolOdeApplicationEvent::getActionType)
                .filter(t -> "SUBSCRIPTION_ASSIGNED".equals(t) || "SUBSCRIPTION_REMOVED".equals(t))
                .reduce((x, y) -> y)
                .map("SUBSCRIPTION_ASSIGNED"::equals)
                .orElse(false);
    }

    /** True when the most recent REOPEN/STATUS_CHANGE event is a reopen of an APPROVED application. */
    private boolean reopenedFromApproved(Long appId) {
        List<BolOdeApplicationEvent> events = eventRepository.findByApplicationIdOrderByCreatedAtAscIdAsc(appId);
        for (int i = events.size() - 1; i >= 0; i--) {
            String t = events.get(i).getActionType();
            // A repeated reopen starts from IN_REVIEW, so keep looking back for the APPROVED one.
            if ("REOPENED".equals(t) && events.get(i).getFromStatus() == BolOdeApplicationStatus.APPROVED) {
                return true;
            }
            if ("STATUS_CHANGED".equals(t) || "ADMIN_CANCEL".equals(t)) {
                return false;
            }
        }
        return false;
    }

    @Transactional(readOnly = true)
    public List<BolOdeHistoryItem> adminHistory(Long id) {
        loadById(id);
        return eventRepository.findByApplicationIdOrderByCreatedAtAscIdAsc(id).stream()
                .map(e -> BolOdeHistoryItem.builder()
                        .id(e.getId())
                        .actorType(e.getActorType())
                        .actorUserId(e.getActorUserId())
                        .fromStatus(e.getFromStatus() != null ? e.getFromStatus().name() : null)
                        .toStatus(e.getToStatus() != null ? e.getToStatus().name() : null)
                        .message(e.getMessage())
                        .declineReason(e.getDeclineReason())
                        .actionType(e.getActionType())
                        .reason(e.getReason())
                        .reasonCode(e.getReasonCode())
                        .createdAt(e.getCreatedAt())
                        .build())
                .toList();
    }

    // --------------------------------------------------------------- helpers

    /** Seconds left of the SLA; 0 for decided/terminal applications or once exceeded. */
    public long waitRemainingSeconds(BolOdeApplication app) {
        if (app.getCreatedAt() == null || !BolOdeApplicationStatus.AWAITING_DECISION.contains(app.getStatus())) {
            return 0;
        }
        long left = WAIT_SLA.minus(Duration.between(app.getCreatedAt(), Instant.now())).getSeconds();
        return Math.max(0, left);
    }

    /** The FIN's search hash; the FIN must already be normalized (trimmed, upper case). */
    static String finSearchHash(PiiCipher cipher, String normalizedFin) {
        return cipher.searchHash(normalizedFin, FinCodeConverter.PURPOSE);
    }

    static String normalizeFin(String raw) {
        String fin = raw == null ? "" : raw.trim().toUpperCase();
        if (!FIN_PATTERN.matcher(fin).matches()) {
            throw new BadRequestException("FIN 7 simvoldan (hərf/rəqəm) ibarət olmalıdır");
        }
        return fin;
    }

    /** Counted in characters as the customer sees them, so an emoji is not two. Too long is refused, never cut. */
    public static final String LEGACY_CANCEL_REASON = "Müştəri tətbiqdən ləğv etdi";

    static String resolveCancelReason(BolOdeCancelReason code, String raw) {
        if (code != null && code != BolOdeCancelReason.OTHER) return code.getText();
        // The no-text fallback below is only for apps that know neither field.
        return normalizeCancelReason(code == BolOdeCancelReason.OTHER && raw == null ? "" : raw);
    }

    public static String normalizeCancelReason(String raw) {
        // shortcut: no body = shipped iOS (BolOdeEndpoint .cancel sends none); drop once iOS sends a reason.
        if (raw == null) return LEGACY_CANCEL_REASON;
        String reason = raw.strip();
        if (reason.isEmpty()) {
            throw new BadRequestException("Ləğv səbəbi məcburidir");
        }
        if (reason.codePointCount(0, reason.length()) > MAX_CANCEL_REASON) {
            throw new BadRequestException("Ləğv səbəbi maksimum " + MAX_CANCEL_REASON + " simvol ola bilər");
        }
        return reason;
    }

    static void validateBirthDate(LocalDate dob) {
        if (dob == null) {
            throw new BadRequestException("Doğum tarixi məcburidir");
        }
        LocalDate today = LocalDate.now();
        if (dob.isAfter(today) || dob.isBefore(LocalDate.of(1900, 1, 1))
                || Period.between(dob, today).getYears() < MIN_AGE_YEARS) {
            throw new BadRequestException("Doğum tarixi etibarsızdır (minimum yaş " + MIN_AGE_YEARS + ")");
        }
    }

    /** Accepts +994XXXXXXXXX, 994XXXXXXXXX, 0XXXXXXXXX or XXXXXXXXX; stores +994XXXXXXXXX. */
    static String normalizePhone(String raw, String field, boolean required) {
        if (raw == null || raw.isBlank()) {
            if (required) {
                throw new BadRequestException(field + " məcburidir");
            }
            return null;
        }
        String digits = raw.replaceAll("[^0-9]", "");
        if (digits.startsWith("994") && digits.length() == 12) {
            digits = digits.substring(3);
        } else if (digits.startsWith("0") && digits.length() == 10) {
            digits = digits.substring(1);
        }
        if (digits.length() != 9) {
            throw new BadRequestException(field + " etibarsız telefon nömrəsidir");
        }
        return "+994" + digits;
    }

    private void requireUser(Long userId) {
        if (userId == null) {
            throw new az.fitnest.payment.exception.UnauthorizedException("Authentication required");
        }
    }

    private void requireActiveAbsent(Long userId) {
        applicationRepository.findFirstByUserIdAndStatusInOrderByCreatedAtDesc(userId, BolOdeApplicationStatus.ACTIVE)
                .ifPresent(existing -> {
                    throw new BolOdeActiveApplicationException(existing.getId(), existing.getDisplayId());
                });
    }

    private BolOdeApplication loadById(Long id) {
        return applicationRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Böl ödə müraciəti tapılmadı"));
    }

    /** 404 (not 403) for foreign ids so ids of other users cannot be probed. */
    private BolOdeApplication loadOwned(Long userId, Long id) {
        requireUser(userId);
        return applicationRepository.findById(id)
                .filter(a -> userId.equals(a.getUserId()))
                .orElseThrow(() -> new ResourceNotFoundException("Böl ödə müraciəti tapılmadı"));
    }

    private Optional<BolOdeApplication> resolve(String idOrRef) {
        if (idOrRef == null || idOrRef.isBlank()) {
            return Optional.empty();
        }
        String key = idOrRef.trim();
        if (key.chars().allMatch(Character::isDigit)) {
            try {
                return applicationRepository.findById(Long.parseLong(key));
            } catch (NumberFormatException e) {
                return Optional.empty();
            }
        }
        Optional<BolOdeApplication> byDisplay = applicationRepository.findByDisplayId(key);
        return byDisplay.isPresent() ? byDisplay : applicationRepository.findByPaymentReference(key);
    }

    /** Keeps the common payments row aligned for terminal outcomes; APPROVED stays PENDING until a later settlement phase. */
    private void syncPayment(BolOdeApplication app) {
        if (app.getPaymentId() == null || !app.getStatus().isTerminal()) {
            return;
        }
        paymentRepository.findById(app.getPaymentId()).ifPresent(p -> {
            p.setStatus(app.getStatus() == BolOdeApplicationStatus.CANCELLED ? "CANCELLED" : "FAILED");
            p.setCallbackProcessed(true);
            paymentRepository.save(p);
        });
    }

    private void recordEvent(Long applicationId, String actorType, Long actorUserId,
                             BolOdeApplicationStatus from, BolOdeApplicationStatus to,
                             String message, String declineReason) {
        recordEvent(applicationId, actorType, actorUserId, from, to, message, declineReason, null, null);
    }

    private void recordEvent(Long applicationId, String actorType, Long actorUserId,
                             BolOdeApplicationStatus from, BolOdeApplicationStatus to,
                             String message, String declineReason, String actionType, String reason) {
        recordEvent(applicationId, actorType, actorUserId, from, to, message, declineReason, actionType, reason, null);
    }

    private void recordEvent(Long applicationId, String actorType, Long actorUserId,
                             BolOdeApplicationStatus from, BolOdeApplicationStatus to,
                             String message, String declineReason, String actionType, String reason, String reasonCode) {
        BolOdeApplicationEvent e = new BolOdeApplicationEvent();
        e.setActionType(actionType);
        e.setReason(reason);
        e.setReasonCode(reasonCode);
        e.setApplicationId(applicationId);
        e.setActorType(actorType);
        e.setActorUserId(actorUserId);
        e.setFromStatus(from);
        e.setToStatus(to);
        e.setMessage(message);
        e.setDeclineReason(declineReason);
        eventRepository.save(e);
    }

    /** Server name wins; the client value is optional and only a fallback if the lookup fails. */
    private String resolvePackageName(Long packageId, String fallback) {
        try {
            return packageClient.getPackageNamesByIds(List.of(packageId)).stream()
                    .map(p -> p.getName())
                    .filter(name -> !name.isBlank())
                    .findFirst()
                    .orElse(fallback);
        } catch (RuntimeException e) {
            log.warn("Package name lookup failed for packageId={}: {}", packageId, e.getMessage());
            return fallback;
        }
    }

    private String customerVisibleReason(BolOdeApplication app) {
        return Boolean.FALSE.equals(app.getDeclineReasonVisibleToCustomer()) ? null : app.getDeclineReason();
    }

    private BolOdeApplicationResponse toUserResponse(BolOdeApplication app) {
        return BolOdeApplicationResponse.builder()
                .id(app.getId())
                .displayId(app.getDisplayId())
                .status(app.getStatus().name())
                .paymentReference(app.getPaymentReference())
                .packageName(app.getPackageName())
                .durationMonths(app.getDurationMonths())
                .finalAmount(app.getFinalAmount())
                .finCode(app.getFinCode())
                .maskedFin(BolOdeMasking.maskFin(app.getFinCode()))
                .birthDate(app.getBirthDate())
                .contactPhone(app.getContactPhone())
                .extraPhone1(app.getExtraPhone1())
                .extraPhone2(app.getExtraPhone2())
                .declineReason(customerVisibleReason(app))
                .cancellable(BolOdeApplicationStatus.CANCELLABLE.contains(app.getStatus()) && !reopenedFromApproved(app.getId()))
                .waitRemainingSeconds(waitRemainingSeconds(app))
                .createdAt(app.getCreatedAt())
                .updatedAt(app.getUpdatedAt())
                .build();
    }

    private BolOdeAdminListItem toAdminListItem(BolOdeApplication app, String customerName) {
        return new BolOdeAdminListItem(
                app.getId(),
                app.getDisplayId(),
                app.getUserId(),
                BolOdeMasking.maskFin(app.getFinCode()),
                app.getContactPhone(),
                app.getPackageName(),
                app.getDurationMonths(),
                app.getFinalAmount(),
                app.getStatus().name(),
                app.getAssignedAdminUserId(),
                waitRemainingSeconds(app),
                app.getCreatedAt(),
                app.getUpdatedAt(),
                customerName);
    }

    private BolOdeAdminDetail toAdminDetail(BolOdeApplication app) {
        return BolOdeAdminDetail.builder()
                .id(app.getId())
                .displayId(app.getDisplayId())
                .paymentId(app.getPaymentId())
                .paymentReference(app.getPaymentReference())
                .userId(app.getUserId())
                .finCode(app.getFinCode())
                .birthDate(app.getBirthDate())
                .contactPhone(app.getContactPhone())
                .extraPhone1(app.getExtraPhone1())
                .extraPhone2(app.getExtraPhone2())
                .birbankConsentAccepted(app.isBirbankConsentAccepted())
                .mygovConsentAccepted(app.isMygovConsentAccepted())
                .packageId(app.getPackageId())
                .optionId(app.getOptionId())
                .packageName(app.getPackageName())
                .durationMonths(app.getDurationMonths())
                .finalAmount(app.getFinalAmount())
                .status(app.getStatus().name())
                .declineReason(app.getDeclineReason())
                .declineReasonVisibleToCustomer(app.getDeclineReasonVisibleToCustomer())
                .assignedAdminUserId(app.getAssignedAdminUserId())
                .internalNote(app.getInternalNote())
                .waitRemainingSeconds(waitRemainingSeconds(app))
                .createdAt(app.getCreatedAt())
                .updatedAt(app.getUpdatedAt())
                .build();
    }
}
