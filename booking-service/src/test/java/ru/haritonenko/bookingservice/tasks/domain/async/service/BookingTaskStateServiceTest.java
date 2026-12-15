package ru.haritonenko.bookingservice.tasks.domain.async.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import ru.haritonenko.bookingservice.cache.service.BookingCacheService;
import ru.haritonenko.bookingservice.domain.db.entity.BookingEntity;
import ru.haritonenko.bookingservice.domain.db.repository.BookingEntityRepository;
import ru.haritonenko.bookingservice.domain.exception.BookingNotFoundException;
import ru.haritonenko.bookingservice.domain.event.BookingEventFactory;
import ru.haritonenko.bookingservice.domain.service.BookingEventDeliveryService;
import ru.haritonenko.bookingservice.domain.status.BookingStatus;
import ru.haritonenko.bookingservice.observability.BookingMetrics;
import ru.haritonenko.commonlibs.dto.kafka.event.BookingEvent;
import ru.haritonenko.commonlibs.dto.kafka.event.type.BookingEventType;
import ru.haritonenko.commonlibs.dto.kafka.payload.BookingPayload;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verifyNoInteractions;

class BookingTaskStateServiceTest {

    private final BookingEntityRepository bookingRepository = mock(BookingEntityRepository.class);
    private final BookingEventDeliveryService eventDeliveryService = mock(BookingEventDeliveryService.class);
    private final BookingEventFactory eventFactory = mock(BookingEventFactory.class);
    private final BookingCacheService cacheService = mock(BookingCacheService.class);
    private final BookingMetrics metrics = mock(BookingMetrics.class);

    private final BookingTaskStateService service =
            new BookingTaskStateService(bookingRepository, eventDeliveryService, eventFactory, cacheService, metrics);

    @BeforeEach
    void setUp() {
        when(bookingRepository.findByIdForUpdate(any(UUID.class)))
                .thenAnswer(invocation -> bookingRepository.findById(invocation.getArgument(0)));
        when(eventFactory.bookingEvent(any(BookingEntity.class), any(BookingEventType.class)))
                .thenAnswer(invocation -> {
                    BookingEntity booking = invocation.getArgument(0);
                    BookingEventType eventType = invocation.getArgument(1);
                    return BookingEvent.<BookingPayload>builder()
                            .eventId(UUID.randomUUID())
                            .eventType(eventType)
                            .source("booking-service-test")
                            .correlationId(booking.getId().toString())
                            .createdAt(OffsetDateTime.now())
                            .payload(BookingPayload.builder()
                                    .bookingId(booking.getId())
                                    .build())
                            .build();
                });
    }

    @Test
    void repeatedHoldShouldNotRepublishOrCountTransitionTwice() {
        BookingEntity booking = booking(BookingStatus.CREATED);
        when(bookingRepository.findById(booking.getId())).thenReturn(Optional.of(booking));
        when(bookingRepository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));
        var expiresAt = OffsetDateTime.now().plusMinutes(15);
        service.setBookingHold(booking.getId(), BigDecimal.TEN, expiresAt);
        service.setBookingHold(booking.getId(), BigDecimal.TEN, expiresAt);
        verify(eventDeliveryService, times(1)).submitForDelivery(any(BookingEvent.class));
        verify(metrics, times(1)).record(BookingStatus.HOLD);
    }

    @Test
    void failedProcessingShouldNotOverwriteCancellation() {
        BookingEntity booking = booking(BookingStatus.CANCELLED);
        when(bookingRepository.findById(booking.getId())).thenReturn(Optional.of(booking));
        service.markBookingFailed(booking.getId(), "late worker failure");
        assertEquals(BookingStatus.CANCELLED, booking.getStatus());
        verifyNoInteractions(eventDeliveryService, metrics);
        assertThrows(ru.haritonenko.bookingservice.domain.exception.IllegalBookingStateException.class,
                () -> service.setBookingHold(booking.getId(), BigDecimal.TEN, OffsetDateTime.now()));
    }

    @Test
    void shouldFindBookingEntity() {
        BookingEntity booking = booking(BookingStatus.CREATED);
        when(bookingRepository.findById(booking.getId())).thenReturn(Optional.of(booking));

        assertEquals(booking, service.findBookingEntity(booking.getId()));
    }

    @Test
    void shouldThrowWhenBookingNotFound() {
        UUID bookingId = UUID.randomUUID();
        when(bookingRepository.findById(bookingId)).thenReturn(Optional.empty());

        assertThrows(BookingNotFoundException.class, () -> service.findBookingEntity(bookingId));
    }

    @Test
    @SuppressWarnings("unchecked")
    void shouldMarkBookingFailedAndSendEvent() {
        BookingEntity booking = booking(BookingStatus.CREATED);
        when(bookingRepository.findById(booking.getId())).thenReturn(Optional.of(booking));
        when(bookingRepository.save(any(BookingEntity.class))).thenAnswer(invocation -> invocation.getArgument(0));

        service.markBookingFailed(booking.getId(), "reason");

        assertEquals(BookingStatus.FAILED, booking.getStatus());
        assertEquals("reason", booking.getCancellationReason());
        assertNull(booking.getHoldExpiresAt());
        verify(eventDeliveryService).submitTerminalFailureForDelivery(argThat((BookingEvent<BookingPayload> event) ->
                event.eventType() == BookingEventType.BOOKING_FAILED
        ));
    }

    @Test
    void missingBookingShouldNotPreventTerminalTaskStatus() {
        UUID bookingId = UUID.randomUUID();
        when(bookingRepository.findById(bookingId)).thenReturn(Optional.empty());

        service.markBookingFailed(bookingId, "Retryable execution error");

        verifyNoInteractions(eventDeliveryService, metrics);
    }

    @Test
    void shouldUpdateBookingPrice() {
        BookingEntity booking = booking(BookingStatus.CREATED);
        when(bookingRepository.findById(booking.getId())).thenReturn(Optional.of(booking));

        service.updateBookingPrice(booking.getId(), BigDecimal.valueOf(9000));

        assertEquals(0, BigDecimal.valueOf(9000).compareTo(booking.getPriceAmount()));
        verify(bookingRepository).save(booking);
    }

    @Test
    void shouldSetBookingHoldAndSendEvent() {
        BookingEntity booking = booking(BookingStatus.CREATED);
        OffsetDateTime holdExpiresAt = OffsetDateTime.now().plusMinutes(15);
        when(bookingRepository.findById(booking.getId())).thenReturn(Optional.of(booking));
        when(bookingRepository.save(any(BookingEntity.class))).thenAnswer(invocation -> invocation.getArgument(0));

        service.setBookingHold(booking.getId(), BigDecimal.valueOf(10000), holdExpiresAt);

        assertEquals(BookingStatus.HOLD, booking.getStatus());
        assertEquals(0, BigDecimal.valueOf(10000).compareTo(booking.getPriceAmount()));
        assertEquals(holdExpiresAt, booking.getHoldExpiresAt());
        verify(eventDeliveryService).submitForDelivery(argThat((BookingEvent<BookingPayload> event) ->
                event.eventType() == BookingEventType.BOOKING_HOLD_CREATED
        ));
    }

    private BookingEntity booking(BookingStatus status) {
        LocalDate checkInDate = LocalDate.now().plusDays(1);
        return BookingEntity.builder()
                .id(UUID.randomUUID())
                .userId(10L)
                .roomCategoryId(1L)
                .bookingCode("BK-TEST")
                .guests(2)
                .adultCount(2)
                .childrenCount(0)
                .checkInDate(checkInDate)
                .checkOutDate(checkInDate.plusDays(1))
                .priceAmount(BigDecimal.ONE)
                .holdExpiresAt(status == BookingStatus.CREATED ? OffsetDateTime.now().plusMinutes(15) : null)
                .hasPromo(false)
                .status(status)
                .build();
    }
}
