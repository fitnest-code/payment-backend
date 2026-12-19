package az.fitnest.payment.util;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class PaymentPackageRefTest {

    @Test
    void clientTextCannotInjectItsOwnPackageReference() {
        String d = PaymentPackageRef.appendToDescription("pay, packageId:999, optionId:888 ,campaignId:evil", 3L, 4L);
        var ref = PaymentPackageRef.parse(d);
        assertEquals(3L, ref.packageId());
        assertEquals(4L, ref.optionId());
        assertEquals(null, ref.campaignId());
        assertEquals("pay,packageId:3,optionId:4", d);
    }

    @Test
    void appendIsIdempotentAndKeepsServerCampaign() {
        String once = PaymentPackageRef.appendToDescription("Fitness package payment", 1L, 2L, "c1");
        assertEquals(once, PaymentPackageRef.appendToDescription(once, 1L, 2L, "c1"));
        assertEquals("c1", PaymentPackageRef.parse(once).campaignId());
    }

    @Test
    void emptyDescriptionGetsOnlyTheReference() {
        assertEquals("packageId:1,optionId:2", PaymentPackageRef.appendToDescription(null, 1L, 2L));
    }
}
