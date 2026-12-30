package ru.haritonenko.bookingservice.domain.service;

import jakarta.persistence.criteria.Predicate;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import ru.haritonenko.bookingservice.api.dto.AvailableRoomSearchRequestDto;
import ru.haritonenko.bookingservice.api.dto.BookingRequestDto;
import ru.haritonenko.bookingservice.api.dto.TariffResponseDto;
import ru.haritonenko.bookingservice.api.dto.filter.BookingPageFilter;
import ru.haritonenko.bookingservice.api.dto.filter.BookingRequestSearchFilter;
import ru.haritonenko.bookingservice.cache.key.BookingPageType;
import ru.haritonenko.bookingservice.config.cancellation.BookingCancellationProperties;
import ru.haritonenko.bookingservice.cache.service.BookingCacheService;
import ru.haritonenko.bookingservice.config.page.BookingPageProperties;
import ru.haritonenko.bookingservice.domain.Booking;
import ru.haritonenko.bookingservice.domain.BookingCreationResult;
import ru.haritonenko.bookingservice.domain.category.RoomCategoryHttpClientProvider;
import ru.haritonenko.bookingservice.domain.db.entity.BookingEntity;
import ru.haritonenko.bookingservice.domain.db.repository.BookingCleanupRepository;
import ru.haritonenko.bookingservice.domain.db.repository.BookingEntityRepository;
import ru.haritonenko.bookingservice.domain.event.BookingEventFactory;
import ru.haritonenko.bookingservice.domain.exception.BookingNotFoundException;
import ru.haritonenko.bookingservice.domain.exception.BookingTransactionExecutionException;
import ru.haritonenko.bookingservice.domain.exception.IllegalBookingStateException;
import ru.haritonenko.bookingservice.domain.mapper.BookingToDomainMapper;
import ru.haritonenko.bookingservice.domain.notification.BookingNotificationContent;
import ru.haritonenko.bookingservice.domain.notification.BookingReviewNotificationFactory;
import ru.haritonenko.bookingservice.domain.service.price.props.PricingProperties;
import ru.haritonenko.bookingservice.domain.status.BookingStatus;
import ru.haritonenko.bookingservice.lock.RedisDistributedLockService;
import ru.haritonenko.bookingservice.observability.BookingMetrics;
import ru.haritonenko.bookingservice.tasks.domain.BookingCreationModeService;
import ru.haritonenko.bookingservice.tasks.domain.async.db.entity.AsyncBookingTaskEntity;
import ru.haritonenko.bookingservice.tasks.domain.async.db.repository.AsyncBookingTaskEntityRepository;
import ru.haritonenko.bookingservice.tasks.domain.async.dispatcher.config.AsyncBookingTaskDispatcherProperties;
import ru.haritonenko.bookingservice.tasks.domain.async.status.AsyncBookingTaskStatus;
import ru.haritonenko.bookingservice.tasks.domain.async.status.ProcessingStep;
import ru.haritonenko.bookingservice.tasks.domain.exception.AsyncBookingTaskNotFoundException;
import ru.haritonenko.bookingservice.tasks.domain.exception.IllegalAsyncTaskStateException;
import ru.haritonenko.commonlibs.dto.kafka.event.type.BookingEventType;
import ru.haritonenko.commonlibs.dto.kafka.event.type.NotificationEventType;
import ru.haritonenko.commonlibs.dto.category.RoomCategoryResponseDto;
import ru.haritonenko.commonlibs.dto.category.RoomCategorySearchRequestDto;
import ru.haritonenko.commonlibs.utils.pages.CommonPageable;
import ru.haritonenko.commonlibs.utils.pages.PageResponse;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BiFunction;

import static ru.haritonenko.bookingservice.domain.status.BookingStatus.ACTIVE_STATUSES;
import static ru.haritonenko.bookingservice.domain.status.BookingStatus.INACTIVE_STATUSES;

@Slf4j
@Service
@RequiredArgsConstructor
public class BookingService {

    private final PricingProperties priceProperties;
    private final BookingPageProperties pageProperties;
    private final AsyncBookingTaskDispatcherProperties taskProperties;
    private final BookingCancellationProperties cancellationProperties;

    private final BookingCleanupRepository cleanupRepository;
    private final BookingEntityRepository bookingRepository;
    private final AsyncBookingTaskEntityRepository taskRepository;

    private final BookingCreationModeService bookingCreationModeService;
    private final BookingInventoryService bookingInventoryService;
    private final BookingEventDeliveryService eventDeliveryService;
    private final BookingValidationService bookingValidationService;
    private final BookingIdempotencyService idempotencyService;
    private final BookingTariffService bookingTariffService;
    private final RedisDistributedLockService lockService;
    private final PromoCodeService promoCodeService;
    private final BookingCacheService cacheService;

    private final BookingReviewNotificationFactory reviewNotificationFactory;
    private final BookingEventFactory eventFactory;

    private final BookingToDomainMapper mapper;
    private final BookingCodeGenerator bookingCodeGenerator;
    private final RoomCategoryHttpClientProvider roomCategoryHttpClientProvider;
    private final TransactionTemplate transactionTemplate;
    private final BookingMetrics bookingMetrics;

    private static final String LOCK_KEY_STARTS_WITH_TITLE = "create-booking:user:";
    private static final String KEY = ":key:";

    public Booking createBooking(BookingRequestDto bookingRequestDto, Long userId, String idempotencyKey) {
        log.info("Creating lock key for user={}", userId);
        String lockKey = LOCK_KEY_STARTS_WITH_TITLE + userId + KEY + idempotencyService.lockKey(idempotencyKey, bookingRequestDto);
        RoomCategoryResponseDto requiredCategory = roomCategoryHttpClientProvider.getRequiredCategory(bookingRequestDto.categoryId());
        bookingValidationService.validateBookingRequest(bookingRequestDto, requiredCategory, userId);
        BookingCreationResult creation = lockService.execute(lockKey,
                () -> createBookingDraft(bookingRequestDto, userId, idempotencyKey));
        UUID bookingId = creation.bookingId();
        Long creationTaskId = creation.taskId();
        if (creationTaskId == null) {
            log.debug("Task for booking {} has not been created before or created with error", bookingId);
            return transactionTemplate.execute(status -> mapper.toDomain(findBookingEntity(bookingId)));
        }
        log.info("Searching for task with booking id={}", bookingId);
        AsyncBookingTaskEntity task = taskRepository.findById(creationTaskId)
                .orElseThrow(() -> {
                    log.warn("Task with id={} not found", creationTaskId);
                    return new AsyncBookingTaskNotFoundException(
                            "Async task with id=%s not found due to unexpected error".formatted(creationTaskId));
                });
        bookingCreationModeService.process(task);
        BookingEntity booking = findBookingEntity(bookingId);
        return mapper.toDomain(booking);
    }

    public List<TariffResponseDto> findApplicableTariffs(BookingRequestDto request) {
        return bookingTariffService.findApplicableTariffs(request);
    }

    @Transactional(readOnly = true)
    public Booking getBookingByUuidAndUserId(Long authUserId, UUID bookingId) {
        log.info("Getting booking by uuid and userId: uuid={}, userId={}", bookingId, authUserId);
        return cacheService.getOrLoadBooking(authUserId, bookingId,
                () -> mapper.toDomain(findBookingEntityByIdAndUserId(bookingId, authUserId)));
    }

    @Transactional(readOnly = true)
    public Page<Booking> getAllActiveBookingsByUserId(Long authUserId, BookingPageFilter pageFilter) {
        log.info("Getting all active bookings by userId={}", authUserId);
        return getBookingsPage(authUserId, pageFilter,
                BookingPageType.ACTIVE, (userId, pageable) ->
                        bookingRepository.findAllByUserIdAndStatusIn(userId, ACTIVE_STATUSES, pageable));
    }

    @Transactional(readOnly = true)
    public Page<Booking> getAllInactiveBookingsByUserId(Long authUserId, BookingPageFilter pageFilter) {
        log.info("Getting all inactive bookings by userId={}", authUserId);
        return getBookingsPage(authUserId, pageFilter,
                BookingPageType.INACTIVE, (userId, pageable) ->
                        bookingRepository.findAllByUserIdAndStatusIn(userId, INACTIVE_STATUSES, pageable));
    }

    @Transactional(readOnly = true)
    public Page<Booking> getAllEarlyCompletedBookingsByUserId(Long authUserId, BookingPageFilter pageFilter) {
        log.info("Getting all early completed bookings by userId={}", authUserId);
        LocalDate threshold = pageProperties.earlyCompletedThreshold();
        Pageable pageable = getPageable(pageFilter);
        return cacheService.getOrLoadPage(authUserId, BookingPageType.EARLY_COMPLETED, pageable, threshold,
                () -> bookingRepository.findAllByUserIdAndStatusAndCheckOutDateBefore(
                        authUserId, BookingStatus.CONFIRMED, threshold, pageable).map(mapper::toDomain));
    }

    @Transactional(readOnly = true)
    public Page<Booking> getAllHistoryBookingsByUserId(Long authUserId, BookingPageFilter pageFilter) {
        log.info("Getting all booking history by userId={}", authUserId);
        return getBookingsPage(authUserId, pageFilter, BookingPageType.HISTORY, bookingRepository::findAllByUserId);
    }

    public Booking cancelBookingByUuidAndUserId(UUID uuid, Long authUserId) {
        log.info("Cancelling booking with uuid={} for user with id={}", uuid, authUserId);

        BookingEntity savedBooking = Optional.ofNullable(transactionTemplate.execute(status -> {
            BookingEntity booking = findBookingEntityByIdAndUserIdForUpdate(uuid, authUserId);

            bookingValidationService.checkBookingAlreadyInactive(INACTIVE_STATUSES, booking, uuid, authUserId);
            bookingValidationService.checkBookingCancelAvailability(booking, uuid, authUserId);

            BookingStatus previousStatus = booking.getStatus();
            switch (previousStatus) {
                case HOLD -> bookingInventoryService.releaseHeldInventory(booking);
                case CONFIRMED -> bookingInventoryService.releaseConfirmedInventory(booking);
            }
            booking.setStatus(BookingStatus.CANCELLED);
            booking.setHoldExpiresAt(null);
            booking.setCancellationReason(cancellationProperties.getUserReason());

            BookingEntity savedCancelledBooking = bookingRepository.save(booking);
            eventDeliveryService.submitForDelivery(eventFactory.bookingEvent(savedCancelledBooking, BookingEventType.BOOKING_CANCELLED));
            cacheService.bookingChanged(savedCancelledBooking, previousStatus);
            return savedCancelledBooking;
        })).orElseThrow(() -> {
            log.warn("Booking cancellation transaction returned null result");
            return new BookingTransactionExecutionException("Error while transaction execution");
        });
        log.info("Booking cancelled successfully: uuid={}, userId={}", uuid, authUserId);
        bookingMetrics.record(BookingStatus.CANCELLED);
        return mapper.toDomain(savedBooking);
    }

    @Transactional
    public Booking confirmBookingByUuidAndUserId(UUID uuid, Long authUserId) {
        log.info("Confirming booking: uuid={}, userId={}", uuid, authUserId);
        BookingEntity booking = findBookingEntityByIdAndUserIdForUpdate(uuid, authUserId);

        bookingValidationService.checkBookingStatusIsNotHold(booking, uuid, authUserId);
        bookingValidationService.checkExpireDate(booking, uuid, authUserId);

        bookingInventoryService.confirmHeldInventory(booking);
        booking.setStatus(BookingStatus.CONFIRMED);
        booking.setHoldExpiresAt(null);
        BookingEntity savedBooking = bookingRepository.save(booking);

        log.info("Sending event to Kafka to confirm booking: eventType={}", BookingEventType.BOOKING_CONFIRMED);
        eventDeliveryService.submitForDelivery(eventFactory.bookingEvent(savedBooking, BookingEventType.BOOKING_CONFIRMED));
        log.info("Booking confirmed successfully: uuid={}, userId={}", uuid, authUserId);
        cacheService.bookingChanged(savedBooking, BookingStatus.HOLD);
        bookingMetrics.record(BookingStatus.CONFIRMED);
        return mapper.toDomain(savedBooking);
    }

    public PageResponse<RoomCategoryResponseDto> searchAvailableRoomCategories(
            AvailableRoomSearchRequestDto request,
            BookingPageFilter pageFilter
    ) {
        log.info("Searching available room categories by dates: checkIn={}, checkOut={}, guests={}, adultCount={}, childrenCount={}",
                request.checkInDate(), request.checkOutDate(), request.guests(), request.adultCount(), request.childrenCount());
        bookingValidationService.validateAvailableRoomSearchRequest(request);

        var filter = RoomCategorySearchRequestDto.builder()
                .guests(request.guests())
                .roomType(request.roomType())
                .priceFrom(request.priceFrom())
                .priceTo(request.priceTo())
                .minArea(request.minArea())
                .build();

        boolean hasAnyFilter = request.guests() != null || request.roomType() != null
                || request.priceFrom() != null || request.priceTo() != null || request.minArea() != null;

        PageResponse<RoomCategoryResponseDto> rawPage = hasAnyFilter
                ? roomCategoryHttpClientProvider.searchRoomCategories(filter,pageProperties.getCatalogSearchNumber(),pageProperties.getCatalogSearchSize())
                : roomCategoryHttpClientProvider.getRoomCategories(pageProperties.getCatalogSearchNumber(), pageProperties.getCatalogSearchSize()
        );

        List<RoomCategoryResponseDto> allRooms = (rawPage == null || rawPage.content() == null) ? List.of() : rawPage.content();
        List<RoomCategoryResponseDto> availableRooms = transactionTemplate.execute(status -> allRooms.stream()
                .map(room -> {
                    int availableUnits = bookingInventoryService.getAvailableUnitsForCategory(
                            room.id(),
                            request.checkInDate(),
                            request.checkOutDate(),
                            room.totalUnits()
                    );
                    if (availableUnits <= 0 || !bookingTariffService.hasAvailableTariff(room, request)) {
                        return null;
                    }
                    return RoomCategoryResponseDto.builder()
                            .id(room.id())
                            .name(room.name())
                            .description(room.description())
                            .maxGuests(room.maxGuests())
                            .basePrice(room.basePrice())
                            .areaSquare(room.areaSquare())
                            .totalUnits(room.totalUnits())
                            .availableUnits(availableUnits)
                            .mainPhotoUrl(room.mainPhotoUrl())
                            .build();
                })
                .filter(Objects::nonNull)
                .toList());

        int safePageSize = pageFilter.getPageSize() == null || pageFilter.getPageSize() <= 0
                ? pageProperties.getDefaultSize()
                : pageFilter.getPageSize();
        int safePageNumber = pageFilter.getPageNumber() == null
                ? pageProperties.getDefaultNumber()
                : Math.max(pageFilter.getPageNumber(), 0);
        int fromIndex = Math.min(safePageNumber * safePageSize, availableRooms.size());
        int toIndex = Math.min(fromIndex + safePageSize, availableRooms.size());
        List<RoomCategoryResponseDto> pageContent = availableRooms.subList(fromIndex, toIndex);
        int totalPages = availableRooms.isEmpty() ? 0 : (int) Math.ceil((double) availableRooms.size() / safePageSize);

        return new PageResponse<>(pageContent, totalPages, availableRooms.size(), safePageSize, safePageNumber);
    }

    @Transactional(readOnly = true)
    public Page<Booking> findAllBookingsByFilterAndByUserId(
            Long authUserId,
            BookingRequestSearchFilter bookingFilter,
            BookingPageFilter pageFilter
    ) {
        ///TODO нужен кеш?
        log.info("Searching bookings by filter: userId={}, filter={}", authUserId, bookingFilter);
        Pageable pageable = getPageable(pageFilter);
        return bookingRepository.findAll((root, query, cb) -> {
            var predicates = new ArrayList<Predicate>();
            predicates.add(cb.equal(root.get("userId"), authUserId));

            if (bookingFilter != null) {
                if (bookingFilter.status() != null) {
                    predicates.add(cb.equal(root.get("status"), bookingFilter.status()));
                } else if (bookingFilter.active() != null) {
                    predicates.add(root.get("status").in(bookingFilter.active() ? ACTIVE_STATUSES : INACTIVE_STATUSES));
                }
                if (bookingFilter.adultCount() != null) {
                    predicates.add(cb.equal(root.get("adultCount"), bookingFilter.adultCount()));
                }
                if (bookingFilter.childrenCount() != null) {
                    predicates.add(cb.equal(root.get("childrenCount"), bookingFilter.childrenCount()));
                }
                if (bookingFilter.checkInDate() != null) {
                    predicates.add(cb.equal(root.get("checkInDate"), bookingFilter.checkInDate()));
                }
                if (bookingFilter.checkOutDate() != null) {
                    predicates.add(cb.equal(root.get("checkOutDate"), bookingFilter.checkOutDate()));
                }
            }

            query.orderBy(cb.desc(root.get("createdAt")));
            return cb.and(predicates.toArray(new Predicate[0]));
        }, pageable).map(mapper::toDomain);
    }

    public BookingEntity findBookingEntity(UUID bookingId) {
        log.info("Searching for booking entity by id={}", bookingId);
        return bookingRepository.findById(bookingId)
                .orElseThrow(() -> {
                    log.warn("Booking entity not found by id={}", bookingId);
                    return new BookingNotFoundException("Booking not found id=%s".formatted(bookingId));
                });
    }

    @Transactional
    public void markBookingFailed(UUID bookingId, String reason) {
        log.warn("Marking booking as failed: bookingId={}, reason={}", bookingId, reason);
        BookingEntity booking = findBookingEntityForUpdate(bookingId);
        if (booking.getStatus() != BookingStatus.CREATED && booking.getStatus() != BookingStatus.HOLD) {
            return;
        }
        if (booking.getStatus() == BookingStatus.HOLD) {
            bookingInventoryService.releaseHeldInventory(booking);
        }
        BookingStatus previousStatus = booking.getStatus();
        booking.setStatus(BookingStatus.FAILED);
        booking.setCancellationReason(reason);
        booking.setHoldExpiresAt(null);
        BookingEntity savedBooking = bookingRepository.save(booking);

        log.info("Sending event to Kafka to mark booking as failed: eventType={}", BookingEventType.BOOKING_FAILED);
        eventDeliveryService.submitForDelivery(eventFactory.bookingEvent(savedBooking, BookingEventType.BOOKING_FAILED));
        log.info("Booking status was updated to {} after starting marking: bookingId={}", booking.getStatus(), bookingId);
        cacheService.bookingChanged(savedBooking, previousStatus);
        bookingMetrics.record(BookingStatus.FAILED);
    }

    @Transactional
    public void expireBooking(UUID bookingId) {
        log.info("Expiring booking: bookingId={}", bookingId);
        BookingEntity booking = findBookingEntityForUpdate(bookingId);

        if (booking.getStatus() != BookingStatus.HOLD) {
            log.warn("Booking status is not HOLD, expiration skipped: bookingId={}, status={}", bookingId, booking.getStatus());
            return;
        }

        bookingInventoryService.releaseHeldInventory(booking);
        booking.setStatus(BookingStatus.EXPIRED);
        booking.setHoldExpiresAt(null);
        booking.setCancellationReason("Hold expired");
        BookingEntity savedBooking = bookingRepository.save(booking);

        log.info("Sending event to Kafka to expire booking: eventType={}", BookingEventType.BOOKING_EXPIRED);
        eventDeliveryService.submitForDelivery(eventFactory.bookingEvent(savedBooking, BookingEventType.BOOKING_EXPIRED));
        log.info("Booking expired successfully: bookingId={}", bookingId);
        cacheService.bookingChanged(savedBooking, BookingStatus.HOLD);
        bookingMetrics.record(BookingStatus.EXPIRED);
    }

    @Transactional(readOnly = true)
    public List<BookingEntity> findExpiredHoldBookings() {
        log.debug("Searching for expired hold bookings");
        return bookingRepository.findExpiredHolds(BookingStatus.HOLD, OffsetDateTime.now());
    }

    @Transactional(readOnly = true)
    public List<BookingEntity> findExpiredCreatedBookings() {
        log.debug("Searching for expired created bookings");
        return bookingRepository.findExpiredCreatedDrafts(BookingStatus.CREATED, OffsetDateTime.now());
    }

    @Transactional
    public void expireCreatedBooking(UUID bookingId) {
        log.info("Expiring created booking: bookingId={}", bookingId);
        BookingEntity booking = findBookingEntityForUpdate(bookingId);

        if (booking.getStatus() != BookingStatus.CREATED) {
            log.warn("Booking status is not CREATED, created expiration skipped: bookingId={}, status={}", bookingId, booking.getStatus());
            return;
        }

        booking.setStatus(BookingStatus.EXPIRED);
        booking.setHoldExpiresAt(null);
        booking.setCancellationReason("Booking processing timed out");
        BookingEntity savedBooking = bookingRepository.save(booking);

        log.info("Sending event to Kafka to expire created booking: eventType={}", BookingEventType.BOOKING_EXPIRED);
        eventDeliveryService.submitForDelivery(eventFactory.bookingEvent(savedBooking, BookingEventType.BOOKING_EXPIRED));
        log.info("Created booking expired successfully: bookingId={}", bookingId);
        cacheService.bookingChanged(savedBooking, BookingStatus.CREATED);
        bookingMetrics.record(BookingStatus.EXPIRED);
    }

    @Transactional(readOnly = true)
    public List<BookingEntity> findHoldBookingsForReminder(OffsetDateTime from, OffsetDateTime to) {
        return bookingRepository.findHoldBookingsForReminder(BookingStatus.HOLD, from, to);
    }

    @Transactional(readOnly = true)
    public List<BookingEntity> findBookingsForCheckInReminder(LocalDate targetDate) {
        return bookingRepository.findBookingsForCheckInReminder(BookingStatus.CONFIRMED, targetDate);
    }

    @Transactional(readOnly = true)
    public List<BookingEntity> findConfirmedBookingsForInventoryRelease(LocalDate today) {
        return bookingRepository.findConfirmedBookingsForInventoryRelease(BookingStatus.CONFIRMED, today);
    }

    @Transactional
    public void releaseInventoryAfterCheckOut(UUID bookingId) {
        log.info("Releasing inventory after check-out: bookingId={}", bookingId);
        BookingEntity booking = findBookingEntityForUpdate(bookingId);
        if (booking.getStatus() != BookingStatus.CONFIRMED || booking.getInventoryReleasedAt() != null) {
            return;
        }
        bookingInventoryService.releaseConfirmedInventory(booking);
        booking.setInventoryReleasedAt(OffsetDateTime.now());
        String promoCode = promoCodeService.generateForBooking(booking);
        BookingEntity savedBooking = bookingRepository.save(booking);
        BookingNotificationContent reviewNotification = reviewNotificationFactory.build(savedBooking, promoCode);
        sendDirectNotification(
                savedBooking,
                NotificationEventType.BOOKING_REVIEW_REQUEST,
                reviewNotification.title(),
                reviewNotification.message()
        );
        cacheService.bookingUpdated(booking);
    }

    @Transactional
    public void markHoldReminderSent(UUID bookingId, OffsetDateTime sentAt) {
        BookingEntity booking = findBookingEntityForUpdate(bookingId);
        booking.setHoldReminderSentAt(sentAt);
        bookingRepository.save(booking);
        cacheService.bookingUpdated(booking);
    }

    @Transactional
    public void markCheckInReminderSent(UUID bookingId, OffsetDateTime sentAt) {
        BookingEntity booking = findBookingEntityForUpdate(bookingId);
        booking.setCheckInReminderSentAt(sentAt);
        bookingRepository.save(booking);
        cacheService.bookingUpdated(booking);
    }

    @Transactional
    public void sendDirectNotification(BookingEntity booking, NotificationEventType type, String title, String message) {
        eventDeliveryService.submitForDelivery(eventFactory.notificationEvent(booking, type, title, message));
    }

    @Transactional
    public void deleteInactiveBookingsCreatedBefore(OffsetDateTime threshold) {
        log.info("Deleting inactive bookings created before {}", threshold);
        var deleted = cleanupRepository.deleteInactiveBefore(threshold);
        cacheService.bookingsDeleted(deleted);
        log.info("Inactive bookings cleanup finished, deletedCount={}", deleted.size());
    }

    @Transactional
    public int deleteInactiveBookingsByUserId(Long userId) {
        var deleted = cleanupRepository.deleteInactiveForUser(userId);
        cacheService.bookingsDeleted(deleted);
        log.info("Inactive user bookings cleanup finished: userId={}, deletedCount={}", userId, deleted.size());
        return deleted.size();
    }

    @Transactional
    public int deleteCompletedBookingsByUserId(Long userId) {
        var deleted = cleanupRepository.deleteCompletedForUser(userId, LocalDate.now());
        cacheService.bookingsDeleted(deleted);
        log.info("Completed user bookings cleanup finished: userId={}, deletedCount={}", userId, deleted.size());
        return deleted.size();
    }

    @Transactional
    public void deleteCompletedBookingsCheckedOutBefore(LocalDate thresholdDate) {
        var deleted = cleanupRepository.deleteCompletedBefore(thresholdDate);
        cacheService.bookingsDeleted(deleted);
        log.info("Completed bookings cleanup finished, deletedCount={}", deleted.size());
    }

    @Transactional(readOnly = true)
    public OffsetDateTime getCleanupThreshold() {
        log.info("Getting cleanup threshold");
        return OffsetDateTime.now().minus(taskProperties.getCleanupRetentionPeriod());
    }

    @Transactional(readOnly = true)
    public LocalDate getCompletedCleanupThresholdDate() {
        log.info("Getting completed cleanup threshold date");
        return LocalDate.now().minusDays(taskProperties.getCleanupRetentionPeriod().toDays());
    }

    private Page<Booking> getBookingsPage(
            Long userId,
            BookingPageFilter pageFilter,
            BookingPageType type,
            BiFunction<Long, Pageable, Page<BookingEntity>> loader
    ) {
        Pageable pageable = getPageable(pageFilter);
        return cacheService.getOrLoadPage(userId, type, pageable, null,
                () -> loader.apply(userId, pageable).map(mapper::toDomain));
    }

    private BookingCreationResult createBookingDraft(BookingRequestDto bookingRequestDto, Long userId, String idempotencyKey) {
        String requestHash = idempotencyService.hash(bookingRequestDto);
        var existingBooking = idempotencyService.findExisting(userId, idempotencyKey, requestHash);
        if (existingBooking.isPresent()) {
            log.info("Booking for user with id={} was created before", userId);
            return new BookingCreationResult(existingBooking.get().getBookingId(), null);
        }
        log.info("Creating new booking for user with id={}", userId);
        return Optional.ofNullable(transactionTemplate.execute(status -> {

            Long categoryId = bookingRequestDto.categoryId();
            LocalDate checkInDate = bookingRequestDto.checkInDate();
            LocalDate checkOutDate = bookingRequestDto.checkOutDate();

            log.info("Creating booking draft: userId={}, categoryId={}, checkInDate={}, checkOutDate={}",
                    userId,
                    categoryId,
                    checkInDate,
                    checkOutDate
            );
            Integer guestsCount = bookingRequestDto.guests();
            Integer adultCount = bookingRequestDto.adultCount();
            Integer childrenCount = bookingRequestDto.childrenCount();

            OffsetDateTime now = OffsetDateTime.now();
            var tariff = bookingTariffService.requireApplicableTariff(BookingEntity.builder()
                    .roomCategoryId(categoryId)
                    .guests(guestsCount)
                    .adultCount(adultCount)
                    .childrenCount(childrenCount)
                    .checkInDate(checkInDate)
                    .checkOutDate(checkOutDate)
                    .tariffCode(bookingRequestDto.tariffCode())
                    .build());

            boolean hasPromo = bookingRequestDto.promoCode() != null &&
                    !bookingRequestDto.promoCode().isBlank();

            BookingEntity savedBooking = bookingRepository.save(BookingEntity.builder()
                    .userId(userId)
                    .roomCategoryId(categoryId)
                    .bookingCode(bookingCodeGenerator.generate())
                    .guests(guestsCount)
                    .adultCount(adultCount)
                    .childrenCount(childrenCount)
                    .checkInDate(checkInDate)
                    .checkOutDate(checkOutDate)
                    .priceAmount(priceProperties.defaultPrice())
                    .tariffCode(tariff.getCode())
                    .tariffTitle(tariff.getTitle())
                    .tariffCancellationPolicy(tariff.getCancellationPolicy().name())
                    .tariffFreeCancellationDaysBefore(tariff.getFreeCancellationDaysBefore())
                    .tariffIncludedServices(tariff.getIncludedServices())
                    .holdExpiresAt(now.plus(taskProperties.getHoldTtl()))
                    .hasPromo(hasPromo)
                    .appliedPromoCode(normalizePromoCode(bookingRequestDto.promoCode()))
                    .status(BookingStatus.CREATED)
                    .build());

            UUID savedBookingId = savedBooking.getId();

            if (savedBookingId == null) {
                log.warn("Booking wasn't saved");
                throw new IllegalBookingStateException("Booking id is null");
            }

            idempotencyService.remember(userId, idempotencyKey, requestHash, savedBookingId);

            AsyncBookingTaskEntity task = taskRepository.save(AsyncBookingTaskEntity.builder()
                    .bookingId(savedBookingId)
                    .status(AsyncBookingTaskStatus.NEW)
                    .processingStep(ProcessingStep.VALIDATE_REQUEST)
                    .attempts(taskProperties.getInitialAttempts())
                    .nextAttemptAt(now)
                    .build());

            Long taskId = task.getId();

            if (taskId == null) {
                log.error("Booking creation transaction returned null result");
                throw new IllegalAsyncTaskStateException("Task id is null");
            }

            cacheService.bookingCreated(userId);
            bookingMetrics.record(BookingStatus.CREATED);

            log.info("Booking draft and async task created: bookingId={}, taskId={}", savedBookingId, taskId);

            return new BookingCreationResult(savedBookingId, taskId);

        })).orElseThrow(() -> {
            log.warn("Transaction finished with failure");
            return new IllegalBookingStateException("Booking creation transaction returned null result");
        });
    }


    private Pageable getPageable(BookingPageFilter pageFilter) {
        log.info("Getting page of bookings with filter: {}", pageFilter);
        Pageable pageable = CommonPageable.getPageable(
                pageFilter,
                pageProperties.getDefaultNumber(),
                pageProperties.getDefaultSize()
        );

        return PageRequest.of(
                pageable.getPageNumber(),
                pageable.getPageSize(),
                Sort.by(Sort.Direction.DESC, "createdAt", "id")
        );
    }

    private BookingEntity findBookingEntityByIdAndUserId(UUID uuid, Long authUserId) {
        log.info("Searching for booking: bookingId={}, userId={}", uuid, authUserId);
        return bookingRepository.findByIdAndUserId(uuid, authUserId)
                .orElseThrow(() -> {
                    log.warn("Booking not found: uuid={}, userId={}", uuid, authUserId);
                    return new BookingNotFoundException("Booking not found uuid=%s userId=%s".formatted(uuid, authUserId));
                });
    }

    private BookingEntity findBookingEntityByIdAndUserIdForUpdate(UUID uuid, Long authUserId) {
        log.info("Searching for booking by uuid={} and userId={}", uuid, authUserId);
        return bookingRepository.findByIdAndUserIdForUpdate(uuid, authUserId)
                .orElseThrow(() -> {
                    log.warn("Booking not found: bookingId={}, userId={}", uuid, authUserId);
                    return new BookingNotFoundException("Booking with id=%s not found, userId=%s ".formatted(uuid,authUserId));
                });
    }

    private BookingEntity findBookingEntityForUpdate(UUID bookingId) {
        log.info("Searching for booking by uuid={}", bookingId);
        return bookingRepository.findByIdForUpdate(bookingId)
                .orElseThrow(() -> {
                    log.warn("Booking not found: bookingId={}", bookingId);
                    return new BookingNotFoundException("Booking with id=%s not found ".formatted(bookingId));
                });

    }

    private String normalizePromoCode(String promoCode) {
        log.info("Normalizing promo code: {}", promoCode);
        return promoCode == null || promoCode.isBlank() ? null : promoCode.trim().toUpperCase();
    }
}

