package ru.haritonenko.bookingservice.cache.config.props;

import jakarta.validation.constraints.NotNull;
import lombok.Getter;
import lombok.Setter;
import org.hibernate.validator.constraints.time.DurationMin;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import java.time.Duration;

@Getter
@Setter
@Validated
@ConfigurationProperties(prefix = "app.booking.cache")
public class BookingCacheProperties {

    @NotNull(message = "Ttl can not be null")
    @DurationMin(millis = 1)
    private Duration ttl;

    @NotNull
    @DurationMin(millis = 1)
    private Duration holdTtl;
}
