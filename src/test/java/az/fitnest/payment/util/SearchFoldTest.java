package az.fitnest.payment.util;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class SearchFoldTest {
    @Test
    void foldsAzerbaijaniLetters() {
        assertEquals("ismayil", SearchFold.fold("İsmayıl"));
        assertEquals("ismayil", SearchFold.fold("ISMAYIL"));
        assertEquals("eouscg", SearchFold.fold("əöüşçğ"));
        assertEquals("eouscg", SearchFold.fold("ƏÖÜŞÇĞ"));
    }

    @Test
    void normalizeTrimsCollapsesAndCaps() {
        assertEquals("a b", SearchFold.normalize("  a   b "));
        assertNull(SearchFold.normalize("   "));
        assertEquals(100, SearchFold.normalize("x".repeat(300)).length());
    }

    @Test
    void escapesLikeWildcards() {
        assertEquals("100\\%\\_\\\\", SearchFold.escapeLike("100%_\\"));
    }
}
