package ru.haritonenko.bookingservice.domain.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.support.TransactionTemplate;
import ru.haritonenko.bookingservice.api.dto.BookingRequestDto;
import ru.haritonenko.bookingservice.api.dto.filter.BookingPageFilter;
import ru.haritonenko.bookingservice.cache.service.BookingCacheService;
import ru.haritonenko.bookingservice.domain.Booking;
import ru.haritonenko.bookingservice.domain.db.entity.BookingEntity;
import ru.haritonenko.bookingservice.domain.db.repository.BookingEntityRepository;
import ru.haritonenko.bookingservice.domain.db.repository.BookingIdempotencyKeyRepository;
import ru.haritonenko.bookingservice.domain.exception.BookingNotFoundException;
import ru.haritonenko.bookingservice.domain.exception.IllegalBookingStateException;
import ru.haritonenko.bookingservice.domain.mapper.BookingToDomainMapper;
import ru.haritonenko.bookingservice.domain.status.BookingStatus;
import ru.haritonenko.bookingservice.external.client.catalog.CatalogServiceHttpClient;
import ru.haritonenko.bookingservice.external.client.users.UserServiceHttpClient;
import ru.haritonenko.bookingservice.kafka.outbox.service.BookingOutboxService;
import ru.haritonenko.bookingservice.kafka.producer.booking.sender.KafkaBookingEventSender;
import ru.haritonenko.bookingservice.kafka.producer.notification.sender.KafkaNotificationEventSender;
import ru.haritonenko.bookingservice.tasks.domain.async.db.repository.AsyncBookingTaskEntityRepository;
import ru.haritonenko.bookingservice.tasks.domain.async.dispatcher.AsyncBookingTaskDispatcher;
import ru.haritonenko.bookingservice.tasks.domain.async.service.BookingTaskStateService;
import ru.haritonenko.bookingservice.tasks.domain.async.status.AsyncBookingTaskStatus;
import ru.haritonenko.bookingservice.tasks.domain.async.status.ProcessingStep;
import ru.haritonenko.commonlibs.dto.category.RoomCategoryResponseDto;
import ru.haritonenko.commonlibs.dto.category.type.RoomType;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import java.util.stream.IntStream;
import java.util.HashSet;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class BookingServiceIntegrationTest extends AbstractIntegrationTest {

    @Autowired private BookingCacheService cache;
    @Autowired private BookingToDomainMapper domainMapper;
    @Autowired private StringRedisTemplate redis;

    @Autowired
    private BookingService bookingService;

    @Autowired
    private BookingCodeGenerator bookingCodeGenerator;

    @Autowired
    private BookingTaskStateService taskStateService;

    @Autowired
    private TransactionTemplate transactionTemplate;

    @Autowired
    private BookingEntityRepository bookingRepository;

    @Autowired
    private AsyncBookingTaskEntityRepository taskRepository;

    @Autowired
    private BookingIdempotencyKeyRepository idempotencyKeyRepository;

    @MockitoBean
    private CatalogServiceHttpClient catalogServiceHttpClient;

    @MockitoBean
    private UserServiceHttpClient userServiceHttpClient;

    @MockitoBean
    private AsyncBookingTaskDispatcher taskDispatcher;

    @MockitoBean
    private BookingInventoryService bookingInventoryService;

    @MockitoBean
    private KafkaBookingEventSender bookingEventSender;

    @MockitoBean
    private KafkaNotificationEventSender notificationEventSender;

    @MockitoBean
    private BookingOutboxService bookingOutboxService;

    @BeforeEach
    void setUp() {
        idempotencyKeyRepository.deleteAll();
        taskRepository.deleteAll();
        bookingRepository.deleteAll();
        when(catalogServiceHttpClient.getRoomCategoryById(1L)).thenReturn(room());
        doNothing().when(taskDispatcher).dispatchTask(any());
        doNothing().when(bookingInventoryService).releaseHeldInventory(any());
        doNothing().when(bookingInventoryService).releaseConfirmedInventory(any());
        doNothing().when(bookingInventoryService).confirmHeldInventory(any());
        when(bookingEventSender.sendEvent(any())).thenReturn(CompletableFuture.completedFuture(null));
        doNothing().when(bookingOutboxService).saveEvent(any());
    }

    @Test
    void shouldCreateBookingDraftAndAsyncTask() {
        Booking created = bookingService.createBooking(request(), 10L, "idem-key");

        assertNotNull(created.id());
        assertEquals(BookingStatus.CREATED, created.status());
        assertEquals(1, bookingRepository.count());
        assertEquals(1, taskRepository.count());
        assertEquals(1, idempotencyKeyRepository.count());
        var task = taskRepository.findAll().getFirst();
        assertEquals(created.id(), task.getBookingId());
        assertEquals(AsyncBookingTaskStatus.NEW, task.getStatus());
        assertEquals(ProcessingStep.VALIDATE_REQUEST, task.getProcessingStep());
        var summary = taskRepository.summarizeByStatus().getFirst();
        assertEquals(AsyncBookingTaskStatus.NEW, summary.getStatus());
        assertEquals(1L, summary.getTotal());
        verify(taskDispatcher).dispatchTask(any());
    }

    @Test
    void shouldNotReuseBookingCodeAfterTransactionRollback() {
        String rolledBack = transactionTemplate.execute(status -> {
            String code = bookingCodeGenerator.generate();
            status.setRollbackOnly();
            return code;
        });
        assertNotEquals(rolledBack, bookingCodeGenerator.generate());
    }

    @Test
    void shouldAllocateUniqueCodesAcrossConcurrentDatabaseConnections() throws Exception {
        try (var executor = Executors.newFixedThreadPool(8)) {
            var calls = IntStream.range(0, 1000)
                    .<java.util.concurrent.Callable<String>>mapToObj(i -> bookingCodeGenerator::generate).toList();
            var results = executor.invokeAll(calls);
            var codes = new HashSet<String>();
            for (var result : results) {
                String code = result.get();
                assertTrue(code.matches("BK-\\d{14}-N[0-9A-Z]{6,13}"));
                assertTrue(codes.add(code));
            }
            assertEquals(1000, codes.size());
        }
    }

    @Test
    void lateReaderCannotRepopulateTheCurrentGenerationAfterConfirmation() throws Exception {
        UUID id = bookingRepository.saveAndFlush(bookingEntity(BookingStatus.HOLD)).getId();
        String scope = "booking-service:v2:bookingByUser:10:" + id;
        var selected = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var pool = Executors.newSingleThreadExecutor()) {
            var oldRead = pool.submit(() -> cache.getOrLoadBooking(10L, id, () -> {
                var snapshot = domainMapper.toDomain(bookingRepository.findById(id).orElseThrow());
                selected.countDown();
                try {
                    assertTrue(release.await(15, TimeUnit.SECONDS));
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(ex);
                }
                return snapshot;
            }));
            String oldVersion;
            try {
                assertTrue(selected.await(10, TimeUnit.SECONDS));
                oldVersion = redis.opsForValue().get(scope + ":version");
                assertNotNull(oldVersion);
                bookingService.confirmBookingByUuidAndUserId(id, 10L);
                assertEquals(BookingStatus.CONFIRMED, bookingService.getBookingByUuidAndUserId(10L, id).status());
            } finally {
                release.countDown();
            }
            assertEquals(BookingStatus.HOLD, oldRead.get(10, TimeUnit.SECONDS).status());
            assertTrue(redis.getExpire(scope + ":" + oldVersion, TimeUnit.MILLISECONDS) > 0);
            assertNotEquals(oldVersion, redis.opsForValue().get(scope + ":version"));
            Booking current = cache.getOrLoadBooking(10L, id, () -> {
                throw new AssertionError("Expected the newer cached booking");
            });
            assertEquals(BookingStatus.CONFIRMED, current.status());
        }
    }

    @Test
    void inactiveCleanupRetainsUnrelatedDataAndRespectsRollback() {
        var inactive = bookingRepository.saveAndFlush(bookingEntity(BookingStatus.CANCELLED));
        var active = bookingRepository.saveAndFlush(bookingEntity(BookingStatus.CONFIRMED));
        var other = bookingRepository.saveAndFlush(bookingEntity(BookingStatus.FAILED).toBuilder().userId(20L).build());
        var filter = new BookingPageFilter();
        bookingService.getBookingByUuidAndUserId(10L, inactive.getId());
        bookingService.getAllActiveBookingsByUserId(10L, filter);
        bookingService.getAllInactiveBookingsByUserId(10L, filter);
        bookingService.getAllHistoryBookingsByUserId(10L, filter);
        bookingService.getAllHistoryBookingsByUserId(20L, filter);
        String prefix = "booking-service:v2:bookingPages:";
        String activeVersion = redis.opsForValue().get(prefix + "10:ACTIVE:version");
        String otherVersion = redis.opsForValue().get(prefix + "20:HISTORY:version");
        String inactiveVersion = redis.opsForValue().get(prefix + "10:INACTIVE:version");
        assertNotNull(activeVersion);
        assertNotNull(otherVersion);
        assertNotNull(inactiveVersion);

        transactionTemplate.executeWithoutResult(status -> {
            assertEquals(1, bookingService.deleteInactiveBookingsByUserId(10L));
            status.setRollbackOnly();
        });
        assertEquals(inactiveVersion, redis.opsForValue().get(prefix + "10:INACTIVE:version"));
        assertEquals(1, bookingService.deleteInactiveBookingsByUserId(10L));
        assertThrows(BookingNotFoundException.class, () -> bookingService.getBookingByUuidAndUserId(10L, inactive.getId()));
        assertTrue(bookingService.getAllInactiveBookingsByUserId(10L, filter).isEmpty());
        assertEquals(active.getId(), bookingService.getAllHistoryBookingsByUserId(10L, filter).getContent().getFirst().id());
        assertEquals(1, bookingService.getAllHistoryBookingsByUserId(10L, filter).getTotalElements());
        assertTrue(bookingRepository.existsById(other.getId()));
        assertEquals(activeVersion, redis.opsForValue().get(prefix + "10:ACTIVE:version"));
        assertEquals(otherVersion, redis.opsForValue().get(prefix + "20:HISTORY:version"));
    }

    @Test
    void shouldAlwaysReadCurrentBookingStatus() {
        BookingEntity booking = bookingRepository.saveAndFlush(bookingEntity(BookingStatus.CREATED));

        assertEquals(
                BookingStatus.CREATED,
                bookingService.getBookingByUuidAndUserId(10L, booking.getId()).status()
        );

        booking.setStatus(BookingStatus.HOLD);
        bookingRepository.saveAndFlush(booking);

        assertEquals(
                BookingStatus.HOLD,
                bookingService.getBookingByUuidAndUserId(10L, booking.getId()).status()
        );
    }

    @Test
    void shouldReturnExistingBookingForRepeatedIdempotencyKey() {
        BookingRequestDto request = request();

        Booking first = bookingService.createBooking(request, 10L, "idem-key");
        Booking second = bookingService.createBooking(request, 10L, "idem-key");

        assertEquals(first.id(), second.id());
        assertEquals(1, bookingRepository.count());
        assertEquals(1, taskRepository.count());
    }

    @Test
    void shouldCancelHoldBookingAndReleaseInventory() {
        BookingEntity booking = bookingRepository.saveAndFlush(bookingEntity(BookingStatus.HOLD));

        Booking cancelled = bookingService.cancelBookingByUuidAndUserId(booking.getId(), 10L);

        assertEquals(BookingStatus.CANCELLED, cancelled.status());
        assertNull(cancelled.holdExpiresAt());
        assertEquals("Отменено", cancelled.cancellationReason());
        verify(bookingInventoryService).releaseHeldInventory(any());
        verify(bookingOutboxService).saveEvent(any());
    }

    @Test
    void shouldConfirmHoldBookingAndMoveInventory() {
        BookingEntity booking = bookingRepository.saveAndFlush(bookingEntity(BookingStatus.HOLD));

        Booking confirmed = bookingService.confirmBookingByUuidAndUserId(booking.getId(), 10L);

        assertEquals(BookingStatus.CONFIRMED, confirmed.status());
        assertNull(confirmed.holdExpiresAt());
        verify(bookingInventoryService).confirmHeldInventory(any());
        verify(bookingOutboxService).saveEvent(any());
    }

    @Test
    void shouldRejectConfirmWhenBookingIsNotHold() {
        BookingEntity booking = bookingRepository.saveAndFlush(bookingEntity(BookingStatus.CREATED));

        assertThrows(
                IllegalBookingStateException.class,
                () -> bookingService.confirmBookingByUuidAndUserId(booking.getId(), 10L)
        );
    }

    @Test
    void shouldRejectConfirmWhenHoldExpired() {
        BookingEntity booking = bookingEntity(BookingStatus.HOLD);
        booking.setHoldExpiresAt(OffsetDateTime.now().minusMinutes(1));
        BookingEntity saved = bookingRepository.saveAndFlush(booking);

        assertThrows(
                IllegalBookingStateException.class,
                () -> bookingService.confirmBookingByUuidAndUserId(saved.getId(), 10L)
        );
    }

    @Test
    void shouldRejectCancelWhenBookingAlreadyInactive() {
        BookingEntity booking = bookingRepository.saveAndFlush(bookingEntity(BookingStatus.CANCELLED));

        assertThrows(
                IllegalBookingStateException.class,
                () -> bookingService.cancelBookingByUuidAndUserId(booking.getId(), 10L)
        );
    }

    @Test
    void shouldRejectCancelWhenBookingBelongsToAnotherUser() {
        BookingEntity booking = bookingRepository.saveAndFlush(bookingEntity(BookingStatus.HOLD));

        assertThrows(
                BookingNotFoundException.class,
                () -> bookingService.cancelBookingByUuidAndUserId(booking.getId(), 11L)
        );
    }

    @Test
    void shouldSerializeHoldAndCancellation() throws Exception {
        BookingEntity saved = bookingRepository.saveAndFlush(bookingEntity(BookingStatus.CREATED));
        CountDownLatch heldInTransaction = new CountDownLatch(1);
        CountDownLatch commitHold = new CountDownLatch(1);
        var executor = Executors.newFixedThreadPool(2);
        try {
            var hold = executor.submit(() -> transactionTemplate.executeWithoutResult(tx -> {
                taskStateService.setBookingHold(saved.getId(), BigDecimal.TEN, OffsetDateTime.now().plusMinutes(15));
                heldInTransaction.countDown();
                try {
                    if (!commitHold.await(10, TimeUnit.SECONDS)) { throw new IllegalStateException("Hold barrier timed out"); }
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(exception);
                }
            }));
            assertTrue(heldInTransaction.await(10, TimeUnit.SECONDS));
            var cancel = executor.submit(() -> bookingService.cancelBookingByUuidAndUserId(saved.getId(), 10L));
            commitHold.countDown();
            hold.get(10, TimeUnit.SECONDS);
            cancel.get(10, TimeUnit.SECONDS);
            assertEquals(BookingStatus.CANCELLED, bookingRepository.findById(saved.getId()).orElseThrow().getStatus());
            verify(bookingInventoryService).releaseHeldInventory(any());
        } finally {
            commitHold.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void lateFailureShouldPreserveCancelledBooking() {
        BookingEntity saved = bookingRepository.saveAndFlush(bookingEntity(BookingStatus.CREATED));
        bookingService.cancelBookingByUuidAndUserId(saved.getId(), 10L);
        taskStateService.markBookingFailed(saved.getId(), "late validation error");
        assertThrows(IllegalBookingStateException.class,
                () -> taskStateService.setBookingHold(saved.getId(), BigDecimal.TEN, OffsetDateTime.now().plusMinutes(15)));
        assertEquals(BookingStatus.CANCELLED, bookingRepository.findById(saved.getId()).orElseThrow().getStatus());
    }

    private BookingRequestDto request() {
        LocalDate checkInDate = LocalDate.now().plusDays(1);
        return BookingRequestDto.builder()
                .categoryId(1L)
                .checkInDate(checkInDate)
                .checkOutDate(checkInDate.plusDays(1))
                .guests(2)
                .adultCount(2)
                .childrenCount(0)
                .build();
    }

    private BookingEntity bookingEntity(BookingStatus status) {
        LocalDate checkInDate = LocalDate.now().plusDays(1);
        return BookingEntity.builder()
                .userId(10L)
                .roomCategoryId(1L)
                .bookingCode("BK-" + UUID.randomUUID())
                .guests(2)
                .adultCount(2)
                .childrenCount(0)
                .checkInDate(checkInDate)
                .checkOutDate(checkInDate.plusDays(1))
                .priceAmount(BigDecimal.valueOf(5000))
                .tariffCode("ROOM_ONLY")
                .tariffTitle("Room only")
                .tariffCancellationPolicy("FLEXIBLE")
                .tariffFreeCancellationDaysBefore(1)
                .tariffIncludedServices("Accommodation")
                .holdExpiresAt(requiresHoldExpiration(status) ? OffsetDateTime.now().plusMinutes(15) : null)
                .hasPromo(false)
                .status(status)
                .build();
    }

    private boolean requiresHoldExpiration(BookingStatus status) {
        return status == BookingStatus.CREATED || status == BookingStatus.HOLD;
    }

    private RoomCategoryResponseDto room() {
        return new RoomCategoryResponseDto(
                1L,
                RoomType.STANDARD,
                "Standard room",
                2,
                BigDecimal.valueOf(5000),
                20.0,
                30,
                null,
                null
        );
    }
}
