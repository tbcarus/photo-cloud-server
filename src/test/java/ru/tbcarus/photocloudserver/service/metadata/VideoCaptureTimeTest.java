package ru.tbcarus.photocloudserver.service.metadata;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.*;

class VideoCaptureTimeTest {
    @Test
    void offsetsRepresentSameMomentAndPrecisionMatchesDatabase() {
        Instant utc = VideoCaptureTime.parse("2024-01-01T00:00:00.123456789Z");
        assertThat(utc).isEqualTo(VideoCaptureTime.parse("2024-01-01T03:00:00.123456+03:00"));
        assertThat(utc).isEqualTo(Instant.parse("2024-01-01T00:00:00.123456Z"));
        assertThat(VideoCaptureTime.resolve("video/mp4", ExtractedFileMetadata.builder().build(), utc,
                LocalDateTime.now())).isEqualTo(LocalDateTime.parse("2024-01-01T00:00:00.123456"));
    }

    @Test
    void rejectsLocalMalformedAndOutOfRangeTimes() {
        for (String value : new String[]{"", "2024-01-01T00:00:00", "2024-02-30T00:00:00Z",
                "999999-01-01T00:00:00Z", "1704067200000"}) {
            assertThatThrownBy(() -> VideoCaptureTime.parse(value)).isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(VideoCaptureTime.parse(null)).isNull();
    }

    @Test
    void imageKeepsExtractedLocalDateEvenWhenParameterIsPresent() {
        LocalDateTime exif = LocalDateTime.parse("2021-05-02T13:00:00");
        ExtractedFileMetadata metadata = ExtractedFileMetadata.builder().capturedAt(exif).build();
        assertThat(VideoCaptureTime.resolve("image/jpeg", metadata, Instant.parse("2024-01-01T00:00:00Z"),
                LocalDateTime.now())).isEqualTo(exif);
    }
}
