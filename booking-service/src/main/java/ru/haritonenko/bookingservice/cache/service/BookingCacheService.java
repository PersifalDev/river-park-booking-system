package ru.haritonenko.bookingservice.cache.service;

import jakarta.annotation.Nullable;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Service;
import ru.haritonenko.bookingservice.cache.config.props.BookingCacheProperties;
import ru.haritonenko.bookingservice.cache.key.BookingPageType;
import ru.haritonenko.bookingservice.cache.mapper.CachePageMapper;
import ru.haritonenko.bookingservice.config.page.BookingPageProperties;
import ru.haritonenko.bookingservice.domain.Booking;
import ru.haritonenko.bookingservice.domain.db.entity.BookingEntity;
import ru.haritonenko.bookingservice.domain.db.repository.BookingCleanupRepository.DeletedBooking;
import ru.haritonenko.bookingservice.domain.status.BookingStatus;
import ru.haritonenko.commonlibs.utils.pages.PageResponse;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

@Service
@RequiredArgsConstructor
public class BookingCacheService {

    private final RedisTemplate<String, Booking> bookingRedisTemplate;
    private final RedisTemplate<String, PageResponse<Booking>> bookingPageRedisTemplate;
    private final VersionedRedisCache cache;
    private final BookingCacheProperties properties;
    private final BookingPageProperties pageProperties;
    private final CachePageMapper mapper;

    public Booking getOrLoadBooking(Long userId, UUID bookingId, Supplier<Booking> loader) {
        return cache.getOrLoad(bookingScope(userId, bookingId), "", "booking", bookingRedisTemplate, loader,
                booking -> bookingId.equals(booking.id()) ? lifetime(userId, booking) : Duration.ZERO);
    }

    public Page<Booking> getOrLoadPage(Long userId, BookingPageType type, Pageable pageable,
                                       @Nullable LocalDate earlyThreshold, Supplier<Page<Booking>> loader) {
        String variant = ":" + pageable.getPageNumber() + ":" + pageable.getPageSize();
        if (type == BookingPageType.EARLY_COMPLETED) {
            variant += ":" + earlyThreshold;
        }
        var result = cache.getOrLoad(pageScope(userId, type), variant, type.name(), bookingPageRedisTemplate,
                () -> mapper.toCachePageResponse(loader.get()),
                page -> pageLifetime(userId, type, pageable, earlyThreshold, page));
        return mapper.toPage(result, pageable);
    }

    private Duration pageLifetime(Long userId, BookingPageType type, Pageable pageable, LocalDate earlyThreshold,
                                  PageResponse<Booking> page) {
        if (page.content() == null || page.number() != pageable.getPageNumber()
                || page.size() != pageable.getPageSize() || page.content().size() > page.size()
                || page.totalElements() < page.content().size()) {
            return Duration.ZERO;
        }
        Duration ttl = properties.getTtl();
        for (Booking booking : page.content()) {
            if (booking == null || !type.includes(booking.status(), booking.checkOutDate(), earlyThreshold)) {
                return Duration.ZERO;
            }
            ttl = shorter(ttl, lifetime(userId, booking));
        }
        return ttl;
    }

    private Duration lifetime(Long userId, Booking booking) {
        if (booking.id() == null || !userId.equals(booking.userId())
                || booking.status() == null || booking.status() == BookingStatus.CREATED) {
            return Duration.ZERO;
        }
        if (booking.status() != BookingStatus.HOLD) {
            return properties.getTtl();
        }
        if (booking.holdExpiresAt() == null) {
            return Duration.ZERO;
        }
        Duration remaining = Duration.between(Instant.now(), booking.holdExpiresAt().toInstant());
        return shorter(remaining, shorter(properties.getTtl(), properties.getHoldTtl()));
    }

    private Duration shorter(Duration first, Duration second) {
        return first.compareTo(second) < 0 ? first : second;
    }

    public void bookingCreated(Long userId) {
        cache.invalidateAfterCommit(Set.of(pageScope(userId, BookingPageType.HISTORY)));
    }

    public void bookingUpdated(BookingEntity booking) {
        bookingChanged(booking, booking.getStatus());
    }

    public void bookingChanged(BookingEntity booking, BookingStatus previousStatus) {
        Set<String> scopes = new LinkedHashSet<>();
        addScopes(scopes, booking.getUserId(), booking.getId(), booking.getCheckOutDate(),
                previousStatus, booking.getStatus(), pageProperties.earlyCompletedThreshold());
        cache.invalidateAfterCommit(scopes);
    }

    public void bookingsDeleted(Collection<DeletedBooking> deleted) {
        if (deleted.isEmpty()) {
            return;
        }
        LocalDate threshold = pageProperties.earlyCompletedThreshold();
        Set<String> scopes = new LinkedHashSet<>();
        for (DeletedBooking row : deleted) {
            addScopes(scopes, row.userId(), row.id(), row.checkOutDate(), row.status(), null, threshold);
        }
        cache.invalidateAfterCommit(scopes);
    }

    private void addScopes(Set<String> scopes, Long userId, UUID bookingId, LocalDate checkOutDate,
                           BookingStatus before, @Nullable BookingStatus after, LocalDate threshold) {
        scopes.add(bookingScope(userId, bookingId));
        for (BookingPageType type : BookingPageType.values()) {
            if (type.includes(before, checkOutDate, threshold) || type.includes(after, checkOutDate, threshold)) {
                scopes.add(pageScope(userId, type));
            }
        }
    }

    private String bookingScope(Long userId, UUID bookingId) {
        return "bookingByUser:" + userId + ":" + bookingId;
    }

    private String pageScope(Long userId, BookingPageType type) {
        return "bookingPages:" + userId + ":" + type;
    }
}
