package ru.haritonenko.catalogservice.category.cache.service;

import jakarta.annotation.Nullable;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.serializer.SerializationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import ru.haritonenko.catalogservice.category.cache.config.props.RoomCategoryCacheProperties;
import ru.haritonenko.catalogservice.category.domain.RoomCategory;
import ru.haritonenko.commonlibs.cache.syncronization.CacheTransactionSynchronization;

import java.util.Objects;

import static java.util.Objects.isNull;
import static java.util.Objects.nonNull;

@Slf4j
@Service
@RequiredArgsConstructor
public class RoomCategoryCacheService {
    private static final String CACHE_KEY_PREFIX = "category-service:v1:categories:";
    private final RedisTemplate<String, RoomCategory> roomCategoryRedisTemplate;
    private final RoomCategoryCacheProperties roomCategoryCacheProperties;

    //Кеш одной категории
    @Nullable
    public RoomCategory getRoomCategoryFromCache(Long categoryId) {
        log.debug("Getting category with id={} from cache", categoryId);
        String cacheKey = getKey(categoryId);
        try {
            RoomCategory roomCategoryFromCache = roomCategoryRedisTemplate.opsForValue().get(cacheKey);
            if (nonNull(roomCategoryFromCache)
                    && Objects.equals(roomCategoryFromCache.id(), categoryId)) {
                log.debug("Room category with id={}, successfully found from cache", roomCategoryFromCache.id());
                return roomCategoryFromCache;
            }
        } catch (QueryTimeoutException ex) {
            log.warn("Redis command timed out. key={}", cacheKey, ex);
        } catch (DataAccessException | SerializationException ex) {
            log.warn("Failed to read room category from cache. key={}", cacheKey, ex);
        }
        return null;
    }

    public void cacheRoomCategory(RoomCategory category) {
        Long categoryId = category.id();
        if (isNull(categoryId)) {
            log.warn("Room category id is null. Nothing to cache");
            return;
        }
        log.debug("Caching room category with id={}", categoryId);
        String cacheKey = getKey(categoryId);
        try {
            roomCategoryRedisTemplate.opsForValue().set(
                    cacheKey,
                    category,
                    roomCategoryCacheProperties.categoriesTtl());
        } catch (DataAccessException | SerializationException ex) {
            log.warn("Failed to cache room category. key={}", cacheKey, ex);
        }
    }

    public void invalidateRoomCategoryCache(Long categoryId) {
        log.debug("Invalidating room category with id={}", categoryId);
        String cacheKey = getKey(categoryId);
        runAfterCommit(() -> roomCategoryRedisTemplate.delete(cacheKey));
    }

    private void runAfterCommit(Runnable cacheInvalidationTask) {
        if (TransactionSynchronizationManager.isActualTransactionActive()
                && TransactionSynchronizationManager.isSynchronizationActive()) {

            CacheTransactionSynchronization synchronization = () -> invalidateSafely(cacheInvalidationTask);
            TransactionSynchronizationManager.registerSynchronization(synchronization);
            return;
        }

        invalidateSafely(cacheInvalidationTask);
    }

    private void invalidateSafely(Runnable cacheInvalidationTask) {
        try {
            cacheInvalidationTask.run();
        } catch (RuntimeException exception) {
            log.warn("Cache invalidation failed; database state remains authoritative", exception);
        }
    }

    private String getKey(Long categoryId) {
        log.debug("Creating cache key for room category with id={}", categoryId);
        return CACHE_KEY_PREFIX + categoryId;
    }

}
