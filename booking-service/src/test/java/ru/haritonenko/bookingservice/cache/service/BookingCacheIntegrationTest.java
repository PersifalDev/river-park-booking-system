package ru.haritonenko.bookingservice.cache.service;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import ru.haritonenko.bookingservice.cache.config.BookingCacheConfig;
import ru.haritonenko.bookingservice.cache.config.props.BookingCacheProperties;
import ru.haritonenko.bookingservice.cache.key.BookingPageType;
import ru.haritonenko.bookingservice.cache.mapper.CachePageMapper;
import ru.haritonenko.bookingservice.config.page.BookingPageProperties;
import ru.haritonenko.bookingservice.domain.Booking;
import ru.haritonenko.bookingservice.domain.db.entity.BookingEntity;
import ru.haritonenko.bookingservice.domain.status.BookingStatus;
import ru.haritonenko.commonlibs.utils.pages.PageResponse;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;

@Testcontainers
class BookingCacheIntegrationTest {

    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:8.2-alpine").withExposedPorts(6379);
    private static LettuceConnectionFactory connections;
    private static StringRedisTemplate redis;
    private static RedisTemplate<String, Booking> bookings;
    private static RedisTemplate<String, PageResponse<Booking>> pages;
    private static final PageRequest FIRST = PageRequest.of(0, 5);
    private final BookingCacheProperties properties = new BookingCacheProperties();
    private BookingCacheService cache;

    @BeforeAll
    static void start() {
        connections = new LettuceConnectionFactory(REDIS.getHost(), REDIS.getMappedPort(6379));
        connections.afterPropertiesSet();
        redis = new StringRedisTemplate(connections);
        var config = new BookingCacheConfig();
        var jackson = JsonMapper.builder().build();
        bookings = config.bookingRedisTemplate(connections, jackson);
        pages = config.bookingPageRedisTemplate(connections, jackson);
        bookings.afterPropertiesSet();
        pages.afterPropertiesSet();
    }

    @AfterAll
    static void stop() {
        connections.destroy();
    }

    @BeforeEach
    void setUp() {
        properties.setTtl(Duration.ofMinutes(5));
        properties.setHoldTtl(Duration.ofSeconds(30));
        cache = newInstance();
    }

    private BookingCacheService newInstance() {
        var versions = new VersionedRedisCache(redis, properties, new SimpleMeterRegistry());
        return new BookingCacheService(bookings, pages, versions, properties,
                new BookingPageProperties(), new CachePageMapper());
    }

    @Test
    void oldPageCannotOverwriteAnotherInstancesNewEmptyPage() throws Exception {
        var old = Booking.builder().userId(31L).id(UUID.randomUUID()).status(BookingStatus.HOLD)
                .holdExpiresAt(OffsetDateTime.now().plusMinutes(1)).build();
        var otherInstance = newInstance();
        var selected = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        try (var pool = Executors.newSingleThreadExecutor()) {
            var slowRead = pool.submit(() -> cache.getOrLoadPage(31L, BookingPageType.ACTIVE, FIRST, null, () -> {
                selected.countDown();
                try {
                    assertTrue(resume.await(10, TimeUnit.SECONDS));
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(ex);
                }
                return new PageImpl<>(List.of(old), FIRST, 1);
            }));
            try {
                assertTrue(selected.await(10, TimeUnit.SECONDS));
                otherInstance.bookingChanged(BookingEntity.builder().id(old.id()).userId(31L)
                        .status(BookingStatus.CANCELLED).build(), BookingStatus.HOLD);
                otherInstance.getOrLoadPage(31L, BookingPageType.ACTIVE, FIRST, null, () -> Page.empty(FIRST));
            } finally {
                resume.countDown();
            }
            assertEquals(1, slowRead.get(10, TimeUnit.SECONDS).getTotalElements());
        }
        assertTrue(cache.getOrLoadPage(31L, BookingPageType.ACTIVE, FIRST, null, expectHit()).isEmpty());
    }

    @Test
    void retiresEveryPageSizeAndNumberOfOneList() {
        var second = PageRequest.of(1, 10);
        for (var page : List.of(FIRST, second)) {
            cache.getOrLoadPage(56L, BookingPageType.HISTORY, page, null, () -> Page.empty(page));
        }
        String oldKey = payloadKey("bookingPages:56:HISTORY");
        cache.bookingCreated(56L);

        var saved = Booking.builder().userId(56L).id(UUID.randomUUID()).status(BookingStatus.CONFIRMED).build();
        for (var page : List.of(FIRST, second)) {
            var actual = cache.getOrLoadPage(56L, BookingPageType.HISTORY, page, null,
                    () -> new PageImpl<>(page.getPageNumber() == 0 ? List.of(saved) : List.of(), page, 1));
            assertEquals(1, actual.getTotalElements());
        }
        assertNotEquals(oldKey, payloadKey("bookingPages:56:HISTORY"));
        assertTrue(redis.getExpire(oldKey + ":0:5") > 0);
        assertTrue(redis.getExpire(oldKey + ":1:10") > 0);
    }

    @Test
    void holdTtlIsLimitedByTheDeadlineAndTheConfiguredCap() {
        var shortHold = Booking.builder().userId(32L).id(UUID.randomUUID()).status(BookingStatus.HOLD)
                .holdExpiresAt(OffsetDateTime.now().plusSeconds(12)).build();
        var longHold = Booking.builder().userId(32L).id(UUID.randomUUID()).status(BookingStatus.HOLD)
                .holdExpiresAt(OffsetDateTime.now().plusHours(1)).build();
        cache.getOrLoadBooking(32L, longHold.id(), () -> longHold);
        cache.getOrLoadPage(32L, BookingPageType.ACTIVE, FIRST, null,
                () -> new PageImpl<>(List.of(longHold, shortHold), FIRST, 2));
        long detailTtl = redis.getExpire(payloadKey("bookingByUser:32:" + longHold.id()), TimeUnit.MILLISECONDS);
        long pageTtl = redis.getExpire(payloadKey("bookingPages:32:ACTIVE") + ":0:5", TimeUnit.MILLISECONDS);
        assertTrue(detailTtl > 0 && detailTtl <= 30_000);
        assertTrue(pageTtl > 0 && pageTtl <= 12_000);
        assertEquals(2, cache.getOrLoadPage(32L, BookingPageType.ACTIVE, FIRST, null, expectHit()).getTotalElements());
    }

    @Test
    void doesNotCacheDraftsOrExpiredHoldsEvenInHistory() {
        var draft = Booking.builder().userId(33L).id(UUID.randomUUID()).status(BookingStatus.CREATED).build();
        var expired = Booking.builder().userId(33L).id(UUID.randomUUID()).status(BookingStatus.HOLD)
                .holdExpiresAt(OffsetDateTime.now().minusSeconds(1)).build();
        for (Booking booking : List.of(draft, expired)) {
            cache.getOrLoadBooking(33L, booking.id(), () -> booking);
            assertFalse(redis.hasKey(payloadKey("bookingByUser:33:" + booking.id())));
            cache.getOrLoadPage(33L, BookingPageType.HISTORY, FIRST, null,
                    () -> new PageImpl<>(List.of(booking), FIRST, 1));
            assertFalse(redis.hasKey(payloadKey("bookingPages:33:HISTORY") + ":0:5"));
        }
    }

    @Test
    void rejectsAnotherUsersCachedPageAndBooking() {
        var other = Booking.builder().userId(41L).id(UUID.randomUUID()).status(BookingStatus.CONFIRMED).build();
        var mine = Booking.builder().userId(40L).id(other.id()).status(BookingStatus.CONFIRMED).build();
        cache.getOrLoadBooking(40L, mine.id(), () -> mine);
        cache.getOrLoadPage(40L, BookingPageType.ACTIVE, FIRST, null, () -> Page.empty(FIRST));
        bookings.opsForValue().set(payloadKey("bookingByUser:40:" + mine.id()), other, properties.getTtl());
        pages.opsForValue().set(payloadKey("bookingPages:40:ACTIVE") + ":0:5",
                new PageResponse<>(List.of(other), 1, 1, 5, 0), properties.getTtl());

        assertEquals(mine, cache.getOrLoadBooking(40L, mine.id(), () -> mine));
        assertTrue(cache.getOrLoadPage(40L, BookingPageType.ACTIVE, FIRST, null, () -> Page.empty(FIRST)).isEmpty());
    }

    @Test
    void usesTheExactEarlyCutoffAndDoesNotRecycleAnEvictedVersion() {
        LocalDate cutoff = LocalDate.of(2026, 12, 1);
        var booking = Booking.builder().userId(42L).id(UUID.randomUUID()).status(BookingStatus.CONFIRMED)
                .checkOutDate(cutoff).build();
        cache.getOrLoadPage(42L, BookingPageType.EARLY_COMPLETED, FIRST, cutoff, () -> Page.empty(FIRST));
        var result = cache.getOrLoadPage(42L, BookingPageType.EARLY_COMPLETED, FIRST, cutoff.plusDays(1),
                () -> new PageImpl<>(List.of(booking), FIRST, 1));
        assertEquals(1, result.getTotalElements());
        String scope = "bookingPages:42:EARLY_COMPLETED";
        String prior = payloadKey(scope);
        redis.delete("booking-service:v2:" + scope + ":version");
        var reloaded = cache.getOrLoadPage(42L, BookingPageType.EARLY_COMPLETED, FIRST, cutoff.plusDays(1),
                () -> Page.empty(FIRST));
        assertTrue(reloaded.isEmpty());
        assertNotEquals(prior, payloadKey(scope));
        assertTrue(redis.hasKey(prior + ":0:5:" + cutoff.plusDays(1)));
    }

    private String payloadKey(String scope) {
        String prefix = "booking-service:v2:" + scope + ":";
        String version = redis.opsForValue().get(prefix + "version");
        assertNotNull(version);
        return prefix + version;
    }

    private <T> Supplier<T> expectHit() {
        return () -> fail("Expected a cache hit");
    }
}
