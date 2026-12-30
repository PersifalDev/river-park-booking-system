package ru.haritonenko.bookingservice.cache.key;

import ru.haritonenko.bookingservice.domain.status.BookingStatus;

import java.time.LocalDate;

public enum BookingPageType {
    ACTIVE,
    INACTIVE,
    EARLY_COMPLETED,
    HISTORY;

    public boolean includes(BookingStatus status, LocalDate checkOutDate, LocalDate earlyThreshold) {
        if (status == null) {
            return false;
        }
        return switch (this) {
            case ACTIVE -> BookingStatus.ACTIVE_STATUSES.contains(status);
            case INACTIVE -> BookingStatus.INACTIVE_STATUSES.contains(status);
            case EARLY_COMPLETED -> status == BookingStatus.CONFIRMED && checkOutDate != null
                    && checkOutDate.isBefore(earlyThreshold);
            case HISTORY -> true;
        };
    }
}
