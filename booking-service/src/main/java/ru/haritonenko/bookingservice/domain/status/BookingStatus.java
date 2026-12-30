package ru.haritonenko.bookingservice.domain.status;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import ru.haritonenko.commonlibs.utils.EnumUtils;

import java.util.List;

public enum BookingStatus implements EnumUtils.IntEnum, EnumUtils.StringEnum{

    CREATED(1, "CREATED"),
    HOLD(2, "HOLD"),
    CONFIRMED(3, "CONFIRMED"),
    CANCELLED(4, "CANCELLED"),
    FAILED(5, "FAILED"),
    EXPIRED(6, "EXPIRED");

    public static final List<BookingStatus> ACTIVE_STATUSES = List.of(HOLD, CONFIRMED);
    public static final List<BookingStatus> INACTIVE_STATUSES = List.of(CANCELLED, EXPIRED, FAILED);

    private final int code;
    private final String value;

    BookingStatus(int code, String value) {
        this.code = code;
        this.value = value;
    }

    @JsonCreator
    public static BookingStatus fromStringValue(String value) {
        return EnumUtils.fromValue(BookingStatus.class, value);
    }

    @Override
    public int getCode() {
        return code;
    }

    @JsonValue
    @Override
    public String getValue() {
        return value;
    }

}
