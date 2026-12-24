package az.fitnest.payment.service;

import az.fitnest.payment.client.epoint.EpointService;
import az.fitnest.payment.client.epoint.EpointSigner;
import az.fitnest.payment.client.epoint.EpointProperties;
import az.fitnest.payment.dto.epoint.EpointResponse;
import az.fitnest.payment.dto.epoint.*;
import az.fitnest.payment.model.entity.Payment;
import az.fitnest.payment.model.entity.UserCard;
import az.fitnest.payment.model.entity.CallbackLog;
import az.fitnest.payment.repository.PaymentRepository;
import az.fitnest.payment.repository.UserCardRepository;
import az.fitnest.payment.repository.CallbackLogRepository;
import az.fitnest.payment.util.CardBrandDetector;
import az.fitnest.payment.util.CardMaskUtil;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import az.fitnest.payment.dto.common.GooglePaySubmitRequest;
import az.fitnest.payment.dto.common.GooglePaySubmitResponse;
import az.fitnest.payment.dto.common.ApplePaySubmitRequest;
import az.fitnest.payment.dto.common.ApplePaySubmitResponse;
import az.fitnest.payment.client.UserGrpcClient;
import az.fitnest.payment.client.epoint.EpointHttpClient;
import az.fitnest.payment.service.checkout.SubscriptionCheckoutService;
import az.fitnest.payment.service.coin.CoinCheckoutHelper;
import az.fitnest.payment.event.PaymentOutboxService;
import az.fitnest.payment.util.EpointTransactionIds;
import az.fitnest.payment.util.PaymentPackageRef;

@Service
@RequiredArgsConstructor
public class EpointIntegrationService {

    private static final Logger log = LoggerFactory.getLogger(EpointIntegrationService.class);
    private static final List<String> ALLOWED_CURRENCIES = List.of("AZN", "USD", "EUR");

    private void validatePaymentRequest(Double amount, String currency) {
        if (amount == null || amount <= 0) {
            throw new IllegalArgumentException("Amount must be positive and non-zero");
        }
        if (currency == null || currency.isBlank()) {
            throw new IllegalArgumentException("Currency must be provided");
        }
        if (!ALLOWED_CURRENCIES.contains(currency.toUpperCase())) {
            throw new IllegalArgumentException("Invalid currency: " + currency);
        }
    }

    /**
     * Coins covered the full price (e.g. auto-pay applies the whole balance) —
     * no bank charge; record a zero-amount SUCCESS payment and run the standard
     * post-payment lifecycle (coin earn + subscription assignment).
     */
    private EpointResponse completeFullCoinPayment(
            Long userId,
            String orderId,
            SubscriptionCheckoutService.CheckoutQuote quote,
            String description,
            String paymentType,
            Boolean autoPaymentEnabled) {
        Payment payment = new Payment();
        payment.setProvider("EPOINT");
        payment.setOrderId(orderId);
        payment.setTransactionId("COIN-" + orderId);
        payment.setAmount(0.0);
        payment.setCurrency(quote.currency());
        payment.setStatus("SUCCESS");
        payment.setUserId(userId);
        payment.setDescription(description);
        payment.setType(paymentType);
        payment.setAutoPaymentEnabled(Boolean.TRUE.equals(autoPaymentEnabled));
        payment.setCoinsUsed(quote.coinsUsed());
        payment.setCallbackProcessed(true);
        payment.setMessage("Paid fully with FitNest Coins");
        payment = paymentRepository.save(payment);
        paymentSubscriptionService.assignFromPaymentDescription(payment, userId, quote.packageRefDescription());
        log.info("[Coin] Full-coin local completion orderId={} coinsUsed={}", orderId, quote.coinsUsed());
        return EpointResponse.builder()
                .status("success")
                .transaction(payment.getTransactionId())
                .orderId(orderId)
                .amount(0.0)
                .message(payment.getMessage())
                .build();
    }

    private boolean isFullCoinCover(SubscriptionCheckoutService.CheckoutQuote quote) {
        return quote.chargeAmountAzn() <= 0
                && quote.coinsUsed() != null && quote.coinsUsed().compareTo(java.math.BigDecimal.ZERO) > 0;
    }

    private final EpointService epointService;
    private final EpointSigner signer;
    private final EpointProperties epointProperties;
    private final PaymentRepository paymentRepository;
    private final UserCardRepository userCardRepository;
    private final CallbackLogRepository callbackLogRepository;
    private final IdempotencyService idempotencyService;
    private final ObjectMapper objectMapper;
    private final org.springframework.data.redis.core.StringRedisTemplate redisTemplate;
    private final az.fitnest.payment.client.SubscriptionPackageGrpcClient subscriptionPackageGrpcClient;
    private final PaymentSubscriptionService paymentSubscriptionService;
    private final UserGrpcClient userGrpcClient;
    private final EpointHttpClient httpClient;
    private final CoinCheckoutHelper coinCheckoutHelper;
    private final PaymentOutboxService paymentOutboxService;
    private final az.fitnest.payment.service.checkout.SubscriptionCheckoutService subscriptionCheckoutService;
    private final PaymentRefundRecorder refundRecorder;
    private final PaymentOwnerGuard ownerGuard;

    public EpointResponse initiatePayment(EpointPaymentRequest request, Long userId) {
        log.info("[PaymentInit] (SERVICE ENTRY) userId={}, orderId={}, amount={}, currency={}, description={}, otherAttr={}, publicKey={}",
                userId, request.orderId(), request.amount(), request.currency(), request.description(), request.otherAttr(), request.publicKey());
        try {
            validatePaymentRequest(request.amount(), request.currency());
            String idempotencyKey = generateIdempotencyKey("payment", request.orderId(), userId);
            Optional<EpointResponse> cachedResponse = idempotencyService.getCachedResponse(idempotencyKey);
            if (cachedResponse.isPresent()) {
                log.info("[PaymentInit] (SERVICE) Returning cached response for idempotency key: {}", idempotencyKey);
                return cachedResponse.get();
            }
            if (!idempotencyService.tryBegin(idempotencyKey, java.time.Duration.ofSeconds(90))) {
                Optional<EpointResponse> racing = idempotencyService.getCachedResponse(idempotencyKey);
                if (racing.isPresent()) {
                    return racing.get();
                }
                log.warn("[PaymentInit] Concurrent init in progress for key {}", idempotencyKey);
            }
            try {
            Optional<Payment> existingPayment = paymentRepository.findByOrderId(request.orderId());
            if (existingPayment.isPresent()) {
                log.warn("[PaymentInit] (SERVICE) Payment with orderId {} already exists", request.orderId());
                Payment payment = existingPayment.get();
                EpointResponse response = buildResponseFromPayment(payment);
                return idempotencyService.persistIdempotentResponse(idempotencyKey, response, payment);
            }
            log.info("[PaymentInit] (SERVICE) Creating payment via epointService.createPayment. orderId={}, userId={}", request.orderId(), userId);
            EpointResponse response = epointService.createPayment(request);
            log.info("[PaymentInit] (SERVICE) Payment created. status={}, message={}, transaction={}, orderId={}", response.status(), response.message(), response.transaction(), response.orderId());
            Payment payment = saveRedirectPayment(response, request.orderId(), request.amount(), request.currency(), userId, request.description(), request.autoPaymentEnabled());
            if (userId != null && request.orderId() != null) {
                String redisKey = "payment-user:" + request.orderId();
                redisTemplate.opsForValue().set(redisKey, String.valueOf(userId), 1, java.util.concurrent.TimeUnit.DAYS);
            }
            log.info("[PaymentInit] (SERVICE) Payment entity saved. paymentId={}, userId={}, orderId={}", payment != null ? payment.getId() : null, userId, request.orderId());
            return idempotencyService.persistIdempotentResponse(idempotencyKey, response.withOrderId(request.orderId()), payment);
            } finally {
                idempotencyService.releaseBegin(idempotencyKey);
            }
        } catch (Exception e) {
            log.error("[PaymentInit] (SERVICE ERROR) Exception occurred: {}", e.getMessage(), e);
            throw e;
        }
    }

    public EpointResponse cardRegistration(Long userId) {
        EpointCardRegistrationRequest request = EpointCardRegistrationRequest.builder()
                .language("az")
                .refund(0)
                .description("card_save")
                .build();
        String idempotencyKey = generateCardRegistrationKey(userId);
        log.info("cardRegistration: userId={}, idempotencyKey={}", userId, idempotencyKey);
        Optional<EpointResponse> cachedResponse = idempotencyService.getCachedResponse(idempotencyKey);
        if (cachedResponse.isPresent()) {
            log.info("Returning cached card registration response for idempotency key: {}", idempotencyKey);
            return cachedResponse.get();
        }
        String registrationId = java.util.UUID.randomUUID().toString();
        EpointResponse response = epointService.cardRegistration(request, registrationId);
        log.info("Epoint cardRegistration response: status={}, message={}, cardId={}, transaction={}",
                response.status(), response.message(), response.cardId(), response.transaction());
        
        if (response.transaction() != null && !response.transaction().isBlank()) {
            String regTxKey = "registration-tx:" + registrationId;
            redisTemplate.opsForValue().set(regTxKey, response.transaction(), 1, java.util.concurrent.TimeUnit.HOURS);
            log.info("Cached registration transaction mapping: {} -> {}", regTxKey, response.transaction());
        }

        if ("success".equalsIgnoreCase(response.status()) && response.cardId() != null) {
            String redisKey = "card-reg:" + response.cardId();
            redisTemplate.opsForValue().set(redisKey, String.valueOf(userId), 30, java.util.concurrent.TimeUnit.MINUTES);
            log.info("Stored card registration mapping cardId={} -> userId={}", response.cardId(), userId);
            // CARD_REGISTERED is published from upsertCardFromCallback after the bank confirms the card.
        }
        return idempotencyService.persistIdempotentResponse(idempotencyKey, response, null);
    }

    public EpointResponse executePay(EpointExecutePayRequest request, Long userId) {
        return executePay(request, userId, null);
    }

    public EpointResponse executePay(EpointExecutePayRequest request, Long userId, java.math.BigDecimal coinsUsed) {
        // successRedirectUrl / errorRedirectUrl are resolved dynamically in EpointService.fillPublicKey
        // based on the incoming request Origin/Referer headers, so no manual override is needed here.
        String idempotencyKey = generateIdempotencyKey("execute-pay", request.orderId(), userId);
        Optional<EpointResponse> cachedResponse = idempotencyService.getCachedResponse(idempotencyKey);
        if (cachedResponse.isPresent()) {
            log.info("Returning cached execute-pay response for idempotency key: {}", idempotencyKey);
            return cachedResponse.get();
        }

        Optional<Payment> existingPayment = paymentRepository.findByOrderId(request.orderId());
        if (existingPayment.isPresent()) {
            log.warn("Payment with orderId {} already exists", request.orderId());
            Payment payment = existingPayment.get();
            EpointResponse response = buildResponseFromPayment(payment);
            return idempotencyService.persistIdempotentResponse(idempotencyKey, response, payment);
        }

        EpointResponse response = epointService.executePay(request);
        Payment payment = saveDirectPayment(response, request.orderId(), request.amount(), request.currency(), userId, request.description(), request.autoPaymentEnabled());
        if (payment != null) {
            // The next renewal charges the card this one was paid with.
            payment.setCardId(request.cardId());
            if (coinsUsed != null) {
                payment.setCoinsUsed(coinsUsed);
            }
            payment = paymentRepository.save(payment);
        }
        if ("success".equalsIgnoreCase(response.status()) && payment != null) {
            assignSubscriptionIfPossible(payment, response, userId);
        }
        return idempotencyService.persistIdempotentResponse(idempotencyKey, response.withOrderId(request.orderId()), payment);
    }

    public EpointResponse cardRegistrationWithPay(Long userId, EpointPaymentRequest request) {
        String idempotencyKey = generateIdempotencyKey("card-reg-pay", request.orderId(), userId);
        Optional<EpointResponse> cachedResponse = idempotencyService.getCachedResponse(idempotencyKey);
        if (cachedResponse.isPresent()) {
            log.info("Returning cached card-registration-with-pay response for idempotency key: {}", idempotencyKey);
            return cachedResponse.get();
        }

        Optional<Payment> existingPayment = paymentRepository.findByOrderId(request.orderId());
        if (existingPayment.isPresent()) {
            log.warn("Payment with orderId {} already exists", request.orderId());
            Payment payment = existingPayment.get();
            EpointResponse response = buildResponseFromPayment(payment);
            return idempotencyService.persistIdempotentResponse(idempotencyKey, response, payment);
        }

        EpointResponse response = epointService.cardRegistrationWithPay(request);
        Payment payment = saveRedirectPayment(response, request.orderId(), request.amount(), request.currency(), userId, request.description(), request.autoPaymentEnabled());
        return idempotencyService.persistIdempotentResponse(idempotencyKey, response.withOrderId(request.orderId()), payment);
    }

    public EpointResponse cardRegistrationWithPay(
            Long userId,
            Long packageId,
            Long optionId,
            Boolean autoPaymentEnabled,
            Boolean isCoinUsed) {
        var quote = subscriptionCheckoutService.quote(userId, packageId, optionId, isCoinUsed, false);
        subscriptionCheckoutService.requireOneMonthForAutoPay(quote, autoPaymentEnabled);
        String orderId = java.util.UUID.randomUUID().toString();
        String description = PaymentPackageRef.appendToDescription(
                Boolean.TRUE.equals(autoPaymentEnabled)
                        ? "Fitness package monthly payment"
                        : "Fitness package payment",
                packageId,
                optionId);
        if (isFullCoinCover(quote)) {
            return completeFullCoinPayment(userId, orderId, quote, description, "PAYMENT", autoPaymentEnabled);
        }
        validatePaymentRequest(quote.chargeAmountAzn(), quote.currency());
        EpointPaymentRequest request = EpointPaymentRequest.builder()
                .currency(quote.currency())
                .amount(quote.chargeAmountAzn())
                .language("az")
                .orderId(orderId)
                .description(description)
                .isInstallment(0)
                .refund(0)
                .otherAttr(quote.packageRefDescription())
                .autoPaymentEnabled(autoPaymentEnabled)
                .build();
        EpointResponse response = cardRegistrationWithPay(userId, request);
        paymentRepository.findByOrderId(orderId).ifPresent(payment -> {
            payment.setCoinsUsed(quote.coinsUsed());
            payment.setDescription(description);
            paymentRepository.save(payment);
        });
        return response;
    }

    public EpointResponse executePayWithCard(
            Long userId,
            String cardId,
            Long packageId,
            Long optionId,
            Boolean autoPaymentEnabled,
            Boolean isCoinUsed) {
        // First purchase: coins are opt-in only (isCoinUsed). The autopay toggle
        // merely enables future renewals; it must not silently spend coins now.
        return executePayWithCard(userId, cardId, packageId, optionId, autoPaymentEnabled, isCoinUsed, false);
    }

    /**
     * Auto-renewals always spend the full available FitNest Coin balance.
     * Used only by the renewal worker via gRPC (order-backend auto-renew cron).
     */
    public EpointResponse executeRenewalWithCard(
            Long userId,
            String cardId,
            Long packageId,
            Long optionId) {
        return executePayWithCard(userId, cardId, packageId, optionId, true, false, true);
    }

    private EpointResponse executePayWithCard(
            Long userId,
            String cardId,
            Long packageId,
            Long optionId,
            Boolean autoPaymentEnabled,
            Boolean isCoinUsed,
            boolean renewalAutospend) {
        var quote = subscriptionCheckoutService.quote(userId, packageId, optionId, isCoinUsed, renewalAutospend);
        subscriptionCheckoutService.requireOneMonthForAutoPay(quote, autoPaymentEnabled);

        String orderId = java.util.UUID.randomUUID().toString();
        String paymentTypeDescription = Boolean.TRUE.equals(autoPaymentEnabled) ? "Monthly payment" : "One-time payment";
        String description = quote.packageRefDescription() + ",type:" + paymentTypeDescription;

        // Coins covered the full price — no bank charge; complete locally.
        if (quote.chargeAmountAzn() <= 0) {
            if (!isFullCoinCover(quote)) {
                throw new IllegalArgumentException("Amount must be positive and non-zero");
            }
            return completeFullCoinPayment(userId, orderId, quote, description, "PAYMENT", autoPaymentEnabled);
        }

        validatePaymentRequest(quote.chargeAmountAzn(), quote.currency());
        ownerGuard.requireOwnCard(userId, cardId);
        String redisKey = "payment:order:" + orderId;
        redisTemplate.opsForHash().put(redisKey, "packageId", String.valueOf(packageId));
        redisTemplate.opsForHash().put(redisKey, "optionId", String.valueOf(optionId));
        redisTemplate.expire(redisKey, java.time.Duration.ofHours(1));
        EpointExecutePayRequest epointRequest = EpointExecutePayRequest.builder()
                .publicKey(epointProperties.getPublicKey())
                .language("az")
                .cardId(cardId)
                .orderId(orderId)
                .amount(quote.chargeAmountAzn())
                .currency(quote.currency())
                .description(description)
                .isInstallment(0)
                .autoPaymentEnabled(autoPaymentEnabled)
                .build();
        return executePay(epointRequest, userId, quote.coinsUsed());
    }

    /**
     * Black Friday / pre-priced saved-card charge (v3 checkout, paymentType=SAVED_CARD).
     * {@link #executePayWithCard} re-quotes via subscriptionCheckoutService.quote at list price, which would
     * drop the campaign discount, so this variant charges exactly {@code amount}: order-backend already resolved
     * campaign + FitCoin and the client orderId (used for polling /me/payments/order/{id}).
     * Persists through the same {@link #executePay} path as legacy with-card (type PAYMENT), so callbacks,
     * coin spending and subscription assignment behave identically. The legacy method is left untouched.
     *
     * @param description must already carry the packageId/optionId[/campaignId] ref so assignment can parse it
     */
    public EpointResponse executePayWithCardPrePriced(
            Long userId, String cardId, String orderId, double amount, String currency,
            String description, java.math.BigDecimal coinsUsed, Boolean autoPaymentEnabled) {
        if (orderId == null || orderId.isBlank()) {
            throw new IllegalArgumentException("orderId required for saved-card pre-priced payment");
        }
        if (cardId == null || cardId.isBlank()) {
            throw new IllegalArgumentException("cardId required for saved-card pre-priced payment");
        }
        validatePaymentRequest(amount, currency);
        ownerGuard.requireOwnCard(userId, cardId);

        log.info("[PayWithCard][PrePriced] userId={}, orderId={}, amount={}", userId, orderId, amount);
        EpointExecutePayRequest epointRequest = EpointExecutePayRequest.builder()
                .publicKey(epointProperties.getPublicKey())
                .language("az")
                .cardId(cardId)
                .orderId(orderId)
                .amount(amount)
                .currency(currency)
                .description(description)
                .isInstallment(0)
                .autoPaymentEnabled(autoPaymentEnabled != null ? autoPaymentEnabled : false)
                .build();
        return executePay(epointRequest, userId, coinsUsed != null ? coinsUsed : java.math.BigDecimal.ZERO);
    }

    public EpointResponse refundRequest(EpointRefundRequest request) {
        EpointResponse response = epointService.refundRequest(request);
        paymentRepository.findByTransactionId(request.transactionId()).ifPresent(payment ->
                refundRecorder.record(payment, request.amount(), "success".equalsIgnoreCase(response.status())));
        if (response.transaction() != null) {
            paymentRepository.findByTransactionId(response.transaction()).ifPresent(payment -> {
                updatePaymentFromEpointResponse(payment, response);
                paymentRepository.save(payment);
            });
        }
        return response;
    }

    public EpointResponse reverse(String transactionId, Double amount, String currency) {
        EpointResponse response = epointService.reverse(transactionId, amount, currency);
        paymentRepository.findByTransactionId(transactionId).ifPresent(payment -> {
            if ("success".equalsIgnoreCase(response.status())) {
                payment.setStatus("REVERSED");
                paymentSubscriptionService.onPaymentReversed(payment); // coins back + PAYMENT_REVERSED event
            }
            payment.setMessage(response.message());
            paymentRepository.save(payment);
            refundRecorder.record(payment, amount, "success".equalsIgnoreCase(response.status()));
        });
        return response;
    }

    public EpointResponse splitRequest(EpointSplitPaymentRequest request, Long userId) {
        String idempotencyKey = generateIdempotencyKey("split-request", request.orderId(), userId);
        Optional<EpointResponse> cachedResponse = idempotencyService.getCachedResponse(idempotencyKey);
        if (cachedResponse.isPresent()) {
            log.info("Returning cached split-request response for idempotency key: {}", idempotencyKey);
            return cachedResponse.get();
        }
        EpointResponse response = epointService.splitRequest(request);
        saveRedirectPayment(response, request.orderId(), request.amount(), request.currency(), userId, request.description(), false);
        return idempotencyService.persistIdempotentResponse(idempotencyKey, response, null);
    }

    public EpointResponse splitExecutePay(EpointSplitExecutePayRequest request, Long userId) {
        String idempotencyKey = generateIdempotencyKey("split-execute-pay", request.orderId(), userId);
        Optional<EpointResponse> cachedResponse = idempotencyService.getCachedResponse(idempotencyKey);
        if (cachedResponse.isPresent()) {
            log.info("Returning cached split-execute-pay response for idempotency key: {}", idempotencyKey);
            return cachedResponse.get();
        }
        EpointResponse response = epointService.splitExecutePay(request);
        saveDirectPayment(response, request.orderId(), request.amount(), request.currency(), userId, null, false);
        return idempotencyService.persistIdempotentResponse(idempotencyKey, response, null);
    }

    public EpointResponse splitCardRegistrationWithPay(EpointSplitPaymentRequest request, Long userId) {
        String idempotencyKey = generateIdempotencyKey("split-card-reg-pay", request.orderId(), userId);
        Optional<EpointResponse> cachedResponse = idempotencyService.getCachedResponse(idempotencyKey);
        if (cachedResponse.isPresent()) {
            log.info("Returning cached split-card-registration-with-pay response for idempotency key: {}", idempotencyKey);
            return cachedResponse.get();
        }
        EpointResponse response = epointService.splitCardRegistrationWithPay(request);
        saveRedirectPayment(response, request.orderId(), request.amount(), request.currency(), userId, request.description(), false);
        return idempotencyService.persistIdempotentResponse(idempotencyKey, response, null);
    }

    public EpointResponse preAuthRequest(EpointPaymentRequest request, Long userId) {
        String idempotencyKey = generateIdempotencyKey("pre-auth-request", request.orderId(), userId);
        Optional<EpointResponse> cachedResponse = idempotencyService.getCachedResponse(idempotencyKey);
        if (cachedResponse.isPresent()) {
            log.info("Returning cached pre-auth-request response for idempotency key: {}", idempotencyKey);
            return cachedResponse.get();
        }
        EpointResponse response = epointService.preAuthRequest(request);
        saveRedirectPayment(response, request.orderId(), request.amount(), request.currency(), userId, request.description(), false);
        return idempotencyService.persistIdempotentResponse(idempotencyKey, response, null);
    }

    public EpointResponse walletPayment(EpointWalletPaymentRequest request, Long userId) {
        String idempotencyKey = generateIdempotencyKey("wallet-payment", request.orderId(), userId);
        Optional<EpointResponse> cachedResponse = idempotencyService.getCachedResponse(idempotencyKey);
        if (cachedResponse.isPresent()) {
            log.info("Returning cached wallet-payment response for idempotency key: {}", idempotencyKey);
            return cachedResponse.get();
        }
        EpointResponse response = epointService.walletPayment(request);
        saveDirectPayment(response, request.orderId(), request.amount(), request.currency(), userId, request.description(), false);
        return idempotencyService.persistIdempotentResponse(idempotencyKey, response, null);
    }

    @Transactional
    public void processCallback(String base64Data, String signature) {
        log.info("[Callback] (ENTRY) processCallback called with base64Data={}, signature={}", base64Data, signature);
        if (base64Data == null || base64Data.isBlank()) {
            log.error("[Callback] Missing base64Data");
            throw new IllegalArgumentException("error.missing_field");
        }
        if (signature == null || signature.isBlank()) {
            log.error("[Callback] Missing signature");
            throw new IllegalArgumentException("error.missing_field");
        }
        boolean verified = signer.verify(base64Data, signature, epointProperties.getPrivateKey());
        log.info("[Callback] Signature verified: {}", verified);
        if (!verified) {
            log.error("[Callback] Signature verification failed");
            throw new SecurityException("error.payment_crypto_error");
        }
        EpointResponse callbackData = signer.decodeData(base64Data, EpointResponse.class);
        log.info("[Callback] Decoded callbackData: {}", callbackData);

        try {
            CallbackLog logEntity = CallbackLog.builder()
                    .orderId(callbackData != null ? callbackData.orderId() : null)
                    .transactionId(callbackData != null ? callbackData.transaction() : null)
                    .rawJson(objectMapper.writeValueAsString(callbackData))
                    .signature(signature)
                    .receivedAt(java.time.Instant.now())
                    .build();
            callbackLogRepository.save(logEntity);
            log.info("[Callback] Saved callback log entity ID: {}", logEntity.getId());
        } catch (Exception e) {
            log.warn("[Callback] Failed to save callback log: {}", e.getMessage());
        }

        log.info("[Callback] Processing callback for bankTransaction: {}, bankResponse: {}, rrn: {}, approvalCode: {}",
                callbackData.bankTransaction(), callbackData.bankResponse(), callbackData.rrn(), callbackData.approvalCode());

        if (callbackData.bankTransaction() == null || callbackData.bankTransaction().isBlank()) {
            log.warn("[Callback] Missing bankTransaction for callbackData: {}", callbackData);
        }

        if ("success".equalsIgnoreCase(callbackData.status())
                && (callbackData.rrn() == null || callbackData.rrn().isBlank())) {
            log.warn("[Callback] Missing rrn for successful callback orderId={}", callbackData.orderId());
        }

        try {
            Optional<Payment> optionalPayment = findPaymentForEpointCallback(callbackData);
            if (optionalPayment.isPresent()) {
                Payment payment = optionalPayment.get();
                if (Boolean.TRUE.equals(payment.getCallbackProcessed())) {
                    log.warn("[Callback] Callback already processed for orderId: {}, transaction: {}. Skipping duplicate.", callbackData.orderId(), callbackData.transaction());
                    return;
                }
                if (amountsMismatch(payment.getAmount(), callbackData.amount())) {
                    log.error("[Callback] Amount mismatch: payment={}, callback={}", payment.getAmount(), callbackData.amount());
                    throw new SecurityException("Amount mismatch");
                }
                if (payment.getUserId() == null && callbackData.orderId() != null && !callbackData.orderId().isBlank()) {
                    String redisKey = "payment-user:" + callbackData.orderId();
                    String userIdStr = redisTemplate.opsForValue().get(redisKey);
                    if (userIdStr != null) {
                        try {
                            Long userId = Long.parseLong(userIdStr);
                            payment.setUserId(userId);
                            log.info("[Callback] Set userId from Redis for orderId={}, userId={}", callbackData.orderId(), userId);
                        } catch (NumberFormatException e) {
                            log.warn("[Callback] Invalid userId in Redis for orderId={}: {}", callbackData.orderId(), userIdStr);
                        }
                    }
                }
                updatePaymentFromEpointResponse(payment, callbackData);
                if ((payment.getCurrency() == null || payment.getCurrency().isBlank()) && callbackData.otherAttr() != null) {
                    String callbackCurrency = getOtherAttrValue(callbackData.otherAttr(), "currency");
                    if (callbackCurrency != null && !callbackCurrency.isBlank()) {
                        payment.setCurrency(callbackCurrency);
                    }
                }
                payment.setCallbackProcessed(true);
                paymentRepository.save(payment);
                log.info("[Callback] Payment updated from callback. OrderId: {}, Status: {}", callbackData.orderId(), callbackData.status());

                if ("success".equalsIgnoreCase(callbackData.status())) {
                    Long userId = payment.getUserId();
                    if (callbackData.cardId() != null && userId != null) {
                        log.info("[Callback] Saving card for userId: {}, cardId: {}", userId, callbackData.cardId());
                        upsertCardFromCallback(userId, callbackData);
                        log.info("[Callback] Card attached to user {} from callback. Card ID: {}", userId, callbackData.cardId());
                        List<UserCard> allCards = userCardRepository.findAllByUserId(userId);
                        log.info("[Callback] All cards for user {}: {}", userId, allCards);
                    }
                    assignSubscriptionIfPossible(payment, callbackData, payment.getUserId());
                } else if (isTerminalFailureStatus(payment.getStatus())) {
                    paymentSubscriptionService.onPaymentFailed(payment);
                }
            } else {
                if (callbackData.cardId() != null && !callbackData.cardId().isBlank()
                        && "success".equalsIgnoreCase(callbackData.status())) {
                    String redisKey = "card-reg:" + callbackData.cardId();
                    String userIdStr = redisTemplate.opsForValue().get(redisKey);
                    if (userIdStr != null) {
                        Long userId = Long.parseLong(userIdStr);
                        log.info("[Callback] Card-registration callback for cardId={}, userId={}", callbackData.cardId(), userId);
                        upsertCardFromCallback(userId, callbackData);
                        redisTemplate.delete(redisKey);
                        log.info("[Callback] Card saved for userId={}, cardId={}", userId, callbackData.cardId());
                    } else {
                        log.warn("[Callback] No userId found in Redis for cardId={}. Card not saved.", callbackData.cardId());
                    }
                }
            }
        } catch (org.springframework.orm.ObjectOptimisticLockingFailureException e) {
            log.warn("[Callback] Concurrent callback detected for orderId: {}. Another thread already processed it. Ignoring.", callbackData.orderId());
        } catch (jakarta.persistence.OptimisticLockException e) {
            log.warn("[Callback] Concurrent callback detected for orderId: {} (JPA). Another thread already processed it. Ignoring.", callbackData.orderId());
        } catch (Exception e) {
            log.error("[Callback] Exception during callback processing", e);
            throw e;
        }
    }

    public EpointResponse getStatus(String id) {
        Optional<Payment> paymentOpt = findPaymentForEpointStatus(id);

        List<String> queryIds = new java.util.ArrayList<>();
        if (paymentOpt.isPresent()) {
            queryIds.addAll(EpointTransactionIds.lookupCandidates(paymentOpt.get().getTransactionId(), id));
        } else {
            queryIds.addAll(EpointTransactionIds.lookupCandidates(id));
        }
        if (queryIds.isEmpty() && id != null && !id.isBlank()) {
            queryIds.add(id);
        }

        EpointResponse response = null;
        for (String queryId : queryIds) {
            if (queryId == null || queryId.isBlank()) {
                continue;
            }
            try {
                EpointResponse candidate = epointService.getStatus(queryId);
                if (candidate == null) {
                    continue;
                }
                response = candidate;
                if (EpointTransactionIds.isDefinitiveStatus(candidate)) {
                    if (!queryId.equals(paymentOpt.map(Payment::getTransactionId).orElse(id))) {
                        log.info("[StatusSync] Epoint recognized alternate transaction id {} (requested {})",
                                queryId, id);
                    }
                    break;
                }
                log.info("[StatusSync] Epoint get-status for {} returned non-definitive status={}; trying next id",
                        queryId, candidate.status());
            } catch (Exception e) {
                log.warn("[StatusSync] Epoint get-status failed for {}: {}", queryId, e.getMessage());
            }
        }
        if (response == null) {
            throw new IllegalStateException("Epoint get-status returned no response for id " + id);
        }

        if (paymentOpt.isPresent()) {
            Payment payment = paymentOpt.get();
            String oldStatus = payment.getStatus();
            updatePaymentFromEpointResponse(payment, response);
            
            if ("SUCCESS".equalsIgnoreCase(payment.getStatus()) && !"SUCCESS".equalsIgnoreCase(oldStatus)) {
                payment.setCallbackProcessed(true);
                paymentRepository.save(payment);
                assignSubscriptionIfPossible(payment, response, payment.getUserId());
            } else if (isTerminalFailureStatus(payment.getStatus()) && !isTerminalFailureStatus(oldStatus)) {
                paymentRepository.save(payment);
                paymentSubscriptionService.onPaymentFailed(payment);
            } else {
                paymentRepository.save(payment);
            }
        }

        return response;
    }

    public EpointResponse preAuthComplete(EpointPreAuthCompleteRequest request) {
        return epointService.preAuthComplete(request);
    }

    public EpointResponse createWidgetUrl(Long userId, Long packageId, Long optionId, Boolean autoPaymentEnabled) {
        return createWidgetUrl(userId, packageId, optionId, autoPaymentEnabled, false);
    }

    public EpointResponse createWidgetUrl(
            Long userId,
            Long packageId,
            Long optionId,
            Boolean autoPaymentEnabled,
            Boolean isCoinUsed) {
        var quote = subscriptionCheckoutService.quote(userId, packageId, optionId, isCoinUsed, false);
        subscriptionCheckoutService.requireOneMonthForAutoPay(quote, autoPaymentEnabled);
        Double amount = quote.chargeAmountAzn();
        String currency = quote.currency();

        String orderId = java.util.UUID.randomUUID().toString();
        String deviceType = az.fitnest.payment.util.DeviceDetector.detectDeviceType();
        String paymentTypeDescription = Boolean.TRUE.equals(autoPaymentEnabled) ? "Monthly payment" : "One-time payment";
        String description = quote.packageRefDescription()
                + ",device:" + deviceType + ",type:" + paymentTypeDescription;

        if (isFullCoinCover(quote)) {
            return completeFullCoinPayment(userId, orderId, quote, description, "WIDGET_PAYMENT", autoPaymentEnabled);
        }
        validatePaymentRequest(amount, currency);

        if (userId != null) {
            String redisKey = "payment-user:" + orderId;
            redisTemplate.opsForValue().set(redisKey, String.valueOf(userId), 1, java.util.concurrent.TimeUnit.DAYS);
            log.info("[WidgetUrl] Stored userId mapping in Redis for orderId: {}", orderId);
        }

        EpointWidgetRequest request = EpointWidgetRequest.builder()
                .amount(amount)
                .currency(currency != null ? currency : "AZN")
                .orderId(orderId)
                .description(description)
                .autoPaymentEnabled(autoPaymentEnabled)
                .build();

        log.info("[WidgetUrl] (SERVICE) Calling Epoint widget API. userId={}, orderId={}, amount={}, coinsUsed={}",
                userId, orderId, amount, quote.coinsUsed());

        EpointResponse response = epointService.createWidgetUrl(request);

        if ("success".equalsIgnoreCase(response.status())) {
            String widgetUrl = response.widgetUrl();
            String transactionId = response.transaction();
            if (widgetUrl != null && !widgetUrl.isBlank()) {
                int widgetIdx = widgetUrl.indexOf("/widget/");
                if (widgetIdx != -1) {
                    String token = widgetUrl.substring(widgetIdx + "/widget/".length()).trim();
                    int questionIdx = token.indexOf('?');
                    if (questionIdx != -1) {
                        token = token.substring(0, questionIdx);
                    }
                    int hashIdx = token.indexOf('#');
                    if (hashIdx != -1) {
                        token = token.substring(0, hashIdx);
                    }
                    if (token.endsWith("/")) {
                        token = token.substring(0, token.length() - 1);
                    }
                    if (!token.isBlank() && token.matches("\\d+")) {
                        try {
                            transactionId = EpointTransactionIds.fromWidgetToken(token);
                            log.info("[WidgetUrl] Extracted widget token: {}, formatted transactionId: {}", token, transactionId);
                        } catch (Exception e) {
                            log.warn("[WidgetUrl] Failed to format widget token: {}", token, e);
                        }
                    }
                }
            }

            Payment payment = new Payment();
            payment.setProvider("EPOINT");
            payment.setOrderId(orderId);
            payment.setTransactionId(transactionId);
            payment.setAmount(amount);
            payment.setCurrency(currency);
            payment.setStatus("PENDING_USER_ACTION");
            payment.setUserId(userId);
            payment.setDescription(description);
            payment.setType("WIDGET_PAYMENT");
            payment.setAutoPaymentEnabled(autoPaymentEnabled != null ? autoPaymentEnabled : false);
            payment.setRedirectUrl(widgetUrl);
            payment.setCoinsUsed(quote.coinsUsed());
            paymentRepository.save(payment);
            log.info("[WidgetUrl] (SERVICE) Pending payment saved. orderId={}, transactionId={}", orderId, transactionId);

            return EpointResponse.builder()
                    .status(response.status())
                    .transaction(transactionId)
                    .orderId(orderId)
                    .widgetUrl(widgetUrl)
                    .message(response.message())
                    .code(response.code())
                    .build();
        }

        return response;
    }

    /**
     * Black Friday / pre-priced Epoint widget (v3 checkout APPLE_PAY). iOS renders Apple Pay inside a
     * WKWebView on the Epoint widget instead of native create/submit, so v3 needs a widget URL for exactly
     * the amount order-backend resolved (campaign + FitCoin). {@link #createWidgetUrl(Long, Long, Long, Boolean, Boolean)}
     * re-quotes from the list price and would charge without the BF discount, hence this variant skips
     * subscriptionCheckoutService.quote and trusts the caller's orderId/amount/description. The legacy REST
     * widget-url path is intentionally left untouched.
     *
     * @param description package ref (packageId/optionId/campaignId) so renewal/assignment can parse it
     */
    @Transactional
    public EpointResponse createWidgetUrlPrePriced(
            Long userId, String orderId, double amount, String currency, String description,
            java.math.BigDecimal coinsUsed, Boolean autoPaymentEnabled) {
        if (orderId == null || orderId.isBlank()) {
            throw new IllegalArgumentException("orderId required for pre-priced widget payment");
        }
        validatePaymentRequest(amount, currency);

        boolean autoPay = Boolean.TRUE.equals(autoPaymentEnabled);
        // Same suffix as createWidgetUrl so downstream parsing/reporting treats both widget rows alike.
        String fullDescription = description
                + ",device:" + az.fitnest.payment.util.DeviceDetector.detectDeviceType()
                + ",type:" + (autoPay ? "Monthly payment" : "One-time payment");

        if (userId != null) {
            // Callback resolves the user from this key when Epoint reports the widget result.
            redisTemplate.opsForValue().set("payment-user:" + orderId, String.valueOf(userId),
                    1, java.util.concurrent.TimeUnit.DAYS);
        }

        EpointWidgetRequest request = EpointWidgetRequest.builder()
                .amount(amount)
                .currency(currency != null ? currency : "AZN")
                .orderId(orderId)
                .description(fullDescription)
                .autoPaymentEnabled(autoPay)
                .build();

        log.info("[WidgetUrl][PrePriced] userId={}, orderId={}, amount={}, coinsUsed={}",
                userId, orderId, amount, coinsUsed);

        EpointResponse response = epointService.createWidgetUrl(request);
        if (!"success".equalsIgnoreCase(response.status())) {
            return response;
        }

        String widgetUrl = response.widgetUrl();
        String transactionId = response.transaction();
        // Same token -> transactionId extraction as createWidgetUrl (widget token is the numeric tail of the URL).
        if (widgetUrl != null && !widgetUrl.isBlank()) {
            int widgetIdx = widgetUrl.indexOf("/widget/");
            if (widgetIdx != -1) {
                String token = widgetUrl.substring(widgetIdx + "/widget/".length()).trim();
                int questionIdx = token.indexOf('?');
                if (questionIdx != -1) {
                    token = token.substring(0, questionIdx);
                }
                int hashIdx = token.indexOf('#');
                if (hashIdx != -1) {
                    token = token.substring(0, hashIdx);
                }
                if (token.endsWith("/")) {
                    token = token.substring(0, token.length() - 1);
                }
                if (!token.isBlank() && token.matches("\\d+")) {
                    try {
                        transactionId = EpointTransactionIds.fromWidgetToken(token);
                    } catch (Exception e) {
                        log.warn("[WidgetUrl][PrePriced] Failed to format widget token: {}", token, e);
                    }
                }
            }
        }

        Payment payment = new Payment();
        payment.setProvider("EPOINT");
        payment.setOrderId(orderId);
        payment.setTransactionId(transactionId);
        payment.setAmount(amount);
        payment.setCurrency(currency);
        payment.setStatus("PENDING_USER_ACTION");
        payment.setUserId(userId);
        payment.setDescription(fullDescription);
        payment.setType("WIDGET_PAYMENT");
        payment.setAutoPaymentEnabled(autoPay);
        payment.setRedirectUrl(widgetUrl);
        payment.setCoinsUsed(coinsUsed != null ? coinsUsed : java.math.BigDecimal.ZERO);
        paymentRepository.save(payment);
        log.info("[WidgetUrl][PrePriced] Pending payment saved. orderId={}, transactionId={}", orderId, transactionId);

        return EpointResponse.builder()
                .status(response.status())
                .transaction(transactionId)
                .orderId(orderId)
                .widgetUrl(widgetUrl)
                .message(response.message())
                .code(response.code())
                .build();
    }

    public EpointResponse createWidgetUrl(EpointWidgetRequest request) {
        return epointService.createWidgetUrl(request);
    }
    public EpointResponse walletStatus() {
        return epointService.walletStatus();
    }
    public EpointResponse createInvoice(EpointInvoiceCreateRequest request) {
        return epointService.createInvoice(request);
    }
    public EpointResponse updateInvoice(EpointInvoiceUpdateRequest request) {
        return epointService.updateInvoice(request);
    }
    public EpointResponse viewInvoice(Long id) {
        return epointService.viewInvoice(id);
    }
    public EpointResponse listInvoices(String type, String order) {
        return epointService.listInvoices(type, order);
    }
    public EpointResponse sendInvoiceSms(Long id, String phone) {
        return epointService.sendInvoiceSms(id, phone);
    }
    public EpointResponse sendInvoiceEmail(Long id, String email) {
        return epointService.sendInvoiceEmail(id, email);
    }
    public EpointResponse heartbeat() {
        return epointService.heartbeat();
    }

    private void updatePaymentFromEpointResponse(Payment payment, EpointResponse response) {
        String newStatus = response.status() != null ? response.status().toUpperCase() : payment.getStatus();

        if (("FAILED".equalsIgnoreCase(newStatus) || "ERROR".equalsIgnoreCase(newStatus) || "SERVER_ERROR".equalsIgnoreCase(newStatus))
                && ("PENDING".equals(payment.getStatus()) || "PENDING_USER_ACTION".equals(payment.getStatus()) || "PENDING_3DS".equals(payment.getStatus()) || "NEW".equals(payment.getStatus()))) {

            boolean hasAttempt = EpointTransactionIds.hasBankAttempt(response);

            if (!hasAttempt) {
                java.time.Instant thirtyMinutesAgo = java.time.Instant.now().minus(30, java.time.temporal.ChronoUnit.MINUTES);
                if (payment.getCreatedDate() != null && payment.getCreatedDate().atZone(java.time.ZoneId.systemDefault()).toInstant().isBefore(thirtyMinutesAgo)) {
                    log.info("[StatusSync] Epoint returned error/failed status and no attempt, but payment is older than 30 minutes. Marking as FAILED.");
                    newStatus = "FAILED";
                } else {
                    log.info("[StatusSync] Epoint returned error/failed/server_error status but no transaction attempt detected. Retaining pending status: {}", payment.getStatus());
                    newStatus = payment.getStatus();
                }
            }
        }

        payment.setStatus(newStatus);
        if (response.transaction() != null && !response.transaction().isBlank()) {
            payment.setTransactionId(
                    EpointTransactionIds.preferredStoredId(payment.getTransactionId(), response.transaction()));
        }
        copyIfPresent(response.bankTransaction(), payment::setBankTransaction);
        copyIfPresent(response.rrn(), payment::setRrn);
        if (response.cardMask() != null && !response.cardMask().isBlank()) {
            payment.setCardMask(CardMaskUtil.toLast4(response.cardMask()));
        }
        copyIfPresent(response.cardName(), payment::setCardName);
        copyIfPresent(response.message(), payment::setMessage);
        copyIfPresent(response.code(), payment::setCode);
        copyIfPresent(response.bankResponse(), payment::setBankResponse);
        copyIfPresent(response.operationCode(), payment::setOperationCode);
        copyIfPresent(response.cardId(), payment::setCardId);
        if (response.orderId() != null && !response.orderId().isBlank()
                && (payment.getOrderId() == null || payment.getOrderId().isBlank())) {
            payment.setOrderId(response.orderId());
        }
    }

    private static void copyIfPresent(String value, java.util.function.Consumer<String> setter) {
        if (value != null && !value.isBlank()) {
            setter.accept(value);
        }
    }

    private Payment saveRedirectPayment(EpointResponse response, String orderId, Double amount, String currency, Long userId, String description, Boolean autoPaymentEnabled) {
        if ("success".equalsIgnoreCase(response.status())) {
            Payment payment = new Payment();
            payment.setProvider("EPOINT");
            payment.setOrderId(orderId);
            payment.setTransactionId(response.transaction());
            payment.setAmount(amount);
            payment.setCurrency(currency);
            payment.setStatus("PENDING_USER_ACTION");
            payment.setUserId(userId);
            payment.setDescription(description);
            payment.setRedirectUrl(response.redirectUrl());
            payment.setCardMask(CardMaskUtil.toLast4(response.cardMask()));
            payment.setCardName(response.cardName());
            payment.setRrn(response.rrn());
            payment.setBankTransaction(response.bankTransaction());
            payment.setMessage(response.message());
            payment.setType("PAYMENT");
            payment.setAutoPaymentEnabled(autoPaymentEnabled != null ? autoPaymentEnabled : false);
            return paymentRepository.save(payment);
        }
        return null;
    }

    private Payment saveRedirectPayment(EpointResponse response, String orderId, Double amount, String currency) {
        return saveRedirectPayment(response, orderId, amount, currency, null, null, false);
    }

    private Payment saveDirectPayment(EpointResponse response, String orderId, Double amount, String currency, Long userId, String description, Boolean autoPaymentEnabled) {
        Payment payment = new Payment();
        payment.setProvider("EPOINT");
        payment.setOrderId(orderId);
        payment.setTransactionId(response.transaction());
        payment.setAmount(amount);
        payment.setCurrency(currency);
        payment.setStatus(response.status() != null ? response.status().toUpperCase() : "UNKNOWN");
        payment.setUserId(userId);
        payment.setDescription(description);
        payment.setCardMask(CardMaskUtil.toLast4(response.cardMask()));
        payment.setCardName(response.cardName());
        payment.setRrn(response.rrn());
        payment.setBankTransaction(response.bankTransaction());
        payment.setBankResponse(response.bankResponse());
        payment.setOperationCode(response.operationCode());
        payment.setCode(response.code());
        payment.setMessage(response.message());
        payment.setCallbackProcessed(true);
        payment.setType("PAYMENT");
        payment.setAutoPaymentEnabled(autoPaymentEnabled != null ? autoPaymentEnabled : false);
        return paymentRepository.save(payment);
    }

    private Payment saveDirectPayment(EpointResponse response, String orderId, Double amount, String currency) {
        return saveDirectPayment(response, orderId, amount, currency, null, null, false);
    }

    private EpointResponse buildResponseFromPayment(Payment payment) {
        return EpointResponse.builder()
                .status(mapInternalStatusToExternalStatus(payment.getStatus()))
                .transaction(payment.getTransactionId())
                .orderId(payment.getOrderId())
                .redirectUrl(payment.getRedirectUrl())
                .bankTransaction(payment.getBankTransaction())
                .bankResponse(payment.getBankResponse())
                .operationCode(payment.getOperationCode())
                .rrn(payment.getRrn())
                .cardName(payment.getCardName())
                .cardMask(CardMaskUtil.toLast4(payment.getCardMask()))
                .amount(payment.getAmount())
                .splitAmount(null)
                .cardId(payment.getCardId())
                .widgetUrl(null)
                .message(payment.getMessage())
                .code(payment.getCode())
                .otherAttr(null)
                .build();
    }

    private String mapInternalStatusToExternalStatus(String internalStatus) {
        if (internalStatus == null) {
            return null;
        }

        switch (internalStatus.toUpperCase()) {
            case "PENDING_USER_ACTION":
                return "new";

            case "SUCCESS":
                return "success";

            case "FAILED":
            case "ERROR":
            case "SERVER_ERROR":
                return internalStatus.toLowerCase();

            case "RETURNED":
            case "REFUNDED":
                return internalStatus.toLowerCase();

            default:
                return internalStatus.toLowerCase();
        }
    }

    private void upsertCardFromCallback(Long userId, EpointResponse callbackData) {
        log.info("[CardSave] (ENTRY) upsertCardFromCallback: userId={}, cardId={}, cardMask={}, cardName={}, callbackData={}", userId, callbackData.cardId(), callbackData.cardMask(), callbackData.cardName(), callbackData);

        if (callbackData.cardId() == null || callbackData.cardId().isBlank()) {
            log.warn("[CardSave] No cardId in callbackData, skipping card save.");
            return;
        }

        java.util.Map<String, String> bankRespMap = new java.util.HashMap<>();
        if (callbackData.bankResponse() != null) {
            String[] lines = callbackData.bankResponse().split("\\n");
            for (String line : lines) {
                int idx = line.indexOf(":");
                if (idx > 0) {
                    String key = line.substring(0, idx).trim();
                    String value = line.substring(idx + 1).trim();
                    bankRespMap.put(key, value);
                }
            }
        }

        java.util.function.BiFunction<String, String, String> getField = (direct, key) -> {
            if (direct != null && !direct.isBlank()) return direct;
            return bankRespMap.getOrDefault(key, null);
        };

        Optional<UserCard> existingCard = userCardRepository.findByUserIdAndCardId(userId, callbackData.cardId());

        if (existingCard.isPresent()) {
            UserCard card = existingCard.get();
            String existingMask = CardMaskUtil.toLast4(card.getCardMask());
            String incomingMask = CardMaskUtil.toLast4(callbackData.cardMask());
            if (incomingMask != null && existingMask != null && !existingMask.equals(incomingMask)) {
                log.warn("[CardSave] Card mask mismatch for cardId {}: existing={}, new={}. Skipping update.",
                        callbackData.cardId(), existingMask, incomingMask);
                return;
            }
            card.setCardName(getField.apply(callbackData.cardName(), "CARDNAME"));
            card.setBankTransaction(callbackData.bankTransaction());
            card.setOperationCode(callbackData.operationCode());
            card.setRrn(getField.apply(callbackData.rrn(), "RRN"));
            card.setApprovalCode(getField.apply(callbackData.approvalCode(), "APPROVAL_CODE"));
            card.setCardNumber(CardMaskUtil.toLast4(getField.apply(callbackData.cardNumber(), "CARD_NUMBER")));
            card.setReccPmntId(getField.apply(callbackData.reccPmntId(), "RECC_PMNT_ID"));
            if (incomingMask != null && !incomingMask.isBlank()) {
                card.setCardMask(incomingMask);
            }
            userCardRepository.save(card);
            log.info("[CardSave] Updated existing card {} for user {}", callbackData.cardId(), userId);
        } else {
            String incomingMask = CardMaskUtil.toLast4(callbackData.cardMask());
            boolean duplicateCard = userCardRepository.findAllByUserId(userId).stream()
                    .anyMatch(card -> {
                        String stored = CardMaskUtil.toLast4(card.getCardMask());
                        return stored != null && stored.equals(incomingMask)
                                && java.util.Objects.equals(card.getCardName(), callbackData.cardName());
                    });

            if (duplicateCard) {
                log.warn("[CardSave] Duplicate card detected for user {} with cardMask {}. Skipping save.", userId, incomingMask);
                return;
            }

            UserCard userCard = UserCard.builder()
                    .userId(userId)
                    .cardId(callbackData.cardId())
                    .cardMask(incomingMask != null ? incomingMask : CardMaskUtil.EMPTY_DISPLAY)
                    .cardName(getField.apply(callbackData.cardName(), "CARDNAME"))
                    .brand(CardBrandDetector.detectBrand(callbackData.cardMask()))
                    .bankTransaction(callbackData.bankTransaction())
                    .operationCode(callbackData.operationCode())
                    .rrn(getField.apply(callbackData.rrn(), "RRN"))
                    .approvalCode(getField.apply(callbackData.approvalCode(), "APPROVAL_CODE"))
                    .cardNumber(CardMaskUtil.toLast4(getField.apply(callbackData.cardNumber(), "CARD_NUMBER")))
                    .reccPmntId(getField.apply(callbackData.reccPmntId(), "RECC_PMNT_ID"))
                    .build();
            userCardRepository.save(userCard);
            log.info("[CardSave] Created new card {} for user {}", callbackData.cardId(), userId);
        }
        paymentOutboxService.recordCardRegistered(userId, callbackData.cardId(),
                CardMaskUtil.toLast4(callbackData.cardMask()));
    }

    private static boolean isTerminalFailureStatus(String status) {
        if (status == null) {
            return false;
        }
        return "FAILED".equalsIgnoreCase(status)
                || "ERROR".equalsIgnoreCase(status)
                || "SERVER_ERROR".equalsIgnoreCase(status);
    }

    private Optional<Payment> findPaymentForEpointCallback(EpointResponse callbackData) {
        if (callbackData == null) {
            return Optional.empty();
        }
        if (callbackData.orderId() != null && !callbackData.orderId().isBlank()) {
            Optional<Payment> byOrder = paymentRepository.findByOrderId(callbackData.orderId());
            if (byOrder.isPresent()) {
                return byOrder;
            }
        }
        for (String candidate : EpointTransactionIds.lookupCandidates(callbackData.transaction())) {
            Optional<Payment> byTransaction = paymentRepository.findByTransactionIdForUpdate(candidate);
            if (byTransaction.isPresent()) {
                if (!candidate.equals(callbackData.transaction())) {
                    log.info("[Callback] Matched payment via alternate transaction id {} (callback transaction={})",
                            candidate, callbackData.transaction());
                }
                return byTransaction;
            }
        }
        return Optional.empty();
    }

    private Optional<Payment> findPaymentForEpointStatus(String id) {
        Optional<Payment> paymentOpt = paymentRepository.findByOrderId(id)
                .or(() -> paymentRepository.findByTransactionId(id));
        if (paymentOpt.isPresent()) {
            return paymentOpt;
        }
        for (String candidate : EpointTransactionIds.lookupCandidates(id)) {
            paymentOpt = paymentRepository.findByTransactionId(candidate);
            if (paymentOpt.isPresent()) {
                return paymentOpt;
            }
        }
        return Optional.empty();
    }

    private static boolean amountsMismatch(Double expected, Double actual) {
        if (expected == null || actual == null) {
            return false;
        }
        java.math.BigDecimal left = java.math.BigDecimal.valueOf(expected).setScale(2, java.math.RoundingMode.HALF_UP);
        java.math.BigDecimal right = java.math.BigDecimal.valueOf(actual).setScale(2, java.math.RoundingMode.HALF_UP);
        return left.compareTo(right) != 0;
    }

    private String generateIdempotencyKey(String operation, String orderId, Long userId) {
        return String.format("%s:%s:%s", operation, orderId, userId != null ? userId : "guest");
    }

    private String generateCardRegistrationKey(Long userId) {
        long timestampWindow = Instant.now().getEpochSecond() / 300;
        return String.format("card-registration:%s:%d",
                userId != null ? userId : "guest",
                timestampWindow);
    }

    public String getSuccessRedirectUrl() {
        return epointProperties.getSuccessRedirectUrl();
    }

    public String getSuccessRedirectUrl(String id) {
        try {
            log.info("[Redirection] Syncing Epoint status before success redirect for id={}", id);
            getStatus(id);
        } catch (Exception e) {
            log.warn("[Redirection] Failed to sync Epoint status before success redirect for id={}", id, e);
        }
        String redisKey = "payment-redirect:success:" + id;
        String targetUrl = redisTemplate.opsForValue().get(redisKey);
        if (targetUrl != null) {
            redisTemplate.delete(redisKey);
            log.info("[Redirection] Found cached success URL for key {}: {}", redisKey, targetUrl);
            return targetUrl;
        }
        log.warn("[Redirection] No cached success URL for key {}, falling back to default", redisKey);
        return epointProperties.getSuccessRedirectUrl();
    }

    public String getErrorRedirectUrl() {
        return epointProperties.getErrorRedirectUrl();
    }

    public String getErrorRedirectUrl(String id) {
        String redisKey = "payment-redirect:error:" + id;
        String targetUrl = redisTemplate.opsForValue().get(redisKey);
        if (targetUrl == null) {
            targetUrl = epointProperties.getErrorRedirectUrl();
        } else {
            redisTemplate.delete(redisKey);
        }

        String transactionId = null;
        String bankCode = null;

        // Try to find in database by orderId or transactionId
        Optional<Payment> optionalPayment = paymentRepository.findByOrderId(id);
        if (optionalPayment.isEmpty()) {
            optionalPayment = paymentRepository.findByTransactionId(id);
        }

        if (optionalPayment.isPresent()) {
            Payment payment = optionalPayment.get();
            transactionId = payment.getTransactionId();
            bankCode = extractBankCode(payment.getBankResponse(), payment.getCode());
        }

        // If not found in DB or if it's a card registration
        if (transactionId == null) {
            String regTxKey = "registration-tx:" + id;
            transactionId = redisTemplate.opsForValue().get(regTxKey);
            if (transactionId != null) {
                redisTemplate.delete(regTxKey);
            }
        }

        // If we have a transaction ID but don't have a bank code yet (or need live check)
        if (bankCode == null && transactionId != null && !transactionId.isBlank()) {
            try {
                log.info("[Redirection] Querying Epoint getStatus for transactionId: {}", transactionId);
                EpointResponse statusResponse = epointService.getStatus(transactionId);
                if (statusResponse != null) {
                    bankCode = extractBankCode(statusResponse.bankResponse(), statusResponse.code());
                    log.info("[Redirection] Epoint status query returned bankCode: {}", bankCode);
                    
                    // Also update payment in DB if it exists
                    if (optionalPayment.isPresent()) {
                        Payment payment = optionalPayment.get();
                        updatePaymentFromEpointResponse(payment, statusResponse);
                        paymentRepository.save(payment);
                    }
                }
            } catch (Exception e) {
                log.error("[Redirection] Failed to query Epoint getStatus for transactionId: {}", transactionId, e);
            }
        }

        String azMessage = az.fitnest.payment.util.EpointBankResponseCodes.getMessage(bankCode);
        log.info("[Redirection] Resolved bankCode: {} -> {}", bankCode, azMessage);

        try {
            String encodedReason = java.net.URLEncoder.encode(azMessage, java.nio.charset.StandardCharsets.UTF_8.toString());
            if (targetUrl.contains("?")) {
                targetUrl = targetUrl + "&reason=" + encodedReason;
            } else {
                targetUrl = targetUrl + "?reason=" + encodedReason;
            }
        } catch (Exception e) {
            log.error("[Redirection] Failed to url-encode error reason: {}", azMessage, e);
        }

        log.info("[Redirection] Final error redirect URL: {}", targetUrl);
        return targetUrl;
    }

    private String extractBankCode(String bankResponseRaw, String code) {
        if (bankResponseRaw != null && !bankResponseRaw.isBlank()) {
            String[] lines = bankResponseRaw.split("[\\r\\n]+");
            for (String line : lines) {
                int idx = line.indexOf(":");
                if (idx > 0) {
                    String key = line.substring(0, idx).trim();
                    String value = line.substring(idx + 1).trim();
                    if ("RESP_CODE".equalsIgnoreCase(key)) {
                        return value;
                    }
                }
            }
        }
        if (code != null && !code.isBlank()) {
            return code;
        }
        return null;
    }

    public String getPublicKey() {
        return epointProperties.getPublicKey();
    }

    private void assignSubscriptionIfPossible(Payment payment, EpointResponse callbackData, Long userId) {
        String fallbackAttr = callbackData != null ? callbackData.otherAttr() : null;
        paymentSubscriptionService.assignFromPaymentDescription(payment, userId, fallbackAttr);
    }

    public EpointResponse initiatePayment(Long userId, Long packageId, Long optionId, Boolean autoPaymentEnabled) {
        return initiatePayment(userId, packageId, optionId, autoPaymentEnabled, false);
    }

    public EpointResponse initiatePayment(Long userId, Long packageId, Long optionId, Boolean autoPaymentEnabled, Boolean isCoinUsed) {
        var quote = subscriptionCheckoutService.quote(userId, packageId, optionId, isCoinUsed, false);
        subscriptionCheckoutService.requireOneMonthForAutoPay(quote, autoPaymentEnabled);
        String orderId = java.util.UUID.randomUUID().toString();
        String description = PaymentPackageRef.appendToDescription(
                Boolean.TRUE.equals(autoPaymentEnabled) ? "Fitness package monthly payment" : "Fitness package payment",
                packageId,
                optionId);
        if (isFullCoinCover(quote)) {
            return completeFullCoinPayment(userId, orderId, quote, description, "PAYMENT", autoPaymentEnabled);
        }
        validatePaymentRequest(quote.chargeAmountAzn(), quote.currency());
        EpointPaymentRequest request = EpointPaymentRequest.builder()
                .currency(quote.currency())
                .amount(quote.chargeAmountAzn())
                .language("az")
                .orderId(orderId)
                .description(description)
                .isInstallment(0)
                .refund(0)
                .otherAttr(quote.packageRefDescription())
                .autoPaymentEnabled(autoPaymentEnabled)
                .build();
        EpointResponse response = initiatePayment(request, userId);
        paymentRepository.findByOrderId(orderId).ifPresent(payment -> {
            payment.setCoinsUsed(quote.coinsUsed());
            payment.setDescription(description);
            paymentRepository.save(payment);
        });
        return response;
    }

    public EpointResponse initiatePayment(Long userId, Long packageId, Long optionId) {
        return initiatePayment(userId, packageId, optionId, false);
    }

    private static String getOtherAttrValue(String otherAttr, String key) {
        if (otherAttr == null || otherAttr.isBlank()) return null;
        String[] pairs = otherAttr.split(",");
        for (String pair : pairs) {
            String[] kv = pair.split(":", 2);
            if (kv.length == 2 && kv[0].trim().equals(key)) {
                return kv[1].trim();
            }
        }
        return null;
    }

    public EpointTokenResponse createGooglePayPayment(Long userId, Long packageId, Long optionId) {
        return createGooglePayPayment(userId, packageId, optionId, false);
    }

    public EpointTokenResponse createGooglePayPayment(Long userId, Long packageId, Long optionId, Boolean isCoinUsed) {
        log.info("[GooglePayCreate] (SERVICE) userId={}, packageId={}, optionId={}, isCoinUsed={}",
                userId, packageId, optionId, isCoinUsed);

        var quote = subscriptionCheckoutService.quote(userId, packageId, optionId, isCoinUsed);
        Double amount = quote.chargeAmountAzn();
        String currency = quote.currency();
        validatePaymentRequest(amount, currency);

        String orderId = java.util.UUID.randomUUID().toString();
        String description = quote.packageRefDescription();

        EpointTokenRequest tokenRequest = EpointTokenRequest.builder()
                .publicKey(epointProperties.getPublicKey())
                .amount(amount)
                .currency(currency != null ? currency : "AZN")
                .language("az")
                .orderId(orderId)
                .description(description)
                .build();

        // Call Epoint's /token/payment endpoint using the overloaded generic postSigned
        EpointTokenResponse tokenResponse = httpClient.postSigned("/token/payment", tokenRequest, EpointTokenResponse.class);
        log.info("[GooglePayCreate] (SERVICE) Epoint token response: status={}, transaction={}, id={}, message={}",
                tokenResponse.status(), tokenResponse.transaction(), tokenResponse.id(), tokenResponse.message());

        boolean isSuccess = "success".equalsIgnoreCase(tokenResponse.status())
                || (tokenResponse.status() == null && tokenResponse.getPaymentId() != null);
        if (!isSuccess) {
            log.error("[GooglePayCreate] Failed to create payment token. Status: {}, Message: {}", tokenResponse.status(), tokenResponse.message());
            throw new RuntimeException("Epoint token creation failed: " + tokenResponse.message());
        }

        // Store initial pending payment in local database
        Payment payment = new Payment();
        payment.setProvider("EPOINT");
        payment.setOrderId(orderId);
        payment.setTransactionId(tokenResponse.getPaymentId());
        payment.setAmount(amount);
        payment.setCurrency(currency);
        payment.setStatus("PENDING");
        payment.setUserId(userId);
        payment.setDescription(description);
        payment.setType("GOOGLE_PAY");
        payment.setAutoPaymentEnabled(false);
        payment.setCoinsUsed(quote.coinsUsed());
        paymentRepository.save(payment);
        log.info("[GooglePayCreate] Saved pending payment orderId={}, transactionId={}, coinsUsed={}",
                orderId, tokenResponse.getPaymentId(), quote.coinsUsed());

        return tokenResponse;
    }

    public GooglePaySubmitResponse submitGooglePayPayment(Long userId, GooglePaySubmitRequest request) {
        log.info("[GooglePaySubmit] (SERVICE) userId={}, paymentId={}, tokenLength={}",
                userId, request.paymentId(), request.token() != null ? request.token().length() : 0);

        Payment payment = paymentRepository.findByTransactionId(request.paymentId())
                .orElseThrow(() -> new IllegalArgumentException("Payment not found for transaction/paymentId: " + request.paymentId()));

        // Ensure user is the owner of the payment
        if (payment.getUserId() != null && !payment.getUserId().equals(userId)) {
            log.error("[GooglePaySubmit] User mismatch. Payment userId={}, Request userId={}", payment.getUserId(), userId);
            throw new SecurityException("Unauthorized access to payment");
        }

        // Populate user ID if not set
        if (payment.getUserId() == null) {
            payment.setUserId(userId);
        }

        // 1. Build billing contact
        String customerEmail = "";
        if (userId != null) {
            var userResp = userGrpcClient.getUser(userId);
            if (userResp != null && userResp.getEmail() != null) {
                customerEmail = userResp.getEmail();
            }
        }

        GooglePaySubmitRequest.BillingAddress addr = request.billingAddress();
        StringBuilder addressBuilder = new StringBuilder();
        if (addr.address1() != null && !addr.address1().isBlank()) {
            addressBuilder.append(addr.address1().trim());
        }
        if (addr.address2() != null && !addr.address2().isBlank()) {
            if (addressBuilder.length() > 0) addressBuilder.append(", ");
            addressBuilder.append(addr.address2().trim());
        }
        if (addr.locality() != null && !addr.locality().isBlank()) {
            if (addressBuilder.length() > 0) addressBuilder.append(", ");
            addressBuilder.append(addr.locality().trim());
        }
        if (addr.postalCode() != null && !addr.postalCode().isBlank()) {
            if (addressBuilder.length() > 0) addressBuilder.append(", ");
            addressBuilder.append(addr.postalCode().trim());
        }
        if (addr.countryCode() != null && !addr.countryCode().isBlank()) {
            if (addressBuilder.length() > 0) addressBuilder.append(", ");
            addressBuilder.append(addr.countryCode().trim());
        }
        String fullAddress = addressBuilder.toString();

        EpointTokenPaymentRequest.BillingContact contact = new EpointTokenPaymentRequest.BillingContact(
            customerEmail,
            addr.phoneNumber() != null ? addr.phoneNumber() : "",
            addr.name() != null ? addr.name() : "",
            fullAddress
        );

        // 2. Base64 encode the Google Pay token string
        String base64Token = java.util.Base64.getEncoder().encodeToString(request.token().getBytes(java.nio.charset.StandardCharsets.UTF_8));

        // 3. Prepare payload for Epoint /token/google/pay endpoint
        EpointTokenPaymentRequest epointReq = EpointTokenPaymentRequest.builder()
                .publicKey(epointProperties.getPublicKey())
                .id(request.paymentId())
                .token(base64Token)
                .billingContact(contact)
                .currency(payment.getCurrency() != null ? payment.getCurrency() : "AZN")
                .language("az")
                .build();

        // 4. Send signed request to Epoint /token/google/pay
        EpointResponse response = httpClient.postSigned("/token/google/pay", epointReq);
        log.info("[GooglePaySubmit] (SERVICE) Epoint response: status={}, transaction={}, redirectUrl={}",
                response.status(), response.transaction(), response.redirectUrl());

        // 5. Update local payment status
        updatePaymentFromEpointResponse(payment, response);

        String responseStatus = response.status() != null ? response.status().toLowerCase() : "error";

        if ("success".equals(responseStatus)) {
            payment.setStatus("SUCCESS");
            payment.setCallbackProcessed(true);
            paymentRepository.save(payment);

            // Assign subscription
            assignSubscriptionIfPossible(payment, response, userId);

            return new GooglePaySubmitResponse("success", null);

        } else if ("3ds".equals(responseStatus)) {
            payment.setStatus("PENDING_3DS");
            payment.setRedirectUrl(response.redirectUrl());
            paymentRepository.save(payment);

            return new GooglePaySubmitResponse("3ds", response.redirectUrl());

        } else {
            payment.setStatus("FAILED");
            paymentRepository.save(payment);
            paymentSubscriptionService.onPaymentFailed(payment);

            return new GooglePaySubmitResponse("error", null);
        }
    }

    public EpointTokenResponse createApplePayPayment(Long userId, Long packageId, Long optionId) {
        return createApplePayPayment(userId, packageId, optionId, false);
    }

    public EpointTokenResponse createApplePayPayment(Long userId, Long packageId, Long optionId, Boolean isCoinUsed) {
        log.info("[ApplePayCreate] (SERVICE) userId={}, packageId={}, optionId={}, isCoinUsed={}",
                userId, packageId, optionId, isCoinUsed);

        var quote = subscriptionCheckoutService.quote(userId, packageId, optionId, isCoinUsed);
        Double amount = quote.chargeAmountAzn();
        String currency = quote.currency();
        validatePaymentRequest(amount, currency);

        String orderId = java.util.UUID.randomUUID().toString();
        String description = quote.packageRefDescription();

        EpointTokenRequest tokenRequest = EpointTokenRequest.builder()
                .publicKey(epointProperties.getPublicKey())
                .amount(amount)
                .currency(currency != null ? currency : "AZN")
                .language("az")
                .orderId(orderId)
                .description(description)
                .build();

        // Call Epoint's /token/payment endpoint using the overloaded generic postSigned
        EpointTokenResponse tokenResponse = httpClient.postSigned("/token/payment", tokenRequest, EpointTokenResponse.class);
        log.info("[ApplePayCreate] (SERVICE) Epoint token response: status={}, transaction={}, id={}, message={}",
                tokenResponse.status(), tokenResponse.transaction(), tokenResponse.id(), tokenResponse.message());

        boolean isSuccess = "success".equalsIgnoreCase(tokenResponse.status())
                || (tokenResponse.status() == null && tokenResponse.getPaymentId() != null);
        if (!isSuccess) {
            log.error("[ApplePayCreate] Failed to create payment token. Status: {}, Message: {}", tokenResponse.status(), tokenResponse.message());
            throw new RuntimeException("Epoint token creation failed: " + tokenResponse.message());
        }

        // Store initial pending payment in local database
        Payment payment = new Payment();
        payment.setProvider("EPOINT");
        payment.setOrderId(orderId);
        payment.setTransactionId(tokenResponse.getPaymentId());
        payment.setAmount(amount);
        payment.setCurrency(currency);
        payment.setStatus("PENDING");
        payment.setUserId(userId);
        payment.setDescription(description);
        payment.setType("APPLE_PAY");
        payment.setAutoPaymentEnabled(false);
        payment.setCoinsUsed(quote.coinsUsed());
        paymentRepository.save(payment);
        log.info("[ApplePayCreate] Saved pending payment orderId={}, transactionId={}, coinsUsed={}",
                orderId, tokenResponse.getPaymentId(), quote.coinsUsed());

        return tokenResponse;
    }

    /**
     * Black Friday / pre-priced Apple Pay create (v3 checkout). Unlike {@link #createApplePayPayment}, this
     * never calls subscriptionCheckoutService.quote: that re-prices from the list price and would charge the
     * user without the campaign discount. order-backend already resolved campaign + FitCoin, so the Epoint
     * token is created for exactly {@code amount}, and the existing submit endpoint then charges that token.
     * The legacy method is intentionally left untouched (non-BF behavior must not change).
     *
     * @return Epoint token response; its paymentId is what mobile passes to /api/v2/payment/apple-pay/submit
     */
    @Transactional
    public EpointTokenResponse createApplePayPaymentPrePriced(
            Long userId, Long packageId, Long optionId, double amount, String currency,
            String clientOrderId, String campaignId, java.math.BigDecimal coinsUsed) {
        if (clientOrderId == null || clientOrderId.isBlank()) {
            throw new IllegalArgumentException("clientOrderId required for Apple Pay pre-priced payment");
        }
        if (packageId == null || optionId == null) {
            throw new IllegalArgumentException("packageId/optionId required for Apple Pay pre-priced payment");
        }
        validatePaymentRequest(amount, currency);

        // Same description format as the quote path so renewal/subscription assignment can parse the ref.
        String description = PaymentPackageRef.encode(packageId, optionId, campaignId);
        log.info("[ApplePayCreate][PrePriced] userId={}, orderId={}, amount={}, campaignId={}",
                userId, clientOrderId, amount, campaignId);

        EpointTokenRequest tokenRequest = EpointTokenRequest.builder()
                .publicKey(epointProperties.getPublicKey())
                .amount(amount)
                .currency(currency)
                .language("az")
                .orderId(clientOrderId)
                .description(description)
                .build();

        EpointTokenResponse tokenResponse = httpClient.postSigned("/token/payment", tokenRequest, EpointTokenResponse.class);
        boolean isSuccess = "success".equalsIgnoreCase(tokenResponse.status())
                || (tokenResponse.status() == null && tokenResponse.getPaymentId() != null);
        if (!isSuccess) {
            log.error("[ApplePayCreate][PrePriced] Token creation failed. Status: {}, Message: {}",
                    tokenResponse.status(), tokenResponse.message());
            throw new RuntimeException("Epoint token creation failed: " + tokenResponse.message());
        }

        Payment payment = new Payment();
        payment.setProvider("EPOINT");
        payment.setOrderId(clientOrderId);
        // submitApplePayPayment looks the payment up by this id.
        payment.setTransactionId(tokenResponse.getPaymentId());
        payment.setAmount(amount);
        payment.setCurrency(currency);
        payment.setStatus("PENDING");
        payment.setUserId(userId);
        payment.setDescription(description);
        payment.setType("APPLE_PAY");
        payment.setAutoPaymentEnabled(false);
        payment.setCoinsUsed(coinsUsed != null ? coinsUsed : java.math.BigDecimal.ZERO);
        paymentRepository.save(payment);
        return tokenResponse;
    }

    /**
     * Black Friday / pre-priced Google Pay create (v3 checkout); mirrors {@link #createApplePayPaymentPrePriced}.
     * {@link #createGooglePayPayment} re-quotes from the list price and would drop the campaign discount, so
     * this variant trusts the amount order-backend already resolved (campaign + FitCoin). The legacy
     * google-pay/create path is intentionally left untouched.
     *
     * @return Epoint token response; its paymentId is what mobile passes to /api/v2/payment/google-pay/submit
     */
    @Transactional
    public EpointTokenResponse createGooglePayPaymentPrePriced(
            Long userId, Long packageId, Long optionId, double amount, String currency,
            String clientOrderId, String campaignId, java.math.BigDecimal coinsUsed) {
        if (clientOrderId == null || clientOrderId.isBlank()) {
            throw new IllegalArgumentException("clientOrderId required for Google Pay pre-priced payment");
        }
        if (packageId == null || optionId == null) {
            throw new IllegalArgumentException("packageId/optionId required for Google Pay pre-priced payment");
        }
        validatePaymentRequest(amount, currency);

        // Same description format as the quote path so renewal/subscription assignment can parse the ref.
        String description = PaymentPackageRef.encode(packageId, optionId, campaignId);
        log.info("[GooglePayCreate][PrePriced] userId={}, orderId={}, amount={}, campaignId={}",
                userId, clientOrderId, amount, campaignId);

        EpointTokenRequest tokenRequest = EpointTokenRequest.builder()
                .publicKey(epointProperties.getPublicKey())
                .amount(amount)
                .currency(currency)
                .language("az")
                .orderId(clientOrderId)
                .description(description)
                .build();

        EpointTokenResponse tokenResponse = httpClient.postSigned("/token/payment", tokenRequest, EpointTokenResponse.class);
        boolean isSuccess = "success".equalsIgnoreCase(tokenResponse.status())
                || (tokenResponse.status() == null && tokenResponse.getPaymentId() != null);
        if (!isSuccess) {
            log.error("[GooglePayCreate][PrePriced] Token creation failed. Status: {}, Message: {}",
                    tokenResponse.status(), tokenResponse.message());
            throw new RuntimeException("Epoint token creation failed: " + tokenResponse.message());
        }

        Payment payment = new Payment();
        payment.setProvider("EPOINT");
        payment.setOrderId(clientOrderId);
        // submitGooglePayPayment looks the payment up by this id.
        payment.setTransactionId(tokenResponse.getPaymentId());
        payment.setAmount(amount);
        payment.setCurrency(currency);
        payment.setStatus("PENDING");
        payment.setUserId(userId);
        payment.setDescription(description);
        payment.setType("GOOGLE_PAY");
        payment.setAutoPaymentEnabled(false);
        payment.setCoinsUsed(coinsUsed != null ? coinsUsed : java.math.BigDecimal.ZERO);
        paymentRepository.save(payment);
        return tokenResponse;
    }

    public ApplePaySubmitResponse submitApplePayPayment(Long userId, ApplePaySubmitRequest request) {
        log.info("[ApplePaySubmit] (SERVICE) userId={}, paymentId={}, tokenLength={}",
                userId, request.paymentId(), request.token() != null ? request.token().length() : 0);

        Payment payment = paymentRepository.findByTransactionId(request.paymentId())
                .orElseThrow(() -> new IllegalArgumentException("Payment not found for transaction/paymentId: " + request.paymentId()));

        // Ensure user is the owner of the payment
        if (payment.getUserId() != null && !payment.getUserId().equals(userId)) {
            log.error("[ApplePaySubmit] User mismatch. Payment userId={}, Request userId={}", payment.getUserId(), userId);
            throw new SecurityException("Unauthorized access to payment");
        }

        // Populate user ID if not set
        if (payment.getUserId() == null) {
            payment.setUserId(userId);
        }

        // 2. Base64 encode the Apple Pay token string
        String base64Token = java.util.Base64.getEncoder().encodeToString(request.token().getBytes(java.nio.charset.StandardCharsets.UTF_8));

        // 3. Prepare payload for Epoint /token/apple/pay endpoint using direct billingContact map
        EpointAppleTokenPaymentRequest epointReq = EpointAppleTokenPaymentRequest.builder()
                .publicKey(epointProperties.getPublicKey())
                .id(request.paymentId())
                .token(base64Token)
                .billingContact(request.billingContact())
                .currency(payment.getCurrency() != null ? payment.getCurrency() : "AZN")
                .language("az")
                .build();

        // 4. Send signed request to Epoint /token/apple/pay
        EpointResponse response = httpClient.postSigned("/token/apple/pay", epointReq);
        log.info("[ApplePaySubmit] (SERVICE) Epoint response: status={}, transaction={}, redirectUrl={}",
                response.status(), response.transaction(), response.redirectUrl());

        // 5. Update local payment status
        updatePaymentFromEpointResponse(payment, response);

        String responseStatus = response.status() != null ? response.status().toLowerCase() : "error";

        if ("success".equals(responseStatus)) {
            payment.setStatus("SUCCESS");
            payment.setCallbackProcessed(true);
            paymentRepository.save(payment);

            // Assign subscription
            assignSubscriptionIfPossible(payment, response, userId);

            return new ApplePaySubmitResponse("success", null);

        } else if ("3ds".equals(responseStatus)) {
            payment.setStatus("PENDING_3DS");
            payment.setRedirectUrl(response.redirectUrl());
            paymentRepository.save(payment);

            return new ApplePaySubmitResponse("3ds", response.redirectUrl());

        } else {
            payment.setStatus("FAILED");
            paymentRepository.save(payment);
            paymentSubscriptionService.onPaymentFailed(payment);

            return new ApplePaySubmitResponse("error", null);
        }
    }

    public Object getApplePaySession(String origin) {
        log.info("[ApplePaySession] Fetching session from Epoint for origin={}", origin);
        String redisKey = "applepay:session:" + origin;
        try {
            String cached = redisTemplate.opsForValue().get(redisKey);
            if (cached != null && !cached.isBlank()) {
                log.info("[ApplePaySession] (CACHE HIT) Returning cached Apple Pay session for origin={}", origin);
                return objectMapper.readValue(cached, Object.class);
            }
        } catch (Exception e) {
            log.warn("[ApplePaySession] Error reading session from Redis cache", e);
        }

        EpointAppleSessionRequest sessionRequest = EpointAppleSessionRequest.builder()
                .publicKey(epointProperties.getPublicKey())
                .origin(origin)
                .build();
        Object session = httpClient.postSigned("/token/apple/session", sessionRequest, Object.class);

        if (session != null) {
            try {
                redisTemplate.opsForValue().set(redisKey, objectMapper.writeValueAsString(session), 35, java.util.concurrent.TimeUnit.MINUTES);
                log.info("[ApplePaySession] Cached Apple Pay session in Redis for 35m, origin={}", origin);
            } catch (Exception e) {
                log.warn("[ApplePaySession] Failed to cache Apple Pay session in Redis", e);
            }
        }
        return session;
    }
}
