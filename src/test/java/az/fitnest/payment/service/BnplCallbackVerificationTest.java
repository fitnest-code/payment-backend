package az.fitnest.payment.service;

import az.fitnest.payment.client.abb.bnpl.AbbBnplProperties;
import az.fitnest.payment.client.abb.bnpl.AbbBnplRestClient;
import az.fitnest.payment.dto.abb.bnpl.BnplAbbOrderDetail;
import az.fitnest.payment.dto.abb.bnpl.BnplCallbackPayload;
import az.fitnest.payment.exception.BnplPaymentException;
import az.fitnest.payment.model.entity.AbbBnplCallbackEvent;
import az.fitnest.payment.model.entity.AbbBnplStatusEvent;
import az.fitnest.payment.model.entity.Payment;
import az.fitnest.payment.repository.AbbBnplCallbackEventRepository;
import az.fitnest.payment.repository.PaymentRepository;
import az.fitnest.payment.service.bnpl.AbbBnplHistoryRecorder;
import az.fitnest.payment.service.bnpl.BnplPaymentStore;
import az.fitnest.payment.service.coin.CoinCheckoutHelper;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** SCRUM-314 section 6: an unauthenticated callback is confirmed with ABB before anything changes; plus the admin refresh. */
class BnplCallbackVerificationTest {

    private final PaymentRepository payments = mock(PaymentRepository.class);
    private final PaymentSubscriptionService subscriptions = mock(PaymentSubscriptionService.class);
    private final AbbBnplRestClient abb = mock(AbbBnplRestClient.class);
    private final AbbBnplCallbackEventRepository events = mock(AbbBnplCallbackEventRepository.class);
    private final AbbBnplHistoryRecorder history = mock(AbbBnplHistoryRecorder.class);
    private final AbbBnplProperties properties = new AbbBnplProperties();
    private final Payment payment = new Payment();
    private BnplIntegrationService service;

    @BeforeEach
    void setUp() {
        properties.setMaintenanceMode(false);
        when(events.save(any())).thenAnswer(call -> call.getArgument(0));
        var store = new BnplPaymentStore(payments, events, new ObjectMapper(),
                mock(az.fitnest.payment.event.PaymentOutboxService.class), mock(PaymentRefundRecorder.class));
        service = new BnplIntegrationService(properties, abb, store, subscriptions, null, null,
                new ObjectMapper(), new CoinCheckoutHelper(null), null, history);
        payment.setId(1L);
        payment.setUserId(7L);
        payment.setOrderId("2830");
        payment.setTransactionId("REF");
        payment.setAmount(200d);
        payment.setStatus("PENDING_USER_ACTION");
        payment.setCode("INIT");
        payment.setBankResponse("{}");
        when(payments.findByIdForUpdate(1L)).thenReturn(Optional.of(payment));
        when(payments.findByOrderId("2830")).thenReturn(Optional.of(payment));
        when(payments.save(any())).thenAnswer(call -> call.getArgument(0));
    }

    @Test
    void unsignedCompletedIsNotCompletedWhenAbbSaysInit() {
        when(abb.getOrder(eq(2830L), any(java.time.Duration.class))).thenReturn(detail("INIT"));

        service.processCallback(completed(), null, null);

        assertEquals("INIT", payment.getCode());
        verify(subscriptions, never()).assignFromPaymentDescription(any(), eq(false));
        AbbBnplCallbackEvent event = savedEvent();
        assertEquals("UNVERIFIED:INIT", event.getProcessingResult());
        assertTrue(event.getProcessed());
    }

    @Test
    void unsignedCompletedIsLeftOpenWhenAbbIsDown() {
        when(abb.getOrder(eq(2830L), any(java.time.Duration.class))).thenThrow(new BnplPaymentException("BNPL_BANK_ERROR", "down"));

        service.processCallback(completed(), null, null);

        assertEquals("INIT", payment.getCode());
        verify(subscriptions, never()).assignFromPaymentDescription(any(), eq(false));
        AbbBnplCallbackEvent event = savedEvent();
        assertEquals("UNVERIFIED:BANK_UNAVAILABLE", event.getProcessingResult());
        assertFalse(event.getProcessed());
    }

    @Test
    void unsignedCompletedNeverAsksAbbAboutTheCallersOrderId() {
        // A forged callback names another customer's completed order next to our reference.
        payment.setOrderId(null);
        when(payments.findByOrderId("2830")).thenReturn(Optional.empty());
        when(payments.findByTransactionId("REF")).thenReturn(Optional.of(payment));
        when(abb.getOrder(eq(2830L), any(java.time.Duration.class))).thenReturn(detail("COMPLETED"));
        BnplCallbackPayload forged = completed();
        forged.setReference("REF");

        service.processCallback(forged, null, null);

        assertEquals("INIT", payment.getCode());
        verify(abb, never()).getOrder(org.mockito.ArgumentMatchers.anyLong(), any(java.time.Duration.class));
        verify(subscriptions, never()).assignFromPaymentDescription(any(), eq(false));
        assertEquals("UNVERIFIED:BANK_UNAVAILABLE", savedEvent().getProcessingResult());
    }

    @Test
    void unsignedCompletedIsAppliedWhenAbbConfirms() {
        when(abb.getOrder(eq(2830L), any(java.time.Duration.class))).thenReturn(detail("COMPLETED"));

        service.processCallback(completed(), null, null);

        assertEquals("COMPLETED", payment.getCode());
        verify(subscriptions).assignFromPaymentDescription(payment, false);
        assertEquals("APPLIED:COMPLETED", savedEvent().getProcessingResult());
        verify(history).statusChanged(eq(AbbBnplStatusEvent.CALLBACK), eq("INIT"), eq("PENDING_USER_ACTION"), eq(payment));
    }

    @Test
    void unsignedReversedOfACompletedOrderIsIgnoredWhenAbbStillSaysCompleted() {
        // Forged: would cancel the subscription and book a refund.
        payment.setCode("COMPLETED");
        payment.setStatus("SUCCESS");
        when(abb.getOrder(eq(2830L), any(java.time.Duration.class))).thenReturn(detail("COMPLETED"));
        BnplCallbackPayload forged = completed();
        forged.setStatus("REVERSED");

        service.processCallback(forged, null, null);

        assertEquals("COMPLETED", payment.getCode());
        verify(subscriptions, never()).onPaymentReversed(any());
        assertEquals("UNVERIFIED:COMPLETED", savedEvent().getProcessingResult());
    }

    @Test
    void unsignedPartialReversalFieldsAreNeverApplied() {
        payment.setCode("COMPLETED");
        payment.setStatus("SUCCESS");
        BnplCallbackPayload forged = completed();
        forged.setPartialReverseCount(1);
        forged.setPartialReverseAmount(99999d);

        service.processCallback(forged, null, null);

        // Same status as stored: no ABB call, nothing booked.
        verify(abb, never()).getOrder(org.mockito.ArgumentMatchers.anyLong(), any(java.time.Duration.class));
        assertEquals("{}", payment.getBankResponse());
        assertEquals("NOOP:COMPLETED", savedEvent().getProcessingResult().replace("APPLIED:", ""));
    }

    @Test
    void authenticatedCompletedIsAppliedWithoutCallingAbb() {
        properties.setCallbackUsername("abb");
        properties.setCallbackPassword("secret");
        String basic = "Basic " + Base64.getEncoder().encodeToString("abb:secret".getBytes(StandardCharsets.UTF_8));

        service.processCallback(completed(),
                new BnplIntegrationService.CallbackHeaders(null, null, null, basic), null);

        assertEquals("COMPLETED", payment.getCode());
        verify(abb, never()).getOrder(org.mockito.ArgumentMatchers.anyLong(), any(java.time.Duration.class));
        verify(subscriptions).assignFromPaymentDescription(payment, false);
    }

    @Test
    void verificationCanBeSwitchedOff() {
        properties.setCallbackVerifyUnsigned(false);

        service.processCallback(completed(), null, null);

        assertEquals("COMPLETED", payment.getCode());
        verify(abb, never()).getOrder(org.mockito.ArgumentMatchers.anyLong(), any(java.time.Duration.class));
    }

    @Test
    void unsignedCallbackAsksAbbWithTheShortCallbackTimeout() {
        when(abb.getOrder(eq(2830L), any(java.time.Duration.class))).thenReturn(detail("INIT"));

        service.processCallback(completed(), null, null);

        verify(abb).getOrder(2830L, BnplIntegrationService.CALLBACK_ABB_TIMEOUT);
        verify(abb, never()).getOrder(2830L);
    }

    @Test
    void aFailedCallbackStaysOpenForTheRetry() {
        when(abb.getOrder(eq(2830L), any(java.time.Duration.class))).thenReturn(detail("COMPLETED"));
        org.mockito.Mockito.doThrow(new RuntimeException("order-backend down"))
                .when(subscriptions).assignFromPaymentDescription(any(), eq(false));

        org.junit.jupiter.api.Assertions.assertThrows(RuntimeException.class,
                () -> service.processCallback(completed(), null, null));

        AbbBnplCallbackEvent event = savedEvent();
        assertFalse(event.getProcessed());
        assertEquals("ERROR:order-backend down", event.getProcessingResult());
    }

    @Test
    void oldOpenCallbackEventsAreClosedSoTheyCannotClogTheRetryQueue() {
        properties.setReconcileEnabled(true);
        AbbBnplCallbackEvent stale = new AbbBnplCallbackEvent();
        stale.setAbbOrderId("2830");
        stale.setPayload("{}");
        stale.setProcessingResult("UNVERIFIED:BANK_UNAVAILABLE");
        stale.setReceivedAt(java.time.LocalDateTime.now().minusDays(2));
        when(events.findTop50ByProcessedFalseOrderByReceivedAtAsc()).thenReturn(java.util.List.of(stale));

        service.retryOrphanCallbacks();

        assertTrue(stale.getProcessed());
        assertEquals("EXPIRED:UNVERIFIED:BANK_UNAVAILABLE", stale.getProcessingResult());
        verify(abb, never()).getOrder(org.mockito.ArgumentMatchers.anyLong(), any(java.time.Duration.class));
    }

    @Test
    void adminRefreshWritesHistoryEvenWithoutChange() {
        when(abb.getOrder(2830L)).thenReturn(detail("INIT"));

        service.adminRefresh(payment, 9L);

        verify(history).record(eq(payment), eq(AbbBnplStatusEvent.MANUAL_REFRESH), eq(AbbBnplStatusEvent.MANUAL_REFRESH),
                eq(9L), eq("INIT"), eq("INIT"), eq("PENDING_USER_ACTION"), eq("PENDING_USER_ACTION"),
                eq(null), eq("ABB-də dəyişiklik yoxdur"));
    }

    @Test
    void adminRefreshAppliesTerminalStatusFromAbb() {
        when(abb.getOrder(2830L)).thenReturn(detail("COMPLETED"));

        service.adminRefresh(payment, 9L);

        assertEquals("COMPLETED", payment.getCode());
        verify(subscriptions).assignFromPaymentDescription(payment, false);
        verify(history).record(eq(payment), eq(AbbBnplStatusEvent.MANUAL_REFRESH), eq(AbbBnplStatusEvent.MANUAL_REFRESH),
                eq(9L), eq("INIT"), eq("COMPLETED"), eq("PENDING_USER_ACTION"), eq("SUCCESS"),
                eq(null), eq("Status dəyişdi: INIT → COMPLETED"));
    }

    @Test
    void adminRefreshKeepsDataWhenAbbFails() {
        when(abb.getOrder(2830L)).thenThrow(new RuntimeException("timeout"));

        BnplPaymentException e = org.junit.jupiter.api.Assertions.assertThrows(BnplPaymentException.class,
                () -> service.adminRefresh(payment, 9L));

        assertEquals("BNPL_BANK_UNAVAILABLE", e.getErrorCode());
        assertEquals(502, e.getHttpStatus().value());
        assertEquals("INIT", payment.getCode());
        verify(payments, never()).save(any());
        verify(history, never()).record(any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
    }

    private AbbBnplCallbackEvent savedEvent() {
        ArgumentCaptor<AbbBnplCallbackEvent> captor = ArgumentCaptor.forClass(AbbBnplCallbackEvent.class);
        verify(events, org.mockito.Mockito.atLeastOnce()).save(captor.capture());
        return captor.getAllValues().getFirst();
    }

    private static BnplCallbackPayload completed() {
        BnplCallbackPayload payload = new BnplCallbackPayload();
        payload.setOrderId(2830L);
        payload.setStatus("COMPLETED");
        return payload;
    }

    private static BnplAbbOrderDetail detail(String status) {
        BnplAbbOrderDetail detail = new BnplAbbOrderDetail();
        detail.setOrderId(2830L);
        detail.setStatus(status);
        return detail;
    }
}
