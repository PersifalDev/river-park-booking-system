package ru.haritonenko.bookingservice.tasks.domain.async.service;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import ru.haritonenko.bookingservice.cache.config.props.BookingCacheProperties;
import ru.haritonenko.bookingservice.cache.mapper.CachePageMapper;
import ru.haritonenko.bookingservice.cache.service.BookingCacheService;
import ru.haritonenko.bookingservice.cache.service.VersionedRedisCache;
import ru.haritonenko.bookingservice.config.page.BookingPageProperties;
import ru.haritonenko.bookingservice.domain.Booking;
import ru.haritonenko.bookingservice.domain.db.entity.BookingEntity;
import ru.haritonenko.bookingservice.domain.db.repository.BookingCleanupRepository.DeletedBooking;
import ru.haritonenko.bookingservice.domain.status.BookingStatus;
import ru.haritonenko.commonlibs.utils.pages.PageResponse;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class BookingCacheServiceTransactionTest {

    private static final String PREFIX = "booking-service:v2:";
    private static final String ACTIVE = PREFIX + "bookingPages:10:ACTIVE:version";
    private static final String INACTIVE = PREFIX + "bookingPages:10:INACTIVE:version";
    private static final String HISTORY = PREFIX + "bookingPages:10:HISTORY:version";
    private static final String EARLY = PREFIX + "bookingPages:10:EARLY_COMPLETED:version";

    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    private final SimpleMeterRegistry metrics = new SimpleMeterRegistry();
    private final BookingCacheProperties properties = new BookingCacheProperties();
    private final BookingPageProperties pages = new BookingPageProperties();
    private final RedisTemplate<String, Booking> bookings = mock();
    private final RedisTemplate<String, PageResponse<Booking>> bookingPages = mock();
    private final BookingCacheService service = new BookingCacheService(bookings, bookingPages,
            new VersionedRedisCache(redis, properties, metrics), properties, pages, new CachePageMapper());

    @AfterEach
    void clearTransaction() {
        TransactionSynchronizationManager.clear();
    }

    @Test
    void retiresOldAndNewListsOnlyAfterCommit() {
        var booking = BookingEntity.builder().id(UUID.randomUUID()).userId(10L)
                .status(BookingStatus.CANCELLED).checkOutDate(LocalDate.now().plusDays(2)).build();
        beginTransaction();

        service.bookingChanged(booking, BookingStatus.HOLD);
        verifyNoInteractions(redis);
        TransactionSynchronizationManager.getSynchronizations().forEach(TransactionSynchronization::afterCommit);

        verify(redis).delete(List.of(version(booking.getId()), ACTIVE, INACTIVE, HISTORY));
    }

    @Test
    void onlyHistoryChangesWhenDraftIsCreated() {
        service.bookingCreated(10L);
        verify(redis).delete(List.of(HISTORY));
    }

    @Test
    void deletesOnlyAffectedVersionsAndDeduplicatesUserLists() {
        var first = new DeletedBooking(UUID.randomUUID(), 10L, BookingStatus.FAILED, LocalDate.now());
        var second = new DeletedBooking(UUID.randomUUID(), 10L, BookingStatus.EXPIRED, LocalDate.now());
        service.bookingsDeleted(List.of(first, second));
        verify(redis).delete(List.of(version(first.id()), INACTIVE, HISTORY, version(second.id())));
    }

    @Test
    void usesCheckoutDateForEarlyCompletedMembership() {
        pages.setEarlyCompletedMonthsBefore(1);
        var recent = new DeletedBooking(UUID.randomUUID(), 10L, BookingStatus.CONFIRMED, LocalDate.now());
        var old = new DeletedBooking(UUID.randomUUID(), 10L, BookingStatus.CONFIRMED, LocalDate.now().minusMonths(2));
        service.bookingsDeleted(List.of(recent));
        service.bookingsDeleted(List.of(old));
        verify(redis).delete(List.of(version(recent.id()), ACTIVE, HISTORY));
        verify(redis).delete(List.of(version(old.id()), ACTIVE, EARLY, HISTORY));
    }

    @Test
    void emptyCleanupDoesNotTouchRedis() {
        service.bookingsDeleted(List.of());
        verifyNoInteractions(redis);
    }

    @Test
    void keepsAllVersionsOnRollback() {
        beginTransaction();
        service.bookingCreated(10L);
        TransactionSynchronizationManager.getSynchronizations().forEach(
                sync -> sync.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK));
        verifyNoInteractions(redis);
    }

    @Test
    void writeTransactionBypassesBothLookupAndPublication() {
        beginTransaction();
        var booking = Booking.builder().id(UUID.randomUUID()).userId(10L).status(BookingStatus.CONFIRMED).build();
        assertSame(booking, service.getOrLoadBooking(10L, booking.id(), () -> booking));
        verifyNoInteractions(redis, bookings, bookingPages);
    }

    @Test
    void doesNotPublishWhenVersionLookupFailsOrFailCommittedOperationOnRedisError() {
        var booking = Booking.builder().id(UUID.randomUUID()).userId(10L).status(BookingStatus.CONFIRMED).build();
        when(redis.opsForValue()).thenThrow(new QueryTimeoutException("Redis timeout"));
        when(redis.delete(anyCollection())).thenThrow(new QueryTimeoutException("Redis timeout"));

        assertSame(booking, service.getOrLoadBooking(10L, booking.id(), () -> booking));
        verifyNoInteractions(bookings);
        service.bookingCreated(10L);
        assertEquals(1, metrics.get("booking.cache.invalidation.errors").counter().count());
    }

    private String version(UUID id) {
        return PREFIX + "bookingByUser:10:" + id + ":version";
    }

    private void beginTransaction() {
        TransactionSynchronizationManager.setActualTransactionActive(true);
        TransactionSynchronizationManager.initSynchronization();
    }
}
