package ru.haritonenko.bookingservice.tasks.domain.async.db.repository;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import ru.haritonenko.bookingservice.tasks.domain.async.db.entity.AsyncBookingTaskEntity;
import ru.haritonenko.bookingservice.tasks.domain.async.status.AsyncBookingTaskStatus;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Collection;
import java.util.Optional;

@Repository
public interface AsyncBookingTaskEntityRepository extends JpaRepository<AsyncBookingTaskEntity, Long> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select task from AsyncBookingTaskEntity task where task.id = :id")
    Optional<AsyncBookingTaskEntity> findByIdForUpdate(@Param("id") Long id);

    @Query(value = """
            SELECT * FROM async_booking_task as t 
            where t.task_status = :newStatus
            or (t.task_status = :retryStatus and t.next_attempt_at <= :now)
            or (t.task_status = :processingStatus and t.next_attempt_at <= :now)
            order by t.id
            limit :batchSize
            for update skip locked
            """, nativeQuery = true)
    List<AsyncBookingTaskEntity> pickBatchForProcessing(
            @Param("newStatus") int newStatus,
            @Param("retryStatus") int retryStatus,
            @Param("processingStatus") int processingStatus,
            @Param("batchSize") int batchSize,
            @Param("now") OffsetDateTime now

    );

    long countByStatus(AsyncBookingTaskStatus status);

    @Query("select t.status as status, count(t) as total, min(t.createdAt) as oldestCreatedAt " +
            "from AsyncBookingTaskEntity t group by t.status")
    List<StatusSummary> summarizeByStatus();

    interface StatusSummary {
        AsyncBookingTaskStatus getStatus();
        long getTotal();
        OffsetDateTime getOldestCreatedAt();
    }

    @Query("select min(t.createdAt) from AsyncBookingTaskEntity t where t.status in :statuses")
    OffsetDateTime findOldestCreatedAtByStatuses(@Param("statuses") Collection<AsyncBookingTaskStatus> statuses);
}
