package az.fitnest.payment.controller;

import az.fitnest.payment.client.SubscriptionPackageGrpcClient;
import az.fitnest.payment.dto.abb.AbbCallbackResponse;
import az.fitnest.payment.dto.abb.AbbInitiateResponse;
import az.fitnest.payment.dto.abb.AbbInstallmentInitRequest;
import az.fitnest.payment.dto.abb.AbbInstallmentInitRequestV2;
import az.fitnest.payment.dto.abb.AbbInstallmentOption;
import az.fitnest.payment.dto.abb.AbbTransactionActionRequest;
import az.fitnest.payment.dto.abb.AbbTransactionActionResponse;
import az.fitnest.payment.exception.AbbMaintenanceException;
import az.fitnest.payment.service.AbbIntegrationService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.net.URI;

/**
 * ABB (Azericard) E-Commerce Gateway üçün REST controller.
 *
 * <h2>Endpoint-lər</h2>
 * <ul>
 *   <li>{@code POST /payment/abb/init}         — Ödəniş başlatma (taksitsiz)</li>
 *   <li>{@code POST /payment/abb/installment}  — Taksit ödənişi başlatma</li>
 *   <li>{@code POST /payment/abb/callback}     — Azericard BACKREF callback</li>
 *   <li>{@code GET  /payment/abb/redirect/success/{orderId}} — Uğurlu ödəniş yönləndirmə (status sync)</li>
 *   <li>{@code GET  /payment/abb/redirect/error/{orderId}}   — Uğursuz ödəniş yönləndirmə</li>
 * </ul>
 *
 * <h2>Təhlükəsizlik</h2>
 * <p>Callback endpoint-i JWT authentication-dan muaf tutulur (SecurityConfig-da permitAll).
 * Bunun əvəzinə ABB-nin P_SIGN imzası {@link AbbIntegrationService#processCallback} daxilində
 * RSA ilə doğrulanır.</p>
 */
@Slf4j
@RestController
@RequiredArgsConstructor
@Tag(name = "ABB Taksit Ödənişləri", description = "ABB (Azericard) E-Commerce Gateway inteqrasiyası")
public class AbbPaymentController {

    private final AbbIntegrationService abbIntegrationService;
    private final SubscriptionPackageGrpcClient subscriptionPackageGrpcClient;
    private final az.fitnest.payment.client.abb.AbbProperties abbProperties;

    private static final String MAINTENANCE_MESSAGE =
            "Hazırda texniki işlər aparılır. Xidmət tezliklə istifadəyə veriləcək";

    /** Maintenance rejimi aktiv olduqda ResourceNotFoundException throw edir.
     * GlobalExceptionHandler bunu: { "error": { "code": "NOT_FOUND", "message": "...", "status": 404 } }
     * formatına çevirir — mobile artıq bu formatı tanıyır.
     */
    private void checkMaintenance(String endpoint) {
        if (abbProperties.isMaintenanceMode()) {
            log.info("[ABB][Controller] {} blocked — maintenance mode active", endpoint);
            throw new AbbMaintenanceException(MAINTENANCE_MESSAGE);
        }
    }


    // ══════════════════════════════════════════════════════════════════════════
    // Ödəniş başlatma endpoint-ləri
    // ══════════════════════════════════════════════════════════════════════════

    @Operation(
            summary = "ABB ödənişi başlat (v1, taksitsiz)",
            description = "Köhnə axın: Coin endirimi yoxdur."
    )
    @PostMapping("/payment/abb/init")
    public ResponseEntity<AbbInitiateResponse> initiatePayment(
            @RequestBody AbbInstallmentInitRequest request,
            Authentication authentication) {
        return initiatePaymentInternal(request, authentication, false);
    }

    @Operation(
            summary = "ABB ödənişi başlat (v2, taksitsiz)",
            description = "Yeni axın / AbbInstallmentInitRequestV2: isCoinUsed ilə Coin endirimi."
    )
    @PostMapping("/api/v2/payment/abb/init")
    public ResponseEntity<AbbInitiateResponse> initiatePaymentV2(
            @RequestBody AbbInstallmentInitRequestV2 request,
            Authentication authentication) {
        return initiatePaymentInternal(request.toV1(), authentication, request.isCoinUsed());
    }

    private ResponseEntity<AbbInitiateResponse> initiatePaymentInternal(
            AbbInstallmentInitRequest request,
            Authentication authentication,
            Boolean isCoinUsed) {

        checkMaintenance("/init");

        Long userId = extractUserId(authentication);
        log.info("[ABB][Controller] /init called: userId={}, packageId={}, optionId={}, isCoinUsed={}",
                userId, request.packageId(), request.optionId(), isCoinUsed);

        if (!validatePackageOption(request.packageId(), request.optionId())) {
            return ResponseEntity.badRequest()
                    .body(AbbInitiateResponse.error("Etibarsız packageId və ya optionId"));
        }

        try {
            AbbInitiateResponse response = abbIntegrationService.initiatePayment(
                    userId, request.packageId(), request.optionId(), isCoinUsed);
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            log.error("[ABB][Controller] /init error: {}", e.getMessage(), e);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(AbbInitiateResponse.error("Daxili server xətası"));
        }
    }

    @Operation(
            summary = "ABB taksit ödənişi başlat (v1)",
            description = "Köhnə axın: Coin endirimi yoxdur."
    )
    @PostMapping("/payment/abb/installment")
    public ResponseEntity<AbbInitiateResponse> initiateInstallmentPayment(
            @RequestBody AbbInstallmentInitRequest request,
            Authentication authentication) {
        return initiateInstallmentInternal(request, authentication, false);
    }

    @Operation(
            summary = "ABB taksit ödənişi başlat (v2)",
            description = "Yeni axın / AbbInstallmentInitRequestV2: isCoinUsed ilə Coin endirimi."
    )
    @PostMapping("/api/v2/payment/abb/installment")
    public ResponseEntity<AbbInitiateResponse> initiateInstallmentPaymentV2(
            @RequestBody AbbInstallmentInitRequestV2 request,
            Authentication authentication) {
        return initiateInstallmentInternal(request.toV1(), authentication, request.isCoinUsed());
    }

    private ResponseEntity<AbbInitiateResponse> initiateInstallmentInternal(
            AbbInstallmentInitRequest request,
            Authentication authentication,
            Boolean isCoinUsed) {

        checkMaintenance("/installment POST");

        Long userId = extractUserId(authentication);
        log.info("[ABB][Controller] /installment called: userId={}, packageId={}, optionId={}, months={}, isCoinUsed={}",
                userId, request.packageId(), request.optionId(), request.installmentMonths(), isCoinUsed);

        if (!validatePackageOption(request.packageId(), request.optionId())) {
            return ResponseEntity.badRequest()
                    .body(AbbInitiateResponse.error("Etibarsız packageId və ya optionId"));
        }

        AbbInstallmentOption installment = resolveInstallmentOption(request.installmentMonths());

        try {
            AbbInitiateResponse response = abbIntegrationService.initiateInstallmentPayment(
                    userId, request.packageId(), request.optionId(), installment, isCoinUsed);
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            log.error("[ABB][Controller] /installment error: {}", e.getMessage(), e);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(AbbInitiateResponse.error("Daxili server xətası"));
        }
    }

    @Operation(
            summary = "Dəstəklənən ABB taksit ayları",
            description = "Sistemdə aktiv olan və bank tərəfindən dəstəklənən taksit aylarının siyahısını qaytarır."
    )
    @GetMapping("/payment/abb/installment")
    public ResponseEntity<java.util.List<Integer>> getSupportedInstallments() {
        checkMaintenance("/installment GET");
        log.info("[ABB][Controller] /installment GET called");
        return ResponseEntity.ok(abbIntegrationService.getSupportedInstallments());
    }

    // ══════════════════════════════════════════════════════════════════════════
    // Callback endpoint
    // ══════════════════════════════════════════════════════════════════════════

    /**
     * Azericard-dan gələn BACKREF callback-ini qəbul edir.
     *
     * <p>Bank bu endpoint-ə {@code application/x-www-form-urlencoded} formatında
     * POST sorğusu göndərir. Bütün sahələr individual {@code @RequestParam} kimi
     * alınır (Jackson JSON parse tələb olunmur).</p>
     *
     * <p>Əgər callback imzası etibarlıdırsa, bank {@code OK} cavabı gözləyir.
     * Xəta halında bank callback-i yenidən cəhd edə bilər.</p>
     */
    @Operation(
            summary = "ABB callback",
            description = "Azericard E-Commerce Gateway-dən BACKREF POST callback-i. " +
                    "Bu endpoint JWT autentifikasiyasından muafdır."
    )
    @PostMapping(value = "/payment/abb/callback", consumes = {"application/x-www-form-urlencoded", "*/*"})
    public ResponseEntity<Void> handleCallback(
            @RequestParam(value = "TERMINAL",  required = false) String terminal,
            @RequestParam(value = "TRTYPE",    required = false) String trtype,
            @RequestParam(value = "ORDER",     required = false) String order,
            @RequestParam(value = "AMOUNT",    required = false) String amount,
            @RequestParam(value = "CURRENCY",  required = false) String currency,
            @RequestParam(value = "ACTION",    required = false) String action,
            @RequestParam(value = "RC",        required = false) String rc,
            @RequestParam(value = "APPROVAL",  required = false) String approval,
            @RequestParam(value = "RRN",       required = false) String rrn,
            @RequestParam(value = "INT_REF",   required = false) String intRef,
            @RequestParam(value = "TIMESTAMP", required = false) String timestamp,
            @RequestParam(value = "NONCE",     required = false) String nonce,
            @RequestParam(value = "P_SIGN",    required = false) String pSign,
            @RequestParam(value = "EXT_NET_REF", required = false) String extNetRef,
            @RequestParam(value = "TOKEN",     required = false) String token,
            @RequestParam(value = "CARD",      required = false) String cardUpper,
            @RequestParam(value = "card",      required = false) String cardLower) {

        log.info("[ABB][Callback] Received: order={}, action={}, rc={}, terminal={}",
                order, action, rc, terminal);

        String card = (cardUpper != null && !cardUpper.isBlank()) ? cardUpper : cardLower;

        AbbCallbackResponse callback = AbbCallbackResponse.builder()
                .terminal(terminal)
                .trtype(trtype)
                .order(order)
                .amount(amount)
                .currency(currency)
                .action(action)
                .rc(rc)
                .approval(approval)
                .rrn(rrn)
                .intRef(intRef)
                .timestamp(timestamp)
                .nonce(nonce)
                .pSign(pSign)
                .extNetRef(extNetRef)
                .token(token)
                .card(card)
                .build();

        try {
            abbIntegrationService.processCallback(callback);
            log.info("[ABB][Callback] Successfully processed for order={}", order);

            String targetUrl = callback.isSuccessful()
                    ? abbIntegrationService.getAbsoluteLocalSuccessRedirectUrl(order)
                    : abbIntegrationService.getAbsoluteLocalErrorRedirectUrl(order);

            log.info("[ABB][Callback] Redirecting (303 SEE_OTHER) to absolute local URL: {}", targetUrl);
            return ResponseEntity.status(HttpStatus.SEE_OTHER)
                    .location(URI.create(targetUrl))
                    .build();

        } catch (IllegalArgumentException e) {
            log.warn("[ABB][Callback] Invalid callback data for order={}: {}", order, e.getMessage());
            return ResponseEntity.status(HttpStatus.SEE_OTHER)
                    .location(URI.create(abbIntegrationService.getAbsoluteLocalErrorRedirectUrl(order)))
                    .build();

        } catch (SecurityException e) {
            log.error("[ABB][Callback] Signature verification failed for order={}", order);
            return ResponseEntity.status(HttpStatus.SEE_OTHER)
                    .location(URI.create(abbIntegrationService.getAbsoluteLocalErrorRedirectUrl(order)))
                    .build();

        } catch (Exception e) {
            log.error("[ABB][Callback] Unexpected error for order={}", order, e);
            return ResponseEntity.status(HttpStatus.SEE_OTHER)
                    .location(URI.create(abbIntegrationService.getAbsoluteLocalErrorRedirectUrl(order)))
                    .build();
        }
    }

    /**
     * Azericard-ın GET probe-ı üçün (bank bəzən callback URL-ini GET ilə yoxlayır).
     */
    @GetMapping("/payment/abb/callback")
    public ResponseEntity<String> handleCallbackGet() {
        log.debug("[ABB][Callback] GET probe received — returning OK");
        return ResponseEntity.ok("OK");
    }

    // ══════════════════════════════════════════════════════════════════════════
    // Redirect endpoint-ləri
    // ══════════════════════════════════════════════════════════════════════════

    @Operation(
            summary = "ABB uğurlu ödəniş yönləndirmə",
            description = "Azericard ödənişi tamamladıqdan sonra istifadəçini uğur səhifəsinə yönləndirir."
    )
    @GetMapping({"/payment/abb/redirect/success", "/payment/abb/redirect/success/{orderId}"})
    public ResponseEntity<Void> redirectSuccess(@PathVariable(required = false) String orderId) {
        if (orderId != null && !orderId.isBlank()) {
            try {
                log.info("[ABB][Redirect] Syncing bank status before success redirect orderId={}", orderId);
                abbIntegrationService.getTransactionStatus(orderId, "1");
            } catch (Exception e) {
                log.warn("[ABB][Redirect] Failed to sync status before success redirect orderId={}", orderId, e);
            }
        }
        String targetUrl = abbIntegrationService.getSuccessRedirectUrl();
        log.info("[ABB][Redirect] Success redirect to: {}", targetUrl);
        return ResponseEntity.status(HttpStatus.FOUND)
                .location(URI.create(targetUrl))
                .build();
    }

    @Operation(
            summary = "ABB uğursuz ödəniş yönləndirmə",
            description = "Azericard ödənişi rədd etdikdən sonra istifadəçini xəta səhifəsinə yönləndirir."
    )
    @GetMapping({"/payment/abb/redirect/error", "/payment/abb/redirect/error/{orderId}"})
    public ResponseEntity<Void> redirectError(@PathVariable(required = false) String orderId) {
        if (orderId != null && !orderId.isBlank()) {
            try {
                abbIntegrationService.getTransactionStatus(orderId, "1");
            } catch (Exception e) {
                log.warn("[ABB][Redirect] Failed to sync status before error redirect orderId={}", orderId, e);
            }
        }
        String targetUrl = abbIntegrationService.getErrorRedirectUrl();
        log.info("[ABB][Redirect] Error redirect to: {}", targetUrl);
        return ResponseEntity.status(HttpStatus.FOUND)
                .location(URI.create(targetUrl))
                .build();
    }

    // ══════════════════════════════════════════════════════════════════════════
    // TRTYPE=21/22/24 — Completion & Reversal endpoint-ləri (admin/internal)
    // ══════════════════════════════════════════════════════════════════════════

    @Operation(
            summary = "ABB ödənişi tamamla (TRTYPE=21)",
            description = "Pre-auth (TRTYPE=0) ilə başladılmış ödənişi tamamlayır. " +
                    "Callback-dən alınmış RRN və INT_REF tələb olunur."
    )
    @PostMapping("/payment/abb/action/complete")
    @org.springframework.security.access.prepost.PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<AbbTransactionActionResponse> completePayment(
            @RequestBody AbbTransactionActionRequest request) {
        log.info("[ABB][Controller] /action/complete called: orderId={}", request.orderId());
        try {
            return ResponseEntity.ok(abbIntegrationService.completePayment(request));
        } catch (Exception e) {
            log.error("[ABB][Controller] /action/complete error: {}", e.getMessage(), e);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(AbbTransactionActionResponse.error("Daxili server xətası"));
        }
    }

    @Operation(
            summary = "ABB online reversal (TRTYPE=22)",
            description = "Eyni bank günündə əməliyyatı geri qaytarır. " +
                    "Callback-dən alınmış RRN, INT_REF tələb olunur."
    )
    @PostMapping("/payment/abb/action/reverse-online")
    @org.springframework.security.access.prepost.PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<AbbTransactionActionResponse> onlineReversal(
            @RequestBody AbbTransactionActionRequest request) {
        log.info("[ABB][Controller] /action/reverse-online called: orderId={}", request.orderId());
        try {
            return ResponseEntity.ok(abbIntegrationService.onlineReversal(request));
        } catch (Exception e) {
            log.error("[ABB][Controller] /action/reverse-online error: {}", e.getMessage(), e);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(AbbTransactionActionResponse.error("Daxili server xətası"));
        }
    }

    @Operation(
            summary = "ABB offline reversal / refund (TRTYPE=24)",
            description = "Bank günü keçdikdən sonra əməliyyatı geri qaytarır (refund). " +
                    "Callback-dən alınmış RRN, INT_REF tələb olunur."
    )
    @PostMapping("/payment/abb/action/reverse-offline")
    @org.springframework.security.access.prepost.PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<AbbTransactionActionResponse> offlineReversal(
            @RequestBody AbbTransactionActionRequest request) {
        log.info("[ABB][Controller] /action/reverse-offline called: orderId={}", request.orderId());
        try {
            return ResponseEntity.ok(abbIntegrationService.offlineReversal(request));
        } catch (Exception e) {
            log.error("[ABB][Controller] /action/reverse-offline error: {}", e.getMessage(), e);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(AbbTransactionActionResponse.error("Daxili server xətası"));
        }
    }

    @Operation(
            summary = "ABB tranzaksiya status sorğusu (TRTYPE=90)",
            description = "Bankdan müəyyən əməliyyatın mövcud statusunu soruşur. " +
                    "orderId: orijinal ORDER, originalTrtype: orijinal əməliyyatın TRTYPE-ı (məs: '1')."
    )
    // Both apps poll this after an ABB payment: customers see only their own order, admins any.
    @GetMapping("/payment/abb/action/status/{orderId}")
    public ResponseEntity<AbbTransactionActionResponse> getTransactionStatus(
            @PathVariable String orderId,
            @RequestParam(defaultValue = "1") String originalTrtype,
            Authentication authentication) {
        Long customerId = isAdmin(authentication) ? null : extractUserId(authentication);
        if (customerId == null && !isAdmin(authentication)) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }
        log.info("[ABB][Controller] /action/status called: orderId={}, originalTrtype={}",
                orderId, originalTrtype);
        try {
            return ResponseEntity.ok(abbIntegrationService.getTransactionStatus(orderId, originalTrtype, customerId));
        } catch (Exception e) {
            log.error("[ABB][Controller] /action/status error: {}", e.getMessage(), e);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(AbbTransactionActionResponse.error("Status sorğusu uğursuz oldu"));
        }
    }

    // ══════════════════════════════════════════════════════════════════════════
    // Köməkçi metodlar
    // ══════════════════════════════════════════════════════════════════════════

    private static boolean isAdmin(Authentication authentication) {
        return authentication != null && authentication.getAuthorities().stream()
                .anyMatch(a -> "ROLE_ADMIN".equals(a.getAuthority()));
    }

    private Long extractUserId(Authentication authentication) {
        return authentication != null ? (Long) authentication.getPrincipal() : null;
    }

    private boolean validatePackageOption(Long packageId, Long optionId) {
        if (packageId == null || optionId == null) {
            return false;
        }
        return subscriptionPackageGrpcClient.checkOptionInPackageExists(packageId, optionId);
    }

    private AbbInstallmentOption resolveInstallmentOption(Integer months) {
        if (months == null || months <= 0) {
            return AbbInstallmentOption.NONE;
        }
        AbbInstallmentOption option = AbbInstallmentOption.fromMonths(months);
        if (option == AbbInstallmentOption.NONE) {
            log.warn("[ABB][Controller] Unrecognized installmentMonths={}, falling back to NONE (ACQ_INST_PAYIN=X)", months);
        }
        return option;
    }
}
