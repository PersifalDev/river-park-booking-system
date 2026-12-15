package ru.haritonenko.bookingservice.external.circuit;

import ru.haritonenko.bookingservice.external.circuit.exception.ExternalCircuitBreakerOpenException;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.function.Supplier;

public class SimpleCircuitBreaker {

    private final String serviceName;
    private final int failureThreshold;
    private final Duration openStateDuration;
    private final Clock clock;

    private int failureCount;
    private Instant openedAt;
    private long generation;

    public SimpleCircuitBreaker(String serviceName, int failureThreshold, Duration openStateDuration) {
        this(serviceName, failureThreshold, openStateDuration, Clock.systemUTC());
    }

    SimpleCircuitBreaker(String serviceName, int failureThreshold, Duration openStateDuration, Clock clock) {
        this.serviceName = serviceName;
        this.failureThreshold = failureThreshold;
        this.openStateDuration = openStateDuration;
        this.clock = clock;
    }

    public <T> T execute(Supplier<T> action) {
        long admittedGeneration = admit();
        T result;
        try {
            result = action.get();
        } catch (RuntimeException ex) {
            recordFailure(admittedGeneration);
            throw ex;
        }
        recordSuccess(admittedGeneration);
        return result;
    }

    private synchronized long admit() {
        if (openedAt != null) {
            if (openedAt.plus(openStateDuration).isAfter(clock.instant())) {
                throw new ExternalCircuitBreakerOpenException(serviceName);
            }
            failureCount = 0;
            openedAt = null;
        }
        return generation;
    }

    private synchronized void recordSuccess(long admittedGeneration) {
        if (generation == admittedGeneration) {
            failureCount = 0;
        }
    }

    private synchronized void recordFailure(long admittedGeneration) {
        if (generation == admittedGeneration && ++failureCount >= failureThreshold) {
            openedAt = clock.instant();
            generation++;
        }
    }
}
