package ru.haritonenko.bookingservice.domain.service;

import lombok.extern.slf4j.Slf4j;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import ru.haritonenko.bookingservice.config.code.BookingCodeProperties;
import ru.haritonenko.bookingservice.domain.db.repository.BookingEntityRepository;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

@Component
@Slf4j
@RequiredArgsConstructor
public class BookingCodeGenerator {

    private final BookingCodeProperties properties;
    private final BookingEntityRepository repository;
    private static final DateTimeFormatter TIMESTAMP = DateTimeFormatter.ofPattern("yyyyMMddHHmmss");

    public String generate() {
        long sequence = repository.nextBookingCodeSequence();
        String suffix = Long.toString(sequence, 36).toUpperCase(Locale.ROOT);
        int width = Math.clamp(properties.getMinSequenceWidth(), 1, 13);
        suffix = "0".repeat(Math.max(0, width - suffix.length())) + suffix;
        // N separates sequence-based codes from legacy hexadecimal random suffixes.
        String code = "BK-" + LocalDateTime.now().format(TIMESTAMP) + "-N" + suffix;
        log.debug("Booking code generated: {}", code);
        return code;
    }
}
