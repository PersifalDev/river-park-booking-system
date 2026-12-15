package ru.haritonenko.bookingservice.lock;

import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

@Testcontainers
class RedisLockAcquisitionIntegrationTest {

    private final DefaultRedisScript<Long> acquireScript = mock(DefaultRedisScript.class);

    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7.2.10").withExposedPorts(6379);

    @Test
    void shouldRecoverLostReplyWithoutAcquiringAnotherOwnersLock() {
        var factory = new LettuceConnectionFactory(REDIS.getHost(), REDIS.getMappedPort(6379));
        factory.afterPropertiesSet();
        factory.start();
        try {
            var template = new StringRedisTemplate(factory);
            var script = acquireScript;
            var key = List.of("lock:ambiguous-reply");

            assertEquals(1L, template.execute(script, key, "owner-one", "30000"));
            assertEquals(1L, template.execute(script, key, "owner-one", "30000"));
            assertEquals(0L, template.execute(script, key, "owner-two", "30000"));
            assertEquals("owner-one", template.opsForValue().get(key.getFirst()));
            assertTrue(template.getExpire(key.getFirst(), TimeUnit.MILLISECONDS) > 0);
        } finally {
            factory.destroy();
        }
    }
}
