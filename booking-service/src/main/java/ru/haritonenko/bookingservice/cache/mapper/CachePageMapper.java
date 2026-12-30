package ru.haritonenko.bookingservice.cache.mapper;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Component;
import ru.haritonenko.bookingservice.domain.Booking;
import ru.haritonenko.commonlibs.utils.pages.PageResponse;

@Component
public class CachePageMapper {

    public PageResponse<Booking> toCachePageResponse(Page<Booking> page) {
        return new PageResponse<>(
                page.getContent(),
                page.getTotalPages(),
                page.getTotalElements(),
                page.getSize(),
                page.getNumber()
        );
    }

    public Page<Booking> toPage(
            PageResponse<Booking> cachedPage,
            Pageable pageable
    ) {
        return new PageImpl<>(
                cachedPage.content(),
                pageable,
                cachedPage.totalElements()
        );
    }
}
