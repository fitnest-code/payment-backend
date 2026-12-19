package az.fitnest.payment.dto.common;

import java.util.List;

/** Same fields as PaginatedResponse plus totalAmount (sum of amount over all filtered rows; payments are AZN-only). */
public record AdminPaymentPage<T>(List<T> items, long total, int page, int pageSize, String message, double totalAmount) {}
