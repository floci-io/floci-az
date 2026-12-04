package io.floci.az.services.iothub.routing;

import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * A route's {@code condition}, in the IoT Hub routing query syntax (Learn, "IoT Hub message routing query syntax", and
 * the operators and functions of "IoT Hub query language"):
 * <ul>
 *   <li>{@code $name} is a system property by its routing keyword ({@code $contentType}, {@code $connectionDeviceId},
 *       {@code $dt-subject}). When the message has none of that name, the application property named {@code $name}
 *       is read: "If an application property name begins with $, then IoT Hub first searches for it in the system
 *       properties, and if it's not found then searches for it in the application properties."</li>
 *   <li>A bare name is an application property. Names are matched ignoring case.</li>
 *   <li>{@code $body.a.b[0]} reads the JSON body; {@code $body} alone and a body that cannot be queried are
 *       undefined.</li>
 *   <li>{@code $twin...} is undefined: floci-az has no device twins. {@code topic_matches(...)} is undefined too: it
 *       reads MQTT 5 topics, and devices connect with MQTT 3.1.1.</li>
 *   <li>Operators: {@code AND OR NOT}, {@code = != <> < > <= >=}, {@code + - * / %}. Literals: strings in single or
 *       double quotes, numbers (decimal or {@code 0x} hex), {@code true}, {@code false}, {@code null},
 *       {@code undefined}, and arrays {@code [c, ...]}. Keywords and function names ignore case.</li>
 * </ul>
 *
 * <p>Evaluation is three-valued, as the query language's is: a comparison or operation on undefined or on values of
 * different types is undefined, and the route matches only when the condition is Boolean {@code true}: "If the
 * expression evaluates to a null or undefined value, it's treated as a Boolean false value". Learn does not say
 * whether string comparison ignores case; it is ordinal here.
 */
public final class RouteCondition {

    /** The condition of a route that sends none: "If no condition is provided, it evaluates to true by default." */
    public static final RouteCondition ALWAYS = new RouteCondition(new Literal(Boolean.TRUE));

    /** A value no property holds. */
    enum Undefined { VALUE }

    /** JSON {@code null}, kept apart from Java's null. */
    enum Null { VALUE }

    private final Node root;

    private RouteCondition(Node root) {
        this.root = root;
    }

    /** {@code condition} parsed; null or blank is {@link #ALWAYS}. */
    public static RouteCondition parse(String condition) throws InvalidCondition {
        if (condition == null || condition.isBlank()) {
            return ALWAYS;
        }
        return new RouteCondition(new Parser(condition).parseAll());
    }

    /** Whether the condition is Boolean {@code true} for {@code message}. */
    public boolean matches(RoutingMessage message) {
        return Boolean.TRUE.equals(root.evaluate(message));
    }

    /** A condition that is not in the routing query syntax: "The query syntax must be correct for the route to be saved". */
    public static final class InvalidCondition extends Exception {
        InvalidCondition(String message) {
            super(message);
        }
    }

    // ── Syntax tree ──────────────────────────────────────────────────────────

    private interface Node {
        Object evaluate(RoutingMessage message);
    }

    private record Literal(Object value) implements Node {
        @Override
        public Object evaluate(RoutingMessage message) {
            return value;
        }
    }

    private record ArrayLiteral(List<Node> items) implements Node {
        @Override
        public Object evaluate(RoutingMessage message) {
            List<Object> values = new ArrayList<>();
            items.forEach(item -> values.add(item.evaluate(message)));
            return values;
        }
    }

    private record SystemProperty(String keyword) implements Node {
        @Override
        public Object evaluate(RoutingMessage message) {
            String value = message.systemProperty(keyword);
            if (value == null) {
                value = message.applicationProperty("$" + keyword);
            }
            return value == null ? Undefined.VALUE : value;
        }
    }

    private record ApplicationProperty(String name) implements Node {
        @Override
        public Object evaluate(RoutingMessage message) {
            String value = message.applicationProperty(name);
            return value == null ? Undefined.VALUE : value;
        }
    }

    /** A step of a body path: a member name, or an array index. */
    private record Step(String member, int index) {
    }

    private record BodyPath(List<Step> steps) implements Node {
        @Override
        public Object evaluate(RoutingMessage message) {
            Optional<JsonNode> body = message.body();
            if (body.isEmpty() || steps.isEmpty()) {
                return Undefined.VALUE;
            }
            JsonNode node = body.get();
            for (Step step : steps) {
                node = step.member() != null ? (node.isObject() ? node.get(step.member()) : null)
                        : (node.isArray() ? node.get(step.index()) : null);
                if (node == null) {
                    return Undefined.VALUE;
                }
            }
            return fromJson(node);
        }
    }

    private record Not(Node operand) implements Node {
        @Override
        public Object evaluate(RoutingMessage message) {
            return operand.evaluate(message) instanceof Boolean value ? !value : Undefined.VALUE;
        }
    }

    private record And(Node left, Node right) implements Node {
        @Override
        public Object evaluate(RoutingMessage message) {
            Object a = left.evaluate(message);
            if (Boolean.FALSE.equals(a)) {
                return false;
            }
            Object b = right.evaluate(message);
            if (Boolean.FALSE.equals(b)) {
                return false;
            }
            return Boolean.TRUE.equals(a) && Boolean.TRUE.equals(b) ? true : Undefined.VALUE;
        }
    }

    private record Or(Node left, Node right) implements Node {
        @Override
        public Object evaluate(RoutingMessage message) {
            Object a = left.evaluate(message);
            if (Boolean.TRUE.equals(a)) {
                return true;
            }
            Object b = right.evaluate(message);
            if (Boolean.TRUE.equals(b)) {
                return true;
            }
            return Boolean.FALSE.equals(a) && Boolean.FALSE.equals(b) ? false : Undefined.VALUE;
        }
    }

    private record Comparison(String operator, Node left, Node right) implements Node {
        @Override
        public Object evaluate(RoutingMessage message) {
            return compare(operator, left.evaluate(message), right.evaluate(message));
        }
    }

    private record Arithmetic(char operator, Node left, Node right) implements Node {
        @Override
        public Object evaluate(RoutingMessage message) {
            if (!(left.evaluate(message) instanceof Double a) || !(right.evaluate(message) instanceof Double b)) {
                return Undefined.VALUE;
            }
            return switch (operator) {
                case '+' -> finite(a + b);
                case '-' -> finite(a - b);
                case '*' -> finite(a * b);
                case '/' -> b == 0 ? Undefined.VALUE : finite(a / b);
                default -> b == 0 ? Undefined.VALUE : finite(a % b);
            };
        }
    }

    private record Negate(Node operand) implements Node {
        @Override
        public Object evaluate(RoutingMessage message) {
            return operand.evaluate(message) instanceof Double value ? -value : Undefined.VALUE;
        }
    }

    private record Call(Function function, List<Node> arguments) implements Node {
        @Override
        public Object evaluate(RoutingMessage message) {
            List<Object> values = new ArrayList<>();
            arguments.forEach(argument -> values.add(argument.evaluate(message)));
            return function.apply(values, message);
        }
    }

    // ── Values ───────────────────────────────────────────────────────────────

    private static Object fromJson(JsonNode node) {
        if (node.isString()) {
            return node.asString();
        }
        if (node.isNumber()) {
            return finite(node.doubleValue());
        }
        if (node.isBoolean()) {
            return node.booleanValue();
        }
        if (node.isNull()) {
            return Null.VALUE;
        }
        return node;
    }

    private static Object finite(double value) {
        return Double.isFinite(value) ? value : Undefined.VALUE;
    }

    private static boolean isPrimitive(Object value) {
        return value instanceof String || value instanceof Double || value instanceof Boolean || value == Null.VALUE;
    }

    private static Object compare(String operator, Object a, Object b) {
        if (!isPrimitive(a) || !isPrimitive(b) || a.getClass() != b.getClass()) {
            return Undefined.VALUE;
        }
        boolean equality = "=".equals(operator) || "!=".equals(operator) || "<>".equals(operator);
        if (equality) {
            // Numbers compare by value, so -0 equals 0; Double.equals would tell them apart.
            boolean equal = a instanceof Double x && b instanceof Double y ? x.doubleValue() == y.doubleValue()
                    : a.equals(b);
            return "=".equals(operator) == equal;
        }
        int order;
        if (a instanceof Double x && b instanceof Double y) {
            double left = x;
            double right = y;
            order = left < right ? -1 : (left > right ? 1 : 0);
        } else if (a instanceof String x && b instanceof String y) {
            order = x.compareTo(y);
        } else {
            return Undefined.VALUE;
        }
        return switch (operator) {
            case "<" -> order < 0;
            case ">" -> order > 0;
            case "<=" -> order <= 0;
            default -> order >= 0;
        };
    }

    // ── Functions ────────────────────────────────────────────────────────────

    /** A function of the query language, with the number of arguments it takes. */
    private enum Function {
        IS_DEFINED(1, 1), IS_NULL(1, 1), IS_BOOL(1, 1), IS_NUMBER(1, 1), IS_STRING(1, 1), IS_OBJECT(1, 1),
        IS_ARRAY(1, 1), IS_PRIMITIVE(1, 1), AS_NUMBER(1, 1),
        CONCAT(2, Integer.MAX_VALUE), LENGTH(1, 1), LOWER(1, 1), UPPER(1, 1), SUBSTRING(2, 3), INDEX_OF(2, 2),
        STARTS_WITH(2, 2), ENDS_WITH(2, 2), CONTAINS(2, 2),
        ABS(1, 1), EXP(1, 1), POWER(2, 2), SQUARE(1, 1), CEILING(1, 1), FLOOR(1, 1), SIGN(1, 1), SQRT(1, 1),
        TOPIC_MATCHES(1, 1);

        private final int min;
        private final int max;

        Function(int min, int max) {
            this.min = min;
            this.max = max;
        }

        Object apply(List<Object> args, RoutingMessage message) {
            Object first = args.getFirst();
            return switch (this) {
                case IS_DEFINED -> first != Undefined.VALUE;
                case IS_NULL -> first == Null.VALUE;
                case IS_BOOL -> first instanceof Boolean;
                case IS_NUMBER -> first instanceof Double;
                case IS_STRING -> first instanceof String;
                case IS_OBJECT -> first instanceof JsonNode node && node.isObject();
                case IS_ARRAY -> first instanceof List<?> || (first instanceof JsonNode node && node.isArray());
                case IS_PRIMITIVE -> isPrimitive(first);
                case AS_NUMBER -> asNumber(first);
                case CONCAT -> concat(args, message);
                case LENGTH -> first instanceof String text ? (Object) (double) text.length() : Undefined.VALUE;
                case LOWER -> first instanceof String text ? changeCase(text, false, message) : Undefined.VALUE;
                case UPPER -> first instanceof String text ? changeCase(text, true, message) : Undefined.VALUE;
                case SUBSTRING -> substring(args, message);
                case INDEX_OF -> first instanceof String text && args.get(1) instanceof String fragment
                        ? (Object) (double) text.indexOf(fragment) : Undefined.VALUE;
                case STARTS_WITH -> first instanceof String text && args.get(1) instanceof String prefix
                        ? (Object) text.startsWith(prefix) : Undefined.VALUE;
                case ENDS_WITH -> first instanceof String text && args.get(1) instanceof String suffix
                        ? (Object) text.endsWith(suffix) : Undefined.VALUE;
                case CONTAINS -> first instanceof String text && args.get(1) instanceof String fragment
                        ? (Object) text.contains(fragment) : Undefined.VALUE;
                case POWER -> first instanceof Double base && args.get(1) instanceof Double exponent
                        ? finite(Math.pow(base, exponent)) : Undefined.VALUE;
                case TOPIC_MATCHES -> Undefined.VALUE;
                default -> first instanceof Double number ? math(number) : Undefined.VALUE;
            };
        }

        private Object math(double number) {
            return switch (this) {
                case ABS -> Math.abs(number);
                case EXP -> finite(Math.exp(number));
                case SQUARE -> finite(number * number);
                case CEILING -> Math.ceil(number);
                case FLOOR -> Math.floor(number);
                case SIGN -> Math.signum(number);
                default -> number < 0 ? Undefined.VALUE : Math.sqrt(number);
            };
        }

        /** "noop if input is a number; Undefined if string doesn't represent a number." */
        private static Object asNumber(Object value) {
            if (value instanceof Double) {
                return value;
            }
            if (value instanceof String text) {
                try {
                    return finite(Double.parseDouble(text.trim()));
                } catch (NumberFormatException e) {
                    return Undefined.VALUE;
                }
            }
            return Undefined.VALUE;
        }

        /** The arguments joined; undefined when one is not a string or the result would exceed the budgets. */
        private static Object concat(List<Object> args, RoutingMessage message) {
            long length = 0;
            for (Object arg : args) {
                if (!(arg instanceof String text)) {
                    return Undefined.VALUE;
                }
                length += text.length();
            }
            if (!built(length, message)) {
                return Undefined.VALUE;
            }
            StringBuilder joined = new StringBuilder((int) length);
            args.forEach(arg -> joined.append((String) arg));
            return joined.toString();
        }

        private static Object substring(List<Object> args, RoutingMessage message) {
            if (!(args.get(0) instanceof String text) || !(args.get(1) instanceof Double start)) {
                return Undefined.VALUE;
            }
            int from = (int) Math.max(0, Math.min(text.length(), start));
            int to = text.length();
            if (args.size() == 3) {
                if (!(args.get(2) instanceof Double length)) {
                    return Undefined.VALUE;
                }
                to = (int) Math.max(from, Math.min(text.length(), from + length));
            }
            return built(to - from, message) ? text.substring(from, to) : Undefined.VALUE;
        }

        /**
         * {@code text} in upper or lower case, within the limits; the result's own length is charged, since a case
         * change can lengthen a string ({@code ß} becomes {@code SS}).
         */
        private static Object changeCase(String text, boolean upper, RoutingMessage message) {
            if (text.length() > MAX_STRING) {
                return Undefined.VALUE;
            }
            String changed = upper ? text.toUpperCase(Locale.ROOT) : text.toLowerCase(Locale.ROOT);
            return built(changed.length(), message) ? changed : Undefined.VALUE;
        }

        /**
         * Whether a function may build a string of {@code length} characters: at most {@link #MAX_STRING}, and
         * taken from the message's budget.
         */
        private static boolean built(long length, RoutingMessage message) {
            return length <= MAX_STRING && message.spend(length);
        }
    }

    // ── Parser ───────────────────────────────────────────────────────────────

    /**
     * How deep a condition may nest (parentheses, {@code NOT}, unary minus, function arguments), and how many values
     * it may hold. Learn states no limit for route conditions; these are floci-az's, so that parsing and evaluating,
     * which recurse, cannot exhaust the stack.
     */
    static final int MAX_DEPTH = 100;
    static final int MAX_VALUES = 500;
    /**
     * The longest string a function may build, in characters: a message's own limit, 256 KB. A longer result is
     * undefined, as is any string once the message's evaluation has built {@link RoutingMessage#STRING_BUDGET}
     * characters across all routes, so one message cannot make the router allocate without bound.
     */
    static final int MAX_STRING = 256 * 1024;

    private static final Map<String, Object> CONSTANTS = Map.of("true", Boolean.TRUE, "false", Boolean.FALSE,
            "null", Null.VALUE, "undefined", Undefined.VALUE);

    /** A recursive-descent parser over the condition text: lowest precedence first. */
    private static final class Parser {
        private final String text;
        private int at;
        private int depth;
        private int values;

        Parser(String text) {
            this.text = text;
        }

        Node parseAll() throws InvalidCondition {
            Node node = or();
            skipSpace();
            if (at < text.length()) {
                throw error("unexpected '" + text.charAt(at) + "'");
            }
            return node;
        }

        private Node or() throws InvalidCondition {
            enter();
            Node node = and();
            while (keyword("OR")) {
                node = new Or(node, and());
            }
            depth--;
            return node;
        }

        private void enter() throws InvalidCondition {
            if (++depth > MAX_DEPTH) {
                throw error("it nests more than " + MAX_DEPTH + " levels deep");
            }
        }

        private Node and() throws InvalidCondition {
            Node node = not();
            while (keyword("AND")) {
                node = new And(node, not());
            }
            return node;
        }

        private Node not() throws InvalidCondition {
            if (keyword("NOT")) {
                enter();
                Node operand = not();
                depth--;
                return new Not(operand);
            }
            return comparison();
        }

        private Node comparison() throws InvalidCondition {
            Node left = additive();
            skipSpace();
            for (String operator : List.of("<=", ">=", "<>", "!=", "=", "<", ">")) {
                if (text.startsWith(operator, at)) {
                    at += operator.length();
                    return new Comparison(operator, left, additive());
                }
            }
            return left;
        }

        private Node additive() throws InvalidCondition {
            Node node = multiplicative();
            while (true) {
                skipSpace();
                if (at < text.length() && (text.charAt(at) == '+' || text.charAt(at) == '-')) {
                    char operator = text.charAt(at++);
                    node = new Arithmetic(operator, node, multiplicative());
                } else {
                    return node;
                }
            }
        }

        private Node multiplicative() throws InvalidCondition {
            Node node = unary();
            while (true) {
                skipSpace();
                if (at < text.length() && "*/%".indexOf(text.charAt(at)) >= 0) {
                    char operator = text.charAt(at++);
                    node = new Arithmetic(operator, node, unary());
                } else {
                    return node;
                }
            }
        }

        private Node unary() throws InvalidCondition {
            skipSpace();
            if (at < text.length() && text.charAt(at) == '-') {
                at++;
                enter();
                Node operand = unary();
                depth--;
                return new Negate(operand);
            }
            return primary();
        }

        private Node primary() throws InvalidCondition {
            skipSpace();
            if (at >= text.length()) {
                throw error("the condition ends where a value is expected");
            }
            if (++values > MAX_VALUES) {
                throw error("it holds more than " + MAX_VALUES + " values");
            }
            char c = text.charAt(at);
            if (c == '(') {
                at++;
                Node inner = or();
                expect(')');
                return inner;
            }
            if (c == '[') {
                return array();
            }
            if (c == '\'' || c == '"') {
                return new Literal(string(c));
            }
            if (Character.isDigit(c) || (c == '.' && at + 1 < text.length() && Character.isDigit(text.charAt(at + 1)))) {
                return new Literal(number());
            }
            if (c == '$') {
                at++;
                return systemReference();
            }
            if (isNameStart(c)) {
                return nameReference();
            }
            throw error("unexpected '" + c + "'");
        }

        private Node array() throws InvalidCondition {
            at++;
            List<Node> items = new ArrayList<>();
            skipSpace();
            if (at < text.length() && text.charAt(at) == ']') {
                at++;
                return new ArrayLiteral(items);
            }
            do {
                items.add(or());
                skipSpace();
            } while (at < text.length() && text.charAt(at) == ',' && at++ >= 0);
            expect(']');
            return new ArrayLiteral(items);
        }

        /** After {@code $}: {@code $body} and {@code $twin} paths, or a system property, which may hold hyphens. */
        private Node systemReference() throws InvalidCondition {
            int start = at;
            while (at < text.length() && (isNamePart(text.charAt(at)) || text.charAt(at) == '-')) {
                at++;
            }
            String name = text.substring(start, at);
            if (name.isEmpty()) {
                throw error("'$' must be followed by a property name");
            }
            if (name.equalsIgnoreCase("body")) {
                return new BodyPath(path());
            }
            if (name.equalsIgnoreCase("twin")) {
                path();
                return new Literal(Undefined.VALUE);
            }
            return new SystemProperty(name);
        }

        /** A constant, a function call, or an application property. */
        private Node nameReference() throws InvalidCondition {
            String name = name();
            skipSpace();
            if (at < text.length() && text.charAt(at) == '(') {
                return call(name);
            }
            Object constant = CONSTANTS.get(name.toLowerCase(Locale.ROOT));
            if (constant != null) {
                return new Literal(constant);
            }
            return new ApplicationProperty(name);
        }

        private Node call(String name) throws InvalidCondition {
            Function function;
            try {
                function = Function.valueOf(name.toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException e) {
                throw error("'" + name + "' is not a function of the routing query language");
            }
            at++;
            List<Node> arguments = new ArrayList<>();
            skipSpace();
            if (at < text.length() && text.charAt(at) == ')') {
                at++;
            } else {
                do {
                    arguments.add(or());
                    skipSpace();
                } while (at < text.length() && text.charAt(at) == ',' && at++ >= 0);
                expect(')');
            }
            if (arguments.size() < function.min || arguments.size() > function.max) {
                throw error(function.name() + " takes " + (function.min == function.max ? function.min
                        : function.min + " or more") + " argument(s), not " + arguments.size());
            }
            return new Call(function, arguments);
        }

        private List<Step> path() throws InvalidCondition {
            List<Step> steps = new ArrayList<>();
            while (at < text.length()) {
                char c = text.charAt(at);
                if (c == '.') {
                    at++;
                    steps.add(new Step(name(), -1));
                } else if (c == '[') {
                    at++;
                    skipSpace();
                    int start = at;
                    while (at < text.length() && Character.isDigit(text.charAt(at))) {
                        at++;
                    }
                    if (start == at) {
                        throw error("an array index must be a whole number");
                    }
                    int index;
                    try {
                        index = Integer.parseInt(text.substring(start, at));
                    } catch (NumberFormatException e) {
                        throw error("the array index " + text.substring(start, at) + " is too large");
                    }
                    expect(']');
                    steps.add(new Step(null, index));
                } else {
                    break;
                }
            }
            return steps;
        }

        private String name() throws InvalidCondition {
            if (at >= text.length() || !isNameStart(text.charAt(at))) {
                throw error("a name is expected");
            }
            int start = at;
            while (at < text.length() && isNamePart(text.charAt(at))) {
                at++;
            }
            return text.substring(start, at);
        }

        private String string(char quote) throws InvalidCondition {
            at++;
            StringBuilder value = new StringBuilder();
            while (at < text.length()) {
                char c = text.charAt(at++);
                if (c == quote) {
                    if (value.length() > MAX_STRING) {
                        throw error("a string literal holds more than " + MAX_STRING + " characters");
                    }
                    return value.toString();
                }
                if (c != '\\') {
                    value.append(c);
                    continue;
                }
                if (at >= text.length()) {
                    break;
                }
                char escaped = text.charAt(at++);
                switch (escaped) {
                    case '\'', '"', '\\', '/' -> value.append(escaped);
                    case 'b' -> value.append('\b');
                    case 'f' -> value.append('\f');
                    case 'n' -> value.append('\n');
                    case 'r' -> value.append('\r');
                    case 't' -> value.append('\t');
                    case 'u' -> {
                        if (at + 4 > text.length()) {
                            throw error("\\u must be followed by four hex digits");
                        }
                        try {
                            value.append((char) Integer.parseInt(text.substring(at, at + 4), 16));
                        } catch (NumberFormatException e) {
                            throw error("\\u must be followed by four hex digits");
                        }
                        at += 4;
                    }
                    default -> throw error("'\\" + escaped + "' is not an escape");
                }
            }
            throw error("a string is not closed");
        }

        private Double number() throws InvalidCondition {
            int start = at;
            if (text.startsWith("0x", at) || text.startsWith("0X", at)) {
                at += 2;
                int digits = at;
                while (at < text.length() && Character.digit(text.charAt(at), 16) >= 0) {
                    at++;
                }
                if (digits == at) {
                    throw error("0x must be followed by hex digits");
                }
                try {
                    return (double) Long.parseLong(text.substring(digits, at), 16);
                } catch (NumberFormatException e) {
                    throw error("the number " + text.substring(start, at) + " is too large");
                }
            }
            while (at < text.length() && (Character.isDigit(text.charAt(at)) || text.charAt(at) == '.')) {
                at++;
            }
            if (at < text.length() && (text.charAt(at) == 'e' || text.charAt(at) == 'E')) {
                at++;
                if (at < text.length() && (text.charAt(at) == '+' || text.charAt(at) == '-')) {
                    at++;
                }
                while (at < text.length() && Character.isDigit(text.charAt(at))) {
                    at++;
                }
            }
            try {
                double value = Double.parseDouble(text.substring(start, at));
                if (!Double.isFinite(value)) {
                    throw error("the number " + text.substring(start, at) + " is too large");
                }
                return value;
            } catch (NumberFormatException e) {
                throw error("'" + text.substring(start, at) + "' is not a number");
            }
        }

        /** Consumes {@code word} when it is the next word, matched ignoring case. */
        private boolean keyword(String word) {
            skipSpace();
            int end = at + word.length();
            if (end <= text.length() && text.regionMatches(true, at, word, 0, word.length())
                    && (end == text.length() || !isNamePart(text.charAt(end)))) {
                at = end;
                return true;
            }
            return false;
        }

        private void expect(char c) throws InvalidCondition {
            skipSpace();
            if (at >= text.length() || text.charAt(at) != c) {
                throw error("'" + c + "' is expected");
            }
            at++;
        }

        private void skipSpace() {
            while (at < text.length() && Character.isWhitespace(text.charAt(at))) {
                at++;
            }
        }

        private InvalidCondition error(String problem) {
            return new InvalidCondition("The condition '" + text + "' is not valid routing query syntax: " + problem
                    + " at position " + (at + 1) + ".");
        }

        private static boolean isNameStart(char c) {
            return Character.isLetter(c) || c == '_';
        }

        private static boolean isNamePart(char c) {
            return Character.isLetterOrDigit(c) || c == '_';
        }
    }
}
