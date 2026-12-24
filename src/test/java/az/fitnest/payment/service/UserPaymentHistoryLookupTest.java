package az.fitnest.payment.service;

import az.fitnest.payment.client.UserGrpcClient;
import az.fitnest.payment.dto.common.PaymentResponse;
import az.fitnest.payment.exception.ResourceNotFoundException;
import az.fitnest.payment.model.entity.Payment;
import az.fitnest.payment.model.entity.UserCard;
import az.fitnest.payment.repository.PaymentRepository;
import az.fitnest.payment.repository.UserCardRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.MessageSource;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class UserPaymentHistoryLookupTest {

    @Mock
    private UserCardRepository userCardRepository;
    @Mock
    private PaymentRepository paymentRepository;
    @Mock
    private EpointIntegrationService integrationService;
    @Mock
    private AbbIntegrationService abbIntegrationService;
    @Mock
    private UserDisplayNameResolver userDisplayNameResolver;
    @Mock
    private MessageSource messageSource;
    @Mock
    private UserGrpcClient userGrpcClient;

    @InjectMocks
    private UserPaymentService userPaymentService;

    private Payment widgetStoredAsTe;

    @BeforeEach
    void setUp() {
        widgetStoredAsTe = payment(
                111L, 27L, "WIDGET_PAYMENT", "SUCCESS", "te022241588",
                "3e633345-d5f7-4aa6-9e78-4915b6e4236a", "625020306717");
        lenient().when(userDisplayNameResolver.resolveFullName(27L)).thenReturn("Tester");
        lenient().when(paymentRepository.findByOrderId(anyString())).thenReturn(Optional.empty());
        lenient().when(paymentRepository.findByTransactionId(anyString())).thenReturn(Optional.empty());
        lenient().when(paymentRepository.findByTransactionIdIn(anyCollection())).thenReturn(List.of());
    }

    @Test
    void renewalStartsWithTheCardLastRenewedAndSkipsBankOfBaku() {
        when(userCardRepository.findAllByUserId(27L)).thenReturn(List.of(
                card("3e633345-d5f7-4aa6-9e78-4915b6e4236a"), card("ce000000001"), card("ce000000002")));
        Payment last = new Payment();
        last.setCardId("ce000000002");
        when(paymentRepository
                .findFirstByUserIdAndProviderAndStatusAndAutoPaymentEnabledTrueAndCardIdIsNotNullOrderByCreatedDateDesc(
                        27L, "EPOINT", "SUCCESS")).thenReturn(Optional.of(last));

        assertEquals(List.of("ce000000002", "ce000000001"),
                userPaymentService.getRenewalCards(27L).stream().map(c -> c.cardId()).toList());
    }

    private static UserCard card(String cardId) {
        return UserCard.builder().userId(27L).cardId(cardId).cardMask("1234").brand("VISA").build();
    }

    @Test
    void historyLookupFindsWidgetPaymentWhenClientSendsTwAndDbHasTe() {
        stubStored(widgetStoredAsTe);

        PaymentResponse response = userPaymentService.getPaymentByTransactionId("tw022241588", 27L);

        assertEquals(111L, response.paymentId());
        assertEquals("te022241588", response.transactionId());
        assertEquals("625020306717", response.rrn());
        assertEquals("************0239", response.maskedPan());
        assertEquals("Uğurlu", response.status());
    }

    @Test
    void adminHistoryLookupUsesSameTwTeCandidates() {
        stubStored(widgetStoredAsTe);

        PaymentResponse response = userPaymentService.getPaymentByTransactionIdAdmin("tw022241588");

        assertEquals(111L, response.paymentId());
        assertEquals("625020306717", response.rrn());
    }

    @Test
    void historyLookupDoesNotReturnCardPaymentWithSameDigitsForTwQuery() {
        Payment cardOnly = payment(
                201L, 27L, "PAYMENT", "SUCCESS", "te022241588",
                "bbbbbbbb-bbbb-cccc-dddd-eeeeeeeeeeee", "999");
        stubStored(cardOnly);

        assertThrows(ResourceNotFoundException.class,
                () -> userPaymentService.getPaymentByTransactionId("tw022241588", 27L));
    }

    @Test
    void historyLookupExactTwWinsWhenWidgetAndCardShareDigits() {
        Payment widgetTw = payment(
                112L, 27L, "WIDGET_PAYMENT", "SUCCESS", "tw022241588",
                "3e633345-d5f7-4aa6-9e78-4915b6e4236a", "625020306717");
        when(paymentRepository.findByTransactionId("tw022241588")).thenReturn(Optional.of(widgetTw));

        PaymentResponse response = userPaymentService.getPaymentByTransactionId("tw022241588", 27L);

        assertEquals(112L, response.paymentId());
        assertEquals("tw022241588", response.transactionId());
    }

    @Test
    void historyLookupExactTeWinsForCardWhenWidgetAlsoExists() {
        Payment cardTe = payment(
                201L, 27L, "PAYMENT", "SUCCESS", "te022241588",
                "bbbbbbbb-bbbb-cccc-dddd-eeeeeeeeeeee", "999");
        when(paymentRepository.findByTransactionId("te022241588")).thenReturn(Optional.of(cardTe));

        PaymentResponse response = userPaymentService.getPaymentByTransactionId("te022241588", 27L);

        assertEquals(201L, response.paymentId());
        assertEquals("999", response.rrn());
    }

    @Test
    void historyLookupDoesNotReturnAnotherUsersWidgetAlias() {
        Payment otherUser = payment(
                300L, 99L, "WIDGET_PAYMENT", "SUCCESS", "te022241588",
                "cccccccc-bbbb-cccc-dddd-eeeeeeeeeeee", "625020306717");
        stubStored(otherUser);

        assertThrows(ResourceNotFoundException.class,
                () -> userPaymentService.getPaymentByTransactionId("tw022241588", 27L));
    }

    @Test
    void historyLookupStill404WhenNoCandidateExists() {
        assertThrows(ResourceNotFoundException.class,
                () -> userPaymentService.getPaymentByTransactionId("tw022249999", 27L));
    }

    @Test
    void adminHistoryShowsBankOrderIdAndBakuTime() {
        Payment kapital = payment(1L, 27L, "KAPITAL_PAYMENT", "SUCCESS", "KAPITAL_1_2", "KAPITAL_1_2", "625020306717");
        kapital.setProviderOrderId("987654");
        kapital.setCreatedDate(java.time.Instant.parse("2026-12-15T10:26:18Z")
                .atZone(java.time.ZoneId.systemDefault()).toLocalDateTime());
        Payment epoint = payment(2L, 27L, "PAYMENT", "SUCCESS", "te022241588", "order-uuid", null);
        when(paymentRepository.findAdminHistory(org.mockito.ArgumentMatchers.eq(27L),
                org.mockito.ArgumentMatchers.any(org.springframework.data.domain.Pageable.class)))
                .thenReturn(new org.springframework.data.domain.PageImpl<>(List.of(kapital, epoint),
                        org.springframework.data.domain.PageRequest.of(1, 2), 7));

        var page = userPaymentService.getUserPaymentHistoryAdmin(27L, 2, 2);
        assertEquals(7, page.total());
        assertEquals(2, page.page());
        var byTransaction = page.items().stream()
                .collect(java.util.stream.Collectors.toMap(p -> p.transactionId(), p -> p));

        assertEquals("987654", byTransaction.get("KAPITAL_1_2").orderId());
        assertEquals("15.12.2026 14:26", byTransaction.get("KAPITAL_1_2").dateTime());
        assertEquals("625020306717", byTransaction.get("KAPITAL_1_2").rrn());
        assertEquals("order-uuid", byTransaction.get("te022241588").orderId());
    }

    @Test
    void adminPaymentListShowsBankOrderId() {
        Payment kapital = payment(1L, 27L, "KAPITAL_PAYMENT", "SUCCESS", "KAPITAL_1_2", "KAPITAL_1_2", "625020306717");
        kapital.setProviderOrderId("987654");
        when(paymentRepository.findAll()).thenReturn(List.of(kapital));

        assertEquals("987654", userPaymentService.getAllPayments().get(0).orderId());
    }

    @Test
    void bankIdFieldNamesTheIdIssuedByTheBank() {
        assertEquals("transactionId", bankIdField("EPOINT", "te022241588", "ours", null));
        assertEquals(null, bankIdField("EPOINT", "COIN-ours", "ours", null));
        assertEquals("transactionId", bankIdField("ABB", "INTREF", "ours", null));
        assertEquals(null, bankIdField("ABB", null, "ours", null));
        assertEquals("orderId", bankIdField("BOB", "ours", "bank", null));
        assertEquals(null, bankIdField("BOB", "ours", null, null));
        assertEquals("orderId", bankIdField("ABB_BNPL", "ours", "123", null));
        assertEquals("orderId", bankIdField("KAPITAL", "ours", "ours", "987654"));
        assertEquals(null, bankIdField("KAPITAL", "ours", "ours", null));
        assertEquals(null, bankIdField("KAPITAL_BOL_ODE", "BOLODE-1", "BOLODE-1", null));
    }

    private static String bankIdField(String provider, String transactionId, String orderId, String providerOrderId) {
        Payment payment = payment(1L, 27L, "PAYMENT", "SUCCESS", transactionId, orderId, null);
        payment.setProvider(provider);
        payment.setProviderOrderId(providerOrderId);
        return UserPaymentService.bankIdField(payment);
    }

    private void stubStored(Payment... payments) {
        stubInLookup(payments);
    }

    private void stubInLookup(Payment... payments) {
        when(paymentRepository.findByTransactionIdIn(anyCollection())).thenAnswer(invocation -> {
            Collection<String> ids = invocation.getArgument(0);
            List<Payment> out = new ArrayList<>();
            for (Payment payment : payments) {
                if (ids.contains(payment.getTransactionId())) {
                    out.add(payment);
                }
            }
            return out;
        });
    }

    private static Payment payment(
            Long id, Long userId, String type, String status, String transactionId, String orderId, String rrn) {
        Payment payment = new Payment();
        payment.setId(id);
        payment.setUserId(userId);
        payment.setProvider("EPOINT");
        payment.setType(type);
        payment.setStatus(status);
        payment.setAmount(0.10);
        payment.setCurrency("AZN");
        payment.setTransactionId(transactionId);
        payment.setOrderId(orderId);
        payment.setRrn(rrn);
        payment.setCardMask("************0239");
        payment.setCreatedDate(LocalDateTime.of(2026, 9, 7, 20, 21, 21));
        return payment;
    }
}
