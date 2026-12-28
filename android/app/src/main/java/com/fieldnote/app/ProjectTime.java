package com.fieldnote.app;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;

final class ProjectTime {
    private ProjectTime() {}

    static Instant parse(String value) {
        int length = value.length();
        // The app writes UTC timestamps at whole-second or millisecond precision.
        if ((length == 20 || (length == 24 && value.charAt(19) == '.')) && value.charAt(length - 1) == 'Z'
                && value.charAt(4) == '-' && value.charAt(7) == '-' && value.charAt(10) == 'T'
                && value.charAt(13) == ':' && value.charAt(16) == ':') {
            try {
                int hour = digits(value, 11, 13);
                int second = digits(value, 17, 19);
                if (hour < 24 && second < 60) {
                    int millis = length == 20 ? 0 : digits(value, 20, 23);
                    return LocalDateTime.of(digits(value, 0, 4), digits(value, 5, 7), digits(value, 8, 10),
                            hour, digits(value, 14, 16), second, millis * 1_000_000).toInstant(ZoneOffset.UTC);
                }
            } catch (DateTimeException | NumberFormatException invalid) {
                // Let the platform decide acceptance and report the original parse error.
            }
        }
        return Instant.parse(value);
    }

    private static int digits(String value, int start, int end) {
        int result = 0;
        for (int i = start; i < end; i++) {
            int digit = value.charAt(i) - '0';
            if (digit < 0 || digit > 9) throw new NumberFormatException();
            result = result * 10 + digit;
        }
        return result;
    }
}
