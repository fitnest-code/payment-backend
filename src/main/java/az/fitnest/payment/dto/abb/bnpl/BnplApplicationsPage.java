package az.fitnest.payment.dto.abb.bnpl;

import java.util.List;

/** Newest first. hasNext instead of a total, so a page costs one query. */
public record BnplApplicationsPage(List<BnplApplicationItem> items, int page, int size, boolean hasNext) {
}
