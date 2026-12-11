package io.floci.az.services.iothub.routing;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;

class PartitionKeyTemplateTest {

    private static final Instant ENQUEUED = Instant.parse("2026-03-07T23:30:00Z");

    @Test
    void eachPlaceholderIsReplaced() {
        assertEquals("hub1-d1-2026-03-07", PartitionKeyTemplate.expand("{iothub}-{deviceid}-{YYYY}-{MM}-{DD}",
                "hub1", "d1", ENQUEUED));
    }

    @Test
    void orderAndOtherTextAreArbitrary() {
        assertEquals("d1/03", PartitionKeyTemplate.expand("{deviceid}/{MM}", "hub1", "d1", ENQUEUED));
        assertEquals("static", PartitionKeyTemplate.expand("static", "hub1", "d1", ENQUEUED));
    }

    @Test
    void theDateIsTheEnqueuedTimesUtcDate() {
        assertEquals("2026-03-08", PartitionKeyTemplate.expand("{YYYY}-{MM}-{DD}", "hub1", "d1",
                Instant.parse("2026-03-08T00:00:00Z")));
    }

    @Test
    void placeholdersAreMatchedAsTheSpecWritesThem() {
        assertEquals("{DeviceId}-{dd}", PartitionKeyTemplate.expand("{DeviceId}-{dd}", "hub1", "d1", ENQUEUED));
    }

    @Test
    void theDateIsInAsciiDigitsWhateverTheDefaultLocale() {
        Locale before = Locale.getDefault(Locale.Category.FORMAT);
        try {
            Locale.setDefault(Locale.Category.FORMAT, Locale.forLanguageTag("th-TH-u-nu-thai"));
            assertEquals("2026-03-07", PartitionKeyTemplate.expand("{YYYY}-{MM}-{DD}", "hub1", "d1", ENQUEUED));
        } finally {
            Locale.setDefault(Locale.Category.FORMAT, before);
        }
    }

    @Test
    void aValueHoldingAPlaceholderIsNotExpandedAgain() {
        assertEquals("{iothub}", PartitionKeyTemplate.expand("{deviceid}", "hub1", "{iothub}", ENQUEUED));
    }
}
