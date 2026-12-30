package ru.haritonenko.bookingservice.domain.tariff;

public enum TariffCancellationPolicy {
    NON_REFUNDABLE("NON_REFUNDABLE"),
    FREE_UNTIL_DEADLINE("FREE_UNTIL_DEADLINE"),
    FLEXIBLE("FLEXIBLE"),
    STRICT("STRICT");

    private String value;

    TariffCancellationPolicy(String value){
        this.value = value;
    }

    public String getValue(){
        return value;
    }
}
