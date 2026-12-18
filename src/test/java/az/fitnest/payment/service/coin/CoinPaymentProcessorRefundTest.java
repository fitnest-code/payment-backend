package az.fitnest.payment.service.coin;

import az.fitnest.payment.model.entity.CoinTransaction;
import az.fitnest.payment.model.entity.Payment;
import az.fitnest.payment.model.enums.CoinTransactionType;
import az.fitnest.payment.repository.CoinTransactionRepository;
import az.fitnest.payment.service.CoinWalletService;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class CoinPaymentProcessorRefundTest {

    private final CoinWalletService wallet = mock(CoinWalletService.class);
    private final CoinTransactionRepository txRepo = mock(CoinTransactionRepository.class);
    private final CoinPaymentProcessor processor = new CoinPaymentProcessor(wallet, txRepo);

    private Payment payment() {
        Payment p = new Payment();
        p.setId(5L);
        p.setUserId(7L);
        p.setOrderId("ORD-1");
        p.setAmount(100.0);
        return p;
    }

    @Test
    void refundWithoutEarnTransactionClawsBackNothing() {
        when(txRepo.findByUserIdAndOrderIdAndTypeIn(7L, "ORD-1", List.of(CoinTransactionType.REFUND))).thenReturn(List.of());
        when(txRepo.findByUserIdAndOrderIdAndTypeIn(7L, "ORD-1", List.of(CoinTransactionType.EARN))).thenReturn(List.of());

        processor.onPaymentRefund(payment());

        verify(wallet).processRefundCoins(7L, "ORD-1", 5L, BigDecimal.ZERO, BigDecimal.ZERO);
    }

    @Test
    void refundClawsBackTheRecordedEarn() {
        CoinTransaction earn = new CoinTransaction();
        earn.setAmount(new BigDecimal("12.50"));
        when(txRepo.findByUserIdAndOrderIdAndTypeIn(7L, "ORD-1", List.of(CoinTransactionType.REFUND))).thenReturn(List.of());
        when(txRepo.findByUserIdAndOrderIdAndTypeIn(7L, "ORD-1", List.of(CoinTransactionType.EARN))).thenReturn(List.of(earn));

        processor.onPaymentRefund(payment());

        verify(wallet).processRefundCoins(7L, "ORD-1", 5L, BigDecimal.ZERO, new BigDecimal("12.50"));
    }
}
