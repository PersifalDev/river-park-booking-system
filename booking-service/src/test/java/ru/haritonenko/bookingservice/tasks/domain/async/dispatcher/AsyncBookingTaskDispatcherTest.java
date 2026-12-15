package ru.haritonenko.bookingservice.tasks.domain.async.dispatcher;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;
import ru.haritonenko.bookingservice.tasks.domain.async.db.entity.AsyncBookingTaskEntity;
import ru.haritonenko.bookingservice.observability.BookingMetrics;
import ru.haritonenko.bookingservice.observability.BookingMetrics.RetryCause;
import ru.haritonenko.bookingservice.observability.BookingMetrics.RetryOutcome;
import ru.haritonenko.bookingservice.observability.BookingMetrics.TaskSource;
import ru.haritonenko.bookingservice.tasks.domain.async.db.repository.AsyncBookingTaskEntityRepository;
import ru.haritonenko.bookingservice.tasks.domain.async.dispatcher.config.AsyncBookingTaskDispatcherProperties;
import ru.haritonenko.bookingservice.tasks.domain.async.processor.AsyncBookingTaskProcessor;
import ru.haritonenko.bookingservice.tasks.domain.async.service.BookingTaskStateService;
import ru.haritonenko.bookingservice.tasks.domain.async.status.AsyncBookingTaskStatus;
import ru.haritonenko.bookingservice.tasks.domain.async.status.ProcessingStep;
import ru.haritonenko.bookingservice.tasks.domain.async.status.TaskExecutionStatus;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.never;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

class AsyncBookingTaskDispatcherTest {

    private final ExecutorService executorService = Executors.newSingleThreadExecutor();
    private final TransactionTemplate transactionTemplate = mock(TransactionTemplate.class);
    private final AsyncBookingTaskEntityRepository taskRepository = mock(AsyncBookingTaskEntityRepository.class);
    private final AsyncBookingTaskProcessor taskProcessor = mock(AsyncBookingTaskProcessor.class);
    private final BookingTaskStateService bookingTaskStateService = mock(BookingTaskStateService.class);
    private final AsyncBookingTaskDispatcherProperties properties = new AsyncBookingTaskDispatcherProperties();
    private final BookingMetrics bookingMetrics = mock(BookingMetrics.class);

    private AsyncBookingTaskDispatcher dispatcher;

    @BeforeEach
    void setUp() {
        properties.setMaxAttempts(3);
        properties.setRetryDelay(Duration.ofMillis(10));
        dispatcher = new AsyncBookingTaskDispatcher(
                executorService,
                transactionTemplate,
                taskRepository,
                taskProcessor,
                bookingTaskStateService,
                properties,
                bookingMetrics
        );
        when(transactionTemplate.execute(any())).thenAnswer(invocation -> {
            TransactionCallback<?> callback = invocation.getArgument(0);
            return callback.doInTransaction(mock(TransactionStatus.class));
        });
        doAnswer(invocation -> {
            Consumer<TransactionStatus> callback = invocation.getArgument(0);
            callback.accept(mock(TransactionStatus.class));
            return null;
        }).when(transactionTemplate).executeWithoutResult(any());
        when(taskRepository.save(any(AsyncBookingTaskEntity.class))).thenAnswer(invocation -> invocation.getArgument(0));
    }

    @AfterEach
    void tearDown() {
        executorService.shutdownNow();
    }

    @Test
    void shouldPreserveTaskForRetryWhenExecutorRejectsSubmission() {
        executorService.shutdown();
        assertDoesNotThrow(() -> dispatcher.dispatchTask(task(0)));
        verify(taskProcessor, never()).processTask(any());
        verify(taskRepository, never()).save(any());
        verify(bookingMetrics).recordTaskRejection(TaskSource.REQUEST);
        verify(bookingMetrics).recordTaskRetry(RetryCause.DISPATCHER_REJECTED, RetryOutcome.SCHEDULED);
    }

    @Test
    void shouldReleasePolledReservationWithoutSpendingAnAttempt() {
        executorService.shutdown();

        dispatcher.dispatchPolledTask(reserve(task(2)));

        verify(taskProcessor, never()).processTask(any());
        verify(taskRepository).save(argThat(saved -> saved.getStatus() == AsyncBookingTaskStatus.FAILED_RETRYABLE
                && saved.getAttempts() == 2 && saved.getNextAttemptAt() != null));
        verify(bookingMetrics).recordTaskRejection(TaskSource.POLLER);
        verify(bookingMetrics).recordTaskRetry(RetryCause.DISPATCHER_REJECTED, RetryOutcome.SCHEDULED);
        verify(bookingMetrics, never()).recordTaskRetry(RetryCause.DISPATCHER_REJECTED, RetryOutcome.EXHAUSTED);
    }

    @Test
    void shouldReleaseUndispatchedBatchReservationsWhenThreadCannotStart() {
        var failed = new OutOfMemoryError("unable to create native thread");
        var delegate = mock(ExecutorService.class);
        doAnswer(invocation -> null).doThrow(failed).when(delegate).execute(any(Runnable.class));
        var batchDispatcher = new AsyncBookingTaskDispatcher(delegate, transactionTemplate, taskRepository,
                taskProcessor, bookingTaskStateService, properties, bookingMetrics);
        var first = reserve(task(1));
        var second = reserve(first.toBuilder().id(2L).attempts(2).build());
        var third = reserve(first.toBuilder().id(3L).attempts(2).build());

        assertSame(failed, assertThrows(OutOfMemoryError.class,
                () -> batchDispatcher.dispatchPolledTasks(List.of(first, second, third))));

        assertEquals(AsyncBookingTaskStatus.IN_PROGRESS, first.getStatus());
        for (var task : List.of(second, third)) {
            assertEquals(AsyncBookingTaskStatus.FAILED_RETRYABLE, task.getStatus());
            assertEquals(2, task.getAttempts());
            verify(taskRepository).save(task);
        }
        verify(taskRepository, never()).save(first);
    }

    @Test
    void shouldNotReleaseAnotherPollerReservation() {
        executorService.shutdown();
        var original = reserve(task(2));
        var renewed = original.toBuilder().nextAttemptAt(original.getNextAttemptAt().plusSeconds(30)).build();
        when(taskRepository.findByIdForUpdate(original.getId())).thenReturn(Optional.of(renewed));

        dispatcher.dispatchPolledTask(original);

        verify(taskRepository, never()).save(any());
    }

    @Test
    void shouldPersistControlledSyncFailureForThePollerAndThenProcessTheRetry() throws Exception {
        properties.setResearchRetryFirstAttempt(true);
        var original = task(0);
        when(taskProcessor.processTask(any(AsyncBookingTaskEntity.class))).thenReturn(TaskExecutionStatus.SUCCESS);

        dispatcher.executeSynchronously(original);

        verify(taskProcessor, never()).processTask(any());
        verify(taskRepository).save(argThat(saved -> saved.getStatus() == AsyncBookingTaskStatus.FAILED_RETRYABLE
                && saved.getAttempts() == 1 && saved.getNextAttemptAt() != null));
        verify(bookingMetrics).recordTaskRetry(RetryCause.CONTROLLED_FAILURE, RetryOutcome.SCHEDULED);

        dispatcher.dispatchPolledTask(reserve(original.toBuilder().attempts(1).build()));
        awaitDispatcher();

        verify(taskRepository).save(argThat(saved -> saved.getStatus() == AsyncBookingTaskStatus.SUCCEEDED
                && saved.getAttempts() == 2));
    }

    @Test
    void shouldMarkTaskSucceededWhenProcessorSucceeds() throws Exception {
        AsyncBookingTaskEntity task = task(0);
        OffsetDateTime dispatchStartedAt = OffsetDateTime.now();
        properties.setProcessingLease(Duration.ofMinutes(2));
        when(taskProcessor.processTask(any(AsyncBookingTaskEntity.class))).thenReturn(TaskExecutionStatus.SUCCESS);

        dispatcher.dispatchTask(task);
        awaitDispatcher();

        verify(taskRepository).save(argThat(saved ->
                saved.getStatus() == AsyncBookingTaskStatus.IN_PROGRESS
                        && saved.getNextAttemptAt() != null
                        && !saved.getNextAttemptAt().isBefore(dispatchStartedAt.plusMinutes(2))
        ));
        verify(taskRepository).save(argThat(saved -> saved.getStatus() == AsyncBookingTaskStatus.SUCCEEDED));
        verify(taskProcessor).processTask(any(AsyncBookingTaskEntity.class));
    }

    @Test
    void shouldScheduleRetryWhenProcessorReturnsRetryableError() throws Exception {
        AsyncBookingTaskEntity task = task(1);
        when(taskProcessor.processTask(any(AsyncBookingTaskEntity.class))).thenReturn(TaskExecutionStatus.RETRYABLE_ERROR);

        dispatcher.dispatchTask(task);
        awaitDispatcher();

        verify(taskRepository).save(argThat(saved ->
                saved.getStatus() == AsyncBookingTaskStatus.FAILED_RETRYABLE
                        && saved.getNextAttemptAt() != null
        ));
    }

    @Test
    void shouldMarkFailedWhenMaxAttemptsReached() throws Exception {
        AsyncBookingTaskEntity task = task(2);
        when(taskProcessor.processTask(any(AsyncBookingTaskEntity.class))).thenReturn(TaskExecutionStatus.RETRYABLE_ERROR);

        dispatcher.dispatchTask(task);
        awaitDispatcher();

        verify(taskRepository).save(argThat(saved ->
                saved.getStatus() == AsyncBookingTaskStatus.FAILED_NON_RETRYABLE
        ));
        verify(bookingTaskStateService).markBookingFailed(
                task.getBookingId(), "Retryable execution error");
        verify(taskRepository, atLeastOnce()).save(any(AsyncBookingTaskEntity.class));
    }

    private void awaitDispatcher() throws Exception {
        executorService.submit(() -> {}).get(10, TimeUnit.SECONDS);
    }

    private AsyncBookingTaskEntity task(Integer attempts) {
        var task = AsyncBookingTaskEntity.builder()
                .id(1L)
                .bookingId(UUID.randomUUID())
                .status(AsyncBookingTaskStatus.NEW)
                .processingStep(ProcessingStep.VALIDATE_REQUEST)
                .attempts(attempts)
                .build();
        when(taskRepository.findByIdForUpdate(task.getId())).thenReturn(Optional.of(task));
        return task;
    }

    private AsyncBookingTaskEntity reserve(AsyncBookingTaskEntity task) {
        task.setStatus(AsyncBookingTaskStatus.IN_PROGRESS);
        task.setNextAttemptAt(OffsetDateTime.now().plusSeconds(30));
        when(taskRepository.findByIdForUpdate(task.getId())).thenReturn(Optional.of(task));
        return task;
    }
}
