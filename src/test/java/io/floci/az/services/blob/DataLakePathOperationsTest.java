package io.floci.az.services.blob;

import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;

class DataLakePathOperationsTest {

    @Test
    void theUnixEpochIsTheKnownWindowsFileTime() {
        assertEquals("116444736000000000", DataLakePathOperations.windowsFileTime(Instant.EPOCH));
    }

    @Test
    void aWindowsFileTimeKeepsHundredNanosecondTicks() {
        assertEquals("134405568001234567",
                DataLakePathOperations.windowsFileTime(Instant.parse("2026-12-01T00:00:00.12345678Z")));
    }
}
