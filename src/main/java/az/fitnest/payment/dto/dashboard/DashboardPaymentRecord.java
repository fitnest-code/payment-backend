package az.fitnest.payment.dto.dashboard;

import java.time.LocalDateTime;

/** Dates are Baku local time. */
public record DashboardPaymentRecord(
        Long paymentId,
        String orderId,
        LocalDateTime paidAt,
        Long userId,
        Long packageId,
        Long optionId,
        String provider,
        /** What the bank took, after campaign and FitCoin discounts. */
        double amount,
        double coinsUsed,
        boolean campaign,
        /** A bank instalment whose transfer is not recorded, so not in the income yet. */
        boolean transferPending,
        /** The pricing campaign's id when the price came from one, else null. */
        String campaignId,
        /** How it was paid within the provider, for example GOOGLE_PAY or KAPITAL_INSTALLMENT. */
        String paymentType
) {}
