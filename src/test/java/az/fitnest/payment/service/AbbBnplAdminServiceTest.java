package az.fitnest.payment.service;

import az.fitnest.payment.client.SubscriptionPackageGrpcClient;
import az.fitnest.payment.client.UserGrpcClient;
import az.fitnest.payment.client.abb.bnpl.AbbBnplProperties;
import az.fitnest.payment.exception.BadRequestException;
import az.fitnest.payment.exception.BnplPaymentException;
import az.fitnest.payment.exception.ResourceNotFoundException;
import az.fitnest.payment.model.entity.AbbBnplStatusEvent;
import az.fitnest.payment.model.entity.Payment;
import az.fitnest.payment.repository.AbbBnplStatusEventRepository;
import az.fitnest.payment.repository.PaymentRepository;
import az.fitnest.payment.service.bnpl.BnplPaymentStore;
import az.fitnest.user.grpc.UserResponse;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.criteria.CriteriaBuilder;
import jakarta.persistence.criteria.CriteriaQuery;
import jakarta.persistence.criteria.Root;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Answers;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AbbBnplAdminServiceTest {

    private final PaymentRepository payments = mock(PaymentRepository.class);
    private final AbbBnplStatusEventRepository events = mock(AbbBnplStatusEventRepository.class);
    private final BnplIntegrationService integration = mock(BnplIntegrationService.class);
    private final UserGrpcClient users = mock(UserGrpcClient.class);
    private final SubscriptionPackageGrpcClient packages = mock(SubscriptionPackageGrpcClient.class);
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    @SuppressWarnings("unchecked")
    private final ValueOperations<String, String> ops = mock(ValueOperations.class);
    private final AbbBnplProperties properties = new AbbBnplProperties();
    private AbbBnplAdminService service;

    @BeforeEach
    void setUp() {
        var store = new BnplPaymentStore(payments, null, new ObjectMapper(), null, null);
        service = new AbbBnplAdminService(payments, events, store, integration, users, packages, redis, properties);
        when(redis.opsForValue()).thenReturn(ops);
    }

    @Test
    @SuppressWarnings("unchecked")
    void listMapsRowsAndResolvesUsersOnce() {
        Payment a = order(1L, "REF-A", "11", 7L);
        Payment b = order(2L, "REF-B", "12", 7L);
        when(payments.findAll(any(Specification.class), any(Pageable.class))).thenReturn(new PageImpl<>(List.of(a, b)));
        when(users.getUsersByIds(List.of(7L))).thenReturn(List.of(user(7L, "Ali", "Aliyev", "+994501234578")));
        when(packages.getOptionDurationMonths(1L, 2L)).thenReturn(6);

        var page = service.list(null, null, null, null, 0, 500);

        verify(users, times(1)).getUsersByIds(any());
        verify(packages, times(1)).getOptionDurationMonths(1L, 2L);
        var item = page.getContent().getFirst();
        assertEquals("REF-A", item.reference());
        assertEquals("11", item.abbOrderId());
        assertEquals("Ali Aliyev", item.customerName());
        assertEquals("+994 50 *** ** 78", item.phone());
        assertEquals("Gold", item.packageName());
        assertEquals(6, item.planDurationMonths());
        assertEquals(12, item.term());
        assertEquals(0, item.amount().compareTo(java.math.BigDecimal.valueOf(300)));
        assertEquals("COMPLETED", item.abbStatus());
        assertEquals("SUCCESS", item.paymentStatus());

        ArgumentCaptor<Pageable> pageable = ArgumentCaptor.forClass(Pageable.class);
        verify(payments).findAll(any(Specification.class), pageable.capture());
        assertEquals(100, pageable.getValue().getPageSize());
        assertEquals("createdDate: DESC", pageable.getValue().getSort().getOrderFor("createdDate").toString());
    }

    @Test
    @SuppressWarnings("unchecked")
    void phoneSearchMatchesCustomersByTheirFullMobile() {
        when(users.searchUserIdsByMobile("050 253 65 26")).thenReturn(List.of(42L));
        when(payments.findAll(any(Specification.class), any(Pageable.class))).thenReturn(new PageImpl<>(List.of()));

        service.list("050 253 65 26", null, null, null, 0, 20);

        verify(users).searchUserIdsByMobile("050 253 65 26");
        ArgumentCaptor<Specification<Payment>> spec = ArgumentCaptor.forClass(Specification.class);
        verify(payments).findAll(spec.capture(), any(Pageable.class));
        Root<Payment> root = mock(Root.class, Answers.RETURNS_DEEP_STUBS);
        spec.getValue().toPredicate(root, mock(CriteriaQuery.class), mock(CriteriaBuilder.class, Answers.RETURNS_DEEP_STUBS));
        verify(root.get("userId")).in(List.of(42L));
    }

    @Test
    @SuppressWarnings("unchecked")
    void nameSearchDoesNotAskIdentityForMobiles() {
        when(payments.findAll(any(Specification.class), any(Pageable.class))).thenReturn(new PageImpl<>(List.of()));
        service.list("ali", null, null, null, 0, 20);
        verify(users, never()).searchUserIdsByMobile(any());
    }

    @Test
    void looksLikePhone() {
        assertTrue(az.fitnest.payment.repository.AbbBnplAdminSpecifications.looksLikePhone("+994 50 253 65 26"));
        assertTrue(az.fitnest.payment.repository.AbbBnplAdminSpecifications.looksLikePhone("0502536526"));
        assertFalse(az.fitnest.payment.repository.AbbBnplAdminSpecifications.looksLikePhone("3525"));
        assertFalse(az.fitnest.payment.repository.AbbBnplAdminSpecifications.looksLikePhone("FITNEST-BNPL-17978"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void searchUsesNameLookupAndFiltersBuild() {
        when(users.searchUserIdsByName("ali", 500)).thenReturn(List.of(7L));
        when(payments.findAll(any(Specification.class), any(Pageable.class))).thenReturn(new PageImpl<>(List.of()));

        service.list(" ali ", List.of("completed", "INIT"), "2026-12-01", "2026-12-21", 0, 20);

        verify(users).searchUserIdsByName("ali", 500);
        ArgumentCaptor<Specification<Payment>> spec = ArgumentCaptor.forClass(Specification.class);
        verify(payments).findAll(spec.capture(), any(Pageable.class));
        Root<Payment> root = mock(Root.class, Answers.RETURNS_DEEP_STUBS);
        CriteriaBuilder cb = mock(CriteriaBuilder.class, Answers.RETURNS_DEEP_STUBS);
        spec.getValue().toPredicate(root, mock(CriteriaQuery.class), cb);
        verify(root).get("provider");
        verify(cb).lessThan(any(jakarta.persistence.criteria.Expression.class), eq(LocalDateTime.of(2026, 12, 22, 0, 0)));
    }

    @Test
    void invalidDateIsRejected() {
        assertThrows(BadRequestException.class, () -> service.list(null, null, "nope", null, 0, 20));
    }

    @Test
    void countsAreZeroFilledForEveryStatus() {
        when(payments.countByCode("ABB_BNPL")).thenReturn(List.of(new Object[]{"COMPLETED", 5L}, new Object[]{"INIT", 2L}));

        var counts = service.counts();

        assertEquals(7, counts.total());
        assertEquals(9, counts.byStatus().size());
        assertEquals(5L, counts.byStatus().get("COMPLETED"));
        assertEquals(0L, counts.byStatus().get("REVERSED"));
    }

    @Test
    void detailIsNotFoundForUnknownOrNonAbbPayments() {
        Payment epoint = order(3L, "EP-1", "99", 7L);
        epoint.setProvider("EPOINT");
        when(payments.findByTransactionId("EP-1")).thenReturn(Optional.of(epoint));

        assertThrows(ResourceNotFoundException.class, () -> service.detail("EP-1"));
        assertThrows(ResourceNotFoundException.class, () -> service.detail("missing"));
    }

    @Test
    void detailAcceptsAbbOrderIdAndFallsBackWithoutHistory() {
        Payment a = order(1L, "REF-A", "11", 7L);
        a.setLastModifiedDate(LocalDateTime.of(2026, 12, 20, 10, 0));
        when(payments.findByOrderId("11")).thenReturn(Optional.of(a));
        when(events.findByPaymentIdOrderByCreatedAtAscIdAsc(1L)).thenReturn(List.of());
        when(events.findFirstByPaymentIdAndActionTypeInOrderByCreatedAtDescIdDesc(eq(1L), any()))
                .thenReturn(Optional.empty());
        when(users.getUsersByIds(any())).thenReturn(List.of(user(7L, "Ali", "Aliyev", "+994501234578")));
        when(redis.getExpire(any(String.class), eq(TimeUnit.SECONDS))).thenReturn(-2L);

        var detail = service.detail("11");

        assertEquals("REF-A", detail.reference());
        assertEquals("ABB_BNPL", detail.paymentMethod());
        assertEquals("+994501234578", detail.customerPhone());
        assertNull(detail.lastStatusSource());
        assertTrue(detail.lastStatusUpdatedAt() != null);
        assertEquals(0, detail.refreshAvailableInSeconds());
        assertEquals("Ödəniş uğurla tamamlandı", detail.statusMessage());
        assertNull(detail.bankSettledAt());
    }

    @Test
    void refreshWithinCooldownIsRejectedWithRetryAfter() {
        Payment a = order(1L, "REF-A", "11", 7L);
        when(payments.findByTransactionId("REF-A")).thenReturn(Optional.of(a));
        when(ops.setIfAbsent(eq("bnpl:admin-refresh:REF-A"), any(), any(Duration.class))).thenReturn(false);
        when(redis.getExpire("bnpl:admin-refresh:REF-A", TimeUnit.SECONDS)).thenReturn(12L);

        BnplPaymentException e = assertThrows(BnplPaymentException.class, () -> service.refresh("REF-A", 1L));

        assertEquals("BNPL_REFRESH_COOLDOWN", e.getErrorCode());
        assertEquals(429, e.getHttpStatus().value());
        assertEquals(12, e.getRetryAfterSeconds());
        verify(integration, never()).adminRefresh(any(), anyLong());
    }

    @Test
    void refreshStillWorksWhenRedisIsDown() {
        Payment a = order(1L, "REF-A", "11", 7L);
        when(payments.findByTransactionId("REF-A")).thenReturn(Optional.of(a));
        when(ops.setIfAbsent(any(), any(), any(Duration.class))).thenThrow(new RuntimeException("redis down"));
        when(redis.getExpire(any(String.class), any(TimeUnit.class))).thenThrow(new RuntimeException("redis down"));
        when(events.findByPaymentIdOrderByCreatedAtAscIdAsc(1L)).thenReturn(List.of());
        when(events.findFirstByPaymentIdAndActionTypeInOrderByCreatedAtDescIdDesc(eq(1L), any()))
                .thenReturn(Optional.of(event(AbbBnplStatusEvent.MANUAL_REFRESH, AbbBnplStatusEvent.MANUAL_REFRESH)));
        when(users.getUsersByIds(any())).thenReturn(List.of());

        var detail = service.refresh("REF-A", 1L);

        verify(integration).adminRefresh(a, 1L);
        assertEquals("MANUAL_REFRESH", detail.lastStatusSource());
        assertEquals(0, detail.refreshAvailableInSeconds());
    }

    @Test
    void refreshRequiresAnAbbOrderId() {
        Payment a = order(1L, "REF-A", null, 7L);
        when(payments.findByTransactionId("REF-A")).thenReturn(Optional.of(a));

        assertThrows(BnplPaymentException.class, () -> service.refresh("REF-A", 1L));
        verify(ops, never()).setIfAbsent(any(), any(), any(Duration.class));
    }

    private static AbbBnplStatusEvent event(String type, String source) {
        AbbBnplStatusEvent e = new AbbBnplStatusEvent();
        e.setActionType(type);
        e.setSource(source);
        e.setCreatedAt(java.time.Instant.parse("2026-12-21T10:00:00Z"));
        return e;
    }

    private static Payment order(Long id, String reference, String orderId, Long userId) {
        Payment p = new Payment();
        p.setId(id);
        p.setProvider("ABB_BNPL");
        p.setTransactionId(reference);
        p.setOrderId(orderId);
        p.setUserId(userId);
        p.setAmount(300d);
        p.setCurrency("AZN");
        p.setCode("COMPLETED");
        p.setStatus("SUCCESS");
        p.setDescription("Gold - option 2,packageId:1,optionId:2");
        p.setBankResponse("{\"productName\":\"Gold - option 2\",\"term\":12,\"phone\":\"+994***578\"}");
        p.setCreatedDate(LocalDateTime.of(2026, 12, 20, 9, 0));
        return p;
    }

    private static UserResponse user(Long id, String first, String last, String mobile) {
        return UserResponse.newBuilder().setUserId(id).setFirstName(first).setLastName(last).setMobile(mobile).build();
    }
}
