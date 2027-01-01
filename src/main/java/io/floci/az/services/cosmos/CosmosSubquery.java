package io.floci.az.services.cosmos;

import java.util.Locale;
import java.util.Map;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A subquery that stands for a value in an expression: a scalar subquery, {@code EXISTS(...)} or {@code ARRAY(...)}.
 *
 * <p>The parser takes these out of the query text and leaves a name in their place, so the rest of the engine
 * evaluates {@code (SELECT VALUE COUNT(1) FROM t IN c.tags) > 2} as any other comparison with a name on its left.
 *
 * @param text  the subquery as written, for messages
 * @param query what runs for each row of the enclosing query
 * @see <a href="https://learn.microsoft.com/en-us/cosmos-db/query/subquery">Subqueries</a>
 */
record CosmosSubquery(Kind kind, String text, CosmosQueryEngine.ParsedQuery query) {

    enum Kind { SCALAR, EXISTS, ARRAY }

    private static final String NAME_PREFIX = "__floci_subquery_";
    private static final Pattern EXPRESSION = Pattern.compile(
            "(?i)(?:(?<![\\w.@])(EXISTS|ARRAY)\\s*)?\\(\\s*SELECT\\b");
    private static final Pattern STRING_LITERAL = Pattern.compile(CosmosQueryEngine.QUOTED_STRING);

    /**
     * Replaces every subquery of {@code sql} that is outside its FROM clause with a name, and puts it in
     * {@code found} under that name.
     *
     * @param fromStart where the FROM clause starts, whose subqueries are sources and not values
     * @param fromEnd   where the FROM clause ends, equal to {@code fromStart} when there is none
     */
    static String extract(String sql, int fromStart, int fromEnd,
                          Function<String, CosmosQueryEngine.ParsedQuery> parser, Map<String, CosmosSubquery> found) {
        String masked = maskStrings(sql);
        Matcher expression = EXPRESSION.matcher(masked);
        String prefix = unusedPrefix(sql);
        StringBuilder rewritten = new StringBuilder();
        int copied = 0;
        int next = 0;
        while (expression.find(next)) {
            int start = expression.start();
            if (start >= fromStart && start < fromEnd) {
                next = fromEnd;
                continue;
            }
            int open = masked.indexOf('(', start);
            int close = CosmosQueryEngine.matchingCloseParen(masked, open);
            if (close < 0) {
                throw CosmosQueryEngine.refused("SC1001",
                        "Syntax error, incorrect syntax near '" + sql.substring(start) + "'.");
            }
            String name = prefix + found.size() + "_";
            found.put(name, new CosmosSubquery(kind(expression.group(1)), sql.substring(start, close + 1),
                    parser.apply(sql.substring(open + 1, close).trim())));
            rewritten.append(sql, copied, start);
            if (start > 0 && CosmosQueryEngine.isNamePart(sql.charAt(start - 1))) {
                rewritten.append(' ');
            }
            rewritten.append(name);
            next = close + 1;
            copied = next;
            if (next < sql.length() && CosmosQueryEngine.isNamePart(sql.charAt(next))) {
                rewritten.append(' ');
            }
        }
        return rewritten.append(sql, copied, sql.length()).toString();
    }

    /** The start of names that {@code sql} has nowhere, so a name of the client is never taken for a subquery. */
    private static String unusedPrefix(String sql) {
        String prefix = NAME_PREFIX;
        while (sql.contains(prefix)) {
            prefix = "_" + prefix;
        }
        return prefix;
    }

    /** Whether {@code expression} reads the value of one of {@code subqueries}. */
    static boolean isReadBy(String expression, Map<String, CosmosSubquery> subqueries) {
        return subqueries.keySet().stream().anyMatch(expression::contains);
    }

    /** {@code expression} as it was written, before {@link #extract}. */
    static String restore(String expression, Map<String, CosmosSubquery> subqueries) {
        String restored = expression;
        for (Map.Entry<String, CosmosSubquery> subquery : subqueries.entrySet()) {
            restored = restored.replace(subquery.getKey(), subquery.getValue().text());
        }
        return restored;
    }

    /** {@code expression} with the content of its string literals blanked, every character at its place. */
    static String maskStrings(String expression) {
        return STRING_LITERAL.matcher(expression)
                .replaceAll(literal -> "'" + "#".repeat(literal.group().length() - 2) + "'");
    }

    private static Kind kind(String keyword) {
        return keyword == null ? Kind.SCALAR : Kind.valueOf(keyword.toUpperCase(Locale.ROOT));
    }
}
