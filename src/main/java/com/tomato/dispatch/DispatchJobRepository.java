package com.tomato.dispatch;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public interface DispatchJobRepository extends JpaRepository<DispatchJobEntity, UUID> {
    boolean existsByOrderIdAndStatusIn(UUID orderId, List<DispatchJobStatus> statuses);

    @Query("""
            SELECT j FROM DispatchJobEntity j
            WHERE j.status = :status AND j.nextRunAt <= :now
            ORDER BY j.nextRunAt ASC
            """)
    List<DispatchJobEntity> findDueJobs(@Param("status") DispatchJobStatus status, @Param("now") Instant now);

    @Modifying
    @Query("""
            UPDATE DispatchJobEntity j
            SET j.status = :cancelled, j.updatedAt = :now
            WHERE j.orderId = :orderId AND j.status IN (:active)
            """)
    int cancelActiveJobsForOrder(
            @Param("orderId") UUID orderId,
            @Param("active") List<DispatchJobStatus> active,
            @Param("cancelled") DispatchJobStatus cancelled,
            @Param("now") Instant now
    );

    @Modifying
    @Query("""
            UPDATE DispatchJobEntity j
            SET j.status = :done, j.updatedAt = :now
            WHERE j.orderId = :orderId AND j.status IN (:active)
            """)
    int completeActiveJobsForOrder(
            @Param("orderId") UUID orderId,
            @Param("active") List<DispatchJobStatus> active,
            @Param("done") DispatchJobStatus done,
            @Param("now") Instant now
    );
}
