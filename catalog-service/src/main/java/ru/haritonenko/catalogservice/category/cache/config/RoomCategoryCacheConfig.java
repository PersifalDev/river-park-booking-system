package ru.haritonenko.catalogservice.category.cache.config;

import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.serializer.JacksonJsonRedisSerializer;
import org.springframework.data.redis.serializer.StringRedisSerializer;
import ru.haritonenko.commonlibs.utils.pages.PageResponse;
import tools.jackson.databind.JavaType;
import tools.jackson.databind.ObjectMapper;
import ru.haritonenko.catalogservice.category.domain.RoomCategory;

@Profile("dev")
@Configuration
@RequiredArgsConstructor
public class RoomCategoryCacheConfig {

    @Bean
    public RedisTemplate<String, RoomCategory> roomCategoryRedisTemplate(
            RedisConnectionFactory connectionFactory,
            ObjectMapper objectMapper
    ) {
        RedisTemplate<String, RoomCategory> template = new RedisTemplate<>();
        template.setConnectionFactory(connectionFactory);

        template.setKeySerializer(new StringRedisSerializer());
        template.setValueSerializer(new JacksonJsonRedisSerializer<>(objectMapper, RoomCategory.class));
        return template;
    }
}
