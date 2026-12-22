package az.fitnest.payment.service.kapital;

import az.fitnest.order.grpc.PackageNameInfo;
import az.fitnest.payment.client.SubscriptionPackageGrpcClient;
import az.fitnest.payment.dto.kapital.bolode.BolOdeAdminUpdateRequest;
import az.fitnest.payment.dto.kapital.bolode.BolOdeInitRequest;
import az.fitnest.payment.dto.kapital.bolode.BolOdeInitResponse;
import az.fitnest.payment.exception.BadRequestException;
import az.fitnest.payment.exception.BolOdeActiveApplicationException;
import az.fitnest.payment.exception.ConflictException;
import az.fitnest.payment.model.entity.BolOdeApplication;
import az.fitnest.payment.model.entity.Payment;
import az.fitnest.payment.model.enums.BolOdeApplicationStatus;
import az.fitnest.payment.model.enums.BolOdeCancelReason;
import az.fitnest.payment.repository.BolOdeApplicationEventRepository;
import az.fitnest.payment.repository.BolOdeApplicationRepository;
import az.fitnest.payment.repository.PaymentRepository;
import az.fitnest.payment.service.checkout.SubscriptionCheckoutService;
import az.fitnest.payment.service.kapital.bolode.BolOdeApplicationService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Optional;

import az.fitnest.payment.model.entity.BolOdeApplicationEvent;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class BolOdeApplicationServiceTest {

    private static final Long USER = 7L;

    @Mock
    private BolOdeApplicationRepository applicationRepository;
    @Mock
    private BolOdeApplicationEventRepository eventRepository;
    @Mock
    private PaymentRepository paymentRepository;
    @Mock
    private SubscriptionCheckoutService checkoutService;
    @Mock
    private SubscriptionPackageGrpcClient packageClient;
    @Mock
    private az.fitnest.payment.client.UserSubscriptionGrpcClient subscriptionClient;
    @Mock
    private az.fitnest.payment.service.coin.CoinNotificationPublisher notifier;
    @Mock
    private az.fitnest.payment.client.UserGrpcClient userClient;
    @Mock
    private az.fitnest.payment.security.pii.PiiCipher piiCipher;
    @Mock
    private az.fitnest.payment.service.UserDisplayNameResolver nameResolver;

    @InjectMocks
    private BolOdeApplicationService service;

    private BolOdeApplication app(BolOdeApplicationStatus status) {
        BolOdeApplication a = new BolOdeApplication();
        a.setId(11L);
        a.setDisplayId("BÖ-1001");
        a.setUserId(USER);
        a.setStatus(status);
        a.setCreatedAt(Instant.now().minusSeconds(60));
        return a;
    }

    private BolOdeInitRequest validRequest() {
        BolOdeInitRequest r = new BolOdeInitRequest();
        r.setPackageId(1L);
        r.setOptionId(2L);
        r.setFinCode("5abc12d");
        r.setBirthDate(LocalDate.now().minusYears(30));
        r.setContactPhone("050 123 45 67");
        r.setBirbankConsentAccepted(true);
        r.setMygovConsentAccepted(true);
        return r;
    }

    @BeforeEach
    void noExistingActive() {
        lenient().when(applicationRepository.findFirstByUserIdAndStatusInOrderByCreatedAtDesc(eq(USER), any()))
                .thenReturn(Optional.empty());
    }

    // ------------------------------------------------------------------ admin list

    @Test
    @SuppressWarnings("unchecked")
    void adminListAddsCustomerNamesWithOneBatchedLookup() {
        when(applicationRepository.findAll(any(org.springframework.data.jpa.domain.Specification.class), any(org.springframework.data.domain.Pageable.class)))
                .thenReturn(new org.springframework.data.domain.PageImpl<>(java.util.List.of(app(BolOdeApplicationStatus.NEW), app(BolOdeApplicationStatus.NEW))));
        when(nameResolver.buildNameCache(java.util.List.of(USER, USER))).thenReturn(java.util.Map.of(USER, "Emil Rahimov"));

        var page = service.adminList(null, null, null, null, 0, 20);

        assertEquals("Emil Rahimov", page.getContent().get(0).customerName());
        assertEquals("Emil Rahimov", page.getContent().get(1).customerName());
        verify(nameResolver, times(1)).buildNameCache(any());
        verifyNoInteractions(userClient);
    }

    @Test
    @SuppressWarnings("unchecked")
    void adminListShowsRowsWithoutNamesWhenNoneResolved() {
        when(applicationRepository.findAll(any(org.springframework.data.jpa.domain.Specification.class), any(org.springframework.data.domain.Pageable.class)))
                .thenReturn(new org.springframework.data.domain.PageImpl<>(java.util.List.of(app(BolOdeApplicationStatus.NEW))));
        when(nameResolver.buildNameCache(any())).thenReturn(java.util.Map.of());

        var page = service.adminList(null, null, null, null, 0, 20);

        assertNull(page.getContent().get(0).customerName());
        assertEquals("BÖ-1001", page.getContent().get(0).displayId());
    }

    // ------------------------------------------------------------------ init

    @Test
    void initFailsWith409DetailsWhenActiveApplicationExists() {
        when(applicationRepository.findFirstByUserIdAndStatusInOrderByCreatedAtDesc(eq(USER), any()))
                .thenReturn(Optional.of(app(BolOdeApplicationStatus.IN_REVIEW)));

        BolOdeActiveApplicationException ex = assertThrows(BolOdeActiveApplicationException.class,
                () -> service.init(USER, validRequest()));

        assertEquals(11L, ex.getApplicationId());
        assertEquals("BÖ-1001", ex.getDisplayId());
        verifyNoInteractions(checkoutService);
    }

    @Test
    void initRejectsMissingConsent() {
        BolOdeInitRequest r = validRequest();
        r.setMygovConsentAccepted(false);
        assertThrows(BadRequestException.class, () -> service.init(USER, r));
        verify(applicationRepository, never()).saveAndFlush(any());
    }

    @Test
    void initRejectsInvalidFin() {
        BolOdeInitRequest r = validRequest();
        r.setFinCode("AB-12");
        assertThrows(BadRequestException.class, () -> service.init(USER, r));
    }

    @Test
    void initCreatesNewApplicationWithGeneratedDisplayId() {
        when(checkoutService.quote(eq(USER), eq(1L), eq(2L), eq(false)))
                .thenReturn(new SubscriptionCheckoutService.CheckoutQuote(
                        1L, 2L, 120.0, 120.0, "AZN", 6, BigDecimal.ZERO, "ref"));
        when(applicationRepository.nextDisplaySeq()).thenReturn(1042L);
        when(paymentRepository.save(any(Payment.class))).thenAnswer(i -> {
            Payment p = i.getArgument(0);
            p.setId(99L);
            return p;
        });
        when(applicationRepository.saveAndFlush(any(BolOdeApplication.class))).thenAnswer(i -> {
            BolOdeApplication a = i.getArgument(0);
            a.setId(5L);
            a.setCreatedAt(Instant.now());
            return a;
        });

        when(packageClient.getPackageNamesByIds(java.util.List.of(1L)))
                .thenReturn(java.util.List.of(PackageNameInfo.newBuilder().setPackageId(1L).setName("Bronze").build()));

        BolOdeInitResponse res = service.init(USER, validRequest());

        verify(applicationRepository).saveAndFlush(argThat(a -> "Bronze".equals(a.getPackageName())));
        assertEquals("BÖ-1042", res.getDisplayId());
        assertEquals("NEW", res.getStatus());
        assertEquals(6, res.getDurationMonths());
        assertTrue(res.getWaitRemainingSeconds() > 800 && res.getWaitRemainingSeconds() <= 900);
        verify(applicationRepository).saveAndFlush(argThat(a ->
                "5ABC12D".equals(a.getFinCode()) && "+994501234567".equals(a.getContactPhone())
                        && Long.valueOf(99L).equals(a.getPaymentId())));
        verify(eventRepository).save(argThat(e -> "SYSTEM".equals(e.getActorType())));
    }

    // ---------------------------------------------------------------- cancel

    @Test
    void cancelAllowedFromNewPendingInReview() {
        for (BolOdeApplicationStatus s : new BolOdeApplicationStatus[]{
                BolOdeApplicationStatus.NEW, BolOdeApplicationStatus.PENDING, BolOdeApplicationStatus.IN_REVIEW}) {
            BolOdeApplication a = app(s);
            when(applicationRepository.findByIdForUpdate(11L)).thenReturn(Optional.of(a));
            when(applicationRepository.save(a)).thenReturn(a);

            service.cancel(USER, 11L, null, "fikrimi dəyişdim");

            assertEquals(BolOdeApplicationStatus.CANCELLED, a.getStatus(), "from " + s);
        }
    }

    @Test
    void cancelRejectedFromApprovedDeclinedCancelled() {
        for (BolOdeApplicationStatus s : new BolOdeApplicationStatus[]{
                BolOdeApplicationStatus.APPROVED, BolOdeApplicationStatus.DECLINED, BolOdeApplicationStatus.CANCELLED}) {
            when(applicationRepository.findByIdForUpdate(11L)).thenReturn(Optional.of(app(s)));
            assertThrows(ConflictException.class, () -> service.cancel(USER, 11L, null, "fikrimi dəyişdim"), "from " + s);
        }
        verify(applicationRepository, never()).save(any());
    }

    @Test
    void cancelOfAnotherUsersApplicationIsForbidden() {
        when(applicationRepository.findByIdForUpdate(11L))
                .thenReturn(Optional.of(app(BolOdeApplicationStatus.NEW)));
        assertThrows(az.fitnest.payment.exception.ForbiddenException.class,
                () -> service.cancel(999L, 11L, null, "səbəb"));
        verify(applicationRepository, never()).save(any());
    }

    @Test
    void cancelNeedsAReasonOfAtMostHundredCharacters() {
        for (String bad : new String[]{"", "  \n ", "ə".repeat(101)}) {
            assertThrows(BadRequestException.class, () -> service.cancel(USER, 11L, null, bad));
        }
        verify(applicationRepository, never()).save(any());

        assertEquals(BolOdeApplicationService.LEGACY_CANCEL_REASON, BolOdeApplicationService.normalizeCancelReason(null));
        for (String ok : new String[]{"ə".repeat(100), "😀".repeat(100)}) {
            BolOdeApplication a = app(BolOdeApplicationStatus.NEW);
            when(applicationRepository.findByIdForUpdate(11L)).thenReturn(Optional.of(a));
            when(applicationRepository.save(a)).thenReturn(a);
            assertEquals(ok, service.cancel(USER, 11L, null, ok).getDeclineReason());
        }
    }

    @Test
    void cancelIsAuditedAsTheCustomersWithTheReason() {
        BolOdeApplication a = app(BolOdeApplicationStatus.IN_REVIEW);
        a.setDeclineReasonVisibleToCustomer(false);
        when(applicationRepository.findByIdForUpdate(11L)).thenReturn(Optional.of(a));
        when(applicationRepository.save(a)).thenReturn(a);

        assertEquals("artıq ehtiyac yoxdur", service.cancel(USER, 11L, null, "  artıq ehtiyac yoxdur ").getDeclineReason());

        verify(eventRepository).save(argThat(e -> "CUSTOMER_CANCEL".equals(e.getActionType())
                && "USER".equals(e.getActorType()) && "artıq ehtiyac yoxdur".equals(e.getReason())
                && e.getFromStatus() == BolOdeApplicationStatus.IN_REVIEW
                && e.getToStatus() == BolOdeApplicationStatus.CANCELLED));
        verify(notifier).sendAdminPush(any(), contains("artıq ehtiyac yoxdur"), eq(java.util.Map.of("targetType", "BOL_ODE", "targetId", "11")));
        verify(notifier, never()).sendPush(any(), any(), any());
    }

    @Test
    void readyCancelReasonNeedsNoTextAndIsAuditedWithItsCode() {
        BolOdeApplication a = app(BolOdeApplicationStatus.NEW);
        when(applicationRepository.findByIdForUpdate(11L)).thenReturn(Optional.of(a));
        when(applicationRepository.save(a)).thenReturn(a);

        assertEquals("Fikrimi dəyişdim",
                service.cancel(USER, 11L, BolOdeCancelReason.CHANGED_MIND, "başqa mətn").getDeclineReason());

        verify(eventRepository).save(argThat(e -> "CHANGED_MIND".equals(e.getReasonCode())
                && "Fikrimi dəyişdim".equals(e.getReason())));
    }

    @Test
    void otherCancelReasonNeedsTheCustomersOwnText() {
        for (String bad : new String[]{null, "", "  ", "ə".repeat(101)}) {
            assertThrows(BadRequestException.class, () -> service.cancel(USER, 11L, BolOdeCancelReason.OTHER, bad));
        }
        BolOdeApplication a = app(BolOdeApplicationStatus.NEW);
        when(applicationRepository.findByIdForUpdate(11L)).thenReturn(Optional.of(a));
        when(applicationRepository.save(a)).thenReturn(a);

        assertEquals("köçürəm", service.cancel(USER, 11L, BolOdeCancelReason.OTHER, " köçürəm ").getDeclineReason());

        verify(eventRepository).save(argThat(e -> "OTHER".equals(e.getReasonCode()) && "köçürəm".equals(e.getReason())));
    }

    @Test
    void cancelSucceedsWhenAdminsCannotBeNotified() {
        BolOdeApplication a = app(BolOdeApplicationStatus.NEW);
        when(applicationRepository.findByIdForUpdate(11L)).thenReturn(Optional.of(a));
        when(applicationRepository.save(a)).thenReturn(a);
        doThrow(new IllegalStateException("kafka")).when(notifier).sendAdminPush(any(), any(), any());

        assertEquals("CANCELLED", service.cancel(USER, 11L, null, "səbəb").getStatus());
    }

    // ----------------------------------------------------------- admin patch

    @Test
    void declineWithoutReasonIsBadRequest() {
        when(applicationRepository.findByIdForUpdate(11L))
                .thenReturn(Optional.of(app(BolOdeApplicationStatus.IN_REVIEW)));
        BolOdeAdminUpdateRequest req = new BolOdeAdminUpdateRequest();
        req.setStatus(BolOdeApplicationStatus.DECLINED);
        req.setDeclineReason("   ");

        assertThrows(BadRequestException.class, () -> service.adminUpdate(11L, 1L, req));
        verify(applicationRepository, never()).save(any());
    }

    @Test
    void declineWithReasonSucceedsAndIsAudited() {
        BolOdeApplication a = app(BolOdeApplicationStatus.IN_REVIEW);
        when(applicationRepository.findByIdForUpdate(11L)).thenReturn(Optional.of(a));
        when(applicationRepository.save(a)).thenReturn(a);
        BolOdeAdminUpdateRequest req = new BolOdeAdminUpdateRequest();
        req.setStatus(BolOdeApplicationStatus.DECLINED);
        req.setDeclineReason("Kredit tarixçəsi uyğun deyil");

        service.adminUpdate(11L, 1L, req);

        assertEquals(BolOdeApplicationStatus.DECLINED, a.getStatus());
        verify(eventRepository).save(argThat(e -> "ADMIN".equals(e.getActorType())
                && "Kredit tarixçəsi uyğun deyil".equals(e.getDeclineReason())));
        verify(notifier).sendPush(eq(USER), eq("Müraciətin təsdiqlənmədi"), any());
    }

    @Test
    void terminalApplicationCannotChangeStatus() {
        when(applicationRepository.findByIdForUpdate(11L))
                .thenReturn(Optional.of(app(BolOdeApplicationStatus.CANCELLED)));
        BolOdeAdminUpdateRequest req = new BolOdeAdminUpdateRequest();
        req.setStatus(BolOdeApplicationStatus.IN_REVIEW);

        assertThrows(ConflictException.class, () -> service.adminUpdate(11L, 1L, req));
    }

    // ------------------------------------------------- reopen / assign

    @Test
    void reopenRequiresNonBlankReason() {
        when(applicationRepository.findByIdForUpdate(11L))
                .thenReturn(Optional.of(app(BolOdeApplicationStatus.APPROVED)));
        assertThrows(BadRequestException.class, () -> service.adminReopen(11L, 1L, "  "));
    }

    @Test
    void reopenRejectsOpenStatus() {
        when(applicationRepository.findByIdForUpdate(11L))
                .thenReturn(Optional.of(app(BolOdeApplicationStatus.NEW)));
        assertThrows(ConflictException.class, () -> service.adminReopen(11L, 1L, "səbəb"));
    }

    @Test
    void reopenRejectsDeclined() {
        when(applicationRepository.findByIdForUpdate(11L))
                .thenReturn(Optional.of(app(BolOdeApplicationStatus.DECLINED)));
        assertThrows(ConflictException.class, () -> service.adminReopen(11L, 1L, "səbəb"));
    }

    @Test
    void cancelRequiresReason() {
        when(applicationRepository.findByIdForUpdate(11L))
                .thenReturn(Optional.of(app(BolOdeApplicationStatus.IN_REVIEW)));
        BolOdeAdminUpdateRequest req = new BolOdeAdminUpdateRequest();
        req.setStatus(BolOdeApplicationStatus.CANCELLED);
        assertThrows(BadRequestException.class, () -> service.adminUpdate(11L, 1L, req));
    }

    @Test
    void approvalSendsPush() {
        BolOdeApplication a = app(BolOdeApplicationStatus.IN_REVIEW);
        when(applicationRepository.findByIdForUpdate(11L)).thenReturn(Optional.of(a));
        when(applicationRepository.save(a)).thenReturn(a);
        BolOdeAdminUpdateRequest req = new BolOdeAdminUpdateRequest();
        req.setStatus(BolOdeApplicationStatus.APPROVED);

        service.adminUpdate(11L, 1L, req);

        verify(notifier).sendPush(eq(USER), eq("Müraciətin təsdiqləndi"), any());
    }

    @Test
    void pushTextIsLocalized() {
        for (String lang : new String[]{"az", "en", "ru"}) {
            String approve = BolOdeApplicationService.pushText("approve", lang, "BÖ-1")[1];
            String decline = BolOdeApplicationService.pushText("decline", lang, "BÖ-1")[1];
            assertTrue(approve.contains("BÖ-1") && decline.contains("BÖ-1"));
            assertNotEquals(approve, decline);
        }
        assertTrue(BolOdeApplicationService.pushText("assign", "ru", "Bronze")[0].contains("подписка"));
        assertTrue(BolOdeApplicationService.pushText("cancel", "en", "BÖ-1")[0].contains("cancelled"));
        assertEquals("Abunəliyin aktivləşdi", BolOdeApplicationService.pushText("assign", "xx", "Bronze")[0]);
    }

    @Test
    void reopenMovesClosedToInReviewAndLogsReason() {
        when(applicationRepository.findByIdForUpdate(11L))
                .thenReturn(Optional.of(app(BolOdeApplicationStatus.APPROVED)));
        when(applicationRepository.saveAndFlush(any(BolOdeApplication.class))).thenAnswer(i -> i.getArgument(0));

        service.adminReopen(11L, 1L, " səhv təsdiq ");

        verify(eventRepository).save(argThat(e -> "REOPENED".equals(e.getActionType())
                && "səhv təsdiq".equals(e.getReason())));
        verify(eventRepository).save(argThat(e -> "AUTO_REVIEW_ON_REOPEN".equals(e.getActionType())
                && e.getToStatus() == BolOdeApplicationStatus.IN_REVIEW));
    }

    @Test
    void reopenDropsTheOldCancelReason() {
        BolOdeApplication a = app(BolOdeApplicationStatus.CANCELLED);
        a.setDeclineReason("müştərinin səbəbi");
        when(applicationRepository.findByIdForUpdate(11L)).thenReturn(Optional.of(a));
        when(applicationRepository.saveAndFlush(a)).thenReturn(a);

        service.adminReopen(11L, 1L, "müştəri fikrini dəyişdi");

        assertNull(a.getDeclineReason());
    }

    @Test
    void reopenRejectedWhileAnotherApplicationIsActive() {
        when(applicationRepository.findByIdForUpdate(11L))
                .thenReturn(Optional.of(app(BolOdeApplicationStatus.CANCELLED)));
        BolOdeApplication other = app(BolOdeApplicationStatus.NEW);
        other.setId(12L);
        when(applicationRepository.findFirstByUserIdAndStatusInOrderByCreatedAtDesc(USER, BolOdeApplicationStatus.ACTIVE))
                .thenReturn(Optional.of(other));

        assertThrows(ConflictException.class, () -> service.adminReopen(11L, 1L, "səbəb"));
    }

    @Test
    void adminCancelIsLoggedAsItsOwnAction() {
        when(applicationRepository.findByIdForUpdate(11L))
                .thenReturn(Optional.of(app(BolOdeApplicationStatus.IN_REVIEW)));
        when(applicationRepository.save(any(BolOdeApplication.class))).thenAnswer(i -> i.getArgument(0));
        BolOdeAdminUpdateRequest req = new BolOdeAdminUpdateRequest();
        req.setStatus(BolOdeApplicationStatus.CANCELLED);
        req.setDeclineReason("müştəri imtina etdi");

        service.adminUpdate(11L, 1L, req);

        verify(applicationRepository).save(argThat(a -> Long.valueOf(1L).equals(a.getAssignedAdminUserId())));
        verify(eventRepository).save(argThat(e -> "ADMIN_CANCEL".equals(e.getActionType())
                && "müştəri imtina etdi".equals(e.getDeclineReason())));
    }

    @Test
    void reopenOfInReviewNeedsNoReason() {
        when(applicationRepository.findByIdForUpdate(11L))
                .thenReturn(Optional.of(app(BolOdeApplicationStatus.IN_REVIEW)));
        when(applicationRepository.saveAndFlush(any(BolOdeApplication.class))).thenAnswer(i -> i.getArgument(0));

        service.adminReopen(11L, 1L, "");

        verify(eventRepository).save(argThat(e -> "REOPENED".equals(e.getActionType()) && e.getReason() == null));
    }

    @Test
    void reopenAllowsInReviewApplication() {
        when(applicationRepository.findByIdForUpdate(11L))
                .thenReturn(Optional.of(app(BolOdeApplicationStatus.IN_REVIEW)));
        when(applicationRepository.saveAndFlush(any(BolOdeApplication.class))).thenAnswer(i -> i.getArgument(0));

        service.adminReopen(11L, 1L, "qeyd");

        verify(eventRepository).save(argThat(e -> "REOPENED".equals(e.getActionType())));
        verifyNoInteractions(paymentRepository);
    }

    @Test
    void reopeningTwiceKeepsApprovedCancelOnlyRule() {
        when(applicationRepository.findByIdForUpdate(11L))
                .thenReturn(Optional.of(app(BolOdeApplicationStatus.IN_REVIEW)));
        BolOdeApplicationEvent first = new BolOdeApplicationEvent();
        first.setActionType("REOPENED");
        first.setFromStatus(BolOdeApplicationStatus.APPROVED);
        BolOdeApplicationEvent second = new BolOdeApplicationEvent();
        second.setActionType("REOPENED");
        second.setFromStatus(BolOdeApplicationStatus.IN_REVIEW);
        when(eventRepository.findByApplicationIdOrderByCreatedAtAscIdAsc(11L)).thenReturn(java.util.List.of(first, second));
        BolOdeAdminUpdateRequest req = new BolOdeAdminUpdateRequest();
        for (BolOdeApplicationStatus forbidden : new BolOdeApplicationStatus[]{
                BolOdeApplicationStatus.CANCELLED, BolOdeApplicationStatus.DECLINED, BolOdeApplicationStatus.PENDING}) {
            req.setStatus(forbidden);
            req.setDeclineReason("səbəb");
            assertThrows(ConflictException.class, () -> service.adminUpdate(11L, 1L, req), forbidden.name());
        }
        assertThrows(ConflictException.class, () -> service.cancel(USER, 11L, null, "fikrimi dəyişdim"));
        verify(applicationRepository, never()).save(any());
    }

    @Test
    void assignSubscriptionRejectedUnlessApproved() {
        when(applicationRepository.findByIdForUpdate(11L))
                .thenReturn(Optional.of(app(BolOdeApplicationStatus.IN_REVIEW)));
        assertThrows(ConflictException.class, () -> service.adminAssignSubscription(11L, 1L, null, null));
        verifyNoInteractions(subscriptionClient);
    }

    @Test
    void assignSubscriptionCallsOrderOnceAndLogsEvent() {
        BolOdeApplication a = app(BolOdeApplicationStatus.APPROVED);
        a.setPackageId(1L);
        a.setOptionId(2L);
        when(applicationRepository.findByIdForUpdate(11L)).thenReturn(Optional.of(a));

        service.adminAssignSubscription(11L, 1L, null, null);

        verify(subscriptionClient).assignBolOdeSubscription(USER, 1L, 2L, null);
        verify(eventRepository).save(argThat(e -> "SUBSCRIPTION_ASSIGNED".equals(e.getActionType())));
    }

    @Test
    void removedSubscriptionCanBeAssignedAgain() {
        BolOdeApplication a = app(BolOdeApplicationStatus.APPROVED);
        a.setPackageId(1L);
        a.setOptionId(2L);
        when(applicationRepository.findByIdForUpdate(11L)).thenReturn(Optional.of(a));
        BolOdeApplicationEvent assigned = new BolOdeApplicationEvent();
        assigned.setActionType("SUBSCRIPTION_ASSIGNED");
        BolOdeApplicationEvent removed = new BolOdeApplicationEvent();
        removed.setActionType("SUBSCRIPTION_REMOVED");
        when(eventRepository.findByApplicationIdOrderByCreatedAtAscIdAsc(11L))
                .thenReturn(java.util.List.of(assigned, removed));

        service.adminAssignSubscription(11L, 1L, null, null);

        verify(subscriptionClient).assignBolOdeSubscription(USER, 1L, 2L, null);
    }

    @Test
    void assignSubscriptionUsesOverriddenPackage() {
        BolOdeApplication a = app(BolOdeApplicationStatus.APPROVED);
        a.setPackageId(1L);
        a.setOptionId(2L);
        when(applicationRepository.findByIdForUpdate(11L)).thenReturn(Optional.of(a));

        assertThrows(BadRequestException.class, () -> service.adminAssignSubscription(11L, 1L, 3L, 4L));
        verifyNoInteractions(subscriptionClient);

        when(packageClient.checkOptionInPackageExists(3L, 4L)).thenReturn(true);
        when(packageClient.getOptionDurationMonths(3L, 4L)).thenReturn(6);
        service.adminAssignSubscription(11L, 1L, 3L, 4L);

        verify(subscriptionClient).assignBolOdeSubscription(USER, 3L, 4L, null);
    }

    // ------------------------------------------------------ status-check

    private void apps(BolOdeApplication... a) {
        when(applicationRepository.findByUserIdOrderByCreatedAtDesc(USER)).thenReturn(java.util.List.of(a));
    }

    @Test
    void statusCheckNoApplicationsNotBlocking() {
        apps();
        assertFalse(service.statusCheck(USER).isHasBlockingApplication());
    }

    @Test
    void statusCheckInReviewBlocksAsUnderReview() {
        apps(app(BolOdeApplicationStatus.IN_REVIEW));
        var r = service.statusCheck(USER);
        assertTrue(r.isHasBlockingApplication());
        assertEquals("UNDER_REVIEW", r.getStatus());
    }

    @Test
    void statusCheckApprovedBlocksOnlyWhileSubscriptionActive() {
        apps(app(BolOdeApplicationStatus.APPROVED));
        when(subscriptionClient.getActiveSubscription(USER)).thenReturn(
                az.fitnest.order.grpc.ActiveSubscriptionResponse.newBuilder()
                        .setSubscriptionStatus("ACTIVE").setRemainingLimit(5).setExpiresAt("2027-03-15T00:00:00Z").build());
        var r = service.statusCheck(USER);
        assertTrue(r.isHasBlockingApplication());
        assertEquals("2027-03-15T00:00:00Z", r.getSubscriptionActiveUntil());

        // both limits exhausted (remaining 0, no home gym) -> new purchase allowed
        when(subscriptionClient.getActiveSubscription(USER)).thenReturn(
                az.fitnest.order.grpc.ActiveSubscriptionResponse.newBuilder().setSubscriptionStatus("ACTIVE").build());
        assertFalse(service.statusCheck(USER).isHasBlockingApplication());

        // standard limit spent but home gym still open -> still blocks
        when(subscriptionClient.getActiveSubscription(USER)).thenReturn(
                az.fitnest.order.grpc.ActiveSubscriptionResponse.newBuilder()
                        .setSubscriptionStatus("ACTIVE").setHomeGymMode(true).build());
        assertTrue(service.statusCheck(USER).isHasBlockingApplication());
    }

    @Test
    void statusCheckDeclinedNeverBlocks() {
        BolOdeApplication declined = app(BolOdeApplicationStatus.DECLINED);
        declined.setUpdatedAt(Instant.now());
        apps(declined);
        assertFalse(service.statusCheck(USER).isHasBlockingApplication());
    }

    // ---------------------------------------------------------------- SLA

    @Test
    void waitRemainingIsZeroForDecidedApplications() {
        assertEquals(0, service.waitRemainingSeconds(app(BolOdeApplicationStatus.APPROVED)));
        assertTrue(service.waitRemainingSeconds(app(BolOdeApplicationStatus.NEW)) > 0);
    }

    @Test
    void adminCountsListsEveryStatusWithZeroForEmptyOnes() {
        when(applicationRepository.countPerStatus()).thenReturn(java.util.List.of(
                new Object[]{BolOdeApplicationStatus.NEW, 3L},
                new Object[]{BolOdeApplicationStatus.APPROVED, 5L}));

        var counts = service.adminCounts();

        assertEquals(8L, counts.total());
        assertEquals(3L, counts.byStatus().get(BolOdeApplicationStatus.NEW));
        assertEquals(5L, counts.byStatus().get(BolOdeApplicationStatus.APPROVED));
        assertEquals(0L, counts.byStatus().get(BolOdeApplicationStatus.DECLINED));
        assertEquals(BolOdeApplicationStatus.values().length, counts.byStatus().size());
    }

    @Test
    void searchMatchesTheAdminsWildcardsAsTyped() {
        assertEquals("%bö-12%", BolOdeApplicationService.containsPattern("  BÖ-12 "));
        assertEquals("%50\\%\\_x\\\\%", BolOdeApplicationService.containsPattern("50%_x\\"));
    }
}
