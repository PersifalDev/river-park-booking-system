package ru.haritonenko.bookingservice.tasks.domain.async.dispatcher;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import ru.haritonenko.bookingservice.observability.BookingMetrics;
import ru.haritonenko.bookingservice.observability.BookingMetrics.RetryCause;
import ru.haritonenko.bookingservice.observability.BookingMetrics.RetryOutcome;
import ru.haritonenko.bookingservice.observability.BookingMetrics.TaskSource;
import ru.haritonenko.bookingservice.tasks.domain.async.db.entity.AsyncBookingTaskEntity;
import ru.haritonenko.bookingservice.tasks.domain.async.db.repository.AsyncBookingTaskEntityRepository;
import ru.haritonenko.bookingservice.tasks.domain.async.dispatcher.config.AsyncBookingTaskDispatcherProperties;
import ru.haritonenko.bookingservice.tasks.domain.async.dispatcher.executor.ConcurrencyLimitedExecutorService;
import ru.haritonenko.bookingservice.tasks.domain.async.processor.AsyncBookingTaskProcessor;
import ru.haritonenko.bookingservice.tasks.domain.async.service.BookingTaskStateService;
import ru.haritonenko.bookingservice.tasks.domain.async.status.AsyncBookingTaskStatus;
import ru.haritonenko.bookingservice.tasks.domain.async.status.TaskExecutionStatus;
import ru.haritonenko.bookingservice.tasks.domain.exception.IllegalArgumentAsyncBookingTaskException;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;

@Slf4j
@Service
public class AsyncBookingTaskDispatcher {

    private final ExecutorService taskDispatcherThreadPool;
    private final TransactionTemplate transactionTemplate;
    private final AsyncBookingTaskEntityRepository taskRepository;
    private final AsyncBookingTaskProcessor taskProcessor;
    private final BookingTaskStateService bookingTaskStateService;
    private final AsyncBookingTaskDispatcherProperties properties;
    private final BookingMetrics bookingMetrics;

    public AsyncBookingTaskDispatcher(
            @Qualifier("taskDispatcherThreadPool") ExecutorService taskDispatcherThreadPool,
            TransactionTemplate transactionTemplate,
            AsyncBookingTaskEntityRepository taskRepository,
            AsyncBookingTaskProcessor taskProcessor,
            BookingTaskStateService bookingTaskStateService,
            AsyncBookingTaskDispatcherProperties properties,
            BookingMetrics bookingMetrics
    ) {
        this.taskDispatcherThreadPool = taskDispatcherThreadPool;
        this.transactionTemplate = transactionTemplate;
        this.taskRepository = taskRepository;
        this.taskProcessor = taskProcessor;
        this.bookingTaskStateService = bookingTaskStateService;
        this.properties = properties;
        this.bookingMetrics = bookingMetrics;
    }

    public void dispatchTask(AsyncBookingTaskEntity task) {
        dispatchTask(task, TaskSource.REQUEST);
    }

    public void dispatchPolledTask(AsyncBookingTaskEntity task) {
        dispatchTask(task, TaskSource.POLLER);
    }

    public void dispatchPolledTasks(List<AsyncBookingTaskEntity> tasks) {
        for (int index = 0; index < tasks.size(); index++) {
            try {
                dispatchPolledTask(tasks.get(index));
            } catch (RuntimeException | Error failure) {
                try {
                    releaseReservations(tasks.subList(index, tasks.size()), failure.getMessage());
                } catch (RuntimeException | Error cleanupFailure) {
                    if (cleanupFailure != failure) {
                        failure.addSuppressed(cleanupFailure);
                    }
                }
                throw failure;
            }
        }
    }

    public int availableTaskSlots() {
        return taskDispatcherThreadPool instanceof ConcurrencyLimitedExecutorService executor
                ? executor.getAvailableTaskSlots() : Integer.MAX_VALUE;
    }

    private void dispatchTask(AsyncBookingTaskEntity task, TaskSource source) {
        checkAsyncTaskArgumentIsValid(task);
        log.info("Dispatching booking task: taskId={}, bookingId={}, step={}, currentStatus={}",
                task.getId(),
                task.getBookingId(),
                task.getProcessingStep(),
                task.getStatus()
        );
        try {
            taskDispatcherThreadPool.execute(() -> processAdmittedTask(task, source));
        } catch (RejectedExecutionException ex) {
            bookingMetrics.recordTaskRejection(source);
            if (source == TaskSource.POLLER) {
                releaseReservations(List.of(task), ex.getMessage());
            }
            // A request rejected before admission leaves its original NEW row for the poller.
            bookingMetrics.recordTaskRetry(RetryCause.DISPATCHER_REJECTED, RetryOutcome.SCHEDULED);
        }
    }

    public void executeSynchronously(AsyncBookingTaskEntity task) {
        checkAsyncTaskArgumentIsValid(task);
        log.info("Executing booking task synchronously: taskId={}, bookingId={}",
                task.getId(),
                task.getBookingId());
        processAdmittedTask(task, TaskSource.REQUEST);
    }

    private void processAdmittedTask(AsyncBookingTaskEntity task, TaskSource source) {
        AsyncBookingTaskEntity inProgressTask = markInProgress(task, source);
        if (inProgressTask == null) {
            return;
        }
        try {
            executeMarkedTask(inProgressTask);
        } catch (RuntimeException ex) {
            handleTaskException(inProgressTask, ex, RetryCause.PROCESSING_ERROR);
        }
    }

    private void executeMarkedTask(AsyncBookingTaskEntity task) {
        if (properties.isResearchRetryFirstAttempt() && Integer.valueOf(1).equals(task.getAttempts())) {
            scheduleTaskRetry(task, "Controlled failure on the first booking task attempt", RetryCause.CONTROLLED_FAILURE);
            return;
        }
        TaskExecutionStatus result = taskProcessor.processTask(task);
        handleTaskExecuted(task, result);
    }

    private AsyncBookingTaskEntity markInProgress(AsyncBookingTaskEntity task, TaskSource source) {
        return transactionTemplate.execute(status -> {
            AsyncBookingTaskEntity current = taskRepository.findByIdForUpdate(task.getId()).orElse(null);
            if (current == null || (source == TaskSource.REQUEST
                    ? current.getStatus() != AsyncBookingTaskStatus.NEW
                    : !hasReservation(current, task))) {
                return null;
            }
            OffsetDateTime processingLeaseUntil = OffsetDateTime.now().plus(properties.getProcessingLease());
            AsyncBookingTaskEntity savedTask = taskRepository.save(current.toBuilder()
                    .status(AsyncBookingTaskStatus.IN_PROGRESS)
                    .attempts(current.getAttempts() == null ? 1 : current.getAttempts() + 1)
                    .nextAttemptAt(processingLeaseUntil)
                    .lastError(null)
                    .build());
            log.info("Task marked as in progress: taskId={}, bookingId={}, attempts={}, leaseUntil={}",
                    savedTask.getId(),
                    savedTask.getBookingId(),
                    savedTask.getAttempts(),
                    savedTask.getNextAttemptAt()
            );
            return savedTask;
        });
    }

    private void releaseReservations(List<AsyncBookingTaskEntity> tasks, String message) {
        transactionTemplate.executeWithoutResult(status -> {
            OffsetDateTime retryAt = OffsetDateTime.now().plus(properties.getRetryDelay());
            for (AsyncBookingTaskEntity task : tasks) {
                AsyncBookingTaskEntity current = taskRepository.findByIdForUpdate(task.getId()).orElse(null);
                if (current != null && hasReservation(current, task)) {
                    current.setStatus(AsyncBookingTaskStatus.FAILED_RETRYABLE);
                    current.setNextAttemptAt(retryAt);
                    current.setLastError(message);
                    taskRepository.save(current);
                }
            }
        });
    }

    private boolean hasReservation(AsyncBookingTaskEntity current, AsyncBookingTaskEntity dispatched) {
        return current.getStatus() == AsyncBookingTaskStatus.IN_PROGRESS
                && current.getNextAttemptAt() != null
                && dispatched.getNextAttemptAt() != null
                && current.getNextAttemptAt().isEqual(dispatched.getNextAttemptAt());
    }

    private void handleTaskException(AsyncBookingTaskEntity task, Throwable ex, RetryCause cause) {
        log.warn("Task failed with unexpected exception: taskId={}, bookingId={}", task.getId(), task.getBookingId(), ex);
        scheduleTaskRetry(task, ex.getMessage(), cause);
    }

    private void handleTaskExecuted(AsyncBookingTaskEntity task, TaskExecutionStatus taskExecutionStatus) {
        log.info("Task executed: taskId={}, bookingId={}, executionStatus={}",
                task.getId(),
                task.getBookingId(),
                taskExecutionStatus
        );
        switch (taskExecutionStatus) {
            case SUCCESS -> handleTaskSucceeded(task);
            case RETRYABLE_ERROR -> scheduleTaskRetry(task, "Retryable execution error", RetryCause.PROCESSING_ERROR);
            case NON_RETRYABLE_ERROR -> handleTaskFailed(task, "Non retryable execution error");
        }
    }

    private void handleTaskFailed(AsyncBookingTaskEntity task, String errorMessage) {
        transactionTemplate.executeWithoutResult(status -> {
            bookingTaskStateService.markBookingFailed(task.getBookingId(), errorMessage);
            taskRepository.save(task.toBuilder()
                    .status(AsyncBookingTaskStatus.FAILED_NON_RETRYABLE)
                    .nextAttemptAt(null)
                    .lastError(errorMessage)
                    .build());
            log.warn("Task marked as failed non-retryable: taskId={}, bookingId={}, error={}",
                    task.getId(),
                    task.getBookingId(),
                    errorMessage
            );
        });
    }

    private void scheduleTaskRetry(AsyncBookingTaskEntity task, String errorMessage, RetryCause cause) {
        log.info("Scheduling retry for task: taskId={}, bookingId={}", task.getId(), task.getBookingId());
        if (task.getAttempts() != null && task.getAttempts() >= properties.getMaxAttempts()) {
            log.warn("Maximum number of task attempts reached: taskId={}, bookingId={}, attempts={}",
                    task.getId(),
                    task.getBookingId(),
                    task.getAttempts()
            );
            handleTaskFailed(task, errorMessage);
            bookingMetrics.recordTaskRetry(cause, RetryOutcome.EXHAUSTED);
            return;
        }

        OffsetDateTime nextAttemptTime = OffsetDateTime.now().plus(properties.getRetryDelay());
        transactionTemplate.executeWithoutResult(status -> {
            taskRepository.save(task.toBuilder()
                    .status(AsyncBookingTaskStatus.FAILED_RETRYABLE)
                    .nextAttemptAt(nextAttemptTime)
                    .lastError(errorMessage)
                    .build());
            log.info("Task retry scheduled: taskId={}, bookingId={}, nextAttemptAt={}, error={}",
                    task.getId(),
                    task.getBookingId(),
                    nextAttemptTime,
                    errorMessage
            );
        });
        bookingMetrics.recordTaskRetry(cause, RetryOutcome.SCHEDULED);
    }

    private void handleTaskSucceeded(AsyncBookingTaskEntity task) {
        transactionTemplate.executeWithoutResult(status -> {
            taskRepository.save(task.toBuilder()
                    .status(AsyncBookingTaskStatus.SUCCEEDED)
                    .nextAttemptAt(null)
                    .lastError(null)
                    .build());
            log.info("Task marked as succeeded: taskId={}, bookingId={}", task.getId(), task.getBookingId());
        });
    }

    private void checkAsyncTaskArgumentIsValid(AsyncBookingTaskEntity task) {
        if(task == null){
            log.warn("Task is null. Nothing to execute synchronously.");
            throw new IllegalArgumentAsyncBookingTaskException("Task is null. Nothing to execute synchronously.");
        }
    }
}
