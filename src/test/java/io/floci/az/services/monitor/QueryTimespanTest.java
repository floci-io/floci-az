package io.floci.az.services.monitor;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.DateTimeException;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class QueryTimespanTest {

    private static final Instant NOW = Instant.parse("2026-03-04T12:00:00Z");

    @ParameterizedTest
    @CsvSource({
        "PT12H, 2026-03-04T00:00:00Z, ",
        "P1DT12H, 2026-03-03T00:00:00Z, ",
        "P1M, 2026-02-04T12:00:00Z, ",
        "P1W, 2026-02-25T12:00:00Z, ",
        "2026-01-01/2026-01-02, 2026-01-01T00:00:00Z, 2026-01-02T00:00:00Z",
        "2026-01-01T02:00:00+02:00/PT1H, 2026-01-01T00:00:00Z, 2026-01-01T01:00:00Z",
        "P1D/2026-01-02T00:00:00Z, 2026-01-01T00:00:00Z, 2026-01-02T00:00:00Z"})
    void aDurationCountsBackFromNowAndAnIntervalFromItsOtherEnd(String text, Instant start, Instant end) {
        assertEquals(new QueryTimespan(start, end), QueryTimespan.parse(text, NOW));
    }

    @ParameterizedTest
    @ValueSource(strings = {"yesterday", "12H", "P", "PT", "2026-01-01/", "/", "P1D/P1D",
        "2026-01-01/2026-01-02/2026-01-03"})
    void anythingElseIsRefused(String text) {
        assertThrows(DateTimeException.class, () -> QueryTimespan.parse(text, NOW));
    }

    @Test
    void twoTimespansIntersectAndTheWidestIntervalTakesEverything() {
        assertEquals(QueryTimespan.parse("2026-01-02/2026-01-03", NOW),
            QueryTimespan.parse("2026-01-01/2026-01-03", NOW)
                .and(QueryTimespan.parse("2026-01-02/2026-01-04", NOW)).and(QueryTimespan.parse(null, NOW)));
        QueryTimespan all = QueryTimespan.parse(
            "-999999999-01-01T00:00:00+18:00/+999999999-12-31T23:59:59.999999999-18:00", NOW);
        assertTrue(all.contains(NOW));
        assertFalse(QueryTimespan.parse("PT1H", NOW).contains(NOW.minusSeconds(3601)));
    }
}
