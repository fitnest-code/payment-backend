package az.fitnest.payment.security.pii;

import org.junit.jupiter.api.Test;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class PiiCipherTest {

    private static final String FIN = FinCodeConverter.PURPOSE;

    private static String key() {
        byte[] b = new byte[32];
        new SecureRandom().nextBytes(b);
        return Base64.getEncoder().encodeToString(b);
    }

    private static final String K1 = key();
    private static final String K2 = key();
    private static final String INDEX = key();

    private static PiiCipher cipher(String active, Map<String, String> keys, String index) {
        return new PiiCipher(new PiiProperties(active, keys, index));
    }

    private final PiiCipher cipher = cipher("k1", Map.of("k1", K1), INDEX);

    @Test
    void roundTripsAndNeverRepeatsACiphertext() {
        String a = cipher.encrypt("5ABC12D", FIN);
        String b = cipher.encrypt("5ABC12D", FIN);
        assertNotEquals(a, b);
        assertTrue(a.startsWith("enc:k1:"));
        assertFalse(a.contains("5ABC12D"));
        assertEquals("5ABC12D", cipher.decrypt(a, FIN));
        assertEquals("5ABC12D", cipher.decrypt(b, FIN));
    }

    @Test
    void refusesATamperedValue() {
        String sealed = cipher.encrypt("5ABC12D", FIN);
        char[] c = sealed.toCharArray();
        int i = c.length - 5;
        c[i] = c[i] == 'A' ? 'B' : 'A';
        assertThrows(IllegalStateException.class, () -> cipher.decrypt(new String(c), FIN));
    }

    @Test
    void aValueCannotBeReadAsAnotherField() {
        String sealed = cipher.encrypt("5ABC12D", FIN);
        assertThrows(IllegalStateException.class, () -> cipher.decrypt(sealed, "other.column"));
    }

    @Test
    void aValueCannotBeRelabelledToAnotherKey() {
        PiiCipher both = cipher("k1", Map.of("k1", K1, "k2", K1), INDEX);
        String relabelled = both.encrypt("5ABC12D", FIN).replace("enc:k1:", "enc:k2:");
        assertThrows(IllegalStateException.class, () -> both.decrypt(relabelled, FIN));
    }

    @Test
    void oldKeysStillReadAfterARotation() {
        String old = cipher.encrypt("5ABC12D", FIN);
        PiiCipher rotated = cipher("k2", Map.of("k1", K1, "k2", K2), INDEX);
        assertEquals("5ABC12D", rotated.decrypt(old, FIN));
        assertFalse(old.startsWith(rotated.activePrefix()));
        assertTrue(rotated.encrypt("5ABC12D", FIN).startsWith(rotated.activePrefix()));
    }

    @Test
    void searchHashIsStablePerKeyAndHidesTheFin() {
        String h = cipher.searchHash("5ABC12D", FIN);
        assertEquals(64, h.length());
        assertEquals(h, cipher.searchHash("5ABC12D", FIN));
        assertNotEquals(h, cipher.searchHash("5ABC12E", FIN));
        assertNotEquals(h, cipher("k1", Map.of("k1", K1), key()).searchHash("5ABC12D", FIN));
    }

    @Test
    void refusesToStartWithABadKey() {
        assertThrows(IllegalStateException.class, () -> cipher("k1", Map.of(), INDEX));
        assertThrows(IllegalStateException.class, () -> cipher("k9", Map.of("k1", K1), INDEX));
        assertThrows(IllegalStateException.class, () -> cipher("k1", Map.of("k1", "c2hvcnQ="), INDEX));
        assertThrows(IllegalStateException.class, () -> cipher("k1", Map.of("k1", K1), null));
        assertThrows(IllegalStateException.class, () -> cipher("k1", Map.of("k1", K1), K1));
        assertThrows(IllegalStateException.class, () -> cipher("K-1", Map.of("K-1", K1), INDEX));
    }

    @Test
    void refusesAPlainValueOnDecrypt() {
        assertThrows(IllegalStateException.class, () -> cipher.decrypt("5ABC12D", FIN));
        assertEquals("5ABC12D", new FinCodeConverter(cipher).convertToEntityAttribute("5ABC12D"));
    }
}
