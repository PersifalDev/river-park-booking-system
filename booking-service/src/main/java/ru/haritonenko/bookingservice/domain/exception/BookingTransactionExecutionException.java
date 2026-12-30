package ru.haritonenko.bookingservice.domain.exception;

public class BookingTransactionExecutionException extends RuntimeException {
    public BookingTransactionExecutionException(String message) {
        super(message);
    }
}
