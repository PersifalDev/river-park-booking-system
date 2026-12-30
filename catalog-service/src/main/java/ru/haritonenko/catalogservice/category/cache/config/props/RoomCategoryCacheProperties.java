package ru.haritonenko.catalogservice.category.cache.config.props;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

@ConfigurationProperties(prefix = "app.cache")
public record RoomCategoryCacheProperties(
        Duration defaultTtl,
        Duration categoriesTtl,
        Duration photosTtl,
        Duration servicesTtl
) {
}