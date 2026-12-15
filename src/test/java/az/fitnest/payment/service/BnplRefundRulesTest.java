package az.fitnest.payment.service;

import az.fitnest.payment.client.abb.bnpl.AbbBnplProperties;
import az.fitnest.payment.dto.abb.bnpl.BnplCallbackPayload;
import az.fitnest.payment.dto.abb.bnpl.BnplInitRequest;
import az.fitnest.payment.event.PaymentOutboxService;
import az.fitnest.payment.exception.BnplPaymentException;
import az.fitnest.payment.model.entity.Payment;
import az.fitnest.payment.model.enums.BnplOrderStatus;
import az.fitnest.payment.repository.AbbBnplCallbackEventRepository;
import az.fitnest.payment.repository.PaymentRepository;
import az.fitnest.payment.service.bnpl.BnplPaymentStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** PO decisions of 2026-12-15 on BNPL refunds, order access and promo codes. */
class BnplRefundRulesTest {

    private final PaymentRepository payments = mock(PaymentRepository.class);
    private final PaymentSubscriptionService subscriptions = mock(PaymentSubscriptionService.class);
    private final AbbBnplProperties properties = new AbbBnplProperties();
    private final Payment payment = new Payment();
    private BnplPaymentStore store;
    private BnplIntegrationService service;

    @BeforeEach
    void setUp() {
        properties.setMaintenanceMode(false);
        AbbBnplCallbackEventRepository events = mock(AbbBnplCallbackEventRepository.class);
        when(events.save(any())).thenAnswer(call -> call.getArgument(0));
        store = new BnplPaymentStore(payments, events,
                new ObjectMapper(), mock(PaymentOutboxService.class));
        service = new BnplIntegrationService(properties, null, store, subscriptions, null, null,
                new ObjectMapper(), null);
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
    }

    @Test
    void repeatedPartialRefundCallback_isCountedOnceAndKeepsSubscription() {
        BnplCallbackPayload payload = new BnplCallbackPayload();
        payload.setOrderId(2830L);
        payload.setStatus("COMPLETED");
        payload.setPartialReverseCount(1);
        payload.setPartialReverseAmount(100d);

        service.processCallback(payload, null, null);
        service.processCallback(payload, null, null);

        assertEquals(0, store.readReversedAmount(payment).compareTo(BigDecimal.valueOf(100)));
        assertEquals("SUCCESS", payment.getStatus());
        verify(subscriptions, never()).onPaymentReversed(any());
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
}
