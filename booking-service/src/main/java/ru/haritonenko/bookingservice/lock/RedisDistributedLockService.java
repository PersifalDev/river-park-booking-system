package ru.haritonenko.bookingservice.lock;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.dao.QueryTimeoutException;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import ru.haritonenko.commonlibs.concurrency.LockWatchdogScheduler;

@Service
@Slf4j
public class RedisDistributedLockService {

    private final StringRedisTemplate redisTemplate;
    private final DefaultRedisScript<Long> redisAcquireScript;
    private final DefaultRedisScript<Long> redisUnlockScript;
    private final DefaultRedisScript<Long> redisRenewScript;
    private final BookingLockProperties properties;
    private final LockWatchdogScheduler watchdogScheduler;
    private final Counter acquireFailures;
    private final Counter releaseFailures;
    private static final String LOCK_KEY_STARTS_WITH_TITLE = "booking-service:lock:";

    public RedisDistributedLockService(
            StringRedisTemplate redisTemplate,
            @Qualifier("redisAcquireScript") DefaultRedisScript<Long> redisAcquireLockScript,
            @Qualifier("redisUnlockScript") DefaultRedisScript<Long> redisUnlockScript,
            @Qualifier("redisRenewScript") DefaultRedisScript<Long> redisRenewScript,
            BookingLockProperties properties,
            @Qualifier("bookingLockWatchdogScheduler") LockWatchdogScheduler watchdogScheduler,
            MeterRegistry meterRegistry
    ) {
        this.redisTemplate = redisTemplate;
        this.redisAcquireScript = redisAcquireLockScript;
        this.redisUnlockScript = redisUnlockScript;
        this.redisRenewScript = redisRenewScript;
        this.properties = properties;
        this.watchdogScheduler = watchdogScheduler;
        this.acquireFailures = Counter.builder("booking_lock_redis_failures").tag("operation", "acquire")
                .description("Transient Redis failures during distributed lock operations").register(meterRegistry);
        this.releaseFailures = Counter.builder("booking_lock_redis_failures").tag("operation", "release")
                .register(meterRegistry);
    }

    public <T> T execute(String lockKey, Supplier<T> action) {
        if (!properties.isEnabled()) {
            return action.get();
        }
        return execute(lockKey, properties.getWaitTime(), properties.getLeaseTime(), action);
    }

    public void execute(String lockKey, Runnable action) {
        execute(lockKey, () -> {
            action.run();
            return null;
        });
    }

    public <T> T execute(String lockKey, Duration waitTime, Duration leaseTime, Supplier<T> action) {
        String key = LOCK_KEY_STARTS_WITH_TITLE + lockKey;
        ////TODO - вероятно стоит лучше генерировать токен
        String token = UUID.randomUUID().toString();
        long deadline = System.nanoTime() + waitTime.toNanos();
        RuntimeException lastFailure = null;

        while (System.nanoTime() <= deadline) {
            boolean acquired;
            try {
                acquired = acquire(key, token, leaseTime);
            } catch (RedisConnectionFailureException | QueryTimeoutException exception) {
                acquireFailures.increment();
                lastFailure = exception;
                acquired = false;
            }
            if (acquired) {
                AtomicBoolean leaseLost = new AtomicBoolean(false);
                ScheduledFuture<?> watchdog = startWatchdog(key, token, leaseTime, leaseLost);
                try {
                    T result = action.get();
                    if (leaseLost.get()) {
                        throw new IllegalStateException("Distributed lock lease was lost: " + lockKey);
                    }
                    return result;
                } finally {
                    if (watchdog != null) {
                        watchdog.cancel(false);
                    }
                    release(key, token);
                }
            }
            if (System.nanoTime() < deadline) {
                sleepBeforeRetry();
            }
        }

        // A timeout may mean that Redis accepted the command but the reply was lost.
        // Retrying the same token above is safe, and this cleanup never deletes another owner's lock.
        release(key, token);
        throw new BookingLockUnavailableException("Booking is temporarily unavailable; retry with the same idempotency key",
                lastFailure);
    }

    private ScheduledFuture<?> startWatchdog(
            String key,
            String token,
            Duration leaseTime,
            AtomicBoolean leaseLost
    ) {
        if (!properties.isWatchdogEnabled()) {
            return null;
        }
        long leaseMillis = leaseTime.toMillis();
        long configuredInterval = properties.getRenewInterval() == null
                ? leaseMillis / 3
                : properties.getRenewInterval().toMillis();
        long intervalMillis = Math.max(1, Math.min(configuredInterval, Math.max(1, leaseMillis / 2)));
        return watchdogScheduler.scheduleAtFixedRate(
                () -> renewLease(key, token, leaseMillis, leaseLost),
                intervalMillis
        );
    }

    private void renewLease(String key, String token, long leaseMillis, AtomicBoolean leaseLost) {
        try {
            Long renewed = redisTemplate.execute(
                    redisRenewScript,
                    List.of(key),
                    token,
                    Long.toString(leaseMillis)
            );
            if (!Long.valueOf(1L).equals(renewed)) {
                leaseLost.set(true);
                log.error("Distributed lock lease could not be renewed because ownership was lost: key={}", key);
            }
        } catch (RuntimeException exception) {
            leaseLost.set(true);
            log.error("Distributed lock lease renewal failed: key={}", key, exception);
        }
    }

    private boolean acquire(String key, String token, Duration leaseTime) {
        return Long.valueOf(1).equals(redisTemplate.execute(redisAcquireScript, List.of(key),
                token, Long.toString(leaseTime.toMillis())));
    }

    private void release(String key, String token) {
        try {
            redisTemplate.execute(redisUnlockScript, List.of(key), token);
        } catch (RedisConnectionFailureException | QueryTimeoutException exception) {
            releaseFailures.increment();
            // The token-checked lock expires by TTL. A cleanup failure must not hide the action's result.
            log.warn("Distributed lock cleanup failed; the lease will expire: key={}", key, exception);
        }
    }

    private void sleepBeforeRetry() {
        try {
            Thread.sleep(properties.getRetrySleepTime().toMillis());
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            log.error("Distributed lock sleep interrupted", exception);
            throw new IllegalStateException("Interrupted while waiting for distributed lock", exception);
        }
    }
}
