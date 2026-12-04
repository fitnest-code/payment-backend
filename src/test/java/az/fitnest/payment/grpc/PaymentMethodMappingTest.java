package az.fitnest.payment.grpc;

import az.fitnest.payment.model.entity.Payment;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class PaymentMethodMappingTest {

    private static Payment payment(String provider, Integer installmentMonths, String type) {
        Payment payment = new Payment();
        payment.setProvider(provider);
        payment.setInstallmentMonths(installmentMonths);
        payment.setType(type);
        return payment;
    }

    @Test
    void mapsAbbBnpl() {
        assertEquals("ABB_BNPL", PaymentGrpcService.toPaymentMethod(payment("ABB_BNPL", null, "ABB_BNPL")));
    }

    @Test
    void mapsKapitalBolOdeToBirbankBolOde() {
        assertEquals("BIRBANK_BOL_ODE", PaymentGrpcService.toPaymentMethod(payment("KAPITAL_BOL_ODE", 6, "KAPITAL_BOL_ODE")));
        assertEquals("BIRBANK_BOL_ODE", PaymentGrpcService.toPaymentMethod(payment("birbank_bol_ode", null, null)));
    }

    @Test
    void mapsCardPaymentsByInstallmentMonths() {
        assertEquals("DEBIT_CARD", PaymentGrpcService.toPaymentMethod(payment("KAPITAL", null, "KAPITAL_PAYMENT")));
        assertEquals("DEBIT_CARD", PaymentGrpcService.toPaymentMethod(payment("EPOINT", 0, "PAYMENT")));
        assertEquals("INSTALLMENT_CARD", PaymentGrpcService.toPaymentMethod(payment("KAPITAL", 6, "KAPITAL_INSTALLMENT")));
        // ABB/BOB installment rows may not persist installment_months; the type still carries it.
        assertEquals("INSTALLMENT_CARD", PaymentGrpcService.toPaymentMethod(payment("ABB", null, "ABB_INSTALLMENT")));
        assertEquals("INSTALLMENT_CARD", PaymentGrpcService.toPaymentMethod(payment("BOB", null, "BOB_INSTALLMENT")));
    }

    @Test
    void ignoresCoinOnlyPayments() {
        assertNull(PaymentGrpcService.toPaymentMethod(payment("COIN", null, "FULL_COIN_PAYMENT")));
        assertNull(PaymentGrpcService.toPaymentMethod(payment("EPOINT", null, "FULL_COIN_PAYMENT")));
    }
}
