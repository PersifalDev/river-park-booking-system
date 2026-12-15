package ru.haritonenko.catalogservice.category.domain.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import ru.haritonenko.catalogservice.category.domain.RoomCategory;
import ru.haritonenko.catalogservice.category.domain.db.repository.RoomCategoryEntityRepository;
import ru.haritonenko.catalogservice.category.domain.mapper.RoomCategoryEntityToDomainMapper;
import ru.haritonenko.catalogservice.config.properties.cache.CacheProperties;
import ru.haritonenko.catalogservice.photo.category.domain.service.RoomCategoryPhotoService;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class RoomCategoryServiceTest {

    @Mock private RoomCategoryEntityRepository repository;
    @Mock private RoomCategoryPhotoService photos;
    @Mock private RoomCategoryEntityToDomainMapper mapper;
    @Mock private RedisTemplate<String, RoomCategory> redis;
    @Mock private ValueOperations<String, RoomCategory> cache;
    @Mock private CacheProperties cacheProperties;
    @InjectMocks private RoomCategoryService service;

    @Test
    void readsCachedCategorySummaryWithoutLoadingPhotosOrOpeningRepository() {
        var category = RoomCategory.builder().id(7L).build();
        when(redis.opsForValue()).thenReturn(cache);
        when(cache.get("room-category-:7")).thenReturn(category);

        assertSame(category, service.getRoomCategorySummaryById(7L));

        verifyNoInteractions(repository, photos);
    }
}
