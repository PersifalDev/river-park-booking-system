package ru.haritonenko.catalogservice.category.domain.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import ru.haritonenko.catalogservice.category.cache.service.RoomCategoryCacheService;
import ru.haritonenko.catalogservice.category.domain.RoomCategory;
import ru.haritonenko.catalogservice.category.domain.db.entity.RoomCategoryEntity;
import ru.haritonenko.catalogservice.category.domain.db.repository.RoomCategoryEntityRepository;
import ru.haritonenko.catalogservice.category.domain.exception.RoomCategoryNotFoundException;
import ru.haritonenko.catalogservice.category.domain.mapper.RoomCategoryEntityToDomainMapper;
import ru.haritonenko.catalogservice.photo.category.domain.RoomCategoryPhoto;
import ru.haritonenko.catalogservice.photo.category.domain.service.RoomCategoryPhotoService;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class RoomCategoryServiceTest {

    @Mock private RoomCategoryEntityRepository repository;
    @Mock private RoomCategoryPhotoService photos;
    @Mock private RoomCategoryEntityToDomainMapper mapper;
    @Mock private RoomCategoryCacheService cache;
    @InjectMocks private RoomCategoryService service;

    @Test
    void readsCachedCategorySummaryWithoutLoadingPhotosOrOpeningRepository() {
        var category = RoomCategory.builder().id(7L).build();
        when(cache.getRoomCategoryFromCache(7L)).thenReturn(category);

        assertSame(category, service.getRoomCategorySummaryById(7L));

        verify(cache).getRoomCategoryFromCache(7L);
        verifyNoMoreInteractions(cache);
        verifyNoInteractions(repository, mapper, photos);
    }

    @Test
    void cachesCategoryWithoutPhotoOnMissAndAddsPhotoToDetails() {
        var entity = RoomCategoryEntity.builder().id(7L).build();
        var category = RoomCategory.builder().id(7L).build();
        var photo = RoomCategoryPhoto.builder().roomCategoryId(7L).path("main.jpg").build();
        when(repository.findCategoryById(7L)).thenReturn(Optional.of(entity));
        when(mapper.toDomain(entity)).thenReturn(category);
        when(photos.getMainPhotoByCategoryId(7L)).thenReturn(photo);

        RoomCategory result = service.getRoomCategoryById(7L);

        assertEquals(category.toBuilder().mainPhotoPath("main.jpg").build(), result);
        verify(cache).getRoomCategoryFromCache(7L);
        verify(cache).cacheRoomCategory(category);
    }

    @Test
    void loadsMainPhotoEvenWhenCategoryIsCached() {
        var category = RoomCategory.builder().id(7L).build();
        var photo = RoomCategoryPhoto.builder().roomCategoryId(7L).path("main.jpg").build();
        when(cache.getRoomCategoryFromCache(7L)).thenReturn(category);
        when(photos.getMainPhotoByCategoryId(7L)).thenReturn(photo);

        assertEquals("main.jpg", service.getRoomCategoryById(7L).mainPhotoPath());

        verifyNoInteractions(repository, mapper);
    }

    @Test
    void doesNotCacheMissingCategoryOrLoadItsPhoto() {
        when(repository.findCategoryById(7L)).thenReturn(Optional.empty());

        assertThrows(RoomCategoryNotFoundException.class, () -> service.getRoomCategoryById(7L));

        verify(cache).getRoomCategoryFromCache(7L);
        verifyNoMoreInteractions(cache);
        verifyNoInteractions(mapper, photos);
    }
}
