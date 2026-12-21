package az.fitnest.payment.repository;

import az.fitnest.payment.model.entity.AbbBnplStatusEvent;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface AbbBnplStatusEventRepository extends JpaRepository<AbbBnplStatusEvent, Long> {

    List<AbbBnplStatusEvent> findByPaymentIdOrderByCreatedAtAscIdAsc(Long paymentId);

    Optional<AbbBnplStatusEvent> findFirstByPaymentIdAndActionTypeInOrderByCreatedAtDescIdDesc(
            Long paymentId, Collection<String> actionTypes);
}
