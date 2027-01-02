package io.floci.az.core.kql;

import io.floci.core.json.CoreJackson;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * The Kusto Query Language subset Azure Resource Graph and Log Analytics clients send, as a parser and a syntax tree.
 *
 * <p>Statements: a table or a parenthesised query, then pipe operators {@code where}, {@code extend},
 * {@code project}, {@code project-away}, {@code summarize ... by}, {@code order by} / {@code sort by},
 * {@code distinct}, {@code take} / {@code limit}, {@code union}, {@code join kind=... on} and
 * {@code count}. Expressions: literals (strings, numbers, booleans, {@code null}, {@code dynamic(...)},
 * {@code datetime(...)}), columns with dotted and indexed property paths, function calls, the comparison
 * operators including the case-insensitive {@code =~} / {@code !~} / {@code in~} / {@code !in~} family,
 * the string operators {@code has}, {@code contains}, {@code startswith}, {@code endswith} and their
 * negations, arithmetic, {@code and} / {@code or} / {@code not}.
 *
 * <p>Resource Graph supports only part of the language, so what Log Analytics takes beyond it is parsed in
 * {@link Dialect#LOG_ANALYTICS} alone: {@code top}, a leading {@code union}, a join on a bare table, typed literals
 * such as {@code long(null)}, and the longer timespan units.
 */
public final class Kql {

    private static final ObjectMapper MAPPER = CoreJackson.jsonMapper();

    /** Whose queries are parsed. */
    public enum Dialect { RESOURCE_GRAPH, LOG_ANALYTICS }

    private Kql() {
    }

    // ── Syntax tree ─────────────────────────────────────────────────────────────

    public record Query(Source source, List<Op> ops) {
    }

    public sealed interface Source permits TableSource, SubquerySource {
    }

    public record TableSource(String name) implements Source {
    }

    public record SubquerySource(Query query) implements Source {
    }

    public sealed interface Op permits Where, Extend, Project, ProjectAway, Summarize, OrderBy, Distinct, Take,
        Union, Join, Count {
    }

    public record Where(Expr predicate) implements Op {
    }

    public record Extend(List<Named> columns) implements Op {
    }

    public record Project(List<Named> columns) implements Op {
    }

    public record ProjectAway(List<String> columns) implements Op {
    }

    public record Summarize(List<Named> aggregates, List<Named> by) implements Op {
    }

    public record OrderBy(List<SortKey> keys) implements Op {
    }

    public record Distinct(List<String> columns) implements Op {
    }

    public record Take(long count) implements Op {
    }

    /** {@code inner} keeps only the columns every input has; {@code outer}, the default, keeps them all. */
    public record Union(List<Query> queries, boolean inner) implements Op {
    }

    public record Join(String kind, Query right, List<JoinKey> keys) implements Op {
    }

    public record Count() implements Op {
    }

    /** A column expression with the name it is bound to; {@code name} is null for an unnamed expression. */
    public record Named(String name, Expr expr) {
    }

    public record SortKey(Expr expr, boolean descending, Boolean nullsFirst) {
    }

    /** {@code $left.a == $right.b}, or a shared column name on both sides. */
    public record JoinKey(List<String> left, List<String> right) {
    }

    public sealed interface Expr permits Lit, Col, Call, Bin, Not, In, Member, Index, Neg, Compiled {
    }

    public record Lit(Object value) implements Expr {
    }

    /** A column reference, with the property path that follows it. */
    public record Col(List<String> path) implements Expr {
        public String leaf() {
            return path.getLast();
        }
    }

    public record Call(String name, List<Expr> args) implements Expr {
    }

    public record Bin(String op, Expr left, Expr right) implements Expr {
    }

    public record Not(Expr expr) implements Expr {
    }

    public record In(Expr expr, List<Expr> options, boolean ignoreCase, boolean negated) implements Expr {
    }

    public record Member(Expr target, String name) implements Expr {
    }

    public record Index(Expr target, Expr index) implements Expr {
    }

    public record Neg(Expr expr) implements Expr {
    }

    /**
     * An expression {@link TypedKql} has already typed: its value for a row, under the null and type rules of
     * Log Analytics rather than the engine's own.
     *
     * @param inferred whether {@code type} was read from the data, see {@link KqlTable.Column}
     */
    record Compiled(KqlType type, boolean inferred, Function<Map<String, Object>, Object> value) implements Expr {
    }

    // ── Lexer ───────────────────────────────────────────────────────────────────

    enum Kind { IDENT, NUMBER, STRING, RAW, PIPE, LPAREN, RPAREN, COMMA, DOT, LBRACKET, RBRACKET, OP, EOF }

    record Token(Kind kind, String text, int position) {
        @Override
        public String toString() {
            return kind == Kind.EOF ? "end of query" : "'" + text + "'";
        }
    }

    private static final Set<String> RAW_FUNCTIONS = Set.of("dynamic", "datetime", "timespan", "time", "guid", "real");

    /** {@code long(5)}, {@code bool(true)} and the like are literals, not calls. */
    private static final Set<String> TYPED_LITERALS = Set.of("bool", "boolean", "date", "datetime", "decimal", "double",
        "dynamic", "guid", "int", "long", "real", "time", "timespan");

    private static List<Token> tokenize(String source, Dialect dialect) {
        boolean logAnalytics = dialect == Dialect.LOG_ANALYTICS;
        Set<String> rawFunctions = logAnalytics ? TYPED_LITERALS : RAW_FUNCTIONS;
        List<Token> out = new ArrayList<>();
        int i = 0;
        int n = source.length();
        while (i < n) {
            char c = source.charAt(i);
            if (Character.isWhitespace(c)) {
                i++;
            } else if (c == '/' && i + 1 < n && source.charAt(i + 1) == '/') {
                while (i < n && source.charAt(i) != '\n') {
                    i++;
                }
            } else if (c == '|') {
                out.add(new Token(Kind.PIPE, "|", i++));
            } else if (c == '(') {
                out.add(new Token(Kind.LPAREN, "(", i++));
            } else if (c == ')') {
                out.add(new Token(Kind.RPAREN, ")", i++));
            } else if (c == ',') {
                out.add(new Token(Kind.COMMA, ",", i++));
            } else if (c == '.' && i + 1 < n && source.charAt(i + 1) == '.') {
                out.add(new Token(Kind.OP, "..", i));
                i += 2;
            } else if (c == '.') {
                out.add(new Token(Kind.DOT, ".", i++));
            } else if (c == '[') {
                out.add(new Token(Kind.LBRACKET, "[", i++));
            } else if (c == ']') {
                out.add(new Token(Kind.RBRACKET, "]", i++));
            } else if (c == '"' || c == '\'') {
                i = string(source, i, out);
            } else if (c == '@' && i + 1 < n && (source.charAt(i + 1) == '"' || source.charAt(i + 1) == '\'')) {
                char quote = source.charAt(i + 1);
                StringBuilder verbatim = new StringBuilder();
                int j = i + 2;
                boolean closed = false;
                while (j < n) {
                    char d = source.charAt(j);
                    if (d == quote) {
                        if (j + 1 < n && source.charAt(j + 1) == quote) {
                            verbatim.append(quote); // a doubled quote stands for one quote
                            j += 2;
                            continue;
                        }
                        closed = true;
                        break;
                    }
                    verbatim.append(d);
                    j++;
                }
                if (!closed) {
                    throw KqlException.parse("Unterminated string literal at position " + i);
                }
                out.add(new Token(Kind.STRING, verbatim.toString(), i));
                i = j + 1;
            } else if (c == 'h' && i + 1 < n && (source.charAt(i + 1) == '"' || source.charAt(i + 1) == '\'')) {
                i = string(source, i + 1, out);
            } else if (Character.isDigit(c)) {
                int start = i++;
                while (i < n) {
                    char d = source.charAt(i);
                    if (d == '.' && i + 1 < n && source.charAt(i + 1) == '.') {
                        break; // the range separator of between (a .. b)
                    }
                    if ((d == 'e' || d == 'E') && i + 2 < n && (source.charAt(i + 1) == '+' || source.charAt(i + 1) == '-')
                            && Character.isDigit(source.charAt(i + 2)) && Character.isDigit(source.charAt(i - 1))) {
                        i += 2; // a signed exponent
                        continue;
                    }
                    if (!Character.isLetterOrDigit(d) && d != '.') {
                        break;
                    }
                    i++;
                }
                out.add(new Token(Kind.NUMBER, source.substring(start, i), start));
            } else if (Character.isLetter(c) || c == '_' || c == '$') {
                int start = i++;
                while (i < n && (Character.isLetterOrDigit(source.charAt(i)) || source.charAt(i) == '_'
                        || (source.charAt(i) == '-' && i + 1 < n && Character.isLetter(source.charAt(i + 1))
                            && isOperatorWord(source.substring(start, i))))) {
                    i++;
                }
                String word = source.substring(start, i);
                if (rawFunctions.contains(word.toLowerCase(Locale.ROOT)) && i < n && source.charAt(i) == '(') {
                    int depth = 0;
                    int j = i;
                    for (; j < n; j++) {
                        char d = source.charAt(j);
                        if (d == '(') {
                            depth++;
                        } else if (d == ')') {
                            depth--;
                            if (depth == 0) {
                                break;
                            }
                        } else if (d == '"' || d == '\'') {
                            j = skipString(source, j);
                        }
                    }
                    if (j >= n) {
                        throw KqlException.parse("Unterminated " + word + "(...) at position " + start);
                    }
                    out.add(new Token(Kind.RAW, word.toLowerCase(Locale.ROOT) + ":" + source.substring(i + 1, j).trim(), start));
                    i = j + 1;
                } else {
                    out.add(new Token(Kind.IDENT, word, start));
                }
            } else {
                String two = i + 1 < n ? source.substring(i, i + 2) : "";
                if (Set.of("==", "!=", "=~", "!~", "<=", ">=", "<>", "..").contains(two)) {
                    out.add(new Token(Kind.OP, two, i));
                    i += 2;
                } else if ("=<>+-*/%!~".indexOf(c) >= 0 || (logAnalytics && c == ';')) {
                    out.add(new Token(Kind.OP, String.valueOf(c), i++));
                } else {
                    throw KqlException.parse("Unexpected character '" + c + "' at position " + i);
                }
            }
        }
        out.add(new Token(Kind.EOF, "", n));
        return out;
    }

    private static boolean isOperatorWord(String word) {
        return word.equalsIgnoreCase("project") || word.equalsIgnoreCase("mv");
    }

    private static int string(String source, int start, List<Token> out) {
        char quote = source.charAt(start);
        StringBuilder sb = new StringBuilder();
        int i = start + 1;
        while (i < source.length()) {
            char c = source.charAt(i);
            if (c == '\\' && i + 1 < source.length()) {
                char e = source.charAt(i + 1);
                switch (e) {
                    case 'n' -> sb.append('\n');
                    case 't' -> sb.append('\t');
                    case 'r' -> sb.append('\r');
                    case '0' -> sb.append('\0');
                    case 'a' -> sb.append('\u0007');
                    case 'b' -> sb.append('\b');
                    case 'f' -> sb.append('\f');
                    case 'v' -> sb.append('\u000B');
                    case 'u' -> {
                        if (i + 6 <= source.length() && source.substring(i + 2, i + 6).matches("[0-9a-fA-F]{4}")) {
                            sb.append((char) Integer.parseInt(source.substring(i + 2, i + 6), 16));
                            i += 4; // the four hex digits, beyond the two the escape itself takes
                        } else {
                            throw KqlException.parse("Invalid unicode escape at position " + i);
                        }
                    }
                    default -> sb.append(e);
                }
                i += 2;
            } else if (c == quote) {
                out.add(new Token(Kind.STRING, sb.toString(), start));
                return i + 1;
            } else {
                sb.append(c);
                i++;
            }
        }
        throw KqlException.parse("Unterminated string literal at position " + start);
    }

    private static int skipString(String source, int start) {
        char quote = source.charAt(start);
        int i = start + 1;
        while (i < source.length()) {
            char c = source.charAt(i);
            if (c == '\\') {
                i += 2;
            } else if (c == quote) {
                return i;
            } else {
                i++;
            }
        }
        return i;
    }

    // ── Parser ──────────────────────────────────────────────────────────────────

    /** Parses a Resource Graph query. */
    public static Query parse(String source) {
        return parse(source, Dialect.RESOURCE_GRAPH);
    }

    public static Query parse(String source, Dialect dialect) {
        if (source == null || source.isBlank()) {
            throw KqlException.parse("The query is empty");
        }
        List<Token> tokens = tokenize(source, dialect);
        refuseDeepNesting(tokens);
        Parser parser = new Parser(tokens, dialect == Dialect.LOG_ANALYTICS);
        Query query = parser.query();
        parser.end();
        return query;
    }

    private static final int MAX_NESTING = 200;

    /** The parser calls itself for each bracket left open and each sign in a row, which a long run would exhaust. */
    private static void refuseDeepNesting(List<Token> tokens) {
        int open = 0;
        int signs = 0;
        for (Token token : tokens) {
            switch (token.kind()) {
                case LPAREN, LBRACKET -> open++;
                case RPAREN, RBRACKET -> open--;
                default -> { }
            }
            boolean sign = token.kind() == Kind.OP && (token.text().equals("-") || token.text().equals("!"));
            signs = sign ? signs + 1 : 0;
            if (open > MAX_NESTING || signs > MAX_NESTING) {
                throw KqlException.parse("The query nests more than " + MAX_NESTING + " levels");
            }
        }
    }

    /** The end of a {@code between} range in Log Analytics, where a timespan counts from the start of the range. */
    static final String RANGE_END = "..";

    private static final Set<String> COMPARISONS = Set.of("==", "!=", "=~", "!~", "<", "<=", ">", ">=", "<>");
    private static final Set<String> STRING_OPERATORS = Set.of("has", "contains", "startswith", "endswith",
        "has_cs", "contains_cs", "startswith_cs", "endswith_cs", "hasprefix", "hassuffix", "matches");
    private static final Set<String> LOG_ANALYTICS_STRING_OPERATORS = Set.of("hasprefix_cs", "hassuffix_cs");

    private static final class Parser {
        private final List<Token> tokens;
        private final boolean logAnalytics;
        private int pos;

        Parser(List<Token> tokens, boolean logAnalytics) {
            this.tokens = tokens;
            this.logAnalytics = logAnalytics;
        }

        void end() {
            if (logAnalytics && isOp(";")) {
                next();
                if (peek().kind() != Kind.EOF) {
                    throw KqlException.parse("A query of several statements is not supported");
                }
            }
            expect(Kind.EOF);
        }

        Query query() {
            List<Op> ops = new ArrayList<>();
            Source source;
            if (logAnalytics && isWord("union") && peekAt(1).kind() != Kind.PIPE) {
                next();
                Union union = union();
                source = new SubquerySource(union.queries().getFirst());
                ops.add(new Union(union.queries().subList(1, union.queries().size()), union.inner()));
            } else if (peek().kind() == Kind.LPAREN) {
                next();
                source = new SubquerySource(query());
                expect(Kind.RPAREN);
            } else {
                source = new TableSource(tableName());
                if (logAnalytics && !endsSource(peek())) {
                    throw KqlException.parse("'" + ((TableSource) source).name() + "' must name a table, found "
                        + peek() + " after it; statements such as let, print and search are not supported");
                }
            }
            while (peek().kind() == Kind.PIPE) {
                next();
                if (logAnalytics && isWord("top")) {
                    next();
                    top(ops);
                } else {
                    ops.add(op());
                }
            }
            return new Query(source, List.copyOf(ops));
        }

        private boolean endsSource(Token token) {
            return token.kind() == Kind.PIPE || token.kind() == Kind.RPAREN || token.kind() == Kind.EOF
                || (token.kind() == Kind.OP && token.text().equals(";"));
        }

        /** A table, whose name the ingestion API writes as {@code Custom-MyTable_CL}: that form is one name here. */
        private String tableName() {
            Token table = expect(Kind.IDENT);
            StringBuilder name = new StringBuilder(table.text());
            while (logAnalytics && isOp("-") && peekAt(1).kind() == Kind.IDENT
                    && peek().position() == table.position() + name.length()
                    && peekAt(1).position() == peek().position() + 1) {
                next();
                name.append('-').append(next().text());
            }
            return name.toString();
        }

        /** {@code top n by key}: the same as ordering by the key and taking {@code n}. */
        private void top(List<Op> ops) {
            long count = count();
            ops.add(new OrderBy(sortKeys("top")));
            ops.add(new Take(count));
        }

        private long count() {
            Token count = expect(Kind.NUMBER);
            try {
                return Long.parseLong(count.text());
            } catch (NumberFormatException e) {
                if (logAnalytics) {
                    throw KqlException.parse("Expected a whole number of rows but found " + count);
                }
                throw e;
            }
        }

        /** The keys after {@code by}; Kusto sorts descending unless {@code asc} is given. */
        private List<SortKey> sortKeys(String operator) {
            if (!isWord("by")) {
                throw KqlException.parse("Expected 'by' after '" + operator + "'");
            }
            next();
            List<SortKey> keys = new ArrayList<>();
            do {
                Expr expr = expr();
                boolean descending = true;
                Boolean nullsFirst = null;
                if (isWord("asc")) {
                    next();
                    descending = false;
                } else if (isWord("desc")) {
                    next();
                }
                if (isWord("nulls")) {
                    next();
                    Token which = expect(Kind.IDENT);
                    nullsFirst = which.text().equalsIgnoreCase("first");
                    if (logAnalytics && !nullsFirst && !which.text().equalsIgnoreCase("last")) {
                        throw KqlException.parse("Expected 'first' or 'last' after 'nulls' but found " + which);
                    }
                }
                keys.add(new SortKey(expr, descending, nullsFirst));
            } while (comma());
            return List.copyOf(keys);
        }

        private Union union() {
            boolean inner = false;
            while (isWord("kind") || (logAnalytics && peekAt(1).kind() == Kind.OP && peekAt(1).text().equals("="))) {
                Token option = next();
                expectOp("=");
                if (!option.text().equalsIgnoreCase("kind")) {
                    throw KqlException.parse("The union option '" + option.text() + "' is not supported");
                }
                String kind = expect(Kind.IDENT).text().toLowerCase(Locale.ROOT);
                if (!kind.equals("inner") && !kind.equals("outer")) {
                    throw KqlException.parse("Unknown union kind '" + kind + "'");
                }
                inner = kind.equals("inner");
                if (!logAnalytics) {
                    break;
                }
            }
            List<Query> queries = new ArrayList<>();
            do {
                if (peek().kind() == Kind.LPAREN) {
                    next();
                    queries.add(query());
                    expect(Kind.RPAREN);
                } else {
                    queries.add(new Query(new TableSource(tableName()), List.of()));
                }
            } while (comma());
            return new Union(List.copyOf(queries), inner);
        }

        private Op op() {
            Token token = expect(Kind.IDENT);
            String word = token.text().toLowerCase(Locale.ROOT);
            switch (word) {
                case "where", "filter" -> {
                    return new Where(expr());
                }
                case "extend" -> {
                    return new Extend(namedList());
                }
                case "project" -> {
                    return new Project(namedList());
                }
                case "project-away" -> {
                    return new ProjectAway(identList());
                }
                case "summarize" -> {
                    List<Named> aggregates = new ArrayList<>();
                    if (!isWord("by")) {
                        aggregates.addAll(namedList());
                    }
                    List<Named> by = new ArrayList<>();
                    if (isWord("by")) {
                        next();
                        by.addAll(namedList());
                    }
                    return new Summarize(List.copyOf(aggregates), List.copyOf(by));
                }
                case "order", "sort" -> {
                    return new OrderBy(sortKeys(word));
                }
                case "distinct" -> {
                    if (peek().kind() == Kind.OP && peek().text().equals("*")) {
                        next();
                        return new Distinct(List.of());
                    }
                    return new Distinct(identList());
                }
                case "take", "limit" -> {
                    return new Take(count());
                }
                case "union" -> {
                    return union();
                }
                case "join" -> {
                    String kind = "innerunique";
                    while (isWord("kind") || isWord("hint")) {
                        String option = next().text().toLowerCase(Locale.ROOT);
                        if (peek().kind() == Kind.DOT) {
                            next();
                            expect(Kind.IDENT);
                        }
                        expectOp("=");
                        String value = expect(Kind.IDENT).text().toLowerCase(Locale.ROOT);
                        if (option.equals("kind")) {
                            kind = value;
                        }
                    }
                    Query right;
                    if (logAnalytics && peek().kind() == Kind.IDENT) {
                        right = new Query(new TableSource(tableName()), List.of());
                    } else {
                        expect(Kind.LPAREN);
                        right = query();
                        expect(Kind.RPAREN);
                    }
                    if (!isWord("on")) {
                        throw KqlException.parse("Expected 'on' after the join source");
                    }
                    next();
                    List<JoinKey> keys = new ArrayList<>();
                    do {
                        keys.add(joinKey());
                    } while (comma() || (logAnalytics && and()));
                    return new Join(kind, right, List.copyOf(keys));
                }
                case "count" -> {
                    return new Count();
                }
                default -> throw KqlException.parse("Unknown operator '" + token.text() + "' at position " + token.position());
            }
        }

        private JoinKey joinKey() {
            if (peek().kind() == Kind.IDENT && peek().text().equals("$left")) {
                List<String> left = sidePath("$left");
                expectOp("==");
                List<String> right = sidePath("$right");
                return new JoinKey(left, right);
            }
            if (peek().kind() == Kind.IDENT && peek().text().equals("$right")) {
                List<String> right = sidePath("$right");
                expectOp("==");
                List<String> left = sidePath("$left");
                return new JoinKey(left, right);
            }
            List<String> path = path();
            return new JoinKey(path, path);
        }

        private List<String> sidePath(String side) {
            Token token = expect(Kind.IDENT);
            if (!token.text().equals(side)) {
                throw KqlException.parse("Expected " + side + " at position " + token.position());
            }
            expect(Kind.DOT);
            return path();
        }

        private List<String> path() {
            List<String> path = new ArrayList<>();
            path.add(expect(Kind.IDENT).text());
            while (peek().kind() == Kind.DOT) {
                next();
                path.add(expect(Kind.IDENT).text());
            }
            return List.copyOf(path);
        }

        private List<Named> namedList() {
            List<Named> out = new ArrayList<>();
            do {
                out.add(named());
            } while (comma());
            return List.copyOf(out);
        }

        private Named named() {
            if (peek().kind() == Kind.IDENT && peekAt(1).kind() == Kind.OP && peekAt(1).text().equals("=")) {
                String name = next().text();
                next();
                return new Named(name, expr());
            }
            return new Named(null, expr());
        }

        private List<String> identList() {
            List<String> out = new ArrayList<>();
            do {
                out.add(expect(Kind.IDENT).text());
            } while (comma());
            return List.copyOf(out);
        }

        private boolean and() {
            if (isWord("and")) {
                next();
                return true;
            }
            return false;
        }

        private boolean comma() {
            if (peek().kind() == Kind.COMMA) {
                next();
                return true;
            }
            return false;
        }

        // expressions

        Expr expr() {
            Expr left = andExpr();
            while (isWord("or")) {
                next();
                left = new Bin("or", left, andExpr());
            }
            return left;
        }

        private Expr andExpr() {
            Expr left = comparison();
            while (isWord("and")) {
                next();
                left = new Bin("and", left, comparison());
            }
            return left;
        }

        private Expr comparison() {
            Expr left = additive();
            Token token = peek();
            if (token.kind() == Kind.OP && COMPARISONS.contains(token.text())) {
                next();
                String op = token.text().equals("<>") ? "!=" : token.text();
                return new Bin(op, left, additive());
            }
            if (token.kind() == Kind.OP && token.text().equals("!") && peekAt(1).kind() == Kind.IDENT) {
                next();
                Token word = next();
                String name = word.text().toLowerCase(Locale.ROOT);
                if (name.equals("in")) {
                    return inList(left, true);
                }
                if (logAnalytics && name.equals("between")) {
                    return new Not(between(left));
                }
                if (logAnalytics && name.equals("matches")) {
                    throw KqlException.parse("Use not(... matches regex ...)");
                }
                if (stringOperator(name)) {
                    return new Not(new Bin(name, left, additive()));
                }
                throw KqlException.parse("Unknown operator '!" + word.text() + "'");
            }
            if (token.kind() == Kind.IDENT) {
                String name = token.text().toLowerCase(Locale.ROOT);
                if (name.equals("in")) {
                    next();
                    return inList(left, false);
                }
                if (name.equals("between")) {
                    next();
                    return between(left);
                }
                if (stringOperator(name)) {
                    next();
                    if (name.equals("matches")) {
                        if (!isWord("regex")) {
                            throw KqlException.parse("Expected 'regex' after 'matches'");
                        }
                        next();
                        return new Bin("matches regex", left, additive());
                    }
                    return new Bin(name, left, additive());
                }
            }
            return left;
        }

        private boolean stringOperator(String name) {
            return STRING_OPERATORS.contains(name) || (logAnalytics && LOG_ANALYTICS_STRING_OPERATORS.contains(name));
        }

        private Expr between(Expr left) {
            expect(Kind.LPAREN);
            Expr low = additive();
            if (!isOp("..")) {
                throw KqlException.parse("Expected '..' in between (low .. high)");
            }
            next();
            Expr high = additive();
            expect(Kind.RPAREN);
            Expr end = logAnalytics ? new Bin(RANGE_END, low, high) : high;
            return new Bin("and", new Bin(">=", left, low), new Bin("<=", left, end));
        }

        private Expr inList(Expr left, boolean negated) {
            boolean ignoreCase = false;
            if (peek().kind() == Kind.OP && peek().text().equals("~")) {
                next();
                ignoreCase = true;
            }
            expect(Kind.LPAREN);
            List<Expr> options = new ArrayList<>();
            if (peek().kind() != Kind.RPAREN) {
                if (peek().kind() == Kind.IDENT && peekAt(1).kind() == Kind.PIPE) {
                    throw KqlException.parse("Subqueries inside 'in' are not supported");
                }
                do {
                    options.add(expr());
                } while (comma());
            }
            expect(Kind.RPAREN);
            return new In(left, List.copyOf(options), ignoreCase, negated);
        }

        private Expr additive() {
            Expr left = multiplicative();
            while (peek().kind() == Kind.OP && (peek().text().equals("+") || peek().text().equals("-"))) {
                String op = next().text();
                left = new Bin(op, left, multiplicative());
            }
            return left;
        }

        private Expr multiplicative() {
            Expr left = unary();
            while (peek().kind() == Kind.OP && (peek().text().equals("*") || peek().text().equals("/") || peek().text().equals("%"))) {
                String op = next().text();
                left = new Bin(op, left, unary());
            }
            return left;
        }

        private Expr unary() {
            if (peek().kind() == Kind.OP && peek().text().equals("-")) {
                next();
                return new Neg(unary());
            }
            if (peek().kind() == Kind.OP && peek().text().equals("!")) {
                next();
                return new Not(unary());
            }
            return postfix(primary());
        }

        private Expr postfix(Expr target) {
            while (true) {
                if (peek().kind() == Kind.DOT) {
                    next();
                    String name = expect(Kind.IDENT).text();
                    if (target instanceof Col col) {
                        List<String> path = new ArrayList<>(col.path());
                        path.add(name);
                        target = new Col(List.copyOf(path));
                    } else {
                        target = new Member(target, name);
                    }
                } else if (peek().kind() == Kind.LBRACKET) {
                    next();
                    Expr index = expr();
                    expect(Kind.RBRACKET);
                    target = new Index(target, index);
                } else {
                    return target;
                }
            }
        }

        private Expr primary() {
            Token token = next();
            switch (token.kind()) {
                case NUMBER -> {
                    return new Lit(logAnalytics ? typedNumber(token.text()) : number(token.text()));
                }
                case STRING -> {
                    return new Lit(token.text());
                }
                case RAW -> {
                    return logAnalytics ? typedLiteral(token.text()) : new Lit(raw(token.text()));
                }
                case LPAREN -> {
                    Expr inner = expr();
                    expect(Kind.RPAREN);
                    return inner;
                }
                case IDENT -> {
                    String lower = token.text().toLowerCase(Locale.ROOT);
                    if (peek().kind() == Kind.LPAREN) {
                        next();
                        List<Expr> args = new ArrayList<>();
                        if (peek().kind() != Kind.RPAREN) {
                            do {
                                if (peek().kind() == Kind.OP && peek().text().equals("*")) {
                                    next();
                                    args.add(new Col(List.of("*")));
                                } else {
                                    args.add(expr());
                                }
                            } while (comma());
                        }
                        expect(Kind.RPAREN);
                        if (lower.equals("not") && args.size() == 1) {
                            return new Not(args.getFirst());
                        }
                        return new Call(lower, List.copyOf(args));
                    }
                    return switch (lower) {
                        case "true" -> new Lit(Boolean.TRUE);
                        case "false" -> new Lit(Boolean.FALSE);
                        case "null" -> {
                            if (logAnalytics) {
                                throw KqlException.parse("A null literal needs a type, such as long(null)");
                            }
                            yield new Lit(null);
                        }
                        default -> new Col(List.of(token.text()));
                    };
                }
                default -> throw KqlException.parse("Unexpected " + token + " at position " + token.position());
            }
        }

        private static final Pattern DURATION_LITERAL =
            Pattern.compile("^\\d+(\\.\\d+)?(" + KqlValues.TIMESPAN_UNITS + ")$");

        private static Object number(String text) {
            if (DURATION_LITERAL.matcher(text).matches()) {
                return KqlValues.toTimespan(text); // a timespan literal such as 7d or 30m
            }
            try {
                if (text.contains(".") || text.contains("e") || text.contains("E")) {
                    return Double.parseDouble(text);
                }
                return Long.parseLong(text);
            } catch (NumberFormatException e) {
                throw KqlException.parse("'" + text + "' is not a number");
            }
        }

        private static Object typedNumber(String text) {
            Object timespan = KqlText.parseTimespan(text);
            return timespan != null ? timespan : number(text);
        }

        /** {@code long(5)}, {@code datetime(2024-01-01)}, {@code bool(null)}: the value, or a conversion to it. */
        private static Expr typedLiteral(String token) {
            int colon = token.indexOf(':');
            String kind = token.substring(0, colon);
            String body = token.substring(colon + 1).trim();
            if (kind.equals("dynamic")) {
                return TypedExpressions.dynamic(KqlText.parseDynamic(body));
            }
            if (kind.equals("guid") || kind.equals("decimal")) {
                throw KqlException.parse("The literal " + kind + "(...) is not supported");
            }
            if (body.length() > 1 && (body.startsWith("\"") || body.startsWith("'"))
                    && body.charAt(body.length() - 1) == body.charAt(0)) {
                body = body.substring(1, body.length() - 1);
            }
            KqlType type = KqlType.named(kind);
            if (type == KqlType.DATETIME && body.isEmpty()) {
                return new Call("now", List.of());
            }
            boolean isNull = body.equals("null");
            if (!isNull && KqlText.convert(body, type) == null) {
                throw KqlException.parse("'" + body + "' is not a valid " + type.label());
            }
            return new Call("to" + type.label(), List.of(new Lit(isNull ? "" : body)));
        }

        private static Object raw(String token) {
            int colon = token.indexOf(':');
            String kind = token.substring(0, colon);
            String body = token.substring(colon + 1);
            switch (kind) {
                case "dynamic" -> {
                    try {
                        return MAPPER.readValue(body, Object.class);
                    } catch (JacksonException e) {
                        throw KqlException.parse("dynamic(...) holds invalid JSON: " + e.getOriginalMessage());
                    }
                }
                case "datetime" -> {
                    String text = body.replace("\"", "").replace("'", "").trim();
                    return KqlValues.toDateTime(text);
                }
                case "real" -> {
                    return Double.parseDouble(body.trim());
                }
                case "guid" -> {
                    return body.replace("\"", "").replace("'", "").trim();
                }
                default -> {
                    return KqlValues.toTimespan(body.replace("\"", "").replace("'", "").trim());
                }
            }
        }

        // tokens

        private Token peek() {
            return tokens.get(pos);
        }

        private Token peekAt(int offset) {
            int index = Math.min(pos + offset, tokens.size() - 1);
            return tokens.get(index);
        }

        private Token next() {
            Token token = tokens.get(pos);
            if (token.kind() != Kind.EOF) {
                pos++;
            }
            return token;
        }

        private boolean isOp(String op) {
            return peek().kind() == Kind.OP && peek().text().equals(op);
        }

        private boolean isWord(String word) {
            return peek().kind() == Kind.IDENT && peek().text().equalsIgnoreCase(word);
        }

        Token expect(Kind kind) {
            Token token = next();
            if (token.kind() != kind) {
                throw KqlException.parse("Expected " + kind.name().toLowerCase(Locale.ROOT) + " but found " + token
                    + " at position " + token.position());
            }
            return token;
        }

        private void expectOp(String op) {
            Token token = next();
            if (token.kind() != Kind.OP || !token.text().equals(op)) {
                throw KqlException.parse("Expected '" + op + "' but found " + token + " at position " + token.position());
            }
        }
    }
}
