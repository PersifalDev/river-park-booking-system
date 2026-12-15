ALTER TABLE booking_outbox DROP CONSTRAINT chk_booking_outbox_event_kind;

ALTER TABLE booking_outbox
    ADD CONSTRAINT chk_booking_outbox_event_kind
        CHECK (event_kind IN ('BOOKING', 'NOTIFICATION', 'BOOKING_HTTP'));
