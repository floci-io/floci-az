package io.floci.az.core.kql;

import io.floci.core.json.CoreJackson;
import tools.jackson.core.JacksonException;
import tools.jackson.core.json.JsonReadFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The text forms Kusto gives the values of a typed query, and the conversions between types. Datetimes and timespans
 * count in ticks of 100 nanoseconds. A failed conversion is null, except to {@code string}, which has no null.
 */
final class KqlText {

    private static final ObjectMapper MAPPER = CoreJackson.jsonMapper();

    private static final ObjectReader LITERALS =
        MAPPER.readerFor(Object.class).with(JsonReadFeature.ALLOW_SINGLE_QUOTES);

    static final long TICKS_PER_SECOND = 10_000_000L;
    private static final long TICKS_PER_DAY = 86_400L * TICKS_PER_SECOND;
    /** Seconds from 0001-01-01, where Kusto's datetime starts, to 1970-01-01. */
    private static final long EPOCH_SECONDS = 62_135_596_800L;
    private static final long MAX_TICKS = 3_155_378_975_999_999_999L;

    private static final Pattern NUMBER = Pattern.compile("[-+]?(\\d+(\\.\\d*)?|\\.\\d+)([eE][-+]?\\d+)?");
    private static final Pattern AMOUNT = Pattern.compile("(-?\\d+(?:\\.\\d+)?)([a-z]+)");
    private static final Pattern CLOCK =
        Pattern.compile("(-)?(?:(\\d+)\\.)?(\\d{1,2}):(\\d{1,2})(?::(\\d{1,2})(?:\\.(\\d{1,7}))?)?");
    private static final Pattern SPACED_DATETIME = Pattern.compile("(\\d{4}-\\d{2}-\\d{2}) +(\\d{2}:\\d{2}.*)");

    private KqlText() {
    }

    static long ticks(Duration span) {
        return span.getSeconds() * TICKS_PER_SECOND + span.getNano() / 100;
    }

    static Duration span(long ticks) {
        return Duration.ofSeconds(Math.floorDiv(ticks, TICKS_PER_SECOND), Math.floorMod(ticks, TICKS_PER_SECOND) * 100);
    }

    /** The ticks since 0001-01-01, the point {@code bin()} counts from. */
    static long ticks(Instant instant) {
        return (instant.getEpochSecond() + EPOCH_SECONDS) * TICKS_PER_SECOND + instant.getNano() / 100;
    }

    /** The datetime at {@code ticks}, or null outside the years 1 to 9999. */
    static Instant instant(long ticks) {
        return ticks < 0 || ticks > MAX_TICKS ? null
            : Instant.ofEpochSecond(ticks / TICKS_PER_SECOND - EPOCH_SECONDS, ticks % TICKS_PER_SECOND * 100);
    }

    static Instant parseDateTime(String text) {
        Matcher spaced = SPACED_DATETIME.matcher(text.trim());
        Instant parsed = KqlValues.toDateTime(spaced.matches() ? spaced.group(1) + "T" + spaced.group(2) : text.trim());
        return parsed == null || parsed.isBefore(instant(0)) || parsed.isAfter(instant(MAX_TICKS)) ? null
            : instant(ticks(parsed));
    }

    /** A timespan as {@code 2h} or as {@code [-][d.]hh:mm[:ss[.fffffff]]}, or null. */
    static Duration parseTimespan(String text) {
        Matcher amount = AMOUNT.matcher(text.trim().toLowerCase(Locale.ROOT));
        if (amount.matches()) {
            long unit = unitTicks(amount.group(2));
            return unit == 0 ? null : span(new BigDecimal(amount.group(1)).multiply(BigDecimal.valueOf(unit)));
        }
        Matcher clock = CLOCK.matcher(text.trim());
        if (!clock.matches()) {
            return null;
        }
        long seconds = number(clock.group(3)) * 3600 + number(clock.group(4)) * 60 + number(clock.group(5));
        String fraction = clock.group(6) == null ? "" : clock.group(6);
        long time = seconds * TICKS_PER_SECOND + number(fraction + "0".repeat(7 - fraction.length()));
        BigDecimal days = clock.group(2) == null ? BigDecimal.ZERO : new BigDecimal(clock.group(2));
        BigDecimal ticks = days.multiply(BigDecimal.valueOf(TICKS_PER_DAY)).add(BigDecimal.valueOf(time));
        return span(clock.group(1) == null ? ticks : ticks.negate());
    }

    /** The timespan of {@code ticks}, or null when it is longer than a timespan can be. */
    private static Duration span(BigDecimal ticks) {
        boolean fits = ticks.abs().compareTo(BigDecimal.valueOf(Long.MAX_VALUE)) <= 0;
        return fits ? span(ticks.longValue()) : null;
    }

    private static long number(String digits) {
        return digits == null ? 0 : Long.parseLong(digits);
    }

    private static long unitTicks(String unit) {
        return switch (unit) {
            case "d", "day", "days" -> TICKS_PER_DAY;
            case "h", "hr", "hrs", "hour", "hours" -> 3600 * TICKS_PER_SECOND;
            case "m", "min", "minute", "minutes" -> 60 * TICKS_PER_SECOND;
            case "s", "sec", "second", "seconds" -> TICKS_PER_SECOND;
            case "ms", "milli", "millis", "millisecond", "milliseconds" -> TICKS_PER_SECOND / 1000;
            case "micro", "micros", "microsecond", "microseconds" -> 10;
            case "tick", "ticks" -> 1;
            default -> 0;
        };
    }

    /** {@code value} as {@code type}, as Kusto's {@code to...()} functions convert it. */
    static Object convert(Object value, KqlType type) {
        return switch (type) {
            case STRING -> text(value);
            case BOOL -> KqlValues.toBool(value);
            case LONG -> value instanceof Instant instant ? (Object) ticks(instant)
                : value instanceof Duration span ? (Object) ticks(span) : wholeOf(value);
            case INT -> {
                Long wide = wholeOf(value);
                yield wide == null || wide != wide.intValue() ? null : wide;
            }
            case REAL -> KqlValues.toDouble(numberOf(value));
            case DATETIME -> value instanceof Instant ? value
                : value instanceof String text ? parseDateTime(text) : null;
            case TIMESPAN -> value instanceof Duration ? value
                : value instanceof String text ? parseTimespan(text) : null;
            case DYNAMIC -> value instanceof String text && text.isEmpty() ? null : KqlValues.toDynamic(value);
            case UNKNOWN -> null;
        };
    }

    private static Long wholeOf(Object value) {
        Object number = numberOf(value);
        boolean outOfRange = number instanceof Double real && !(real >= -0x1p63 && real < 0x1p63);
        return outOfRange ? null : KqlValues.toLong(number);
    }

    /** A text that is a number in Kusto, or {@code nan} or an {@code inf}; null for what only Java reads as one. */
    private static Object numberOf(Object value) {
        if (!(value instanceof String text)) {
            return value;
        }
        return switch (text.trim().toLowerCase(Locale.ROOT)) {
            case "nan" -> Double.NaN;
            case "inf", "+inf" -> Double.POSITIVE_INFINITY;
            case "-inf" -> Double.NEGATIVE_INFINITY;
            default -> NUMBER.matcher(text.trim()).matches() ? text : null;
        };
    }

    /** {@code dynamic(...)}, whose JSON may also have its strings in single quotes. */
    static Object parseDynamic(String json) {
        try {
            return LITERALS.readValue(json);
        } catch (JacksonException e) {
            throw KqlException.parse("dynamic(...) holds invalid JSON: " + e.getOriginalMessage());
        }
    }

    /** {@code tostring()}. */
    static String text(Object value) {
        return switch (value) {
            case null -> "";
            case Instant instant -> dateTime(instant, false);
            case Duration span -> timespan(span);
            case Double real -> real(real);
            case Map<?, ?> bag -> write(json(bag));
            case List<?> array -> write(json(array));
            default -> KqlValues.toString(value);
        };
    }

    private static String real(double value) {
        if (Double.isInfinite(value)) {
            return value > 0 ? "Infinity" : "-Infinity";
        }
        if (value == Math.rint(value) && Math.abs(value) < 1e15) {
            return String.valueOf((long) value);
        }
        String text = Double.toString(value);
        int exponent = text.indexOf('E');
        if (exponent < 0) {
            return text;
        }
        String mantissa = text.substring(0, exponent);
        int power = Integer.parseInt(text.substring(exponent + 1));
        return (mantissa.endsWith(".0") ? mantissa.substring(0, mantissa.length() - 2) : mantissa)
            + String.format(Locale.ROOT, "E%s%02d", power < 0 ? "-" : "+", Math.abs(power));
    }

    /** The value a response row carries: datetimes and timespans as text, at any depth of a dynamic value. */
    static Object json(Object value) {
        return switch (value) {
            case null -> null;
            case Instant instant -> dateTime(instant, true);
            case Duration span -> timespan(span);
            case Map<?, ?> bag -> {
                Map<String, Object> out = new LinkedHashMap<>();
                bag.forEach((key, member) -> out.put(String.valueOf(key), json(member)));
                yield out;
            }
            case List<?> array -> {
                List<Object> out = new ArrayList<>(array.size());
                array.forEach(member -> out.add(json(member)));
                yield out;
            }
            default -> value;
        };
    }

    private static String write(Object value) {
        try {
            return MAPPER.writeValueAsString(value);
        } catch (JacksonException e) {
            throw KqlException.semantic("A dynamic value cannot be written as JSON: " + e.getOriginalMessage());
        }
    }

    private static String dateTime(Instant instant, boolean shortest) {
        String text = formatDateTime(instant, "yyyy-MM-dd'T'HH:mm:ss");
        String fraction = String.format(Locale.ROOT, "%07d", instant.getNano() / 100);
        if (shortest) {
            fraction = fraction.replaceAll("0+$", "");
        }
        return text + (fraction.isEmpty() ? "" : "." + fraction) + "Z";
    }

    private static String timespan(Duration span) {
        long ticks = ticks(span);
        long rest = Math.abs(ticks);
        long days = rest / TICKS_PER_DAY;
        long seconds = rest % TICKS_PER_DAY / TICKS_PER_SECOND;
        long fraction = rest % TICKS_PER_SECOND;
        return (ticks < 0 ? "-" : "") + (days == 0 ? "" : days + ".")
            + String.format(Locale.ROOT, "%02d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60)
            + (fraction == 0 ? "" : String.format(Locale.ROOT, ".%07d", fraction));
    }

    /** {@code format_datetime()}: the format elements its page lists, and any other character as it is. */
    static String formatDateTime(Instant instant, String format) {
        OffsetDateTime date = instant.atOffset(ZoneOffset.UTC);
        String fraction = String.format(Locale.ROOT, "%07d", instant.getNano() / 100);
        StringBuilder out = new StringBuilder();
        int i = 0;
        while (i < format.length()) {
            char c = format.charAt(i);
            if (c == '\'') {
                int end = format.indexOf('\'', i + 1);
                if (end < 0) {
                    throw KqlException.semantic("Invalid datetime format '" + format + "'");
                }
                out.append(format, i + 1, end);
                i = end + 1;
                continue;
            }
            int run = 1;
            while (i + run < format.length() && format.charAt(i + run) == c) {
                run++;
            }
            if (run > 2 && "MdHhmst".indexOf(c) >= 0) {
                throw KqlException.semantic("Invalid datetime format '" + format + "'");
            }
            switch (c) {
                case 'y' -> out.append(pad(run <= 2 ? date.getYear() % 100 : date.getYear(), run));
                case 'M' -> out.append(pad(date.getMonthValue(), run));
                case 'd' -> out.append(pad(date.getDayOfMonth(), run));
                case 'H' -> out.append(pad(date.getHour(), run));
                case 'h' -> out.append(pad((date.getHour() + 11) % 12 + 1, run));
                case 'm' -> out.append(pad(date.getMinute(), run));
                case 's' -> out.append(pad(date.getSecond(), run));
                case 'f' -> out.append(fraction, 0, Math.min(run, 7));
                case 'F' -> out.append(fraction.substring(0, Math.min(run, 7)).replaceAll("0+$", ""));
                case 't' -> out.append(date.getHour() < 12 ? "AM" : "PM");
                default -> {
                    if (Character.isLetter(c)) {
                        throw KqlException.semantic("Invalid datetime format '" + format + "'");
                    }
                    out.append(String.valueOf(c).repeat(run));
                }
            }
            i += run;
        }
        return out.toString();
    }

    private static String pad(int value, int width) {
        return String.format(Locale.ROOT, "%0" + width + "d", value);
    }
}
