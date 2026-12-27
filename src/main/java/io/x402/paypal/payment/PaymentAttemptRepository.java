package io.x402.paypal.payment;

import java.util.List;
import java.util.Optional;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface PaymentAttemptRepository extends JpaRepository<PaymentAttemptEntity, String> {

    long countByPrincipalId(String principalId);

    long countByPrincipalIdAndStatus(String principalId, String status);

    @Query("""
            select coalesce(sum(a.amountCents), 0)
              from PaymentAttemptEntity a
             where a.principalId = :principalId
               and a.status = :status
            """)
    long sumAmountCentsByPrincipalIdAndStatus(@Param("principalId") String principalId,
                                              @Param("status") String status);

    Optional<PaymentAttemptEntity> findByChallengeId(String challengeId);

    Optional<PaymentAttemptEntity> findByIdAndPrincipalId(String id, String principalId);

    Optional<PaymentAttemptEntity> findByCaptureId(String captureId);

    Optional<PaymentAttemptEntity> findByOrderId(String orderId);

    List<PaymentAttemptEntity> findByStatusIn(List<String> statuses);

    List<PaymentAttemptEntity> findByPrincipalIdOrderByCreatedAtDesc(String principalId, Pageable pageable);

    List<PaymentAttemptEntity> findByPrincipalIdAndStatusOrderByCreatedAtDesc(String principalId, String status, Pageable pageable);
}
