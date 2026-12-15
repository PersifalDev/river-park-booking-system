package ru.haritonenko.bookingservice.observability;

import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import org.junit.jupiter.api.Test;
import ru.haritonenko.bookingservice.kafka.outbox.db.repository.BookingOutboxRepository;
import ru.haritonenko.bookingservice.kafka.outbox.status.OutboxStatus;
import ru.haritonenko.bookingservice.tasks.domain.async.db.repository.AsyncBookingTaskEntityRepository;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class BookingBacklogSnapshotTest {

    @Test
    void scrapeShouldNeverQueryOrWaitForTheDatabase() throws Exception {
        var registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        try {
            var outbox = mock(BookingOutboxRepository.class);
            var tasks = mock(AsyncBookingTaskEntityRepository.class);
            var metrics = new BookingMetrics(registry, outbox, tasks);
            String initial = registry.scrape();
            assertTrue(initial.contains("booking_outbox_backlog{status=\"new\"} NaN"));
            verifyNoInteractions(outbox, tasks);

            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            when(outbox.summarizeByStatus()).thenAnswer(call -> {
                entered.countDown();
                assertTrue(release.await(5, TimeUnit.SECONDS));
                return List.of();
            });
            CompletableFuture<Void> refresh = CompletableFuture.runAsync(metrics::refreshBacklog);
            try {
                assertTrue(entered.await(2, TimeUnit.SECONDS));
                assertTimeoutPreemptively(Duration.ofMillis(500), () -> registry.scrape());
                assertFalse(refresh.isDone());
            } finally {
                release.countDown();
                refresh.get(5, TimeUnit.SECONDS);
            }
            assertEquals(1, registry.get("booking_backlog_refresh_success").gauge().value());
            assertEquals(0, registry.get("booking_outbox_backlog").tag("status", "new").gauge().value());
        } finally {
            registry.close();
        }
    }

    @Test
    void refreshFailureShouldRetainCountsAndExposeUnsuccessfulRefresh() {
        var registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        try {
            var outbox = mock(BookingOutboxRepository.class);
            var tasks = mock(AsyncBookingTaskEntityRepository.class);
            var row = mock(BookingOutboxRepository.StatusSummary.class);
            when(row.getStatus()).thenReturn(OutboxStatus.NEW);
            when(row.getTotal()).thenReturn(7L);
            when(row.getOldestCreatedAt()).thenReturn(OffsetDateTime.now().minusSeconds(30));
            when(outbox.summarizeByStatus()).thenReturn(List.of(row));
            var metrics = new BookingMetrics(registry, outbox, tasks);
            metrics.refreshBacklog();
            assertEquals(7, registry.get("booking_outbox_backlog").tag("status", "new").gauge().value());
            assertTrue(registry.get("booking_outbox_oldest_pending_age_seconds").gauge().value() >= 30);

            when(outbox.summarizeByStatus()).thenThrow(new org.springframework.dao.QueryTimeoutException("DB busy"));
            metrics.refreshBacklog();
            assertEquals(7, registry.get("booking_outbox_backlog").tag("status", "new").gauge().value());
            assertEquals(0, registry.get("booking_backlog_refresh_success").gauge().value());
            assertEquals(1, registry.get("booking_backlog_refresh_failures").counter().count());
            clearInvocations(outbox, tasks);
            registry.scrape();
            verifyNoInteractions(outbox, tasks);
        } finally {
            registry.close();
        }
    }
}
