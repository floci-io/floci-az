package io.floci.az.core.kql;

import io.floci.az.core.kql.Kql.Call;
import io.floci.az.core.kql.Kql.Compiled;
import io.floci.az.core.kql.Kql.Expr;
import io.floci.az.core.kql.Kql.Lit;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

import static io.floci.az.core.kql.KqlType.BOOL;
import static io.floci.az.core.kql.KqlType.DATETIME;
import static io.floci.az.core.kql.KqlType.DYNAMIC;
import static io.floci.az.core.kql.KqlType.INT;
import static io.floci.az.core.kql.KqlType.LONG;
import static io.floci.az.core.kql.KqlType.REAL;
import static io.floci.az.core.kql.KqlType.STRING;
import static io.floci.az.core.kql.KqlType.TIMESPAN;
import static io.floci.az.core.kql.KqlType.UNKNOWN;

/**
 * The scalar functions of a Log Analytics query: the types each takes and answers. The text functions and those on
 * dynamic values run in {@link KqlFunctions}, which Resource Graph uses too; what differs between the two is here.
 */
final class TypedFunctions {

    /** One moment for the whole query, as Kusto defines {@code now()}. */
    private final Instant now;

    TypedFunctions(Instant now) {
        this.now = now;
    }

    Compiled call(Call call, List<Compiled> args) {
        String name = call.name();
        return switch (name) {
            case "tostring", "toint", "tolong", "todouble", "toreal", "tobool", "toboolean", "todatetime", "totimespan",
                 "todynamic", "parse_json" -> {
                arity(call, 1, 1);
                yield TypedExpressions.cast(args.getFirst(),
                    name.equals("parse_json") ? DYNAMIC : KqlType.named(name.substring(2)));
            }
            case "iff", "iif", "case" -> choice(call, args);
            case "coalesce", "min_of", "max_of" -> firstOrBest(call, args);
            case "isnull", "isnotnull" -> {
                arity(call, 1, 1);
                boolean expected = name.equals("isnull");
                yield value(BOOL, args, v -> (v[0] == null) == expected);
            }
            case "isempty", "isnotempty" -> {
                arity(call, 1, 1);
                boolean expected = name.equals("isempty");
                yield value(BOOL, args, v -> KqlValues.isEmpty(v[0]) == expected);
            }
            case "strcat" -> shared(call, STRING, 1, 64, texts(args));
            case "strcat_delim" -> shared(call, STRING, 3, 65, texts(args));
            case "tolower", "toupper" -> shared(call, STRING, 1, 1, texts(args));
            case "strcmp" -> shared(call, LONG, 2, 2, texts(args));
            case "strlen" -> shared(call, LONG, 1, 1, typed(call, args, STRING));
            case "replace_string" -> shared(call, STRING, 3, 3, typed(call, args, STRING, STRING, STRING));
            case "replace_regex" -> {
                arity(call, 3, 3);
                checkPattern(call.args().get(1));
                yield shared(call, STRING, 3, 3, typed(call, args, STRING, STRING, STRING));
            }
            case "trim", "trim_start", "trim_end" -> {
                arity(call, 2, 2);
                checkPattern(call.args().getFirst());
                yield shared(call, STRING, 2, 2, typed(call, args, STRING, STRING));
            }
            case "extract" -> {
                arity(call, 3, 3);
                checkPattern(call.args().getFirst());
                yield shared(call, STRING, 3, 3, typed(call, args, STRING, LONG, STRING));
            }
            case "substring" -> shared(call, STRING, 2, 3, typed(call, args, null, LONG, LONG));
            case "split" -> shared(call, DYNAMIC, 2, 3, typed(call, args, null, STRING, LONG));
            case "indexof" -> indexOf(call, args);
            case "array_length" -> shared(call, LONG, 1, 1, typed(call, args, DYNAMIC));
            case "bag_keys" -> shared(call, DYNAMIC, 1, 1, typed(call, args, DYNAMIC));
            case "pack_array" -> packed(call, 1, args);
            case "pack", "bag_pack" -> {
                if (args.size() % 2 != 0) {
                    throw KqlException.semantic(name + "() takes pairs of a key and a value");
                }
                yield packed(call, 2, args);
            }
            case "now" -> {
                arity(call, 0, 1);
                yield args.isEmpty() ? value(DATETIME, args, v -> now)
                    : strict(DATETIME, typed(call, args, TIMESPAN), v -> plus(now, KqlText.ticks((Duration) v[0])));
            }
            case "ago" -> {
                arity(call, 1, 1);
                yield strict(DATETIME, typed(call, args, TIMESPAN), v -> plus(now, -KqlText.ticks((Duration) v[0])));
            }
            case "bin", "floor" -> bin(call, args);
            case "startofday", "startofweek", "startofmonth", "startofyear", "endofday", "endofweek", "endofmonth",
                 "endofyear" -> edgeOfPeriod(call, args);
            case "hourofday", "dayofmonth", "dayofyear", "monthofyear", "getmonth", "getyear", "dayofweek" ->
                datePart(call, args);
            case "datetime_add" -> {
                arity(call, 3, 3);
                String part = constant(call, 0).toLowerCase(Locale.ROOT);
                checkPart(part);
                yield strict(DATETIME, typed(call, args, STRING, LONG, DATETIME),
                    v -> add(part, (Long) v[1], (Instant) v[2]));
            }
            case "datetime_diff" -> {
                arity(call, 3, 3);
                String part = constant(call, 0).toLowerCase(Locale.ROOT);
                checkPart(part);
                yield strict(LONG, typed(call, args, STRING, DATETIME, DATETIME),
                    v -> boundaries(part, (Instant) v[1]) - boundaries(part, (Instant) v[2]));
            }
            case "format_datetime" -> {
                arity(call, 2, 2);
                String format = constant(call, 1);
                KqlText.formatDateTime(Instant.EPOCH, format);
                yield value(STRING, typed(call, args, DATETIME, STRING),
                    v -> v[0] == null ? "" : KqlText.formatDateTime((Instant) v[0], format));
            }
            case "abs", "round", "ceiling" -> rounded(call, args);
            default -> throw KqlException.semantic("The function '" + name + "' is unknown or not supported");
        };
    }

    private static Compiled value(KqlType type, List<Compiled> args, Function<Object[], Object> function) {
        return TypedExpressions.value(type, row -> {
            Object[] values = new Object[args.size()];
            for (int i = 0; i < values.length; i++) {
                values[i] = args.get(i).value().apply(row);
            }
            return function.apply(values);
        });
    }

    /** As {@link #value}, null when any argument is. */
    private static Compiled strict(KqlType type, List<Compiled> args, Function<Object[], Object> function) {
        return value(type, args, values -> {
            for (Object value : values) {
                if (value == null) {
                    return null;
                }
            }
            return function.apply(values);
        });
    }

    /** A function whose values {@link KqlFunctions} computes; a {@code string} it has no value for is empty. */
    private static Compiled shared(Call call, KqlType type, int least, int most, List<Compiled> args) {
        arity(call, least, most);
        return value(type, args, values -> {
            List<Expr> literals = new ArrayList<>(values.length);
            for (int i = 0; i < values.length; i++) {
                if (values[i] == null && args.get(i).type() == LONG) {
                    return type == STRING ? "" : null;
                }
                literals.add(new Lit(values[i]));
            }
            try {
                Object result = KqlFunctions.call(call.name(), literals, Map.of());
                return result == null && type == STRING ? "" : result;
            } catch (PatternSyntaxException e) {
                throw KqlException.semantic("Invalid regular expression: " + e.getDescription());
            }
        });
    }

    /** {@code pack_array()} and {@code bag_pack()}, which keep a null among the values they pack. */
    private static Compiled packed(Call call, int least, List<Compiled> args) {
        arity(call, least, Integer.MAX_VALUE);
        return value(DYNAMIC, args, values -> KqlFunctions.call(call.name(),
            Arrays.stream(values).<Expr>map(Lit::new).toList(), Map.of()));
    }

    private static void arity(Call call, int least, int most) {
        int given = call.args().size();
        if (given < least || given > most) {
            throw KqlException.semantic(call.name() + "() takes " + least + (most == least ? ""
                : most == Integer.MAX_VALUE ? " or more" : " to " + most) + " arguments but got " + given);
        }
    }

    /** Each argument as the type at its position; null there takes any type, as text. */
    private static List<Compiled> typed(Call call, List<Compiled> args, KqlType... types) {
        List<Compiled> out = new ArrayList<>(args.size());
        for (int i = 0; i < args.size() && i < types.length; i++) {
            out.add(types[i] == null ? TypedExpressions.cast(args.get(i), STRING)
                : types[i] == STRING && args.get(i).type() == DYNAMIC && call.name().equals("strlen")
                    ? TypedExpressions.cast(args.get(i), STRING)
                    : TypedExpressions.as(args.get(i), types[i], call.name() + "()"));
        }
        return out;
    }

    private static List<Compiled> texts(List<Compiled> args) {
        return args.stream().map(arg -> TypedExpressions.cast(arg, STRING)).toList();
    }

    /** Refuses a literal that is no regular expression, also when no row would reach it. */
    static void checkPattern(Expr pattern) {
        if (pattern instanceof Lit lit && lit.value() instanceof String text) {
            try {
                Pattern.compile(text);
            } catch (PatternSyntaxException e) {
                throw KqlException.semantic("Invalid regular expression: " + e.getDescription());
            }
        }
    }

    private static String constant(Call call, int index) {
        if (call.args().get(index) instanceof Lit lit && lit.value() instanceof String text) {
            return text;
        }
        throw KqlException.semantic("Argument " + (index + 1) + " of " + call.name() + "() must be a string literal");
    }

    /** {@code iff()} and {@code case()}: pairs of a predicate and a value, then the value without a match. */
    private static Compiled choice(Call call, List<Compiled> args) {
        if (call.name().equals("case")) {
            if (args.size() < 3 || args.size() % 2 == 0) {
                throw KqlException.semantic("case() takes pairs of a predicate and a value, then a default value");
            }
        } else {
            arity(call, 3, 3);
        }
        List<Compiled> predicates = new ArrayList<>();
        List<Compiled> values = new ArrayList<>();
        for (int i = 0; i + 1 < args.size(); i += 2) {
            predicates.add(TypedExpressions.as(args.get(i), BOOL, call.name() + "()"));
            values.add(args.get(i + 1));
        }
        values.add(args.getLast());
        KqlType type = commonType(call, values);
        List<Compiled> converted = values.stream().map(v -> TypedExpressions.cast(v, type)).toList();
        return TypedExpressions.value(type, row -> {
            for (int i = 0; i < predicates.size(); i++) {
                if (Boolean.TRUE.equals(predicates.get(i).value().apply(row))) {
                    return converted.get(i).value().apply(row);
                }
            }
            return converted.getLast().value().apply(row);
        });
    }

    private static Compiled firstOrBest(Call call, List<Compiled> args) {
        arity(call, 2, 64);
        KqlType type = commonType(call, args);
        boolean coalesce = call.name().equals("coalesce");
        if (!coalesce && type == DYNAMIC) {
            throw KqlException.semantic(call.name() + "() does not take dynamic values. Try adding explicit casts");
        }
        List<Compiled> converted = args.stream().map(arg -> TypedExpressions.cast(arg, type)).toList();
        return value(type, converted, values -> {
            Object best = null;
            for (Object value : values) {
                if (coalesce && !KqlValues.isEmpty(value)) {
                    return value;
                }
                if (!coalesce && value != null && (best == null
                        || KqlValues.compare(value, best) * (call.name().equals("max_of") ? 1 : -1) > 0)) {
                    best = value;
                }
            }
            return best == null && type == STRING ? "" : best;
        });
    }

    private static KqlType commonType(Call call, List<Compiled> values) {
        KqlType type = TypedExpressions.common(values);
        if (type == null) {
            throw KqlException.semantic("The values of " + call.name()
                + "() must be of one type. Try adding explicit casts");
        }
        return type;
    }

    private static Compiled indexOf(Call call, List<Compiled> args) {
        List<Compiled> typed = typed(call, args, null, null, LONG);
        Compiled index = shared(call, LONG, 2, 3, typed);
        if (args.size() < 3) {
            return index;
        }
        return TypedExpressions.value(LONG, row -> {
            if (typed.getLast().value().apply(row) instanceof Long start && start < 0) {
                throw KqlException.semantic("indexof() from a negative start is not supported");
            }
            return index.value().apply(row);
        });
    }

    /** Rounds down to a multiple of the second argument; datetimes count from 0001-01-01. */
    private static Compiled bin(Call call, List<Compiled> args) {
        arity(call, 2, 2);
        Compiled value = args.get(0);
        Compiled size = args.get(1);
        KqlType sizeType = size.type();
        KqlType type = value.type() == UNKNOWN || value.inferred() && value.type() == STRING
            ? (sizeType == TIMESPAN ? DATETIME : sizeType) : value.type();
        if (type.numeric() && (sizeType.numeric() || sizeType == UNKNOWN)) {
            KqlType widest = type == REAL || sizeType == REAL ? REAL : type == LONG || sizeType == LONG ? LONG : INT;
            List<Compiled> numbers = List.of(TypedExpressions.cast(value, widest), TypedExpressions.cast(size, widest));
            return strict(widest, numbers, v -> {
                if (widest == REAL) {
                    double to = (Double) v[1];
                    return to > 0 ? (Object) (Math.floor((Double) v[0] / to) * to) : null;
                }
                long to = (Long) v[1];
                return to > 0 ? (Object) (Math.floorDiv((Long) v[0], to) * to) : null;
            });
        }
        if ((type != DATETIME && type != TIMESPAN) || (sizeType != TIMESPAN && sizeType != UNKNOWN)) {
            throw KqlException.semantic(call.name() + "() does not take values of types " + value.type().label()
                + " and " + sizeType.label() + ". Try adding explicit casts");
        }
        return strict(type, List.of(TypedExpressions.cast(value, type), TypedExpressions.cast(size, TIMESPAN)), v -> {
            long to = KqlText.ticks((Duration) v[1]);
            if (to <= 0) {
                return null;
            }
            return v[0] instanceof Instant instant
                ? KqlText.instant(Math.floorDiv(KqlText.ticks(instant), to) * to)
                : KqlText.span(Math.floorDiv(KqlText.ticks((Duration) v[0]), to) * to);
        });
    }

    private static Compiled rounded(Call call, List<Compiled> args) {
        arity(call, 1, call.name().equals("round") ? 2 : 1);
        Compiled number = args.getFirst();
        if (call.name().equals("abs") && number.type() == TIMESPAN) {
            return strict(TIMESPAN, args, v -> ((Duration) v[0]).abs());
        }
        if (!number.type().numeric()) {
            number = TypedExpressions.as(number, REAL, call.name() + "()");
        }
        KqlType type = call.name().equals("abs") && number.type() == INT ? LONG : number.type();
        List<Compiled> typed = args.size() == 1 ? List.of(number)
            : List.of(number, TypedExpressions.as(args.get(1), LONG, "round()"));
        return strict(type, typed, v -> {
            if (call.name().equals("abs")) {
                return v[0] instanceof Long whole ? (Object) Math.abs(whole) : (Object) Math.abs((Double) v[0]);
            }
            if (!(v[0] instanceof Double real) || real.isNaN() || real.isInfinite()) {
                return v[0];
            }
            if (call.name().equals("ceiling")) {
                return Math.ceil(real);
            }
            int digits = v.length > 1 ? (int) Math.clamp((Long) v[1], -400, 400) : 0;
            return BigDecimal.valueOf(real).setScale(digits, RoundingMode.HALF_UP).doubleValue();
        });
    }

    private static Instant plus(Instant instant, long ticks) {
        return KqlText.instant(KqlText.ticks(instant) + ticks);
    }

    private static Compiled datePart(Call call, List<Compiled> args) {
        arity(call, 1, 1);
        List<Compiled> date = typed(call, args, DATETIME);
        if (call.name().equals("dayofweek")) {
            return strict(TIMESPAN, date, v -> Duration.ofDays(utc(v[0]).getDayOfWeek().getValue() % 7));
        }
        return strict(INT, date, v -> (long) switch (call.name()) {
            case "hourofday" -> utc(v[0]).getHour();
            case "dayofmonth" -> utc(v[0]).getDayOfMonth();
            case "dayofyear" -> utc(v[0]).getDayOfYear();
            case "getyear" -> utc(v[0]).getYear();
            default -> utc(v[0]).getMonthValue();
        });
    }

    private static OffsetDateTime utc(Object instant) {
        return ((Instant) instant).atOffset(ZoneOffset.UTC);
    }

    /** {@code startofday()} to {@code endofyear()}: the end is the last tick before the next period starts. */
    private static Compiled edgeOfPeriod(Call call, List<Compiled> args) {
        arity(call, 1, 2);
        boolean end = call.name().startsWith("end");
        String period = call.name().substring(end ? "endof".length() : "startof".length());
        return strict(DATETIME, typed(call, args, DATETIME, LONG), v -> {
            long offset = (v.length > 1 ? (Long) v[1] : 0) + (end ? 1 : 0);
            OffsetDateTime day = utc(v[0]).truncatedTo(ChronoUnit.DAYS);
            OffsetDateTime edge = switch (period) {
                case "day" -> day.plusDays(offset);
                case "week" -> day.minusDays(day.getDayOfWeek().getValue() % 7).plusWeeks(offset);
                case "month" -> day.withDayOfMonth(1).plusMonths(offset);
                default -> day.withDayOfYear(1).plusYears(offset);
            };
            return plus(edge.toInstant(), end ? -1 : 0);
        });
    }

    private static void checkPart(String part) {
        boundaries(part, Instant.EPOCH);
    }

    private static Instant add(String part, long amount, Instant instant) {
        OffsetDateTime date = utc(instant);
        OffsetDateTime moved = switch (part) {
            case "year" -> date.plusYears(amount);
            case "quarter" -> date.plusMonths(amount * 3);
            case "month" -> date.plusMonths(amount);
            case "week" -> date.plusWeeks(amount);
            case "day" -> date.plusDays(amount);
            case "hour" -> date.plusHours(amount);
            case "minute" -> date.plusMinutes(amount);
            case "second" -> date.plusSeconds(amount);
            case "millisecond" -> date.plus(amount, ChronoUnit.MILLIS);
            case "microsecond" -> date.plus(amount, ChronoUnit.MICROS);
            default -> date.plusNanos(amount);
        };
        return plus(moved.toInstant(), 0);
    }

    /** How many starts of {@code part} lie before {@code instant}: {@code datetime_diff()} counts those between two. */
    private static long boundaries(String part, Instant instant) {
        OffsetDateTime date = utc(instant);
        long ticks = KqlText.ticks(instant);
        long second = KqlText.TICKS_PER_SECOND;
        return switch (part) {
            case "year" -> date.getYear();
            case "quarter" -> date.getYear() * 4L + (date.getMonthValue() - 1) / 3;
            case "month" -> date.getYear() * 12L + date.getMonthValue();
            case "week" -> Math.floorDiv(date.toLocalDate().toEpochDay() + 4, 7);
            case "day" -> ticks / (86_400 * second);
            case "hour" -> ticks / (3_600 * second);
            case "minute" -> ticks / (60 * second);
            case "second" -> ticks / second;
            case "millisecond" -> ticks / (second / 1_000);
            case "microsecond" -> ticks / 10;
            case "nanosecond" -> ticks * 100;
            default -> throw KqlException.semantic("'" + part
                + "' is not a period of datetime_add() or datetime_diff()");
        };
    }
}
