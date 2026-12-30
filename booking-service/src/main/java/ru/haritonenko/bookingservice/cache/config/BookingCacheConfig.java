package ru.haritonenko.bookingservice.cache.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.serializer.JacksonJsonRedisSerializer;
import org.springframework.data.redis.serializer.StringRedisSerializer;
import ru.haritonenko.bookingservice.domain.Booking;
import ru.haritonenko.commonlibs.utils.pages.PageResponse;
import tools.jackson.databind.JavaType;
import tools.jackson.databind.ObjectMapper;

@Configuration
public class BookingCacheConfig{

    @Bean
    public RedisTemplate<String, Booking> bookingRedisTemplate(
            RedisConnectionFactory connectionFactory,
            ObjectMapper objectMapper
    ) {
        RedisTemplate<String, Booking> template = new RedisTemplate<>();
        template.setConnectionFactory(connectionFactory);

        template.setKeySerializer(new StringRedisSerializer());
        template.setValueSerializer(new JacksonJsonRedisSerializer<>(objectMapper, Booking.class));
        return template;
    }

    @Bean
    public RedisTemplate<String, PageResponse<Booking>> bookingPageRedisTemplate(
            RedisConnectionFactory connectionFactory,
            ObjectMapper objectMapper
    ) {
        RedisTemplate<String, PageResponse<Booking>> template = new RedisTemplate<>();

        template.setConnectionFactory(connectionFactory);

        JavaType javaType = objectMapper.getTypeFactory()
                .constructParametricType(PageResponse.class, Booking.class);

        template.setKeySerializer(new StringRedisSerializer());
        template.setValueSerializer(new JacksonJsonRedisSerializer<PageResponse<Booking>>(
                objectMapper,
                javaType
        ));

        return template;
    }
}
