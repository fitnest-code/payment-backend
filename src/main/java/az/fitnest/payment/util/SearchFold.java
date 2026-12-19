package az.fitnest.payment.util;

import java.util.Locale;

/**
 * Azerbaijani-safe search folding. The SQL twin is
 * {@code translate(lower(col), 'ıəöüşçğİ', 'ieouscgi')}; keep both in sync.
 */
public final class SearchFold {
    public static final int MAX_LEN = 100;
    private static final Locale AZ = Locale.forLanguageTag("az");

    private SearchFold() {}

    /** Trim, collapse spaces, cap length; null for blank input. */
    public static String normalize(String raw) {
        if (raw == null) return null;
        String s = raw.trim().replaceAll("\\s+", " ");
        if (s.length() > MAX_LEN) s = s.substring(0, MAX_LEN).trim();
        return s.isEmpty() ? null : s;
    }

    /** Case-insensitive, diacritic-free form: "İsmayıl" -> "ismayil". */
    public static String fold(String s) {
        if (s == null) return null;
        return s.replace('İ', 'i').replace('I', 'ı').toLowerCase(AZ)
                .replace('ı', 'i').replace('ə', 'e').replace('ö', 'o')
                .replace('ü', 'u').replace('ş', 's').replace('ç', 'c').replace('ğ', 'g');
    }

    /** Escape LIKE wildcards (escape char is backslash). */
    public static String escapeLike(String s) {
        return s.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }
}
