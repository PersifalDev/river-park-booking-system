package ru.haritonenko.bookingservice.observability;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Meter.MeterProvider;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.stereotype.Component;
import org.springframework.beans.factory.annotation.Value;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import ru.haritonenko.bookingservice.domain.status.BookingStatus;
import ru.haritonenko.bookingservice.kafka.outbox.db.repository.BookingOutboxRepository;
import ru.haritonenko.bookingservice.kafka.outbox.status.OutboxStatus;
import ru.haritonenko.bookingservice.tasks.domain.async.db.repository.AsyncBookingTaskEntityRepository;
import ru.haritonenko.bookingservice.tasks.domain.async.status.AsyncBookingTaskStatus;

import java.util.EnumMap;
import java.util.List;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

@Component
public class BookingMetrics {

    private static final Logger log = LoggerFactory.getLogger(BookingMetrics.class);

    private final Map<BookingStatus, Counter> bookingEvents;
    private final Counter polledTasks;
    private final Timer taskPollDuration;
    private final MeterProvider<Counter> taskRejections;
    private final MeterProvider<Counter> taskRetries;
    private final Counter dispatchedOutboxEvents;
    private final Timer createdToHold;
    private final AtomicInteger lastTaskPollBatchSize = new AtomicInteger();
    private final AtomicInteger lastOutboxBatchSize = new AtomicInteger();
    private final BookingOutboxRepository outboxRepository;
    private final AsyncBookingTaskEntityRepository taskRepository;
    private final Counter backlogRefreshFailures;
    private final AtomicInteger backlogRefreshSuccess = new AtomicInteger();
    private volatile BacklogSnapshot backlog;
    private ScheduledExecutorService backlogExecutor;
    @Value("${app.scheduling.enabled:true}")
    private boolean schedulingEnabled;
    @Value("${app.metrics.backlog-refresh-ms:5000}")
    private long backlogRefreshMillis;

    public BookingMetrics(
            MeterRegistry meterRegistry,
            BookingOutboxRepository outboxRepository,
            AsyncBookingTaskEntityRepository taskRepository
    ) {
        this.outboxRepository = outboxRepository;
        this.taskRepository = taskRepository;
        backlogRefreshFailures = Counter.builder("booking_backlog_refresh_failures")
                .description("Failed database refreshes of the cached backlog snapshot").register(meterRegistry);
        Gauge.builder("booking_backlog_refresh_success", backlogRefreshSuccess, AtomicInteger::get)
                .description("Whether the latest backlog database refresh succeeded").register(meterRegistry);
        Gauge.builder("booking_backlog_snapshot_age_seconds", this, value -> {
            BacklogSnapshot snapshot = value.backlog;
            return snapshot == null ? Double.NaN : ageSeconds(snapshot.observedAt());
        }).description("Age of the last successful backlog snapshot; NaN until initialized").register(meterRegistry);
        createdToHold = Timer.builder("booking_created_to_hold")
                .description("Time from booking creation to committed HOLD")
                .publishPercentileHistogram().minimumExpectedValue(Duration.ofMillis(1))
                .maximumExpectedValue(Duration.ofMinutes(2)).register(meterRegistry);
        bookingEvents = new EnumMap<>(BookingStatus.class);
        for (BookingStatus status : BookingStatus.values()) {
            bookingEvents.put(status, Counter.builder("booking_events_total")
                    .description("Booking lifecycle events")
                    .tag("status", tag(status.name()))
                    .register(meterRegistry));
        }
        for (OutboxStatus status : OutboxStatus.values()) {
            Gauge.builder("booking_outbox_backlog", this, value -> {
                BacklogSnapshot snapshot = value.backlog;
                return snapshot == null ? Double.NaN : snapshot.outbox().getOrDefault(status, 0L);
            })
                    .description("Booking outbox records by status")
                    .tag("status", tag(status.name()))
                    .register(meterRegistry);
        }
        for (AsyncBookingTaskStatus status : AsyncBookingTaskStatus.values()) {
            Gauge.builder("async_booking_task_backlog", this, value -> {
                BacklogSnapshot snapshot = value.backlog;
                return snapshot == null ? Double.NaN : snapshot.tasks().getOrDefault(status, 0L);
            })
                    .description("Async booking tasks by status")
                    .tag("status", tag(status.name()))
                    .register(meterRegistry);
        }
        Gauge.builder("booking_task_oldest_pending_age_seconds", this, value -> {
            BacklogSnapshot snapshot = value.backlog;
            return snapshot == null ? Double.NaN : ageSeconds(snapshot.oldestTask());
        })
                .description("Age of the oldest unfinished booking task").register(meterRegistry);
        Gauge.builder("booking_outbox_oldest_pending_age_seconds", this, value -> {
            BacklogSnapshot snapshot = value.backlog;
            return snapshot == null ? Double.NaN : ageSeconds(snapshot.oldestOutbox());
        })
                .description("Age of the oldest undelivered booking event").register(meterRegistry);
        polledTasks = Counter.builder("booking_task_poller_tasks_total")
                .description("Async booking tasks picked by the poller")
                .register(meterRegistry);
        taskPollDuration = Timer.builder("booking_task_poller_duration")
                .description("Duration of one booking task poll, including submission to the dispatcher")
                .register(meterRegistry);
        taskRejections = Counter.builder("booking_task_dispatcher_submission_rejections")
                .description("Booking dispatcher submission rejections by source")
                .withRegistry(meterRegistry);
        taskRetries = Counter.builder("booking_task_retry_decisions")
                .description("Persisted booking task retry decisions by cause and outcome")
                .withRegistry(meterRegistry);
        for (TaskSource source : TaskSource.values()) {
            taskRejections.withTags("source", tag(source.name()));
        }
        for (RetryCause cause : RetryCause.values()) {
            for (RetryOutcome outcome : RetryOutcome.values()) {
                taskRetries.withTags("cause", tag(cause.name()), "outcome", tag(outcome.name()));
            }
        }
        dispatchedOutboxEvents = Counter.builder("booking_outbox_dispatched_total")
                .description("Booking outbox events picked for dispatch")
                .register(meterRegistry);
        Gauge.builder("booking_task_poller_last_batch_size", lastTaskPollBatchSize, AtomicInteger::get)
                .description("Number of tasks picked during the latest poll")
                .register(meterRegistry);
        Gauge.builder("booking_outbox_last_batch_size", lastOutboxBatchSize, AtomicInteger::get)
                .description("Number of outbox events picked during the latest poll")
                .register(meterRegistry);
    }

    public void record(BookingStatus status) {
        Counter counter = bookingEvents.get(status);
        if (counter != null) {
            if (TransactionSynchronizationManager.isSynchronizationActive()
                    && TransactionSynchronizationManager.isActualTransactionActive()) {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        counter.increment();
                    }
                });
            } else {
                counter.increment();
            }
        }
    }

    @PostConstruct
    void startBacklogRefresh() {
        if (schedulingEnabled) {
            backlogExecutor = Executors.newSingleThreadScheduledExecutor(
                    Thread.ofPlatform().daemon().name("booking-backlog-metrics").factory());
            backlogExecutor.scheduleWithFixedDelay(this::refreshBacklog, 0,
                    Math.max(100, backlogRefreshMillis), TimeUnit.MILLISECONDS);
        }
    }

    @PreDestroy
    void stopBacklogRefresh() {
        if (backlogExecutor != null) {
            backlogExecutor.shutdownNow();
        }
    }

    void refreshBacklog() {
        try {
            Map<OutboxStatus, Long> outbox = new EnumMap<>(OutboxStatus.class);
            Map<AsyncBookingTaskStatus, Long> tasks = new EnumMap<>(AsyncBookingTaskStatus.class);
            OffsetDateTime oldestOutbox = null;
            OffsetDateTime oldestTask = null;
            for (var row : outboxRepository.summarizeByStatus()) {
                outbox.put(row.getStatus(), row.getTotal());
                if (row.getStatus() == OutboxStatus.NEW || row.getStatus() == OutboxStatus.PROCESSING) {
                    oldestOutbox = earlier(oldestOutbox, row.getOldestCreatedAt());
                }
            }
            for (var row : taskRepository.summarizeByStatus()) {
                tasks.put(row.getStatus(), row.getTotal());
                if (List.of(AsyncBookingTaskStatus.NEW, AsyncBookingTaskStatus.IN_PROGRESS,
                        AsyncBookingTaskStatus.FAILED_RETRYABLE).contains(row.getStatus())) {
                    oldestTask = earlier(oldestTask, row.getOldestCreatedAt());
                }
            }
            backlog = new BacklogSnapshot(Map.copyOf(outbox), Map.copyOf(tasks), oldestOutbox,
                    oldestTask, OffsetDateTime.now());
            backlogRefreshSuccess.set(1);
        } catch (RuntimeException exception) {
            backlogRefreshSuccess.set(0);
            backlogRefreshFailures.increment();
            log.warn("Cannot refresh backlog metrics; retaining the last successful snapshot", exception);
        }
    }

    private static OffsetDateTime earlier(OffsetDateTime first, OffsetDateTime second) {
        return first == null || (second != null && second.isBefore(first)) ? second : first;
    }

    private record BacklogSnapshot(Map<OutboxStatus, Long> outbox,
                                   Map<AsyncBookingTaskStatus, Long> tasks,
                                   OffsetDateTime oldestOutbox, OffsetDateTime oldestTask,
                                   OffsetDateTime observedAt) {}

    public void recordTaskPoll(int batchSize) {
        lastTaskPollBatchSize.set(batchSize);
        polledTasks.increment(batchSize);
    }

    public void timeTaskPoll(Runnable poll) {
        taskPollDuration.record(poll);
    }

    public void recordTaskRejection(TaskSource source) {
        taskRejections.withTags("source", tag(source.name())).increment();
    }

    public void recordTaskRetry(RetryCause cause, RetryOutcome outcome) {
        taskRetries.withTags("cause", tag(cause.name()), "outcome", tag(outcome.name())).increment();
    }

    public void recordHoldLatency(OffsetDateTime createdAt) {
        if (createdAt == null) {
            return;
        }
        Runnable record = () -> createdToHold.record(Duration.ofMillis(Math.max(0,
                Duration.between(createdAt, OffsetDateTime.now()).toMillis())));
        if (TransactionSynchronizationManager.isSynchronizationActive()
                && TransactionSynchronizationManager.isActualTransactionActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    record.run();
                }
            });
        } else {
            record.run();
        }
    }

    public void recordOutboxPoll(int batchSize) {
        lastOutboxBatchSize.set(batchSize);
        dispatchedOutboxEvents.increment(batchSize);
    }

    private String tag(String value) {
        return value.toLowerCase(Locale.ROOT);
    }

    private static double ageSeconds(OffsetDateTime createdAt) {
        return createdAt == null ? 0 : Math.max(0, Duration.between(createdAt, OffsetDateTime.now()).toMillis() / 1000.0);
    }

    public enum TaskSource { REQUEST, POLLER }

    public enum RetryCause { DISPATCHER_REJECTED, PROCESSING_ERROR, CONTROLLED_FAILURE }

    public enum RetryOutcome { SCHEDULED, EXHAUSTED }
}
