package ru.haritonenko.bookingservice.lock;

public class BookingLockUnavailableException extends RuntimeException {

    public BookingLockUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
