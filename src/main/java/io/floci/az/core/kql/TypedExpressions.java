package io.floci.az.core.kql;

import io.floci.az.core.kql.Kql.Bin;
import io.floci.az.core.kql.Kql.Call;
import io.floci.az.core.kql.Kql.Col;
import io.floci.az.core.kql.Kql.Compiled;
import io.floci.az.core.kql.Kql.Expr;
import io.floci.az.core.kql.Kql.In;
import io.floci.az.core.kql.Kql.Index;
import io.floci.az.core.kql.Kql.Lit;
import io.floci.az.core.kql.Kql.Member;
import io.floci.az.core.kql.Kql.Neg;
import io.floci.az.core.kql.Kql.Not;
import io.floci.az.core.kql.KqlTable.Column;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.BinaryOperator;
import java.util.function.Function;
import java.util.regex.Pattern;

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
 * Types the expressions of a Log Analytics query as Kusto does before it runs one, and gives each its value for a row:
 * the promotion of numbers, the null rules, and an error for operands an operator does not take. Where the type of a
 * column was only read from the data, the column converts to what the query uses it as instead of failing it.
 */
final class TypedExpressions {

    /**
     * The columns an expression sees.
     *
     * @param open       whether a name that is not listed is a column without values rather than an error
     * @param aggregates types an aggregation function, or null outside {@code summarize}
     */
    record Scope(List<Column> columns, boolean open, Function<Call, Compiled> aggregates) {

        Scope(List<Column> columns, boolean open) {
            this(columns, open, null);
        }

        /** The column {@code name}, or null in an open scope without it. Names are case-sensitive in Kusto. */
        Column find(String name) {
            for (Column column : columns) {
                if (column.name().equals(name)) {
                    return column;
                }
            }
            for (Column column : columns) {
                if (column.name().equalsIgnoreCase(name)) {
                    throw KqlException.semantic("Failed to resolve column or scalar expression named '" + name
                        + "'. Did you mean '" + column.name() + "'?");
                }
            }
            if (!open) {
                throw KqlException.semantic("Failed to resolve column or scalar expression named '" + name + "'");
            }
            return null;
        }
    }

    private static final Pattern TERM_CHARACTER = Pattern.compile("[\\p{L}\\p{N}]");

    /** How deep an expression may be: a chain of operators such as {@code a or b or c} is one level deeper for each. */
    private static final int MAX_DEPTH = 500;

    private final TypedFunctions functions;
    private int depth;

    TypedExpressions(Instant now) {
        this.functions = new TypedFunctions(now);
    }

    static Compiled value(KqlType type, Function<Map<String, Object>, Object> value) {
        return new Compiled(type, false, value);
    }

    /** The literal {@code dynamic(...)}, which stays dynamic whatever it holds. */
    static Compiled dynamic(Object literal) {
        Object value = KqlValues.normalize(literal);
        return value(DYNAMIC, row -> value);
    }

    static Compiled column(Column column) {
        String name = column.name();
        return new Compiled(column.type(), column.inferred(), row -> row.get(name));
    }

    /** Types {@code expr}, which must yield a {@code bool}. */
    Compiled predicate(Expr expr, Scope scope, String where) {
        return as(bind(expr, scope), BOOL, where);
    }

    Compiled bind(Expr expr, Scope scope) {
        if (depth == MAX_DEPTH) {
            throw KqlException.semantic("The query is too complex: an expression is more than " + MAX_DEPTH
                + " operators deep");
        }
        depth++;
        try {
            return typed(expr, scope);
        } finally {
            depth--;
        }
    }

    private Compiled typed(Expr expr, Scope scope) {
        return switch (expr) {
            case Lit lit -> literal(lit.value());
            case Col col -> {
                Column column = scope.find(col.path().getFirst());
                Compiled value = column == null ? value(UNKNOWN, row -> null) : column(column);
                for (String property : col.path().subList(1, col.path().size())) {
                    value = member(value, property);
                }
                yield value;
            }
            case Member member -> member(bind(member.target(), scope), member.name());
            case Index index -> index(bind(index.target(), scope), bind(index.index(), scope));
            case Neg neg -> negate(bind(neg.expr(), scope));
            case Not not -> {
                Compiled operand = predicate(not.expr(), scope, "not()");
                yield value(BOOL, row -> operand.value().apply(row) instanceof Boolean b ? !b : null);
            }
            case In in -> in(in, scope);
            case Bin bin -> binary(bin, scope);
            case Call call -> call(call, scope);
            case Compiled compiled -> compiled;
        };
    }

    private Compiled call(Call call, Scope scope) {
        if (KqlEngine.AGGREGATES.contains(call.name())) {
            if (scope.aggregates() == null) {
                throw KqlException.semantic("The aggregation function '" + call.name()
                    + "' is only allowed in summarize, and not inside another one");
            }
            return scope.aggregates().apply(call);
        }
        List<Compiled> args = new ArrayList<>(call.args().size());
        for (Expr arg : call.args()) {
            args.add(bind(arg, scope));
        }
        return functions.call(call, args);
    }

    private static Compiled literal(Object literal) {
        Object value = KqlValues.normalize(literal);
        KqlType type = switch (value) {
            case null -> DYNAMIC;
            case String ignored -> STRING;
            case Long ignored -> LONG;
            case Double ignored -> REAL;
            case Boolean ignored -> BOOL;
            case Instant ignored -> DATETIME;
            case Duration ignored -> TIMESPAN;
            default -> DYNAMIC;
        };
        return value(type, row -> value);
    }

    private static Compiled member(Compiled target, String name) {
        Compiled bag = as(target, DYNAMIC, "The property '" + name + "'");
        return value(DYNAMIC, row -> KqlValues.property(bag.value().apply(row), name));
    }

    private static Compiled index(Compiled target, Compiled index) {
        Compiled container = as(target, DYNAMIC, "An index");
        return value(DYNAMIC, row -> KqlValues.element(container.value().apply(row), index.value().apply(row)));
    }

    private static Compiled negate(Compiled operand) {
        if (operand.type() == TIMESPAN) {
            return value(TIMESPAN, row -> operand.value().apply(row) instanceof Duration span ? span.negated() : null);
        }
        if (!operand.type().numeric() && operand.type() != UNKNOWN) {
            throw KqlException.semantic("Unary minus does not take a value of type " + operand.type().label());
        }
        return value(operand.type() == INT ? LONG : operand.type(), row -> switch (operand.value().apply(row)) {
            case Long number -> -number;
            case Double number -> -number;
            case null, default -> null;
        });
    }

    /** {@code value} as {@code type}, or a semantic error naming {@code where} when Kusto would ask for a cast. */
    static Compiled as(Compiled value, KqlType type, String where) {
        if (value.type() == type) {
            return value;
        }
        boolean promoted = value.type().numeric() && (type == REAL || (type == LONG && value.type() == INT));
        if (!promoted && value.type() != UNKNOWN && !value.inferred()) {
            throw KqlException.semantic(where + " expects a value of type " + type.label() + " but got "
                + value.type().label() + ". Try adding an explicit cast");
        }
        return cast(value, type);
    }

    static Compiled cast(Compiled value, KqlType type) {
        return value.type() == type && type != STRING ? value
            : value(type, row -> KqlText.convert(value.value().apply(row), type));
    }

    /**
     * The type all of {@code values} share, after the promotion of numbers, or null when there is none. Types read
     * from the data give way to the others, without cutting the fraction of a number.
     */
    static KqlType common(List<Compiled> values) {
        KqlType declared = common(values, false);
        if (declared == INT || declared == LONG) {
            boolean fraction = values.stream().anyMatch(value -> value.inferred() && value.type() != INT
                && value.type() != LONG && value.type() != UNKNOWN);
            return fraction ? REAL : values.stream().anyMatch(Compiled::inferred) ? LONG : declared;
        }
        if (declared != UNKNOWN) {
            return declared;
        }
        KqlType guessed = common(values, true);
        return guessed == null ? STRING : guessed;
    }

    private static KqlType common(List<Compiled> values, boolean inferred) {
        KqlType common = UNKNOWN;
        for (Compiled value : values) {
            KqlType type = value.type();
            if (value.inferred() != inferred || type == UNKNOWN || type == common) {
                continue;
            }
            if (common == UNKNOWN) {
                common = type;
            } else if (common.numeric() && type.numeric()) {
                common = common == REAL || type == REAL ? REAL : LONG;
            } else {
                return null;
            }
        }
        return common;
    }

    private static KqlException incomparable(Compiled left, Compiled right) {
        return KqlException.semantic("Cannot compare values of types " + left.type().label() + " and "
            + right.type().label() + ". Try adding explicit casts");
    }

    private Compiled binary(Bin bin, Scope scope) {
        if (bin.op().equals("and") || bin.op().equals("or")) {
            return logical(bin.op().equals("or"), predicate(bin.left(), scope, "'" + bin.op() + "'"),
                predicate(bin.right(), scope, "'" + bin.op() + "'"));
        }
        if (bin.op().equals("matches regex")) {
            TypedFunctions.checkPattern(bin.right());
        }
        Compiled left = bind(bin.left(), scope);
        Compiled right = bind(bin.right(), scope);
        return switch (bin.op()) {
            case Kql.RANGE_END -> left.type() == DATETIME && right.type() == TIMESPAN
                ? arithmetic("+", left, right) : right;
            case "==", "!=" -> equality(bin.op().equals("!="), left, right);
            case "<", "<=", ">", ">=" -> ordering(bin.op(), left, right);
            case "+", "-", "*", "/", "%" -> arithmetic(bin.op(), left, right);
            default -> text(bin.op(), left, right);
        };
    }

    /** Three-valued: {@code false and null} is false, {@code true or null} is true, and null decides nothing else. */
    private static Compiled logical(boolean deciding, Compiled left, Compiled right) {
        return value(BOOL, row -> {
            Object l = left.value().apply(row);
            if (l instanceof Boolean b && b == deciding) {
                return deciding;
            }
            Object r = right.value().apply(row);
            if (r instanceof Boolean b && b == deciding) {
                return deciding;
            }
            return l == null || r == null ? null : !deciding;
        });
    }

    private static Compiled equality(boolean negated, Compiled left, Compiled right) {
        BinaryOperator<Object> equal;
        Compiled l = left;
        Compiled r = right;
        if (left.type() == DYNAMIC || right.type() == DYNAMIC) {
            KqlType other = left.type() == DYNAMIC ? right.type() : left.type();
            if (other == DYNAMIC || other == DATETIME || other == TIMESPAN) {
                throw incomparable(left, right);
            }
            equal = TypedExpressions::sameKindAndValue;
        } else {
            KqlType type = comparable(left, right);
            l = cast(left, type);
            r = cast(right, type);
            equal = (a, b) -> KqlValues.equal(a, b, false);
        }
        Function<Map<String, Object>, Object> x = l.value();
        Function<Map<String, Object>, Object> y = r.value();
        return value(BOOL, row -> {
            Object a = x.apply(row);
            Object b = y.apply(row);
            return a == null && b == null ? null : negated != (a != null && b != null && (Boolean) equal.apply(a, b));
        });
    }

    /** A value inside a dynamic equals a scalar of its own kind: {@code "5"} is not 5. */
    private static boolean sameKindAndValue(Object a, Object b) {
        boolean sameKind = a instanceof Number ? b instanceof Number : a.getClass() == b.getClass();
        return sameKind && KqlValues.equal(a, b, false);
    }

    private static KqlType comparable(Compiled left, Compiled right) {
        KqlType type = left.type() == right.type() ? left.type() : common(List.of(left, right));
        boolean datetimeAndText = (left.type() == DATETIME && right.type() == STRING)
            || (left.type() == STRING && right.type() == DATETIME);
        if (datetimeAndText && (left.inferred() || right.inferred())) {
            return DATETIME;
        }
        if (type == null) {
            throw incomparable(left, right);
        }
        return type;
    }

    private static Compiled ordering(String op, Compiled left, Compiled right) {
        KqlType type;
        if (left.type() == DYNAMIC || right.type() == DYNAMIC) {
            type = left.type() == DYNAMIC ? right.type() : left.type();
            if (!type.numeric() && type != UNKNOWN) {
                throw incomparable(left, right);
            }
        } else {
            type = comparable(left, right);
            if (type == STRING || type == BOOL) {
                throw KqlException.semantic("Cannot compare values of types " + left.type().label() + " and "
                    + right.type().label() + " with '" + op + "'"
                    + (type == STRING ? ". Use strcmp() to order strings" : ""));
            }
        }
        Function<Map<String, Object>, Object> x = left.type() == DYNAMIC ? left.value() : cast(left, type).value();
        Function<Map<String, Object>, Object> y = right.type() == DYNAMIC ? right.value() : cast(right, type).value();
        boolean numeric = type.numeric() || type == UNKNOWN;
        return value(BOOL, row -> {
            Object a = x.apply(row);
            Object b = y.apply(row);
            if (a == null || b == null || (numeric && !(a instanceof Number && b instanceof Number))) {
                return null;
            }
            if (a instanceof Double || b instanceof Double) {
                double m = ((Number) a).doubleValue();
                double n = ((Number) b).doubleValue();
                return switch (op) {
                    case "<" -> m < n;
                    case "<=" -> m <= n;
                    case ">" -> m > n;
                    default -> m >= n;
                };
            }
            int order = KqlValues.compare(a, b);
            return switch (op) {
                case "<" -> order < 0;
                case "<=" -> order <= 0;
                case ">" -> order > 0;
                default -> order >= 0;
            };
        });
    }

    /** An {@code or} of equalities, and {@code !in} an {@code and} of inequalities: null when only nulls could match. */
    private Compiled in(In in, Scope scope) {
        Compiled left = bind(in.expr(), scope);
        List<Compiled> matches = new ArrayList<>();
        for (Expr option : in.options()) {
            Compiled candidate = bind(option, scope);
            if (candidate.type() == DYNAMIC) {
                matches.add(value(BOOL, row -> contains(candidate.value().apply(row), left.value().apply(row),
                    in.ignoreCase())));
            } else {
                matches.add(in.ignoreCase() ? text("=~", left, candidate) : equality(false, left, candidate));
            }
        }
        return value(BOOL, row -> {
            Boolean found = false;
            for (Compiled match : matches) {
                Object matched = match.value().apply(row);
                if (Boolean.TRUE.equals(matched)) {
                    return !in.negated();
                }
                found = matched == null ? null : found;
            }
            return found == null ? null : in.negated();
        });
    }

    /**
     * Whether the dynamic {@code options}, a single value or an array, also in the arrays within it, hold
     * {@code value}; null when both are null.
     */
    private static Boolean contains(Object options, Object value, boolean ignoreCase) {
        boolean bothNull = false;
        for (Object option : options instanceof List<?> list ? list : Collections.singletonList(options)) {
            if (option instanceof List<?>) {
                Boolean held = contains(option, value, ignoreCase);
                if (Boolean.TRUE.equals(held)) {
                    return true;
                }
                bothNull |= held == null;
                continue;
            }
            Object candidate = KqlValues.normalize(option);
            bothNull |= candidate == null && value == null;
            if (candidate != null && value != null && (sameKindAndValue(candidate, value)
                    || (ignoreCase && candidate instanceof String text && value instanceof String other
                        && text.equalsIgnoreCase(other)))) {
                return true;
            }
        }
        return bothNull ? null : false;
    }

    /** The string operators, over the text of a {@code string} or a {@code dynamic}. */
    private static Compiled text(String op, Compiled left, Compiled right) {
        Compiled source = textOf(left, op);
        Compiled search = textOf(right, op);
        return value(BOOL, row -> {
            String text = (String) source.value().apply(row);
            String sought = (String) search.value().apply(row);
            return switch (op) {
                case "=~" -> text.equalsIgnoreCase(sought);
                case "!~" -> !text.equalsIgnoreCase(sought);
                case "has" -> hasTerm(lower(text), lower(sought), true, true);
                case "has_cs" -> hasTerm(text, sought, true, true);
                case "hasprefix" -> hasTerm(lower(text), lower(sought), true, false);
                case "hasprefix_cs" -> hasTerm(text, sought, true, false);
                case "hassuffix" -> hasTerm(lower(text), lower(sought), false, true);
                case "hassuffix_cs" -> hasTerm(text, sought, false, true);
                default -> KqlEngine.eval(new Bin(op, new Lit(text), new Lit(sought)), row);
            };
        });
    }

    private static String lower(String text) {
        return text.toLowerCase(Locale.ROOT);
    }

    private static Compiled textOf(Compiled value, String op) {
        return value.type() == DYNAMIC ? cast(value, STRING) : as(value, STRING, "'" + op + "'");
    }

    /** Whether {@code sought} stands in {@code text} between characters that are no letters or digits. */
    private static boolean hasTerm(String text, String sought, boolean startsTerm, boolean endsTerm) {
        if (sought.isEmpty()) {
            return false;
        }
        for (int at = text.indexOf(sought); at >= 0; at = text.indexOf(sought, at + 1)) {
            int end = at + sought.length();
            if ((!startsTerm || at == 0 || !termCharacter(text, at - 1))
                    && (!endsTerm || end == text.length() || !termCharacter(text, end))) {
                return true;
            }
        }
        return false;
    }

    private static boolean termCharacter(String text, int index) {
        return TERM_CHARACTER.matcher(text.substring(index, index + 1)).matches();
    }

    private static Compiled arithmetic(String op, Compiled first, Compiled second) {
        Compiled left = first.inferred() && first.type() == STRING ? cast(first, operandType(second)) : first;
        Compiled right = second.inferred() && second.type() == STRING ? cast(second, operandType(first)) : second;
        KqlType type = resultType(op, left.type(), right.type());
        if (type == null) {
            boolean strings = first.type() == STRING || second.type() == STRING;
            throw KqlException.semantic("The operator '" + op + "' does not take values of types "
                + first.type().label() + " and " + second.type().label()
                + (strings ? ". Use strcat() to join strings" : ". Try adding explicit casts"));
        }
        return value(type, row -> {
            Object a = left.value().apply(row);
            Object b = right.value().apply(row);
            return a == null || b == null ? null : compute(op, type, a, b);
        });
    }

    private static KqlType operandType(Compiled other) {
        return other.type() == DATETIME || other.type() == TIMESPAN || other.type() == LONG ? other.type() : REAL;
    }

    private static KqlType resultType(String op, KqlType left, KqlType right) {
        if (left == UNKNOWN || right == UNKNOWN) {
            KqlType other = left == UNKNOWN ? right : left;
            return switch (other) {
                case INT, LONG -> LONG;
                case REAL -> REAL;
                case STRING, DYNAMIC -> null;
                default -> UNKNOWN;
            };
        }
        if (left.numeric() && right.numeric()) {
            return left == REAL || right == REAL ? REAL : LONG;
        }
        boolean spans = left == TIMESPAN && right == TIMESPAN;
        return switch (op) {
            case "+" -> spans ? TIMESPAN : (left == DATETIME && right == TIMESPAN)
                || (left == TIMESPAN && right == DATETIME) ? DATETIME : null;
            case "-" -> spans || (left == DATETIME && right == DATETIME) ? TIMESPAN
                : left == DATETIME && right == TIMESPAN ? DATETIME : null;
            case "*" -> (left == TIMESPAN && right.numeric()) || (left.numeric() && right == TIMESPAN)
                ? TIMESPAN : null;
            case "/" -> spans ? REAL : left == TIMESPAN && right.numeric() ? TIMESPAN : null;
            default -> spans ? TIMESPAN : null;
        };
    }

    private static Object compute(String op, KqlType type, Object a, Object b) {
        if (a instanceof Number x && b instanceof Number y) {
            return type == LONG ? (Object) longs(op, x.longValue(), y.longValue())
                : (Object) reals(op, x.doubleValue(), y.doubleValue());
        }
        if (type == REAL) {
            return (double) ticksOf(a) / ticksOf(b);
        }
        if (type == TIMESPAN && (a instanceof Number || b instanceof Number)) {
            double ticks = reals(op, a instanceof Number x ? x.doubleValue() : ticksOf(a),
                b instanceof Number y ? y.doubleValue() : ticksOf(b));
            return Double.isFinite(ticks) ? KqlText.span(Math.round(ticks)) : null;
        }
        Long ticks = longs(op, ticksOf(a), ticksOf(b));
        return ticks == null ? null : type == TIMESPAN ? KqlText.span(ticks) : KqlText.instant(ticks);
    }

    private static long ticksOf(Object value) {
        return value instanceof Instant instant ? KqlText.ticks(instant) : KqlText.ticks((Duration) value);
    }

    private static Long longs(String op, long a, long b) {
        return switch (op) {
            case "+" -> a + b;
            case "-" -> a - b;
            case "*" -> a * b;
            case "/" -> b == 0 ? null : (Long) (a / b);
            default -> b == 0 ? null : (Long) Math.floorMod(a, Math.abs(b));
        };
    }

    private static double reals(String op, double a, double b) {
        return switch (op) {
            case "+" -> a + b;
            case "-" -> a - b;
            case "*" -> a * b;
            case "/" -> a / b;
            default -> {
                double rest = a % b;
                yield rest < 0 ? rest + Math.abs(b) : rest;
            }
        };
    }
}
