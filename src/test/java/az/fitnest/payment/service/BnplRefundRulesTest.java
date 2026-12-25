package az.fitnest.payment.service;

import az.fitnest.order.grpc.ActiveSubscriptionResponse;
import az.fitnest.payment.client.SubscriptionPackageGrpcClient;
import az.fitnest.payment.client.UserSubscriptionGrpcClient;
import az.fitnest.payment.client.abb.bnpl.AbbBnplProperties;
import az.fitnest.payment.client.abb.bnpl.AbbBnplRestClient;
import az.fitnest.payment.dto.abb.bnpl.BnplAbbSubmitResponse;
import az.fitnest.payment.dto.abb.bnpl.BnplCallbackPayload;
import az.fitnest.payment.dto.abb.bnpl.BnplInitRequest;
import az.fitnest.payment.event.PaymentOutboxService;
import az.fitnest.payment.exception.BnplPaymentException;
import az.fitnest.payment.model.entity.Payment;
import az.fitnest.payment.model.enums.BnplOrderStatus;
import az.fitnest.payment.repository.AbbBnplCallbackEventRepository;
import az.fitnest.payment.repository.PaymentRepository;
import az.fitnest.payment.service.bnpl.BnplPaymentStore;
import az.fitnest.payment.service.coin.CoinCheckoutHelper;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** PO decisions of 2026-12-15 on BNPL refunds, order access, promo codes and who may buy what. */
class BnplRefundRulesTest {

    private final PaymentRepository payments = mock(PaymentRepository.class);
    private final PaymentSubscriptionService subscriptions = mock(PaymentSubscriptionService.class);
    private final AbbBnplProperties properties = new AbbBnplProperties();
    private final Payment payment = new Payment();
    private final PaymentOutboxService outbox = mock(PaymentOutboxService.class);
    private final SubscriptionPackageGrpcClient packages = mock(SubscriptionPackageGrpcClient.class);
    private final UserSubscriptionGrpcClient userSubscriptions = mock(UserSubscriptionGrpcClient.class);
    private final AbbBnplRestClient abb = mock(AbbBnplRestClient.class);
    private final PaymentRefundRecorder refunds = mock(PaymentRefundRecorder.class);
    private final CoinCheckoutHelper coinCheckoutHelper = mock(CoinCheckoutHelper.class);
    private BnplPaymentStore store;
    private BnplIntegrationService service;

    @BeforeEach
    void setUp() {
        properties.setMaintenanceMode(false);
        AbbBnplCallbackEventRepository events = mock(AbbBnplCallbackEventRepository.class);
        when(events.save(any())).thenAnswer(call -> call.getArgument(0));
        store = new BnplPaymentStore(payments, events,
                new ObjectMapper(), outbox, refunds);
        when(coinCheckoutHelper.applyForSubscription(any(), any(), any(), any(Boolean.class), any(Double.class)))
                .thenAnswer(call -> {
                    double original = call.getArgument(4, Double.class);
                    return new CoinCheckoutHelper.AppliedCheckout(BigDecimal.valueOf(original), original, BigDecimal.ZERO);
                });
        service = new BnplIntegrationService(properties, abb, store, subscriptions, packages, null,
                new ObjectMapper(), coinCheckoutHelper, userSubscriptions,
                mock(az.fitnest.payment.service.bnpl.AbbBnplHistoryRecorder.class));
        payment.setId(1L);
        payment.setUserId(7L);
        payment.setOrderId("2830");
        payment.setTransactionId("REF");
        payment.setAmount(200d);
        payment.setStatus("SUCCESS");
        payment.setCode("COMPLETED");
        payment.setBankResponse("{}");
        when(payments.findByIdForUpdate(1L)).thenReturn(Optional.of(payment));
        when(payments.findByOrderId("2830")).thenReturn(Optional.of(payment));
        when(payments.save(any())).thenAnswer(call -> call.getArgument(0));
    }

    @Test
    void bankStartedFullRefund_recordsWholeAmount() {
        store.applyStatus(1L, BnplOrderStatus.REVERSED, null);

        assertEquals("REVERSED", payment.getStatus());
        assertEquals(0, store.readReversedAmount(payment).compareTo(BigDecimal.valueOf(200)));
        verify(refunds).record(payment, 200d, true);
    }

    @Test
    void repeatedPartialRefundCallback_isCountedOnceAndKeepsSubscription() {
        BnplCallbackPayload payload = new BnplCallbackPayload();
        payload.setOrderId(2830L);
        payload.setStatus("COMPLETED");
        payload.setPartialReverseCount(1);
        payload.setPartialReverseAmount(100d);
        // Partial-reversal fields are trusted from an authenticated callback only.
        properties.setCallbackUsername("abb");
        properties.setCallbackPassword("secret");
        var headers = new BnplIntegrationService.CallbackHeaders(null, null, null,
                "Basic " + java.util.Base64.getEncoder().encodeToString("abb:secret".getBytes(java.nio.charset.StandardCharsets.UTF_8)));

        service.processCallback(payload, headers, null);
        service.processCallback(payload, headers, null);

        assertEquals(0, store.readReversedAmount(payment).compareTo(BigDecimal.valueOf(100)));
        assertEquals("SUCCESS", payment.getStatus());
        verify(subscriptions, never()).onPaymentReversed(any());
        verify(refunds, times(1)).record(payment, 100d, true);
        verify(outbox, times(1)).recordPartialReversal(any(), argThat(v -> v.compareTo(BigDecimal.valueOf(100)) == 0));
    }

    @Test
    void orderIsVisibleToItsOwnerOnly() {
        assertDoesNotThrow(() -> service.requireOwner("2830", 7L));
        assertEquals("BNPL_ORDER_NOT_FOUND", assertThrows(BnplPaymentException.class,
                () -> service.requireOwner("2830", 8L)).getErrorCode());
    }

    @Test
    void promoCodeIsRejected() {
        BnplInitRequest request = BnplInitRequest.builder().promoCode("YAY20").build();

        assertEquals("BNPL_PROMO_NOT_ALLOWED", assertThrows(BnplPaymentException.class,
                () -> service.initiate(7L, request)).getErrorCode());
    }

    @Test
    void onlyThreeSixAndTwelveMonthPackages() {
        assertEquals("BNPL_PACKAGE_NOT_ALLOWED", initError(1, subscription("NONE", 0)));
    }

    @Test
    void newPurchaseNeedsUsedUpVisits() {
        assertEquals("BNPL_ACTIVE_SUBSCRIPTION", initError(3, subscription("ACTIVE", 5)));
        assertEquals("BNPL_ACTIVE_SUBSCRIPTION", initError(3, subscription("FROZEN", 5)));
    }

    @Test
    void usedUpSubscriberBuysAtCampaignPriceAndCampaignIsRemembered() {
        BnplAbbSubmitResponse accepted = new BnplAbbSubmitResponse();
        accepted.setOrderId(99L);
        accepted.setStatus("INIT");
        when(abb.submitOrder(any())).thenReturn(accepted);
        when(payments.save(any())).thenAnswer(call -> {
            Payment saved = call.getArgument(0);
            saved.setId(5L);
            when(payments.findByIdForUpdate(5L)).thenReturn(Optional.of(saved));
            return saved;
        });
        stubPackage(12, subscription("ACTIVE", 0));

        assertEquals(150d, service.initiate(7L, request()).getAmount());

        verify(abb).submitOrder(argThat(order -> order.getPrice().doubleValue() == 150d));
        verify(payments, org.mockito.Mockito.atLeastOnce()).save(argThat(
                p -> p.getDescription().contains("campaignId:camp-1")));
    }

    @Test
    void campaignPriceDisablesCoinsEvenWhenRequested() {
        stubAcceptedSubmit();
        stubPackage(12, "camp-1", subscription("ACTIVE", 0));
        BnplInitRequest request = request();
        request.setIsCoinUsed(true);
        request.setCoinsToUse(new BigDecimal("50"));

        assertEquals(150d, service.initiate(7L, request).getAmount());

        verify(abb).submitOrder(argThat(order -> order.getPrice().doubleValue() == 150d));
    }

    @Test
    void bnplNeverAppliesFitCoin_campaignActive_coinRequested() {
        assertBnplCoinsNeverApplied("camp-1", true);
    }

    @Test
    void bnplNeverAppliesFitCoin_campaignActive_coinNotRequested() {
        assertBnplCoinsNeverApplied("camp-1", false);
    }

    @Test
    void bnplNeverAppliesFitCoin_noCampaign_coinRequested() {
        assertBnplCoinsNeverApplied(null, true);
    }

    @Test
    void bnplNeverAppliesFitCoin_noCampaign_coinNotRequested() {
        assertBnplCoinsNeverApplied(null, false);
    }

    @Test
    void openOrderPrefersTheOneAbbKnows() {
        Payment duplicate = new Payment();
        duplicate.setStatus("SUBMIT_UNKNOWN");
        payment.setStatus("PENDING_USER_ACTION");
        payment.setCode("IN_PROGRESS");
        when(payments.findTop20ByProviderAndUserIdAndStatusInAndCreatedDateAfterOrderByCreatedDateDesc(
                any(), any(), any(), any())).thenReturn(List.of(duplicate, payment), List.of());

        assertEquals("REF", service.findOpen(7L).orElseThrow().getReference());
        assertEquals(Optional.empty(), service.findOpen(7L));
    }

    @Test
    void listShowsFinishedRequestsWithPlanNameAndDate() {
        payment.setBankResponse("{\"productName\":\"Gold - option 7\",\"term\":12}");
        payment.setCreatedDate(java.time.LocalDateTime.now());
        when(payments.findByProviderAndUserIdOrderByCreatedDateDesc("ABB_BNPL", 7L)).thenReturn(List.of(payment));

        var item = service.findAll(7L).getFirst();

        assertEquals("Gold", item.getPackageName());
        assertEquals("COMPLETED", item.getAbbStatus());
        assertEquals(12, item.getTerm());
        org.junit.jupiter.api.Assertions.assertNotNull(item.getCreatedAt());
    }

    private String initError(int months, ActiveSubscriptionResponse current) {
        stubPackage(months, current);
        return assertThrows(BnplPaymentException.class, () -> service.initiate(7L, request())).getErrorCode();
    }

    private void stubPackage(int months, ActiveSubscriptionResponse current) {
        stubPackage(months, "camp-1", current);
    }

    private void stubPackage(int months, String campaignId, ActiveSubscriptionResponse current) {
        when(packages.getOptionPriceCurrency(1L, 2L, 7L)).thenReturn(
                new SubscriptionPackageGrpcClient.OptionPriceCurrency(150d, "AZN", months, campaignId));
        when(userSubscriptions.getActiveSubscription(7L)).thenReturn(current);
    }

    private void stubAcceptedSubmit() {
        BnplAbbSubmitResponse accepted = new BnplAbbSubmitResponse();
        accepted.setOrderId(99L);
        accepted.setStatus("INIT");
        when(abb.submitOrder(any())).thenReturn(accepted);
        when(payments.save(any())).thenAnswer(call -> {
            Payment saved = call.getArgument(0);
            saved.setId(5L);
            when(payments.findByIdForUpdate(5L)).thenReturn(Optional.of(saved));
            return saved;
        });
    }

    private void assertBnplCoinsNeverApplied(String campaignId, boolean coinRequested) {
        stubAcceptedSubmit();
        stubPackage(12, campaignId, subscription("ACTIVE", 0));
        BnplInitRequest req = request();
        req.setIsCoinUsed(coinRequested);
        req.setCoinsToUse(coinRequested ? new BigDecimal("50") : null);

        double amount = service.initiate(7L, req).getAmount();

        assertEquals(150d, amount);
        verify(abb).submitOrder(argThat(order -> order.getPrice().doubleValue() == 150d));
        // Installment rails must never apply FitCoin, regardless of campaign/coin request.
        verify(coinCheckoutHelper).applyForSubscription(
                org.mockito.ArgumentMatchers.eq(7L),
                org.mockito.ArgumentMatchers.eq(1L),
                org.mockito.ArgumentMatchers.eq(2L),
                org.mockito.ArgumentMatchers.eq(false),
                org.mockito.ArgumentMatchers.eq(150d));
    }

    private BnplInitRequest request() {
        return BnplInitRequest.builder().packageId(1L).optionId(2L).fin("ABC1234")
                .phone("+994501234567").term(properties.getActiveTerms().iterator().next()).build();
    }

    private static ActiveSubscriptionResponse subscription(String status, int remaining) {
        return ActiveSubscriptionResponse.newBuilder()
                .setSubscriptionStatus(status).setRemainingLimit(remaining).build();
    }
}
