package ru.haritonenko.bookingservice.domain.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import ru.haritonenko.bookingservice.api.dto.AvailableRoomSearchRequestDto;
import ru.haritonenko.bookingservice.api.dto.BookingRequestDto;
import ru.haritonenko.bookingservice.config.validation.BookingValidationProperties;
import ru.haritonenko.bookingservice.domain.Booking;
import ru.haritonenko.bookingservice.domain.db.entity.BookingEntity;
import ru.haritonenko.bookingservice.domain.exception.IllegalBookingStateException;
import ru.haritonenko.bookingservice.domain.status.BookingStatus;
import ru.haritonenko.bookingservice.domain.tariff.TariffCancellationPolicy;
import ru.haritonenko.bookingservice.external.client.catalog.CatalogServiceHttpClient;
import ru.haritonenko.commonlibs.dto.category.RoomCategoryResponseDto;
import ru.haritonenko.commonlibs.exception.BookingGuestsOverloadedException;
import ru.haritonenko.commonlibs.exception.CategoryIllegalArgumentException;
import ru.haritonenko.commonlibs.exception.RoomCategoryNotFoundException;
import ru.haritonenko.commonlibs.exception.UserIllegalArgumentException;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import static java.util.Objects.isNull;

@Slf4j
@Service
@RequiredArgsConstructor
public class BookingValidationService {

    private final PromoCodeService promoCodeService;
    private final BookingValidationProperties bookingValidationProperties;

    protected void validateBookingRequest(
            BookingRequestDto bookingRequest,
            RoomCategoryResponseDto requiredCategory,
            Long userId
    ) {
        log.info("Validating booking request");
        Long categoryIdFromRequest = bookingRequest.categoryId();

        if (isNull(categoryIdFromRequest)) {
            log.warn("Room category id from request has null value");
            throw new CategoryIllegalArgumentException("Category id from request is null");
        }

        if (bookingRequest.guests() > requiredCategory.maxGuests()) {
            throw new BookingGuestsOverloadedException(
                    "More guests have been selected than are available"
            );
        }

        if (isNull(userId)) {
            log.warn("User id from request has null value");
            throw new UserIllegalArgumentException("User id from request is null");
        }
        log.info("Validating booking request against external services: userId={}, categoryId={}",
                userId, categoryIdFromRequest);

        if (bookingRequest.promoCode() != null
                && !bookingRequest.promoCode().isBlank()
                && !promoCodeService.isPromoCodeUsableForUser(bookingRequest.promoCode(), userId)) {
            log.warn("Promo code is invalid or already used, booking will continue without discount: userId={}", userId);
        }
    }


    protected void checkBookingStatusIsNotHold(BookingEntity booking, UUID uuid, Long userId) {
        if (booking.getStatus() != BookingStatus.HOLD) {
            log.warn("Booking must be in HOLD status for confirmation: uuid={}, userId={}, status={}",
                    uuid,
                    userId,
                    booking.getStatus()
            );
            throw new IllegalBookingStateException("Booking must be in HOLD status for confirmation id=%s".formatted(uuid));
        }
    }

    protected void checkExpireDate(BookingEntity booking, UUID uuid, Long userId){
        if (booking.getHoldExpiresAt() == null || booking.getHoldExpiresAt().isBefore(OffsetDateTime.now())) {
            log.warn("Booking hold already expired: uuid={}, userId={}", uuid, userId);
            throw new IllegalBookingStateException("Booking hold already expired id=%s".formatted(uuid));
        }
    }

    protected void checkBookingAlreadyInactive(
            List inactiveStatusesList,
            BookingEntity booking,
            UUID uuid,
            Long userId
    ) {
        if (inactiveStatusesList.contains(booking.getStatus())) {
            log.warn("Booking already inactive and can not be cancelled: uuid={}, userId={}, status={}",
                    uuid,
                    userId,
                    booking.getStatus()
            );
            throw new IllegalBookingStateException("Booking already inactive id=%s".formatted(uuid));
        }
    }

    protected void checkBookingCancelAvailability(BookingEntity booking, UUID uuid, Long userId) {
        if (TariffCancellationPolicy.NON_REFUNDABLE.getValue().equals(booking.getTariffCancellationPolicy())
                && booking.getStatus() == BookingStatus.CONFIRMED) {
            log.warn("Non-refundable confirmed booking can not be cancelled by user: uuid={}, userId={}", uuid, userId);
            throw new IllegalBookingStateException("Non-refundable confirmed booking can not be cancelled id=%s".formatted(uuid));
        }
    }

    protected void validateAvailableRoomSearchRequest(AvailableRoomSearchRequestDto request){
        checkAvailableRoomSearchRequestIsCorrect(request, bookingValidationProperties);
    }

    private static void checkAvailableRoomSearchRequestIsCorrect(AvailableRoomSearchRequestDto request, BookingValidationProperties bookingValidationProperties) {
        if (request.checkInDate() == null || request.checkOutDate() == null || !request.checkOutDate().isAfter(request.checkInDate())) {
            throw new IllegalArgumentException("Check-out date must be after check-in date");
        }
        if (request.checkInDate().isBefore(LocalDate.now(bookingValidationProperties.getDateZone()))) {
            throw new IllegalArgumentException("Check-in date can not be in the past");
        }
    }
}
