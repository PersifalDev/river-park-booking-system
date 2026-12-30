package ru.haritonenko.bookingservice.domain.category;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import ru.haritonenko.bookingservice.config.page.BookingPageProperties;
import ru.haritonenko.bookingservice.external.client.catalog.CatalogServiceHttpClient;
import ru.haritonenko.commonlibs.dto.category.RoomCategoryResponseDto;
import ru.haritonenko.commonlibs.dto.category.RoomCategorySearchRequestDto;
import ru.haritonenko.commonlibs.exception.RoomCategoryNotFoundException;
import ru.haritonenko.commonlibs.utils.pages.PageResponse;

@Slf4j
@Service
@RequiredArgsConstructor
public class RoomCategoryHttpClientProvider {

    private final CatalogServiceHttpClient catalogServiceHttpClient;

    private final BookingPageProperties pageProperties;


    public RoomCategoryResponseDto getRequiredCategory(Long categoryId) {
        var category = catalogServiceHttpClient.getRoomCategoryById(categoryId);
        if (category == null) {
            log.info("Room category not found with id {}", categoryId);
            throw new RoomCategoryNotFoundException(
                    "Room category not found id=%s".formatted(categoryId)
            );
        }
        return category;
    }

    public PageResponse<RoomCategoryResponseDto> searchRoomCategories(RoomCategorySearchRequestDto filter, int pageNumber, int pageSize) {
        return catalogServiceHttpClient.searchRoomCategories(filter, pageNumber, pageSize);
    }

    public PageResponse<RoomCategoryResponseDto> getRoomCategories(int pageNumber, int pageSize) {
        return catalogServiceHttpClient.getRoomCategories(pageNumber, pageSize);
    }

}
