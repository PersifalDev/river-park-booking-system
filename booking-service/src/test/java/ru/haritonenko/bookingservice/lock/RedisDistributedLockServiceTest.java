package ru.haritonenko.bookingservice.lock;

import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.dao.QueryTimeoutException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import ru.haritonenko.commonlibs.concurrency.LockWatchdogScheduler;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.ScheduledFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.times;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertFalse;
import org.mockito.ArgumentCaptor;
import java.util.concurrent.atomic.AtomicBoolean;

@SuppressWarnings("unchecked")
class RedisDistributedLockServiceTest {

    private final StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
    private final DefaultRedisScript<Long> unlockScript = mock(DefaultRedisScript.class);
    private final DefaultRedisScript<Long> renewScript = mock(DefaultRedisScript.class);
    private final DefaultRedisScript<Long> acquireScript = mock(DefaultRedisScript.class);
    private final LockWatchdogScheduler watchdogScheduler = mock(LockWatchdogScheduler.class);
    private final BookingLockProperties properties = properties();
    private final RedisDistributedLockService service = new RedisDistributedLockService(
            redisTemplate,
            acquireScript,
            unlockScript,
            renewScript,
            properties,
            watchdogScheduler,
            new SimpleMeterRegistry()
    );

    @Test
    void shouldRenewLeaseAndReleaseOnlyOwnedLock() {
        ScheduledFuture<?> scheduledFuture = mock(ScheduledFuture.class);
        when(redisTemplate.execute(eq(acquireScript), any(List.class), any(), any())).thenReturn(1L);
        when(redisTemplate.execute(eq(renewScript), any(List.class), any(), any())).thenReturn(1L);
        when(watchdogScheduler.scheduleAtFixedRate(any(), anyLong())).thenAnswer(invocation -> {
            invocation.<Runnable>getArgument(0).run();
            return scheduledFuture;
        });

        String result = service.execute("booking:1", () -> "ok");

        assertEquals("ok", result);
        verify(redisTemplate).execute(eq(renewScript), any(List.class), any(), eq("30000"));
        verify(redisTemplate).execute(eq(unlockScript), any(List.class), any());
        verify(scheduledFuture).cancel(false);
    }

    @Test
    void shouldFailWhenLeaseOwnershipIsLost() {
        when(redisTemplate.execute(eq(acquireScript), any(List.class), any(), any())).thenReturn(1L);
        when(redisTemplate.execute(eq(renewScript), any(List.class), any(), any())).thenReturn(0L);
        when(watchdogScheduler.scheduleAtFixedRate(any(), anyLong())).thenAnswer(invocation -> {
            invocation.<Runnable>getArgument(0).run();
            return mock(ScheduledFuture.class);
        });

        assertThrows(IllegalStateException.class, () -> service.execute("booking:1", () -> "ok"));
    }

    private BookingLockProperties properties() {
        BookingLockProperties value = new BookingLockProperties();
        value.setEnabled(true);
        value.setWaitTime(Duration.ofMillis(50));
        value.setLeaseTime(Duration.ofSeconds(30));
        value.setRetrySleepTime(Duration.ofMillis(1));
        value.setWatchdogEnabled(true);
        value.setRenewInterval(Duration.ofSeconds(10));
        return value;
    }

    @Test
    void shouldRetryUnknownAcquisitionOutcomeWithTheSameToken() {
        properties.setWatchdogEnabled(false);
        when(redisTemplate.execute(eq(acquireScript), any(List.class), any(), any()))
                .thenThrow(new QueryTimeoutException("reply lost")).thenReturn(1L);

        assertEquals("ok", service.execute("booking:1", () -> "ok"));

        ArgumentCaptor<String> tokens = ArgumentCaptor.forClass(String.class);
        verify(redisTemplate, times(2)).execute(eq(acquireScript),
                eq(List.of("booking-service:lock:booking:1")), tokens.capture(), eq("30000"));
        assertEquals(tokens.getAllValues().get(0), tokens.getAllValues().get(1));
    }

    @Test
    void shouldNeverExecuteActionWhenRedisCannotConfirmOwnership() {
        properties.setWatchdogEnabled(false);
        var timeout = new QueryTimeoutException("unavailable");
        when(redisTemplate.execute(eq(acquireScript), any(List.class), any(), any()))
                .thenThrow(timeout);
        AtomicBoolean executed = new AtomicBoolean();

        var error = assertThrows(BookingLockUnavailableException.class,
                () -> service.execute("booking:1", () -> executed.set(true)));

        assertFalse(executed.get());
        assertSame(timeout, error.getCause());
        verify(redisTemplate).execute(eq(unlockScript), any(List.class), any());
    }

    @Test
    void shouldPreserveCommittedResultWhenUnlockReplyTimesOut() {
        properties.setWatchdogEnabled(false);
        when(redisTemplate.execute(eq(acquireScript), any(List.class), any(), any())).thenReturn(1L);
        when(redisTemplate.execute(eq(unlockScript), any(List.class), any()))
                .thenThrow(new QueryTimeoutException("unlock timeout"));

        assertEquals("committed", service.execute("booking:1", () -> "committed"));
    }

    @Test
    void shouldPreserveOriginalActionFailureWhenUnlockFails() {
        properties.setWatchdogEnabled(false);
        when(redisTemplate.execute(eq(acquireScript), any(List.class), any(), any())).thenReturn(1L);
        when(redisTemplate.execute(eq(unlockScript), any(List.class), any()))
                .thenThrow(new QueryTimeoutException("unlock timeout"));
        var failure = new IllegalArgumentException("action failure");

        assertSame(failure, assertThrows(IllegalArgumentException.class,
                () -> service.execute("booking:1", () -> { throw failure; })));
    }
}
