package ru.haritonenko.bookingservice.domain.db.repository;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import ru.haritonenko.bookingservice.domain.converter.BookingStatusConverter;
import ru.haritonenko.bookingservice.domain.status.BookingStatus;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

@Repository
@RequiredArgsConstructor
public class BookingCleanupRepository {

    private final JdbcClient jdbc;
    private final BookingStatusConverter statusConverter;

    public record DeletedBooking(UUID id, Long userId, BookingStatus status, LocalDate checkOutDate) {}

    public List<DeletedBooking> deleteInactiveBefore(OffsetDateTime threshold) {
        return deletedRows(jdbc.sql("""
                DELETE FROM booking WHERE status IN (:statuses) AND created_at < :threshold
                RETURNING id, user_id, status, check_out_date
                """).param("statuses", inactiveCodes()).param("threshold", threshold));
    }

    public List<DeletedBooking> deleteInactiveForUser(Long userId) {
        return deletedRows(jdbc.sql("""
                DELETE FROM booking WHERE user_id = :userId AND status IN (:statuses)
                RETURNING id, user_id, status, check_out_date
                """).param("userId", userId).param("statuses", inactiveCodes()));
    }

    public List<DeletedBooking> deleteCompletedBefore(LocalDate threshold) {
        return deletedRows(jdbc.sql("""
                DELETE FROM booking WHERE status = :confirmed AND check_out_date < :threshold
                RETURNING id, user_id, status, check_out_date
                """).param("confirmed", BookingStatus.CONFIRMED.getCode()).param("threshold", threshold));
    }

    public List<DeletedBooking> deleteCompletedForUser(Long userId, LocalDate today) {
        return deletedRows(jdbc.sql("""
                DELETE FROM booking WHERE user_id = :userId AND status = :confirmed AND check_out_date <= :today
                RETURNING id, user_id, status, check_out_date
                """).param("userId", userId).param("confirmed", BookingStatus.CONFIRMED.getCode()).param("today", today));
    }

    private List<Integer> inactiveCodes() {
        return BookingStatus.INACTIVE_STATUSES.stream().map(BookingStatus::getCode).toList();
    }

    private List<DeletedBooking> deletedRows(JdbcClient.StatementSpec statement) {
        return statement.query((rs, row) -> new DeletedBooking(
                rs.getObject("id", UUID.class),
                rs.getLong("user_id"),
                statusConverter.convertToEntityAttribute(rs.getInt("status")),
                rs.getObject("check_out_date", LocalDate.class)
        )).list();
    }
}
