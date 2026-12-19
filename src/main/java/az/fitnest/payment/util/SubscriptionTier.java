package az.fitnest.payment.util;

import java.util.Locale;
import java.util.Optional;

/** The one place that recognises a subscription tier from a plan name (az/en/ru, any letter case). */
public enum SubscriptionTier {
    BRONZE(1, "bronz", "burunc", "бронз"),
    SILVER(2, "silver", "gumus", "серебр"),
    GOLD(3, "gold", "qizil", "золот"),
    PLATINUM(4, "platin", "платин");

    private final int rank;
    private final String[] markers;

    SubscriptionTier(int rank, String... markers) {
        this.rank = rank;
        this.markers = markers;
    }

    public int rank() {
        return rank;
    }

    /** Lowercase API code, e.g. "gold". */
    public String code() {
        return name().toLowerCase(Locale.ROOT);
    }

    /** Rank of the plan name, 0 when it is not a known tier. */
    public static int rankOf(String planName) {
        return fromName(planName).map(SubscriptionTier::rank).orElse(0);
    }

    public static Optional<SubscriptionTier> fromName(String planName) {
        if (planName == null) {
            return Optional.empty();
        }
        String n = planName.replace('İ', 'i').replace('I', 'i').toLowerCase(Locale.ROOT)
                .replace('ı', 'i').replace('ü', 'u').replace('ş', 's').replace('ç', 'c')
                .replace('ö', 'o').replace('ğ', 'g').replace('ə', 'e').replace('ё', 'е').trim();
        // Checked highest first, as the shared rule requires.
        for (SubscriptionTier t : new SubscriptionTier[] {PLATINUM, GOLD, SILVER, BRONZE}) {
            for (String m : t.markers) {
                if (n.contains(m)) {
                    return Optional.of(t);
                }
            }
        }
        return Optional.empty();
    }
}
