package az.fitnest.payment.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Optional;
import org.junit.jupiter.api.Test;

class SubscriptionTierTest {

    private static void is(SubscriptionTier t, String... names) {
        for (String n : names) {
            assertEquals(Optional.of(t), SubscriptionTier.fromName(n), n);
        }
    }

    @Test
    void recognisesAllLanguagesAndCases() {
        is(SubscriptionTier.BRONZE, "Bronze", "BRONZE", "bronze", "Бронза", "БРОНЗА", "Bürünc", "BÜRÜNC", "BURUNC");
        is(SubscriptionTier.SILVER, "Silver", "SILVER", "Серебро", "СЕРЕБРО", "Gümüş", "GÜMÜŞ", "gumus");
        is(SubscriptionTier.GOLD, "Gold", "GOLD", "Золото", "ЗОЛОТО", "qızıl", "Qızıl", "QIZIL", "QIZIL");
        is(SubscriptionTier.PLATINUM, "Platinum", "PLATINUM", "Платина", "ПЛАТИНА", "Platin", "PLATİN");
    }

    @Test
    void trimsAndHandlesDottedI() {
        is(SubscriptionTier.SILVER, "  SİLVER ");
        is(SubscriptionTier.GOLD, "QIZIL ");
    }

    @Test
    void unknownIsEmptyAndRanksOrder() {
        assertTrue(SubscriptionTier.fromName("Trial").isEmpty());
        assertTrue(SubscriptionTier.fromName(null).isEmpty());
        assertTrue(SubscriptionTier.fromName("").isEmpty());
        assertEquals(0, SubscriptionTier.rankOf("Free"));
        assertTrue(SubscriptionTier.rankOf("Bronze") < SubscriptionTier.rankOf("Gümüş"));
        assertTrue(SubscriptionTier.rankOf("Silver") < SubscriptionTier.rankOf("Золото"));
        assertTrue(SubscriptionTier.rankOf("qızıl") < SubscriptionTier.rankOf("Платина"));
        assertEquals("gold", SubscriptionTier.GOLD.code());
    }
}
