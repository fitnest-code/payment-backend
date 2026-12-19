package az.fitnest.payment.repository;

import az.fitnest.payment.model.entity.Payment;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import jakarta.persistence.Tuple;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Component;

import java.util.List;

/** One page query, plus one aggregate (count + sum) query only when the page cannot tell the totals. */
@Component
public class PaymentAdminQuery {
    public record Result(List<Payment> content, long total, double totalAmount) {}

    @PersistenceContext
    private EntityManager em;

    public Result find(Specification<Payment> spec, Pageable pageable) {
        var cb = em.getCriteriaBuilder();
        var cq = cb.createQuery(Payment.class);
        var root = cq.from(Payment.class);
        var pred = spec.toPredicate(root, cq, cb);
        if (pred != null) cq.where(pred);
        cq.orderBy(cb.desc(root.get("createdDate")), cb.desc(root.get("id")));
        List<Payment> content = em.createQuery(cq)
                .setFirstResult((int) pageable.getOffset()).setMaxResults(pageable.getPageSize()).getResultList();

        if (pageable.getOffset() == 0 && content.size() < pageable.getPageSize()) {
            // The first short page holds every matching row: no aggregate query needed.
            double sum = content.stream().mapToDouble(p -> p.getAmount() != null ? p.getAmount() : 0d).sum();
            return new Result(content, content.size(), sum);
        }
        var tq = cb.createTupleQuery();
        var r2 = tq.from(Payment.class);
        var p2 = spec.toPredicate(r2, tq, cb);
        if (p2 != null) tq.where(p2);
        tq.multiselect(cb.count(r2), cb.coalesce(cb.sum(r2.<Double>get("amount")), 0d));
        Tuple t = em.createQuery(tq).getSingleResult();
        return new Result(content, t.get(0, Long.class), ((Number) t.get(1)).doubleValue());
    }
}
