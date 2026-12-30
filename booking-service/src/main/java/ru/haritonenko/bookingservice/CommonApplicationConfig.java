package ru.haritonenko.bookingservice;

import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.client.RestClient;
import ru.haritonenko.bookingservice.cache.config.props.BookingCacheProperties;
import ru.haritonenko.bookingservice.config.cancellation.BookingCancellationProperties;
import ru.haritonenko.bookingservice.config.code.BookingCodeProperties;
import ru.haritonenko.bookingservice.config.idempotency.BookingIdempotencyProperties;
import ru.haritonenko.bookingservice.config.inventory.BookingRoomInventoryProperties;
import ru.haritonenko.bookingservice.config.notification.BookingReminderNotificationProperties;
import ru.haritonenko.bookingservice.config.notification.BookingReviewNotificationProperties;
import ru.haritonenko.bookingservice.config.page.BookingPageProperties;
import ru.haritonenko.bookingservice.config.pricing.BookingPriceCalendarProperties;
import ru.haritonenko.bookingservice.config.promo.BookingPromoProperties;
import ru.haritonenko.bookingservice.config.tariff.BookingTariffProperties;
import ru.haritonenko.bookingservice.config.validation.BookingValidationProperties;
import ru.haritonenko.bookingservice.config.workmode.BookingWorkModeProperties;
import ru.haritonenko.bookingservice.domain.service.price.props.PricingProperties;
import ru.haritonenko.bookingservice.kafka.outbox.config.BookingOutboxProperties;
import ru.haritonenko.bookingservice.lock.BookingLockProperties;
import ru.haritonenko.bookingservice.tasks.domain.async.dispatcher.config.AsyncBookingTaskDispatcherProperties;
import ru.haritonenko.bookingservice.tasks.domain.async.dispatcher.executor.ConcurrencyLimitedExecutorService;

import java.util.TimeZone;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

@Configuration
@EnableConfigurationProperties({BookingCacheProperties.class,
        AsyncBookingTaskDispatcherProperties.class,
        BookingValidationProperties.class,
        BookingTariffProperties.class,
        BookingReviewNotificationProperties.class,
        BookingReminderNotificationProperties.class,
        BookingPriceCalendarProperties.class,
        BookingRoomInventoryProperties.class,
        BookingPageProperties.class,
        BookingPromoProperties.class,
        BookingIdempotencyProperties.class,
        BookingLockProperties.class,
        BookingOutboxProperties.class,
        BookingCancellationProperties.class,
        BookingCodeProperties.class,
        PricingProperties.class,
        BookingWorkModeProperties.class})
public class CommonApplicationConfig {

    @Bean
    public InitializingBean bookingTimeZoneInitializer(BookingValidationProperties properties) {
        return () -> {
            if (properties.getDateZone() != null) {
                TimeZone.setDefault(TimeZone.getTimeZone(properties.getDateZone()));
            }
        };
    }

    @Bean
    @ConditionalOnMissingBean(RestClient.Builder.class)
    public RestClient.Builder restClientBuilder() {
        return RestClient.builder();
    }

    @Bean(destroyMethod = "shutdown")
    public ExecutorService taskDispatcherThreadPool(
            AsyncBookingTaskDispatcherProperties properties,
            MeterRegistry meterRegistry
    ) {
        var settings = properties.getDispatcher();
        boolean virtualThreads = settings.isVirtualThreadsEnabled();
        int concurrency = settings.getThreadPoolSize();
        int queueCapacity = settings.getQueueCapacity();
        String threadType = virtualThreads ? "virtual" : "platform";
        Timer queueWait = Timer.builder("booking_task_dispatcher_queue_wait")
                .description("Time from admission to execution of a booking task")
                .tag("thread.type", threadType)
                .register(meterRegistry);
        Timer execution = Timer.builder("booking_task_dispatcher_execution")
                .description("Time a running booking task occupies a dispatcher permit")
                .tag("thread.type", threadType)
                .register(meterRegistry);
        var executor = new ConcurrencyLimitedExecutorService(
                virtualThreads ? Executors.newVirtualThreadPerTaskExecutor()
                        : Executors.newFixedThreadPool(concurrency),
                concurrency, queueCapacity, nanos -> queueWait.record(nanos, TimeUnit.NANOSECONDS),
                nanos -> execution.record(nanos, TimeUnit.NANOSECONDS));
        Gauge.builder("booking_task_dispatcher_active_tasks", executor, ConcurrencyLimitedExecutorService::getActiveTaskCount)
                .tag("thread.type", threadType).register(meterRegistry);
        Gauge.builder("booking_task_dispatcher_waiting_tasks", executor, ConcurrencyLimitedExecutorService::getWaitingTaskCount)
                .tag("thread.type", threadType).register(meterRegistry);
        Gauge.builder("booking_task_dispatcher_max_concurrency", executor, ConcurrencyLimitedExecutorService::getMaxConcurrency)
                .tag("thread.type", threadType).register(meterRegistry);
        Gauge.builder("booking_task_dispatcher_queue_capacity", executor,
                        pool -> pool.getMaxAdmittedTasks() - pool.getMaxConcurrency())
                .tag("thread.type", threadType).register(meterRegistry);
        FunctionCounter.builder("booking_task_dispatcher_rejected_tasks", executor,
                        ConcurrencyLimitedExecutorService::getRejectedTaskCount)
                .tag("thread.type", threadType).register(meterRegistry);
        return executor;
    }

    @Bean(destroyMethod = "shutdown")
    public ExecutorService bookingHttpTransportExecutor() {
        return Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("booking-http-transport-", 0).factory());
    }

    @Bean(destroyMethod = "shutdown")
    public ExecutorService externalHttpThreadPool(
            AsyncBookingTaskDispatcherProperties properties,
            MeterRegistry meterRegistry
    ) {
        boolean virtualThreads = Boolean.TRUE.equals(properties.getExternalHttp().getVirtualThreadsEnabled());
        Gauge.builder("booking_external_http_virtual_threads_enabled", () -> virtualThreads ? 1 : 0)
                .description("Whether booking external HTTP executor uses virtual threads")
                .register(meterRegistry);
        String threadType = virtualThreads ? "virtual" : "platform";
        var executor = new ConcurrencyLimitedExecutorService(
                virtualThreads ? Executors.newVirtualThreadPerTaskExecutor()
                        : Executors.newFixedThreadPool(properties.getExternalHttp().getPlatform().getThreadPoolSize()),
                virtualThreads ? properties.getExternalHttp().getVirtualMaxConcurrency()
                        : properties.getExternalHttp().getPlatform().getThreadPoolSize(),
                properties.getExternalHttp().getPlatform().getQueueCapacity()
        );
        Gauge.builder("booking_external_http_active_tasks", executor,
                        ConcurrencyLimitedExecutorService::getActiveTaskCount)
                .description("Active tasks in the external HTTP executor")
                .tag("thread.type", threadType)
                .register(meterRegistry);
        Gauge.builder("booking_external_http_waiting_tasks", executor,
                        ConcurrencyLimitedExecutorService::getWaitingTaskCount)
                .description("Admitted tasks waiting for execution")
                .tag("thread.type", threadType)
                .register(meterRegistry);
        Gauge.builder("booking_external_http_max_concurrency", executor,
                        ConcurrencyLimitedExecutorService::getMaxConcurrency)
                .description("Maximum external HTTP task concurrency")
                .tag("thread.type", threadType)
                .register(meterRegistry);
        Gauge.builder("booking_external_http_max_admitted_tasks", executor,
                        ConcurrencyLimitedExecutorService::getMaxAdmittedTasks)
                .tag("thread.type", threadType).register(meterRegistry);
        FunctionCounter.builder("booking_external_http_rejected_tasks", executor,
                        ConcurrencyLimitedExecutorService::getRejectedTaskCount)
                .tag("thread.type", threadType).register(meterRegistry);
        return executor;
    }
}
