package ru.haritonenko.bookingservice.tasks.domain.exception;

public class IllegalAsyncTaskStateException extends IllegalStateException {
    public IllegalAsyncTaskStateException(String message) {
        super(message);
    }
}
