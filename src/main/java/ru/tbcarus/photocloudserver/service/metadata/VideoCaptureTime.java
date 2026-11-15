package ru.tbcarus.photocloudserver.service.metadata;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;

public final class VideoCaptureTime {
    private VideoCaptureTime() { }

    public static Instant parse(String value) {
        if (value == null) return null;
        try {
            Instant instant = OffsetDateTime.parse(value, DateTimeFormatter.ISO_OFFSET_DATE_TIME)
                    .toInstant().truncatedTo(ChronoUnit.MICROS);
            int year = LocalDateTime.ofInstant(instant, ZoneOffset.UTC).getYear();
            if (year < 1 || year > 9999) throw new DateTimeException("Year outside supported range");
            return instant;
        } catch (DateTimeException ex) {
            throw new IllegalArgumentException("capturedAt must be an ISO-8601 date-time with UTC offset", ex);
        }
    }

    public static LocalDateTime resolve(String mimeType, ExtractedFileMetadata extracted,
                                        Instant supplied, LocalDateTime uploadedAt) {
        if (mimeType != null && mimeType.toLowerCase(java.util.Locale.ROOT).startsWith("video/") && supplied != null) {
            return LocalDateTime.ofInstant(supplied, ZoneOffset.UTC);
        }
        return extracted.getCapturedAt() == null ? uploadedAt : extracted.getCapturedAt();
    }
}
