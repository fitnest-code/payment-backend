package az.fitnest.payment.service;

import az.fitnest.payment.dto.abb.bnpl.BnplApplicationsPage;
import az.fitnest.payment.dto.abb.bnpl.BnplHistoryItem;
import az.fitnest.payment.dto.abb.bnpl.BnplStatusResponse;
import az.fitnest.payment.exception.BnplPaymentException;
import az.fitnest.payment.model.entity.AbbBnplStatusEvent;
import az.fitnest.payment.model.entity.Payment;
import az.fitnest.payment.repository.AbbBnplStatusEventRepository;
import az.fitnest.payment.repository.PaymentRepository;
import az.fitnest.payment.service.bnpl.BnplPaymentStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class BnplMyApplicationsServiceTest {

    private final PaymentRepository payments = mock(PaymentRepository.class);
    private final AbbBnplStatusEventRepository events = mock(AbbBnplStatusEventRepository.class);
    private final BnplPaymentStore store = new BnplPaymentStore(mock(PaymentRepository.class), null, new ObjectMapper(), null, null);
    private final BnplIntegrationService integration = mock(BnplIntegrationService.class);
    private final BnplMyApplicationsService service = new BnplMyApplicationsService(payments, events, store, integration);

    private static AbbBnplStatusEvent ev(String action, String to, int minute, String amount) {
        AbbBnplStatusEvent e = new AbbBnplStatusEvent();
        e.setActionType(action);
        e.setToAbbStatus(to);
        e.setCreatedAt(Instant.parse("2026-12-17T06:00:00Z").plusSeconds(60L * minute));
        e.setAmount(amount == null ? null : new BigDecimal(amount));
        return e;
    }

    private static List<String> statuses(List<BnplHistoryItem> h) {
        return h.stream().map(BnplHistoryItem::status).toList();
    }

    @Test
    void history_showsEachStatusOnce_andReversalsWithAmounts() {
        List<BnplHistoryItem> h = BnplMyApplicationsService.toHistory(List.of(
                ev(AbbBnplStatusEvent.CREATED, "INIT", 0, "228"),
                ev(AbbBnplStatusEvent.STATUS_CHANGED, "IN_PROGRESS", 3, null),
                ev(AbbBnplStatusEvent.MANUAL_REFRESH, "IN_PROGRESS", 4, null),
                ev(AbbBnplStatusEvent.STATUS_CHANGED, "COMPLETED", 5, null),
                ev(AbbBnplStatusEvent.PARTIAL_REVERSE, "COMPLETED", 60, "50"),
                ev(AbbBnplStatusEvent.PARTIAL_REVERSE, "REVERSED", 90, "178"),
                ev(AbbBnplStatusEvent.STATUS_CHANGED, "REVERSED", 91, null)));

        assertEquals(List.of("INIT", "IN_PROGRESS", "COMPLETED", "PARTIAL_REVERSE", "PARTIAL_REVERSE", "REVERSED"),
                statuses(h));
        assertNull(h.get(0).amount(), "INIT carries no amount");
        assertEquals(new BigDecimal("50"), h.get(3).amount());
        assertEquals(Instant.parse("2026-12-17T06:03:00Z"), h.get(1).occurredAt());
    }

    @Test
    void history_fullReverse_thenItsCallback_isOneStep() {
        List<BnplHistoryItem> h = BnplMyApplicationsService.toHistory(List.of(
                ev(AbbBnplStatusEvent.CREATED, "INIT", 0, null),
                ev(AbbBnplStatusEvent.STATUS_CHANGED, "COMPLETED", 2, null),
                ev(AbbBnplStatusEvent.FULL_REVERSE, "REVERSED", 30, "576"),
                ev(AbbBnplStatusEvent.STATUS_CHANGED, "REVERSED", 31, null)));
        assertEquals(List.of("INIT", "COMPLETED", "REVERSED"), statuses(h));
        assertEquals(new BigDecimal("576"), h.get(2).amount());
    }

    @Test
    void list_mapsBothProviders_andTellsIfThereIsMore() {
        String meta = "{\"productName\":\"Gold - option 7\",\"term\":4,\"planMonths\":3,"
                + "\"partialReverseCount\":1,\"reversedAmount\":50}";
        List<Object[]> rows = new ArrayList<>();
        rows.add(new Object[]{"ABB_BNPL", "REF1", OffsetDateTime.of(2026, 12, 17, 6, 3, 0, 0, ZoneOffset.UTC),
                "COMPLETED", 228.0, "AZN", meta, null, null});
        rows.add(new Object[]{"KAPITAL_BOL_ODE", "41", Instant.parse("2026-12-16T10:00:00Z"),
                "DECLINED", new BigDecimal("312.00"), "AZN", null, "Silver", 6});
        rows.add(new Object[]{"KAPITAL_BOL_ODE", "40", Instant.parse("2026-12-15T10:00:00Z"),
                "APPROVED", 115.0, "AZN", null, "Gold", 3});
        when(payments.findMyBnplApplications(eq(7L), any(), any(), anyBoolean(), any(), eq(3), eq(2L)))
                .thenReturn(rows);

        BnplApplicationsPage page = service.list(7L, 1, 2, null, null, null);

        assertTrue(page.hasNext());
        assertEquals(2, page.items().size());
        var abb = page.items().get(0);
        assertEquals("Gold", abb.packageName());
        assertEquals(3, abb.planDurationMonths());
        assertTrue(abb.terminal());
        assertEquals(new BigDecimal("50.00"), abb.reversedAmount());
        var bol = page.items().get(1);
        assertEquals(312.0, bol.amount());
        assertEquals(6, bol.planDurationMonths());
        assertTrue(bol.terminal());
        assertNull(bol.reversedAmount());
    }

    @Test
    void list_filters_areBakuDaysInclusive_andStatusesChecked() {
        when(payments.findMyBnplApplications(anyLong(), any(), any(), anyBoolean(), any(), anyInt(), anyLong()))
                .thenReturn(List.of());
        service.list(7L, 0, 20, List.of("completed", " APPROVED "), LocalDate.of(2026, 12, 1), LocalDate.of(2026, 12, 1));
        verify(payments).findMyBnplApplications(7L, Instant.parse("2026-11-30T20:00:00Z"),
                Instant.parse("2026-12-01T20:00:00Z"), false, new java.util.TreeSet<>(List.of("APPROVED", "COMPLETED")), 21, 0L);

        assertThrows(BnplPaymentException.class, () -> service.list(7L, 0, 20, List.of("DROP TABLE"), null, null));
        assertThrows(BnplPaymentException.class, () -> service.list(7L, 0, 51, null, null, null));
        assertThrows(BnplPaymentException.class, () -> service.list(7L, -1, 20, null, null, null));
        assertThrows(BnplPaymentException.class,
                () -> service.list(7L, 0, 20, null, LocalDate.of(2026, 12, 2), LocalDate.of(2026, 12, 1)));
    }

    @Test
    void detail_someoneElsesOrder_is404() {
        when(payments.findByTransactionIdAndUserIdAndProvider("REF1", 7L, "ABB_BNPL"))
                .thenReturn(java.util.Optional.empty());
        BnplPaymentException e = assertThrows(BnplPaymentException.class, () -> service.abbDetail(7L, "REF1"));
        assertEquals(404, e.getHttpStatus().value());
        verifyNoInteractions(events, integration);
    }

    @Test
    void detail_finishedOrder_hasNoBankAppLink() {
        Payment p = new Payment();
        p.setId(5L);
        when(payments.findByTransactionIdAndUserIdAndProvider("REF1", 7L, "ABB_BNPL")).thenReturn(java.util.Optional.of(p));
        when(integration.toStatusResponse(p, null)).thenReturn(
                BnplStatusResponse.builder().terminal(true).bankAppUrl("abb://x").build());
        when(events.findByPaymentIdOrderByCreatedAtAscIdAsc(5L)).thenReturn(List.of(ev(AbbBnplStatusEvent.CREATED, "INIT", 0, null)));

        BnplStatusResponse r = service.abbDetail(7L, "REF1");
        assertNull(r.getBankAppUrl());
        assertEquals(1, r.getHistory().size());
    }

    @Test
    void detail_refusedAtSubmit_isFailedNotWaiting() {
        Payment p = new Payment();
        p.setId(6L);
        p.setCode("INIT");
        p.setStatus("FAILED");
        when(payments.findByTransactionIdAndUserIdAndProvider("REF2", 7L, "ABB_BNPL")).thenReturn(java.util.Optional.of(p));
        when(integration.toStatusResponse(p, az.fitnest.payment.model.enums.BnplOrderStatus.FAILED)).thenReturn(
                BnplStatusResponse.builder().abbStatus("FAILED").terminal(true).bankAppUrl("abb://x").build());
        when(events.findByPaymentIdOrderByCreatedAtAscIdAsc(6L)).thenReturn(List.of(ev(AbbBnplStatusEvent.CREATED, "INIT", 0, null)));

        BnplStatusResponse r = service.abbDetail(7L, "REF2");
        assertEquals("FAILED", r.getAbbStatus());
        assertNull(r.getBankAppUrl());
        assertEquals(List.of("INIT", "FAILED"), statuses(r.getHistory()));
    }

    @Test
    void callbackTime_isUsedOnlyWhenBelievable() {
        Payment p = new Payment();
        p.setCreatedDate(LocalDateTime.now().minusHours(1));
        Instant tenMinAgo = Instant.now().minusSeconds(600);
        assertEquals(tenMinAgo, BnplCallbackTime.parse(tenMinAgo.toString(), p));
        assertEquals(tenMinAgo.toEpochMilli(), BnplCallbackTime.parse(String.valueOf(tenMinAgo.toEpochMilli()), p).toEpochMilli());
        assertNull(BnplCallbackTime.parse(Instant.now().plusSeconds(600).toString(), p), "future");
        assertNull(BnplCallbackTime.parse(Instant.now().minusSeconds(7200).toString(), p), "before the order");
        assertNull(BnplCallbackTime.parse("not a time", p));
        assertNull(BnplCallbackTime.parse(null, p));
        assertEquals(Instant.parse("2026-12-17T06:03:00Z"), BnplCallbackTime.read("2026-12-17T10:03:00"), "Baku local");
    }
}
