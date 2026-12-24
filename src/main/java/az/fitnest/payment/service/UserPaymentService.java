package az.fitnest.payment.service;

import az.fitnest.payment.dto.common.PaymentOrderStatusV2Response;
import az.fitnest.payment.dto.common.PaymentResponse;
import az.fitnest.payment.dto.common.UserCardResponse;
import az.fitnest.payment.dto.common.PaginatedResponse;
import az.fitnest.payment.exception.ForbiddenException;
import az.fitnest.payment.exception.ResourceNotFoundException;
import az.fitnest.payment.model.entity.Payment;
import az.fitnest.payment.model.entity.UserCard;
import az.fitnest.payment.repository.PaymentRepository;
import az.fitnest.payment.repository.UserCardRepository;
import az.fitnest.payment.util.CardBrandDetector;
import az.fitnest.payment.util.CardMaskUtil;
import az.fitnest.payment.util.EpointTransactionIds;
import az.fitnest.payment.util.PaymentTypeLabels;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.MessageSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.PageImpl;

import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;
import az.fitnest.payment.client.UserGrpcClient;

@Service
@RequiredArgsConstructor
public class UserPaymentService {

    private static final Logger log = LoggerFactory.getLogger(UserPaymentService.class);

    private final UserCardRepository userCardRepository;
    private final PaymentRepository paymentRepository;
    private final EpointIntegrationService integrationService;
    private final AbbIntegrationService abbIntegrationService;
    private final UserDisplayNameResolver userDisplayNameResolver;
    @Autowired(required = false)
    private BobIntegrationService bobIntegrationService;
    @Autowired(required = false)
    private BnplIntegrationService bnplIntegrationService;
    @Autowired(required = false)
    private KapitalIntegrationService kapitalIntegrationService;
    @Autowired
    private MessageSource messageSource;

    public List<UserCardResponse> getUserCards(Long userId) {
        log.info("[FetchCards] Fetching all cards for user: {}", userId);
        List<UserCard> cards = userCardRepository.findAllByUserId(userId);
        log.info("[FetchCards] Found {} cards for user {}", cards.size(), userId);
        for (UserCard card : cards) {
            log.info("[FetchCards] Card: id={}, cardId={}, cardMask={}, cardName={}, brand={}, createdDate={}, lastModifiedDate={}",
                card.getId(), card.getCardId(), card.getCardMask(), card.getCardName(), card.getBrand(), card.getCreatedDate(), card.getLastModifiedDate());
        }
        return cards.stream()
                .map(this::mapToCardResponse)
                .collect(Collectors.toList());
    }

    /**
     * Cards the nightly renewal may charge; it takes the first one. Renewals run through Epoint, so cards saved by
     * Bank of Baku are left out, and the card of the customer's last renewing payment comes first.
     */
    public List<UserCardResponse> getRenewalCards(Long userId) {
        String lastCardId = paymentRepository
                .findFirstByUserIdAndProviderAndStatusAndAutoPaymentEnabledTrueAndCardIdIsNotNullOrderByCreatedDateDesc(
                        userId, "EPOINT", "SUCCESS")
                .map(Payment::getCardId)
                .orElse(null);
        return getUserCards(userId).stream()
                .filter(card -> !"Bank of Baku".equals(card.bank()))
                .sorted(Comparator.comparing(card -> !card.cardId().equals(lastCardId)))
                .toList();
    }

    @Transactional
    public void deleteCard(Long userId, String cardId) {
        log.info("Deleting card {} for user: {}", cardId, userId);

        UserCard card = userCardRepository.findByUserIdAndCardId(userId, cardId)
                .orElseThrow(() -> new ResourceNotFoundException(
                        messageSource.getMessage("error.card.not.found", null, Locale.getDefault())));

        if ("Bank of Baku".equalsIgnoreCase(card.getBrand()) && bobIntegrationService != null) {
            try {
                bobIntegrationService.deleteSavedCard(userId, cardId);
                return;
            } catch (Exception e) {
                log.warn("[CardDelete] Bank unbind failed for Bank of Baku card {}, deleting DB entity: {}", cardId, e.getMessage());
            }
        }

        userCardRepository.delete(card);
    }

    private List<Payment> deduplicatePayments(List<Payment> payments) {
        List<Payment> deduplicated = new java.util.ArrayList<>();
        for (Payment p : payments) {
            if ("WIDGET_PAYMENT".equalsIgnoreCase(p.getType())) {
                boolean hasSpecificPayment = payments.stream()
                    .anyMatch(other -> !other.getId().equals(p.getId())
                        && !"WIDGET_PAYMENT".equalsIgnoreCase(other.getType())
                        && p.getAmount() != null && p.getAmount().equals(other.getAmount())
                        && other.getCreatedDate() != null && p.getCreatedDate() != null
                        && Math.abs(java.time.Duration.between(p.getCreatedDate(), other.getCreatedDate()).toMinutes()) <= 5);
                if (hasSpecificPayment) {
                    continue;
                }
            }
            deduplicated.add(p);
        }
        return deduplicated;
    }

    public List<PaymentResponse> getUserPayments(Long userId) {
        log.info("Fetching all payments for user: {}", userId);
        String userLanguage = resolveUserLanguage();
        List<Payment> allPayments = paymentRepository.findAllByUserId(userId);
        List<Payment> deduplicated = deduplicatePayments(allPayments);
        return deduplicated.stream()
                .map(payment -> mapToPaymentResponse(payment, userLanguage))
                .collect(Collectors.toList());
    }

    /** One page of a customer's payments for the admin panel, newest first (page is 1-based, size 1..100). */
    public az.fitnest.payment.dto.common.PaginatedResponse<az.fitnest.payment.dto.admin.AdminUserPaymentHistoryResponse>
            getUserPaymentHistoryAdmin(Long userId, int page, int pageSize) {
        int safePage = Math.max(1, page);
        int safeSize = Math.min(Math.max(1, pageSize), 100);
        java.time.format.DateTimeFormatter formatter = java.time.format.DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm");
        org.springframework.data.domain.Page<Payment> rows = paymentRepository.findAdminHistory(userId,
                org.springframework.data.domain.PageRequest.of(safePage - 1, safeSize));
        return az.fitnest.payment.dto.common.PaginatedResponse.<az.fitnest.payment.dto.admin.AdminUserPaymentHistoryResponse>builder()
                .items(rows.getContent().stream().map(payment -> toAdminHistory(payment, formatter)).toList())
                .total(rows.getTotalElements())
                .page(safePage)
                .pageSize(safeSize)
                .build();
    }

    private az.fitnest.payment.dto.admin.AdminUserPaymentHistoryResponse toAdminHistory(
            Payment payment, java.time.format.DateTimeFormatter formatter) {
        String brand;
        if ("GOOGLE_PAY".equalsIgnoreCase(payment.getType()) || "GOOGLE_PAY".equalsIgnoreCase(payment.getProvider())) {
            brand = "Google Pay";
        } else if ("APPLE_PAY".equalsIgnoreCase(payment.getType()) || "APPLE_PAY".equalsIgnoreCase(payment.getProvider())) {
            brand = "Apple Pay";
        } else if ("ABB_INSTALLMENT".equalsIgnoreCase(payment.getType())) {
            brand = "ABB installment";
        } else if ("ABB_PAYMENT".equalsIgnoreCase(payment.getType()) || "ABB".equalsIgnoreCase(payment.getProvider())) {
            brand = "ABB";
        } else if ("BOB_INSTALLMENT".equalsIgnoreCase(payment.getType())) {
            brand = "Bank of Baku installment";
        } else if ("BOB_PAYMENT".equalsIgnoreCase(payment.getType()) || "BOB".equalsIgnoreCase(payment.getProvider()) || "BANK_OF_BAKU".equalsIgnoreCase(payment.getProvider())) {
            brand = "Bank of Baku";
        } else {
            brand = CardBrandDetector.detectBrand(payment.getCardMask());
            if ("UNKNOWN".equalsIgnoreCase(brand)) {
                String detectedBank = detectBank(null, payment.getCardMask());
                if (detectedBank != null) {
                    brand = detectedBank;
                } else if (payment.getProvider() != null && !payment.getProvider().isBlank()) {
                    brand = "BOB".equalsIgnoreCase(payment.getProvider()) ? "Bank of Baku" : payment.getProvider();
                }
            }
        }
        if (brand == null || brand.isEmpty()) brand = "N/A";

        String status = payment.getStatus();
        if ("SUCCESS".equalsIgnoreCase(status)) status = "Uğurlu";
        else if ("FAILED".equalsIgnoreCase(status)) status = "Uğursuz";
        else if ("PENDING".equalsIgnoreCase(status)) status = "Gözləmədə";
        else if ("PENDING_USER_ACTION".equalsIgnoreCase(status)) status = "Natamam ödəniş";
        else if ("REVERSED".equalsIgnoreCase(status)) status = "Geri qaytarıldı";
        else if ("REFUNDED".equalsIgnoreCase(status)) status = "İadə edildi";
        else if (status != null) {
            status = status.substring(0, 1).toUpperCase() + status.substring(1).toLowerCase();
        }

        return az.fitnest.payment.dto.admin.AdminUserPaymentHistoryResponse.builder()
                .transactionId(payment.getTransactionId())
                .orderId(shownOrderId(payment))
                .rrn(payment.getRrn())
                .bankIdField(bankIdField(payment))
                .dateTime(payment.getCreatedDate() != null
                        ? payment.getCreatedDate().atZone(java.time.ZoneId.systemDefault())
                                .withZoneSameInstant(java.time.ZoneId.of("Asia/Baku")).format(formatter)
                        : "N/A")
                .amount(payment.getAmount() + " " + (payment.getCurrency() != null ? payment.getCurrency() : "AZN"))
                .paymentMethod(brand)
                .status(status)
                .build();
    }

    public PaymentResponse getPaymentById(Long paymentId, Long userId) {
        log.info("Fetching payment with id: {} for user: {}", paymentId, userId);
        Payment payment = paymentRepository.findById(paymentId)
                .orElseThrow(() -> new ResourceNotFoundException("Payment not found with id: " + paymentId));
        verifyOwnership(payment, userId);
        return mapToPaymentResponse(payment, resolveUserLanguage());
    }

    public PaymentResponse getPaymentByOrderId(String orderId, Long userId) {
        log.info("Fetching payment with order id: {} for user: {}", orderId, userId);
        Payment payment = findByClientOrderId(orderId)
                .orElseThrow(() -> new ResourceNotFoundException("Payment not found with order id: " + orderId));
        verifyOwnership(payment, userId);
        payment = syncPendingProviderStatus(payment);
        return mapToPaymentResponse(payment, resolveUserLanguage());
    }

    /**
     * Poll lookup by the order-backend orderId. BOB pre-priced (BolKart) payments keep the client orderId
     * in transaction_id because order_id holds the SmartVista id used for status sync/refunds.
     */
    private java.util.Optional<Payment> findByClientOrderId(String orderId) {
        java.util.Optional<Payment> byOrder = paymentRepository.findByOrderId(orderId);
        return byOrder.isPresent() ? byOrder : paymentRepository.findByTransactionId(orderId);
    }

    public PaymentResponse getPaymentByTransactionId(String transactionId, Long userId) {
        log.info("Fetching payment with transaction id: {} for user: {}", transactionId, userId);
        Payment payment = findPaymentByTransactionOrOrderId(transactionId, userId)
                .orElseThrow(() -> new ResourceNotFoundException("Payment not found with transaction/order id: " + transactionId));
        verifyOwnership(payment, userId);
        payment = syncPendingProviderStatus(payment);
        return mapToPaymentResponse(payment, resolveUserLanguage());
    }

    /**
     * v1 poll: status only. Shares one indexed lookup + pending sync with v2.
     */
    public String getRawPaymentStatusByOrderId(String orderId, Long userId) {
        return getPaymentOrderStatusByOrderId(orderId, userId).status();
    }

    /**
     * v2 poll: status + transactionId for receipt chain
     * ({@code GET /api/v1/me/payments/history/{transactionId}}).
     * Avoids full PaymentResponse mapping (i18n / card / owner) on the hot path.
     */
    public PaymentOrderStatusV2Response getPaymentOrderStatusByOrderId(String orderId, Long userId) {
        log.info("Fetching payment order status with order id: {} for user: {}", orderId, userId);
        Payment payment = findByClientOrderId(orderId)
                .orElseThrow(() -> new ResourceNotFoundException("Payment not found with order id: " + orderId));
        verifyOwnership(payment, userId);
        payment = syncPendingProviderStatus(payment);
        return PaymentOrderStatusV2Response.of(
                normalizeClientStatus(payment.getStatus()),
                payment.getTransactionId()
        );
    }

    /** Maps provider/DB statuses to the four client poll values. */
    static String normalizeClientStatus(String rawStatus) {
        String status = rawStatus != null ? rawStatus.toUpperCase() : "PENDING";
        return switch (status) {
            case "SUCCESS" -> "SUCCESS";
            case "FAILED", "ERROR", "SERVER_ERROR" -> "FAILED";
            case "PENDING_USER_ACTION", "NEW", "PENDING", "PENDING_3DS" -> "PENDING";
            case "REVERSED", "REFUNDED", "RETURNED", "CANCELLED" -> "CANCELLED";
            default -> "PENDING";
        };
    }

    private Payment syncPendingProviderStatus(Payment payment) {
        if (payment == null) {
            return payment;
        }
        String status = payment.getStatus() != null ? payment.getStatus().toUpperCase() : "PENDING";
        if (!"PENDING".equals(status)
                && !"PENDING_USER_ACTION".equals(status)
                && !"PENDING_3DS".equals(status)
                && !"NEW".equals(status)) {
            return payment;
        }
        String lookupId;
        boolean isEpoint = payment.getProvider() == null
                || "EPOINT".equalsIgnoreCase(payment.getProvider())
                || "WIDGET_PAYMENT".equalsIgnoreCase(payment.getType());
        if (isEpoint && payment.getTransactionId() != null && !payment.getTransactionId().isBlank()) {
            lookupId = payment.getTransactionId();
        } else {
            lookupId = payment.getOrderId() != null ? payment.getOrderId() : payment.getTransactionId();
        }
        try {
            boolean isBnpl = "ABB_BNPL".equalsIgnoreCase(payment.getProvider())
                    || (payment.getType() != null && payment.getType().contains("BNPL"));
            boolean isAbb = !isBnpl && ("ABB".equalsIgnoreCase(payment.getProvider())
                    || (payment.getType() != null && payment.getType().startsWith("ABB")));
            boolean isBob = "BOB".equalsIgnoreCase(payment.getProvider())
                    || "BANK_OF_BAKU".equalsIgnoreCase(payment.getProvider())
                    || (payment.getType() != null && payment.getType().startsWith("BOB"));
            boolean isKapital = "KAPITAL".equalsIgnoreCase(payment.getProvider())
                    || (payment.getType() != null && payment.getType().startsWith("KAPITAL"));
            if (isBnpl && bnplIntegrationService != null) {
                log.info("[StatusSync] Actively querying ABB BNPL status for id: {}", lookupId);
                bnplIntegrationService.refreshStatus(lookupId);
            } else if (isAbb) {
                log.info("[StatusSync] Actively querying ABB status for orderId: {}", lookupId);
                abbIntegrationService.getTransactionStatus(lookupId, "1");
            } else if (isBob && bobIntegrationService != null) {
                log.info("[StatusSync] Actively querying BOB status for orderId: {}", lookupId);
                bobIntegrationService.checkPaymentStatus(lookupId);
            } else if (isKapital && kapitalIntegrationService != null) {
                String kapitalOrderId = payment.getProviderOrderId() != null && !payment.getProviderOrderId().isBlank()
                        ? payment.getProviderOrderId()
                        : lookupId;
                log.info("[StatusSync] Actively querying Kapital status for providerOrderId: {}", kapitalOrderId);
                kapitalIntegrationService.checkPaymentStatus(kapitalOrderId);
            } else {
                log.info("[StatusSync] Actively querying Epoint status for id: {}", lookupId);
                integrationService.getStatus(lookupId);
            }
            Payment refreshed = payment.getId() != null
                    ? paymentRepository.findById(payment.getId()).orElse(payment)
                    : payment;
            log.info("[StatusSync] Synchronized status: {} for id: {}", refreshed.getStatus(), lookupId);
            return refreshed;
        } catch (Exception e) {
            log.error("[StatusSync] Failed to actively sync status for id: {}", lookupId, e);
            return payment;
        }
    }

    public List<PaymentResponse> getAllPayments() {
        log.info("Admin: fetching all payments");
        try {
            List<Payment> payments = paymentRepository.findAll();
            log.info("Admin: found {} payments", payments.size());
            var userNameCache = buildUserNameCache(payments);
            return payments.stream()
                    .map(payment -> mapToPaymentResponse(payment, "AZ", userNameCache))
                    .collect(Collectors.toList());
        } catch (Exception e) {
            log.error("Admin: error fetching payments", e);
            throw e;
        }
    }

    public PaginatedResponse<PaymentResponse> getAllPaymentsPaginated(org.springframework.data.domain.Pageable pageable) {
        var r = searchPaymentsAdmin(null, null, null, null, null, pageable);
        return new PaginatedResponse<>(r.items(), r.total(), r.page(), r.pageSize(), r.message());
    }

    @org.springframework.beans.factory.annotation.Autowired
    private az.fitnest.payment.repository.PaymentAdminQuery paymentAdminQuery;

    /** Filters, sort and limit run in SQL: one page query plus at most one count+sum query; owners are one batched call. */
    public az.fitnest.payment.dto.common.AdminPaymentPage<PaymentResponse> searchPaymentsAdmin(
            String search, String status, String cardBrand, String from, String to,
            org.springframework.data.domain.Pageable pageable) {
        String s = az.fitnest.payment.util.SearchFold.normalize(search);
        List<Long> ownerIds = s == null ? List.of() : userGrpcClient.searchUserIdsByName(s, 500);
        var spec = az.fitnest.payment.repository.PaymentAdminSpecifications.of(search, status, cardBrand, from, to, ownerIds);
        var r = paymentAdminQuery.find(spec, pageable);
        var userNameCache = buildUserNameCache(r.content());
        List<PaymentResponse> content = r.content().stream()
                .map(payment -> mapToPaymentResponse(payment, "AZ", userNameCache))
                .collect(Collectors.toList());
        return new az.fitnest.payment.dto.common.AdminPaymentPage<>(
                content, r.total(), pageable.getPageNumber() + 1, pageable.getPageSize(), null, r.totalAmount());
    }

    public PaymentResponse getPaymentByIdAdmin(Long paymentId) {
        log.info("Admin: fetching payment with id: {}", paymentId);
        return paymentRepository.findById(paymentId)
                .map(payment -> mapToPaymentResponse(payment, "AZ"))
                .orElseThrow(() -> new ResourceNotFoundException("Payment not found with id: " + paymentId));
    }

    public PaymentResponse getPaymentByOrderIdAdmin(String orderId) {
        log.info("Admin: fetching payment with order id: {}", orderId);
        return paymentRepository.findByOrderId(orderId)
                .map(payment -> mapToPaymentResponse(payment, "AZ"))
                .orElseThrow(() -> new ResourceNotFoundException("Payment not found with order id: " + orderId));
    }

    public PaymentResponse getPaymentByTransactionIdAdmin(String transactionId) {
        log.info("Admin: fetching payment with transaction id: {}", transactionId);
        return findPaymentByTransactionOrOrderId(transactionId, null)
                .map(payment -> mapToPaymentResponse(payment, "AZ"))
                .orElseThrow(() -> new ResourceNotFoundException("Payment not found with transaction id: " + transactionId));
    }

    /**
     * Resolves an Epoint history id without mixing up two payments that happen to share digits.
     * Exact {@code transaction_id} / {@code order_id} always win. Aliases ({@code tw}↔{@code te},
     * 9 vs 10 digit padding) are applied only when {@link EpointTransactionIds#selectAliasMatch}
     * can pick a single compatible row for this user.
     */
    private java.util.Optional<Payment> findPaymentByTransactionOrOrderId(String id, Long userId) {
        if (id == null || id.isBlank()) {
            return java.util.Optional.empty();
        }
        java.util.Optional<Payment> exact = paymentRepository.findByTransactionId(id);
        if (exact.isPresent()) {
            return exact;
        }
        java.util.Optional<Payment> byOrder = paymentRepository.findByOrderId(id);
        if (byOrder.isPresent()) {
            return byOrder;
        }

        java.util.List<String> candidates = EpointTransactionIds.lookupCandidates(id);
        if (candidates.isEmpty()) {
            return java.util.Optional.empty();
        }
        java.util.List<Payment> found = paymentRepository.findByTransactionIdIn(candidates);
        if (found == null || found.isEmpty()) {
            return java.util.Optional.empty();
        }
        java.util.Optional<Payment> alias = EpointTransactionIds.selectAliasMatch(
                id,
                found,
                userId,
                Payment::getTransactionId,
                Payment::getType,
                Payment::getUserId);
        alias.ifPresent(payment -> log.info(
                "[History] Matched payment id={} storedTx={} (requested={})",
                payment.getId(), payment.getTransactionId(), id));
        if (alias.isEmpty() && found != null && found.size() > 1) {
            log.warn("[History] Ambiguous Epoint token for requested={}, candidates={}",
                    id, found.stream().map(Payment::getTransactionId).toList());
        }
        return alias;
    }

    public PaginatedResponse<PaymentResponse> getUserPaymentHistory(Long userId, Pageable pageable, Integer fromMonth) {
        List<Payment> allPayments = paymentRepository.findAllByUserId(userId);
        java.time.LocalDate startDate;
        java.time.LocalDate endDate = java.time.LocalDate.now();
        int currentYear = endDate.getYear();
        if (fromMonth != null && fromMonth >= 1 && fromMonth <= 12) {
            startDate = java.time.LocalDate.of(currentYear, fromMonth, 1);
        } else {
            startDate = java.time.LocalDate.of(currentYear, 1, 1);
        }
        List<Payment> filtered = allPayments.stream()
            .filter(p -> {
                String t = p.getType();
                String prov = p.getProvider();
                boolean isBob = "BOB".equalsIgnoreCase(prov) || "BANK_OF_BAKU".equalsIgnoreCase(prov)
                        || (t != null && t.toUpperCase().contains("BOB"));
                boolean isKapital = "KAPITAL".equalsIgnoreCase(prov)
                        || (t != null && t.toUpperCase().contains("KAPITAL"));
                return isBob || isKapital || (t != null && (
                    "PAYMENT".equalsIgnoreCase(t)
                    || "WIDGET_PAYMENT".equalsIgnoreCase(t)
                    || "ABB_PAYMENT".equalsIgnoreCase(t)
                    || "ABB_INSTALLMENT".equalsIgnoreCase(t)
                    || "BOB_PAYMENT".equalsIgnoreCase(t)
                    || "BOB_INSTALLMENT".equalsIgnoreCase(t)
                    || "KAPITAL_PAYMENT".equalsIgnoreCase(t)
                    || "KAPITAL_INSTALLMENT".equalsIgnoreCase(t)
                    || "GOOGLE_PAY".equalsIgnoreCase(t)
                    || "APPLE_PAY".equalsIgnoreCase(t)
                ));
            })
            .filter(p -> {
                if (p.getCreatedDate() == null) return false;
                java.time.LocalDate date = p.getCreatedDate().toLocalDate();
                return !date.isBefore(startDate);
            })
            .sorted(java.util.Comparator.comparing(Payment::getCreatedDate, java.util.Comparator.nullsLast(java.util.Comparator.reverseOrder())))
            .toList();
        List<Payment> deduplicated = deduplicatePayments(filtered);
        int startIdx = (int) pageable.getOffset();
        int endIdx = Math.min((startIdx + pageable.getPageSize()), deduplicated.size());
        String userLanguage = resolveUserLanguage();
        List<PaymentResponse> responses = deduplicated.stream().map(p -> mapToPaymentResponse(p, userLanguage)).toList();
        List<PaymentResponse> pageContent = responses.subList(Math.min(startIdx, responses.size()), Math.min(endIdx, responses.size()));
        Page<PaymentResponse> page = new PageImpl<>(pageContent, pageable, responses.size());
        return PaginatedResponse.of(page);
    }

    private void verifyOwnership(Payment payment, Long userId) {
        if (!userId.equals(payment.getUserId())) {
            log.warn("User {} attempted to access payment {} owned by user {}",
                    userId, payment.getId(), payment.getUserId());
            throw new ForbiddenException("error.forbidden");
        }
    }

    private UserCardResponse mapToCardResponse(UserCard card) {
        String rawMask = card.getCardMask();
        String bank = detectBank(card.getBrand(), rawMask, card.getCardId());
        if (bank != null && ("BOB".equalsIgnoreCase(bank) || "BOB_PAYMENT".equalsIgnoreCase(bank) || "BANK_OF_BAKU".equalsIgnoreCase(bank))) {
            bank = "Bank of Baku";
        }
        String brand = card.getBrand();
        if (brand != null && ("BOB".equalsIgnoreCase(brand) || "BOB_PAYMENT".equalsIgnoreCase(brand) || "BANK_OF_BAKU".equalsIgnoreCase(brand))) {
            brand = "Bank of Baku";
        }

        // Only detect network from BIN when mask still has more than last 4 digits.
        if (CardMaskUtil.hasMoreThanLast4(rawMask)) {
            String detectedNetwork = CardBrandDetector.detectBrand(rawMask);
            if (brand == null || brand.isBlank() || "ABB".equalsIgnoreCase(brand) || "Bank of Baku".equalsIgnoreCase(brand) || "BOB".equalsIgnoreCase(brand)) {
                brand = detectedNetwork != null && !"UNKNOWN".equalsIgnoreCase(detectedNetwork)
                        ? detectedNetwork
                        : (brand != null ? brand : "Bank of Baku");
            }
        }

        return new UserCardResponse(
            card.getCardId(),
            card.getCardName(),
            CardMaskUtil.toLast4(rawMask),
            brand,
            bank
        );
    }

    private String detectBank(String existingBrand, String cardMask) {
        return detectBank(existingBrand, cardMask, null);
    }

    private String detectBank(String existingBrand, String cardMask, String cardId) {
        // SmartVista bindingIds are UUIDs; Epoint cards use ce… ids.
        if (cardId != null) {
            String id = cardId.trim();
            if (id.matches("(?i)[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")) {
                return "Bank of Baku";
            }
        }
        if (existingBrand != null) {
            String b = existingBrand.toLowerCase(Locale.ROOT);
            if (b.contains("abb") || b.contains("azericard") || b.contains("ibar")) {
                return "ABB";
            }
            if (b.contains("bank of baku") || b.contains("bob")) {
                return "Bank of Baku";
            }
            if (b.contains("epoint")) {
                return "Epoint";
            }
        }
        if (cardMask != null) {
            String clean = cardMask.replaceAll("[^0-9]", "");
            if (clean.length() >= 4) {
                // ABB BINs
                if (clean.startsWith("552209") || clean.startsWith("416973") || clean.startsWith("512061") || clean.startsWith("402839")
                        || clean.startsWith("403866") || clean.startsWith("405837") || clean.startsWith("412720") || clean.startsWith("412721")
                        || clean.startsWith("412722") || clean.startsWith("417240") || clean.startsWith("421060") || clean.startsWith("421634")
                        || clean.startsWith("427210") || clean.startsWith("437340") || clean.startsWith("444320") || clean.startsWith("454310")
                        || clean.startsWith("462050") || clean.startsWith("462150") || clean.startsWith("471020") || clean.startsWith("477120")
                        || clean.startsWith("483640") || clean.startsWith("484320") || clean.startsWith("492010") || clean.startsWith("523520")
                        || clean.startsWith("523920") || clean.startsWith("524020") || clean.startsWith("528320") || clean.startsWith("532240")
                        || clean.startsWith("535420") || clean.startsWith("542220") || clean.startsWith("545630") || clean.startsWith("552220")
                        || clean.startsWith("558020") || clean.startsWith("4127") || clean.startsWith("4098") || clean.startsWith("4836")
                        || clean.startsWith("5322") || clean.startsWith("5456")) {
                    return "ABB";
                }
                // Bank of Baku BINs
                if (clean.startsWith("534938") || clean.startsWith("552608") || clean.startsWith("416949") || clean.startsWith("416950")
                        || clean.startsWith("516369") || clean.startsWith("523924") || clean.startsWith("402824") || clean.startsWith("489955")
                        || clean.startsWith("542289") || clean.startsWith("531599")) {
                    return "Bank of Baku";
                }
            }
        }
        return null;
    }

    @org.springframework.beans.factory.annotation.Value("${payment.card-logos-base-url:https://api.fitnest.az/assets/cards}")
    private String cardLogosBaseUrl;

    private String resolveCardLogoUrl(String brand, String cardMask) {
        String baseUrl = cardLogosBaseUrl != null ? cardLogosBaseUrl.replaceAll("/+$", "") : "https://api.fitnest.az/assets/cards";

        if (brand != null) {
            String b = brand.toLowerCase(Locale.ROOT);
            if (b.contains("bank of baku") || b.contains("bob")) {
                return baseUrl + "/bankofbaku.png";
            }
            if (b.contains("abb") || b.contains("azericard") || b.contains("ibar")) {
                return baseUrl + "/abb.png";
            }
            if (b.contains("mastercard") || b.contains("master")) {
                return baseUrl + "/mastercard.png";
            }
            if (b.contains("visa")) {
                return baseUrl + "/visa.png";
            }
            if (b.contains("epoint")) {
                return baseUrl + "/epoint.png";
            }
        }
        String detected = CardBrandDetector.detectBrand(cardMask);
        if (detected != null) {
            String d = detected.toLowerCase(Locale.ROOT);
            if (d.contains("visa")) {
                return baseUrl + "/visa.png";
            }
            if (d.contains("mastercard")) {
                return baseUrl + "/mastercard.png";
            }
        }
        return baseUrl + "/default.png";
    }

    /** Kapital: order_id repeats our own id, the bank's order id is kept separately. */
    private static String shownOrderId(Payment payment) {
        return payment.getProviderOrderId() != null ? payment.getProviderOrderId() : payment.getOrderId();
    }

    /** The shown id issued by the bank or Epoint; null when there is none (yet). */
    static String bankIdField(Payment payment) {
        String transactionId = payment.getTransactionId();
        return switch (payment.getProvider() == null ? "" : payment.getProvider()) {
            case "EPOINT" -> transactionId != null && !transactionId.startsWith("COIN-") ? "transactionId" : null;
            case "ABB" -> transactionId != null ? "transactionId" : null;
            case "BOB", "ABB_BNPL" -> payment.getOrderId() != null ? "orderId" : null;
            case "KAPITAL" -> payment.getProviderOrderId() != null ? "orderId" : null;
            default -> null;
        };
    }

    private PaymentResponse mapToPaymentResponse(Payment payment) {
        return mapToPaymentResponse(payment, "AZ");
    }

    @org.springframework.beans.factory.annotation.Autowired
    private az.fitnest.payment.client.UserGrpcClient userGrpcClient;

    private String resolveUserLanguage() {
        // 1. First priority: Authenticated users (from UserContext / Database lookup via gRPC)
        Long userId = az.fitnest.payment.util.UserContext.getCurrentUserId();
        if (userId != null) {
            try {
                String lang = userGrpcClient.getUserLanguage(userId);
                if (lang != null && !lang.trim().isEmpty()) {
                    return PaymentTypeLabels.normalizeLang(lang);
                }
            } catch (Exception ignored) {
            }
        }

        // 2. Second priority: Anonymous users (Accept-Language header)
        try {
            org.springframework.web.context.request.RequestAttributes requestAttributes = 
                    org.springframework.web.context.request.RequestContextHolder.getRequestAttributes();
            if (requestAttributes instanceof org.springframework.web.context.request.ServletRequestAttributes) {
                jakarta.servlet.http.HttpServletRequest request = 
                        ((org.springframework.web.context.request.ServletRequestAttributes) requestAttributes).getRequest();
                String acceptLanguage = request.getHeader("Accept-Language");
                if (acceptLanguage != null && !acceptLanguage.trim().isEmpty()) {
                    return PaymentTypeLabels.normalizeLang(acceptLanguage.split("[,;-]")[0]);
                }
            }
        } catch (Exception ignored) {
        }

        return "AZ";
    }

    private String translateStatus(String status, String lang) {
        if (status == null || status.isEmpty()) return status;
        String upperStatus = status.toUpperCase().trim();
        String l = lang != null ? lang.toUpperCase() : "AZ";

        switch (upperStatus) {
            case "SUCCESS":
            case "UĞURLU":
            case "PAID":
            case "APPROVED":
                if ("RU".equals(l)) return "Успешно";
                if ("EN".equals(l)) return "Success";
                return "Uğurlu";

            case "FAILED":
            case "UĞURSUZ":
            case "REJECTED":
            case "DECLINED":
                if ("RU".equals(l)) return "Неуспешно";
                if ("EN".equals(l)) return "Failed";
                return "Uğursuz";

            case "PENDING":
            case "GÖZLƏMƏDƏ":
                if ("RU".equals(l)) return "В ожидании";
                if ("EN".equals(l)) return "Pending";
                return "Gözləmədə";

            case "PENDING_USER_ACTION":
                if ("RU".equals(l)) return "Незавершенная оплата";
                if ("EN".equals(l)) return "Incomplete payment";
                return "Natamam ödəniş";

            case "CANCELLED":
            case "CANCELED":
                if ("RU".equals(l)) return "Отменено";
                if ("EN".equals(l)) return "Cancelled";
                return "Ləğv edildi";

            case "REFUNDED":
            case "REVERSED":
                if ("RU".equals(l)) return "Возвращено";
                if ("EN".equals(l)) return "Refunded";
                return "Geri qaytarıldı";

            case "EXPIRED":
                if ("RU".equals(l)) return "Истекло";
                if ("EN".equals(l)) return "Expired";
                return "Müddəti bitdi";

            default:
                return humanize(status);
        }
    }

    private String translatePaymentType(String type, String lang) {
        if (type == null || type.isEmpty()) return type;
        String upperType = type.toUpperCase().trim();
        String l = lang != null ? lang.toUpperCase() : "AZ";

        switch (upperType) {
            case "AUTO_RENEWAL":
                if ("RU".equals(l)) return "Автопродление";
                if ("EN".equals(l)) return "Auto renewal";
                return "Avtomatik uzadılma";

            case "ONE_TIME":
                if ("RU".equals(l)) return "Разовый";
                if ("EN".equals(l)) return "One time";
                return "Birdəfəlik";

            case "WIDGET_PAYMENT":
                if ("RU".equals(l)) return "Оплата виджетом";
                if ("EN".equals(l)) return "Widget Payment";
                return "Vidcet ödənişi";

            case "APPLE_PAY":
                return "Apple Pay";

            case "GOOGLE_PAY":
                return "Google Pay";

            case "CARD_BIND":
                if ("RU".equals(l)) return "Привязка карты";
                if ("EN".equals(l)) return "Card Binding";
                return "Kartın bağlanması";

            case "SAVED_CARD":
                if ("RU".equals(l)) return "Сохраненная карта";
                if ("EN".equals(l)) return "Saved Card";
                return "Yadda saxlanılmış kart";

            case "INSTALLMENT":
            case "BOB_INSTALLMENT":
            case "ABB_INSTALLMENT":
                if ("RU".equals(l)) return "Рассрочка";
                if ("EN".equals(l)) return "Installment";
                return "Taksitli ödəniş";

            default:
                return humanize(type);
        }
    }

    private String humanize(String text) {
        if (text == null || text.isBlank()) return text;
        String formatted = text.replace('_', ' ').toLowerCase();
        return Character.toUpperCase(formatted.charAt(0)) + formatted.substring(1);
    }

    private PaymentResponse mapToPaymentResponse(Payment payment, String userLanguage) {
        return mapToPaymentResponse(payment, userLanguage, null);
    }

    private PaymentResponse mapToPaymentResponse(Payment payment, String userLanguage, java.util.Map<Long, String> userNameCache) {
        String statusVal = payment.getStatus();
        if (statusVal != null && (
            "PENDING".equalsIgnoreCase(statusVal)
            || "PENDING_USER_ACTION".equalsIgnoreCase(statusVal)
            || "PENDING_3DS".equalsIgnoreCase(statusVal)
            || "NEW".equalsIgnoreCase(statusVal)
        )) {
            if (payment.getCreatedDate() != null) {
                java.time.Instant thirtyMinutesAgo = java.time.Instant.now().minus(30, java.time.temporal.ChronoUnit.MINUTES);
                if (payment.getCreatedDate().atZone(java.time.ZoneId.systemDefault()).toInstant().isBefore(thirtyMinutesAgo)) {
                    statusVal = "FAILED";
                }
            }
        }
        String formattedStatus = translateStatus(statusVal, userLanguage);

        String cardBrand;
        if ("GOOGLE_PAY".equalsIgnoreCase(payment.getType()) || "GOOGLE_PAY".equalsIgnoreCase(payment.getProvider())) {
            cardBrand = "Google Pay";
        } else if ("APPLE_PAY".equalsIgnoreCase(payment.getType()) || "APPLE_PAY".equalsIgnoreCase(payment.getProvider())) {
            cardBrand = "Apple Pay";
        } else {
            cardBrand = CardBrandDetector.detectBrand(payment.getCardMask());
            // Do not fall back to provider/bank name — cardBrand must be a network (VISA/MC/…).
            if ("UNKNOWN".equalsIgnoreCase(cardBrand)) {
                cardBrand = "UNKNOWN";
            }
        }

        String bank = detectBank(payment.getProvider(), payment.getCardMask());
        if (bank == null || bank.isBlank()) {
            if ("BOB".equalsIgnoreCase(payment.getProvider())) {
                bank = "Bank of Baku";
            } else if ("ABB".equalsIgnoreCase(payment.getProvider())) {
                bank = "ABB";
            } else if (payment.getProvider() != null) {
                bank = payment.getProvider();
            }
        }
        String typeVal = payment.getType();
        String rawType = PaymentTypeLabels.rawTypeKey(typeVal, payment.getAutoPaymentEnabled());
        String actualType = PaymentTypeLabels.translate(rawType, userLanguage);
        log.info("[History] paymentId={} provider={} typeRawDb={} typeKey={} typeLocalized={} lang={}",
                payment.getId(), payment.getProvider(), typeVal, rawType, actualType, userLanguage);

        String ownerName = null;
        if (payment.getUserId() != null) {
            if (userNameCache != null) {
                ownerName = userNameCache.get(payment.getUserId());
            } else {
                ownerName = userDisplayNameResolver.resolveFullName(payment.getUserId());
            }
        }

        return new PaymentResponse(
            payment.getId(),
            payment.getAmount(),
            payment.getCurrency(),
            payment.getCreatedDate() != null ? payment.getCreatedDate().atZone(java.time.ZoneId.systemDefault()).toInstant() : null,
            cardBrand,
            bank,
            CardMaskUtil.toLast4(payment.getCardMask()),
            actualType,
            formattedStatus,
            payment.getCode(),
            payment.getTransactionId(),
            ownerName,
            payment.getDescription(),
            payment.getRrn(),
            shownOrderId(payment),
            bankIdField(payment)
        );
    }

    private java.util.Map<Long, String> buildUserNameCache(java.util.List<Payment> payments) {
        return userDisplayNameResolver.buildNameCache(
                payments.stream().map(Payment::getUserId).toList());
    }

}
