package az.fitnest.payment.controller;

import az.fitnest.payment.dto.common.AdminPaymentPage;
import az.fitnest.payment.exception.BadRequestException;
import az.fitnest.payment.repository.PaymentAdminSpecifications;
import az.fitnest.payment.service.UserPaymentService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.domain.Pageable;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class PaymentAdminListTest {
    private final UserPaymentService service = mock(UserPaymentService.class);
    private final PaymentAdminController controller = new PaymentAdminController(service);

    @Test
    void noParamsKeepsPlainList() {
        when(service.getAllPayments()).thenReturn(List.of());
        assertEquals(List.of(), controller.getAllPayments(null, null, null, null, null, null, null).getBody());
        verify(service, never()).searchPaymentsAdmin(any(), any(), any(), any(), any(), any());
    }

    @Test
    void pagedClampsSizeAndSortsNewestFirst() {
        when(service.searchPaymentsAdmin(any(), any(), any(), any(), any(), any()))
                .thenReturn(new AdminPaymentPage<>(List.of(), 0, 3, 100, null, 0d));
        controller.getAllPayments(3, 5000, "x", "failed", "visa", "2026-01-01", null);
        var cap = ArgumentCaptor.forClass(Pageable.class);
        verify(service).searchPaymentsAdmin(eq("x"), eq("failed"), eq("visa"), eq("2026-01-01"), isNull(), cap.capture());
        assertEquals(100, cap.getValue().getPageSize());
        assertEquals(2, cap.getValue().getPageNumber());
        assertEquals("createdDate: DESC,id: DESC", cap.getValue().getSort().toString());
    }

    @Test
    void defaultSizeIs20() {
        when(service.searchPaymentsAdmin(any(), any(), any(), any(), any(), any()))
                .thenReturn(new AdminPaymentPage<>(List.of(), 0, 1, 20, null, 0d));
        controller.getAllPayments(1, null, null, null, null, null, null);
        var cap = ArgumentCaptor.forClass(Pageable.class);
        verify(service).searchPaymentsAdmin(any(), any(), any(), any(), any(), cap.capture());
        assertEquals(20, cap.getValue().getPageSize());
    }

    @Test
    void dateParsingIsInclusiveForDayAndRejectsGarbage() {
        assertThrows(BadRequestException.class, () -> PaymentAdminSpecifications.of(null, null, null, "nope", null));
        assertEquals(java.time.LocalDate.of(2026, 1, 2).atStartOfDay(),
                invoke("parseToExclusive", "2026-01-01"));
        assertEquals(java.time.LocalDate.of(2026, 1, 1).atStartOfDay(), invoke("parseFrom", "2026-01-01"));
        assertNotNull(invoke("parseFrom", "2026-01-01T10:15:00Z"));
        assertNotNull(invoke("parseFrom", "2026-01-01T10:15:00"));
    }

    private Object invoke(String name, String arg) {
        try {
            var m = PaymentAdminSpecifications.class.getDeclaredMethod(name, String.class);
            m.setAccessible(true);
            return m.invoke(null, arg);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }
}
