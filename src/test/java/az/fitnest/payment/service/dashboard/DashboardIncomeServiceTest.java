package az.fitnest.payment.service.dashboard;

import az.fitnest.payment.dto.dashboard.DashboardIncomeSummaryResponse;
import az.fitnest.payment.model.entity.Payment;
import az.fitnest.payment.model.entity.PaymentRefund;
import az.fitnest.payment.model.enums.RefundBankStatus;
import az.fitnest.payment.model.enums.RefundType;
import az.fitnest.payment.repository.CoinTransactionRepository;
import az.fitnest.payment.repository.PaymentRefundRepository;
import az.fitnest.payment.repository.PaymentRefundRepository.RefundedPayment;
import az.fitnest.payment.repository.PaymentRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class DashboardIncomeServiceTest {

    private static final LocalDate FROM = LocalDate.of(2026, 11, 1);
    private static final LocalDate TO = LocalDate.of(2026, 11, 30);
    /** Baku 2 Oct 2026 00:00 (inclusive) to 1 Dec 2026 00:00 (exclusive), in UTC. */
    private static final LocalDateTime START = LocalDateTime.of(2026, 10, 1, 20, 0);
    private static final LocalDateTime END = LocalDateTime.of(2026, 11, 30, 20, 0);
    private static final long TEAM_MEMBER = 99;

    @Mock
    private PaymentRepository paymentRepository;
    @Mock
    private PaymentRefundRepository refundRepository;
    @Mock
    private CoinTransactionRepository coinTransactionRepository;

    @InjectMocks
    private DashboardIncomeService service;

    @Test
    void splitsIncomeByPeriodBakuDayAndPlan() {
        when(paymentRepository.findTaken(START, END)).thenReturn(List.of(
                payment(1, "EPOINT", "2026-10-31T19:59:59", 100.0, "packageId:1,optionId:1"),
                payment(1, "EPOINT", "2026-10-31T20:00", 50.0, "packageId:1,optionId:1"),
                payment(1, "EPOINT", "2026-11-30T19:59", 70.0, "Gold,packageId:3,optionId:9,campaignId:x"),
                payment(1, "EPOINT", "2026-11-30T08:00", 30.0, "packageId:1,optionId:2"),
                payment(1, "EPOINT", "2026-11-15T08:00", 50.0, null),
                payment(TEAM_MEMBER, "EPOINT", "2026-11-15T08:00", 500.0, "packageId:1,optionId:1")));

        DashboardIncomeSummaryResponse res = summary();

        assertEquals(200.0, res.totalIncome());
        assertEquals(200.0, res.paidAmount());
        assertEquals(100.0, res.previousIncome());
        assertEquals(100.0, res.incomeDeltaPct());
        assertTrue(res.incomePositiveTrend());
        assertEquals(30, res.sparkline().size());
        assertEquals(50.0, res.sparkline().get(0));
        assertEquals(100.0, res.sparkline().get(29));
        assertEquals(Map.of(1L, 80.0, 3L, 70.0), res.incomeByPackage());
    }

    @Test
    void confirmedRefundsReduceTheDayTheyWereConfirmedOn() {
        Payment paidLastMonth = payment(1, "EPOINT", "2026-10-10T08:00", 80.0, "packageId:1,optionId:1");
        when(paymentRepository.findTaken(START, END)).thenReturn(List.of(paidLastMonth,
                payment(1, "EPOINT", "2026-11-02T08:00", 100.0, "packageId:1,optionId:1")));
        when(refundRepository.findWithPayment(START, END)).thenReturn(List.of(
                refund(paidLastMonth, 30, RefundBankStatus.SUCCESS),
                refund(paidLastMonth, 20, RefundBankStatus.PENDING),
                refund(paidLastMonth, 10, RefundBankStatus.FAILED)));

        DashboardIncomeSummaryResponse res = summary();

        assertEquals(100.0, res.paidAmount());
        assertEquals(30.0, res.refundAmount());
        assertEquals(1, res.refundCount());
        assertEquals(70.0, res.totalIncome());
        assertEquals(80.0, res.previousIncome());
        assertEquals(1, res.pendingRefundCount());
        assertEquals(20.0, res.pendingRefundAmount());
        assertEquals(-30.0, res.sparkline().get(4));
        assertEquals(30.0, res.refundSparkline().get(4));
        assertEquals(70.0, res.incomeByPackage().get(1L));
    }

    @Test
    void instalmentsWithoutARecordedTransferAreNotIncomeYet() {
        when(paymentRepository.findTaken(any(), any())).thenReturn(List.of(
                payment(1, "ABB_BNPL", "2026-11-15T08:00", 40.0, "packageId:1,optionId:1")));

        DashboardIncomeSummaryResponse res = summary();

        assertEquals(0.0, res.totalIncome());
        assertEquals(40.0, res.pendingBnplAmount());
        assertNull(res.incomeDeltaPct());
    }

    @Test
    void aRecordCarriesItsCampaignAndPaymentType() {
        Payment campaign = payment(1, "EPOINT", "2026-11-15T08:00", 70.0, "Gold,packageId:3,optionId:9,campaignId:945f75e5");
        campaign.setType("GOOGLE_PAY");
        when(paymentRepository.findTaken(any(), any())).thenReturn(List.of(campaign,
                payment(2, "EPOINT", "2026-11-15T09:00", 50.0, "packageId:1,optionId:1")));

        var records = service.payments(FROM, TO, Set.of());

        assertEquals("945f75e5", records.get(0).campaignId());
        assertTrue(records.get(0).campaign());
        assertEquals("GOOGLE_PAY", records.get(0).paymentType());
        assertNull(records.get(1).campaignId());
    }

    private DashboardIncomeSummaryResponse summary() {
        return service.getIncomeSummary(FROM, TO, Set.of(TEAM_MEMBER));
    }

    private static Payment payment(long userId, String provider, String createdUtc, double amount, String description) {
        Payment payment = new Payment();
        payment.setId(userId);
        payment.setUserId(userId);
        payment.setProvider(provider);
        payment.setCreatedDate(LocalDateTime.parse(createdUtc));
        payment.setAmount(amount);
        payment.setDescription(description);
        return payment;
    }

    /** Started and confirmed on 4 November 21:00 UTC, which is the 5th in Baku. */
    private static RefundedPayment refund(Payment payment, double amount, RefundBankStatus status) {
        LocalDateTime moment = LocalDateTime.of(2026, 11, 4, 21, 0);
        PaymentRefund refund = PaymentRefund.builder().paymentId(payment.getId()).amount(amount)
                .type(RefundType.PARTIAL).bankStatus(status).initiatedAt(moment)
                .bankConfirmedAt(status == RefundBankStatus.SUCCESS ? moment : null).build();
        return new RefundedPayment() {
            @Override
            public PaymentRefund getRefund() {
                return refund;
            }

            @Override
            public Payment getPayment() {
                return payment;
            }
        };
    }
}
