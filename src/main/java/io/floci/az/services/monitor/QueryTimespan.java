package io.floci.az.services.monitor;

import io.floci.az.core.kql.KqlType;
import io.floci.az.core.kql.TypedValues;

import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.Period;
import java.time.ZoneOffset;

/**
 * The {@code timespan} of a query: an ISO 8601 duration back from now, or a pair of a start and an end, either of which
 * may be a duration. A null bound is open.
 */
record QueryTimespan(Instant start, Instant end) {

    static final QueryTimespan ALL = new QueryTimespan(null, null);

    /** @throws DateTimeException when {@code text} is no ISO 8601 duration or interval */
    static QueryTimespan parse(String text, Instant now) {
        if (text == null || text.isBlank()) {
            return ALL;
        }
        String[] bounds = text.trim().split("/", -1);
        if (bounds.length == 1) {
            return new QueryTimespan(shift(now, bounds[0], -1), null);
        }
        if (bounds.length > 2 || (isDuration(bounds[0]) && isDuration(bounds[1]))) {
            throw new DateTimeException("'" + text + "' is not an ISO 8601 interval");
        }
        if (isDuration(bounds[0])) {
            Instant end = instant(bounds[1]);
            return new QueryTimespan(shift(end, bounds[0], -1), end);
        }
        Instant start = instant(bounds[0]);
        return new QueryTimespan(start, isDuration(bounds[1]) ? shift(start, bounds[1], 1) : instant(bounds[1]));
    }

    /** "If you specify timespan in both the query string and the body, the service uses the intersection". */
    QueryTimespan and(QueryTimespan other) {
        boolean laterStart = start == null || (other.start != null && other.start.isAfter(start));
        boolean earlierEnd = end == null || (other.end != null && other.end.isBefore(end));
        return new QueryTimespan(laterStart ? other.start : start, earlierEnd ? other.end : end);
    }

    boolean contains(Instant time) {
        return (start == null || !time.isBefore(start)) && (end == null || !time.isAfter(end));
    }

    private static boolean isDuration(String text) {
        return text.startsWith("P");
    }

    private static Instant instant(String text) {
        Object parsed = TypedValues.convert(text, KqlType.DATETIME);
        return parsed instanceof Instant instant ? instant : OffsetDateTime.parse(text).toInstant();
    }

    /** {@code from} moved by a duration such as {@code P1M}, {@code P1DT12H} or {@code PT30M}, forward or back. */
    private static Instant shift(Instant from, String duration, int direction) {
        int time = duration.indexOf('T');
        String date = time < 0 ? duration : duration.substring(0, time);
        Period period = date.equals("P") && time > 0 ? Period.ZERO : Period.parse(date);
        Duration rest = time < 0 ? Duration.ZERO : Duration.parse("P" + duration.substring(time));
        return OffsetDateTime.ofInstant(from, ZoneOffset.UTC).plus(period.multipliedBy(direction))
            .plus(rest.multipliedBy(direction)).toInstant();
    }
}
