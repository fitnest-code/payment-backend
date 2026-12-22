package az.fitnest.payment.service;

import az.fitnest.payment.model.entity.Payment;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;

/** ABB's own event time from a callback, used as the history time when it is believable. */
final class BnplCallbackTime {

    private static final ZoneId BAKU = ZoneId.of("Asia/Baku");

    private BnplCallbackTime() {
    }

    /** Null (record "now") when missing, unreadable, in the future, or before the order existed. */
    static Instant parse(String value, Payment payment) {
        Instant time = read(value);
        if (time == null || time.isAfter(Instant.now())) {
            return null;
        }
        LocalDateTime created = payment != null ? payment.getCreatedDate() : null;
        if (created != null && time.isBefore(created.atZone(ZoneId.systemDefault()).toInstant())) {
            return null;
        }
        return time;
    }

    static Instant read(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String s = value.trim();
        try {
            if (s.chars().allMatch(Character::isDigit)) {
                long n = Long.parseLong(s);
                return n > 100_000_000_000L ? Instant.ofEpochMilli(n) : Instant.ofEpochSecond(n);
            }
            try {
                return OffsetDateTime.parse(s).toInstant();
            } catch (DateTimeParseException noOffset) {
                return LocalDateTime.parse(s).atZone(BAKU).toInstant();
            }
        } catch (RuntimeException e) {
            return null;
        }
    }
}
