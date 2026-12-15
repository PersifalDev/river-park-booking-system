package ru.haritonenko.bookingservice.external.circuit;

import org.junit.jupiter.api.Test;
import ru.haritonenko.bookingservice.external.circuit.exception.ExternalCircuitBreakerOpenException;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SimpleCircuitBreakerTest {
    @Test
    void allowsConcurrentUpstreamRequestsWhileClosed() throws Exception {
        var breaker = new SimpleCircuitBreaker("payment-service", 2, Duration.ofSeconds(30));
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> breaker.execute(() -> waitForRelease(entered, release)));
            try {
                assertTrue(entered.await(3, TimeUnit.SECONDS));
                var second = executor.submit(() -> breaker.execute(() -> "second"));
                assertEquals("second", second.get(3, TimeUnit.SECONDS));
            } finally {
                release.countDown();
            }
            assertEquals("first", first.get(3, TimeUnit.SECONDS));
        }
    }

    @Test
    void lateSuccessDoesNotCloseAnOpenedBreaker() throws Exception {
        var breaker = new SimpleCircuitBreaker("payment-service", 1, Duration.ofSeconds(30));
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var executor = Executors.newSingleThreadExecutor()) {
            var inFlight = executor.submit(() -> breaker.execute(() -> waitForRelease(entered, release)));
            try {
                assertTrue(entered.await(3, TimeUnit.SECONDS));
                assertThrows(IllegalStateException.class, () -> breaker.execute(() -> {
                    throw new IllegalStateException("timeout");
                }));
            } finally {
                release.countDown();
            }
            assertEquals("first", inFlight.get(3, TimeUnit.SECONDS));
            assertThrows(ExternalCircuitBreakerOpenException.class, () -> breaker.execute(() -> "unexpected"));
        }
    }

    private static String waitForRelease(CountDownLatch entered, CountDownLatch release) {
        entered.countDown();
        try {
            assertTrue(release.await(10, TimeUnit.SECONDS));
            return "first";
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new AssertionError(ex);
        }
    }
}
