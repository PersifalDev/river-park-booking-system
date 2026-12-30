package ru.haritonenko.commonlibs.dto.category;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.Builder;
import ru.haritonenko.commonlibs.dto.category.type.RoomType;

import java.math.BigDecimal;

@Builder
@JsonIgnoreProperties(ignoreUnknown = true)
public record RoomCategoryResponseDto(
        Long id,
        RoomType name,
        String description,
        Integer maxGuests,
        BigDecimal basePrice,
        Double areaSquare,
        Integer totalUnits,
        Integer availableUnits,
        String mainPhotoUrl
) {
}
