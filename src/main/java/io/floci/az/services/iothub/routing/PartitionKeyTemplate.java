package io.floci.az.services.iothub.routing;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Locale;

/**
 * A Cosmos DB routing endpoint's {@code partitionKeyTemplate}: "a synthetic partition key value" built from "the
 * following placeholders: {iothub}, {deviceid}, {DD}, {MM}, and {YYYY}", with "order and non-placeholder components
 * arbitrary" ({@code Microsoft.Devices} spec, 2023-06-30). {@link RoutingRules} checks a template when it is stored.
 */
public final class PartitionKeyTemplate {

    public static final String IOTHUB = "{iothub}";
    public static final String DEVICE_ID = "{deviceid}";
    public static final String DAY = "{DD}";
    public static final String MONTH = "{MM}";
    public static final String YEAR = "{YYYY}";

    /** The placeholders, as the spec writes them; matched exactly. */
    public static final List<String> PLACEHOLDERS = List.of(IOTHUB, DEVICE_ID, DAY, MONTH, YEAR);

    private PartitionKeyTemplate() {
    }

    /**
     * {@code template} with each placeholder replaced: the hub's name, the device's ID, and the UTC day, month and
     * year of {@code enqueuedTime}, two digits for the day and month and four for the year. The spec does not say
     * which time the date placeholders read; floci-az uses the message's enqueued time.
     */
    public static String expand(String template, String hubName, String deviceId, Instant enqueuedTime) {
        ZonedDateTime utc = enqueuedTime.atZone(ZoneOffset.UTC);
        // One pass over the template: a hub name or device ID that holds a placeholder's text is not expanded again.
        StringBuilder out = new StringBuilder();
        int at = 0;
        while (at < template.length()) {
            String placeholder = placeholderAt(template, at);
            if (placeholder == null) {
                out.append(template.charAt(at));
                at++;
                continue;
            }
            out.append(switch (placeholder) {
                case IOTHUB -> hubName;
                case DEVICE_ID -> deviceId;
                case DAY -> String.format(Locale.ROOT, "%02d", utc.getDayOfMonth());
                case MONTH -> String.format(Locale.ROOT, "%02d", utc.getMonthValue());
                default -> String.format(Locale.ROOT, "%04d", utc.getYear());
            });
            at += placeholder.length();
        }
        return out.toString();
    }

    private static String placeholderAt(String template, int at) {
        for (String placeholder : PLACEHOLDERS) {
            if (template.startsWith(placeholder, at)) {
                return placeholder;
            }
        }
        return null;
    }
}
