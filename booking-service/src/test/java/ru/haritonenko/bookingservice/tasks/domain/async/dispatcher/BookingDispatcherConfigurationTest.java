package ru.haritonenko.bookingservice.tasks.domain.async.dispatcher;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.haritonenko.bookingservice.CommonApplicationConfig;
import ru.haritonenko.bookingservice.tasks.domain.async.dispatcher.config.AsyncBookingTaskDispatcherProperties;

import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;

class BookingDispatcherConfigurationTest {

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void shouldUseConfiguredThreadTypeAndExposeComparableMetrics(boolean virtual) throws Exception {
        var properties = new AsyncBookingTaskDispatcherProperties();
        properties.getDispatcher().setVirtualThreadsEnabled(virtual);
        properties.getDispatcher().setThreadPoolSize(2);
        properties.getDispatcher().setQueueCapacity(3);
        var registry = new SimpleMeterRegistry();
        String type = virtual ? "virtual" : "platform";

        try {
            try (var executor = new CommonApplicationConfig().taskDispatcherThreadPool(properties, registry)) {
                assertEquals(virtual, executor.submit(() -> Thread.currentThread().isVirtual()).get(5, TimeUnit.SECONDS));
                assertEquals(2, registry.get("booking_task_dispatcher_max_concurrency").tag("thread.type", type).gauge().value());
                assertEquals(3, registry.get("booking_task_dispatcher_queue_capacity").tag("thread.type", type).gauge().value());
                assertEquals(1, registry.get("booking_task_dispatcher_queue_wait").tag("thread.type", type).timer().count());
            }
            assertEquals(1, registry.get("booking_task_dispatcher_execution").tag("thread.type", type).timer().count());
        } finally {
            registry.close();
        }
    }
}
