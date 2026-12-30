package ru.haritonenko.bookingservice.domain.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;
import ru.haritonenko.bookingservice.api.dto.AvailableRoomSearchRequestDto;
import ru.haritonenko.bookingservice.api.dto.filter.BookingPageFilter;
import ru.haritonenko.bookingservice.cache.key.BookingPageType;
import ru.haritonenko.bookingservice.cache.service.BookingCacheService;
import ru.haritonenko.bookingservice.config.page.BookingPageProperties;
import ru.haritonenko.bookingservice.domain.db.repository.BookingEntityRepository;
import ru.haritonenko.bookingservice.domain.mapper.BookingToDomainMapper;
import ru.haritonenko.bookingservice.domain.category.RoomCategoryHttpClientProvider;
import ru.haritonenko.bookingservice.domain.db.repository.BookingCleanupRepository;
import ru.haritonenko.bookingservice.domain.db.repository.BookingCleanupRepository.DeletedBooking;
import ru.haritonenko.bookingservice.domain.status.BookingStatus;
import ru.haritonenko.commonlibs.dto.category.RoomCategoryResponseDto;
import ru.haritonenko.commonlibs.dto.category.type.RoomType;
import ru.haritonenko.commonlibs.utils.pages.PageResponse;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class BookingServiceTest {

    @Mock private BookingEntityRepository repository;
    @Mock private BookingCacheService cache;
    @Mock private BookingPageProperties pages;
    @Mock private BookingToDomainMapper mapper;
    @Mock private BookingValidationService validation;
    @Mock private RoomCategoryHttpClientProvider catalog;
    @Mock private BookingCleanupRepository cleanup;
    @Mock private BookingInventoryService inventory;
    @Mock private BookingTariffService tariffs;
    @Mock private TransactionTemplate transactions;
    @InjectMocks private BookingService service;

    @Test
    void preservesCategoryFieldsAndReturnsCalculatedAvailability() {
        LocalDate start = LocalDate.now().plusDays(1);
        LocalDate end = start.plusDays(2);
        var request = new AvailableRoomSearchRequestDto(start, end, null, null, null, null, null, null, null);
        var room = new RoomCategoryResponseDto(7L, RoomType.STUDIO, "Studio", 3,
                BigDecimal.valueOf(5000), 35.5, 10, null, "main.jpg");
        when(pages.getCatalogSearchSize()).thenReturn(100);
        when(pages.getDefaultSize()).thenReturn(10);
        when(catalog.getRoomCategories(0, 100)).thenReturn(new PageResponse<>(List.of(room), 1, 1, 100, 0));
        when(inventory.getAvailableUnitsForCategory(7L, start, end, 10)).thenReturn(4);
        when(tariffs.hasAvailableTariff(room, request)).thenReturn(true);
        when(transactions.execute(any())).thenAnswer(invocation -> {
            TransactionCallback<?> callback = invocation.getArgument(0);
            return callback.doInTransaction(new SimpleTransactionStatus());
        });

        var result = service.searchAvailableRoomCategories(request, new BookingPageFilter());

        assertEquals(List.of(new RoomCategoryResponseDto(7L, RoomType.STUDIO, "Studio", 3,
                BigDecimal.valueOf(5000), 35.5, 10, 4, "main.jpg")), result.content());
    }

    @Test
    void storesHistoryUnderTheSamePageTypeUsedForLookup() {
        when(pages.getDefaultSize()).thenReturn(10);
        var pageable = PageRequest.of(0, 10, Sort.by(Sort.Direction.DESC, "createdAt", "id"));
        when(repository.findAllByUserId(10L, pageable)).thenReturn(Page.empty(pageable));

        when(cache.getOrLoadPage(eq(10L), eq(BookingPageType.HISTORY), eq(pageable), isNull(), any()))
                .thenAnswer(invocation -> invocation.<Supplier<?>>getArgument(4).get());

        var result = service.getAllHistoryBookingsByUserId(10L, new BookingPageFilter());

        assertEquals(pageable, result.getPageable());
        verify(repository).findAllByUserId(10L, pageable);
    }

    @Test
    void passesOnlyActuallyDeletedBookingsToCache() {
        var deleted = List.of(new DeletedBooking(UUID.randomUUID(), 10L, BookingStatus.FAILED, LocalDate.now()));
        when(cleanup.deleteInactiveForUser(10L)).thenReturn(deleted);
        assertEquals(1, service.deleteInactiveBookingsByUserId(10L));
        verify(cache).bookingsDeleted(deleted);

        assertEquals(0, service.deleteCompletedBookingsByUserId(10L));
        service.deleteInactiveBookingsCreatedBefore(OffsetDateTime.now());
        service.deleteCompletedBookingsCheckedOutBefore(LocalDate.now());
        verify(cache, times(3)).bookingsDeleted(List.of());
    }
}
