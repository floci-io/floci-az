package io.floci.az.services.cosmos;

import tools.jackson.core.JacksonException;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The FROM clause of a query: a first source and the sources joined to it.
 *
 * @see <a href="https://learn.microsoft.com/en-us/cosmos-db/query/from">FROM</a>
 * @see <a href="https://learn.microsoft.com/en-us/cosmos-db/query/join">Self-joins</a>
 */
record CosmosFromClause(List<Source> sources) {

    private static final String NAME = "[^\\s.\\[\\](),]+";
    private static final Pattern ITERATED = Pattern.compile("(?is)(" + NAME + ")\\s+IN\\b\\s*(.+)");
    private static final Pattern ALIAS = Pattern.compile("(?is)\\s*(?:\\bAS\\s+)?(" + NAME + ")");
    private static final Pattern SELECT = Pattern.compile("(?is)\\s*SELECT\\b.*");
    private static final Pattern ROOT = Pattern.compile(NAME);
    private static final Pattern STEP = Pattern.compile("\\s*(?:\\.\\s*(" + NAME + ")|\\[\\s*(?:(\\d+)|("
            + CosmosQueryEngine.QUOTED_STRING + "))\\s*])");

    /**
     * One input of the query.
     *
     * @param alias    the name its values go by, or {@code null} when it has none
     * @param root     the container or the earlier alias the path starts from, {@code null} for a subquery
     * @param steps    the property names and array indexes that follow the root
     * @param subquery the query that gives the values, {@code null} for a path
     * @param iterated whether the values are the elements of the arrays found ({@code alias IN ...})
     */
    record Source(String alias, String root, List<Object> steps, CosmosQueryEngine.ParsedQuery subquery,
                  boolean iterated) {

        /** What the path finds under {@code value}: one value, or none when a step is missing. */
        List<Object> walk(Object value) {
            Object current = value;
            for (Object step : steps) {
                if (step instanceof Integer index && current instanceof List<?> list && index < list.size()) {
                    current = list.get(index);
                } else if (step instanceof String name && current instanceof Map<?, ?> map && map.containsKey(name)) {
                    current = map.get(name);
                } else {
                    return List.of();
                }
            }
            return Collections.singletonList(current);
        }
    }

    static CosmosFromClause parse(String text, Function<String, CosmosQueryEngine.ParsedQuery> subqueries) {
        List<Source> sources = new ArrayList<>();
        Set<String> aliases = new HashSet<>();
        for (String part : splitJoins(text)) {
            Source source = parseSource(part, subqueries);
            if (source.alias() != null && !aliases.add(source.alias())) {
                throw CosmosQueryEngine.refused(null, "The input alias '" + source.alias()
                        + "' is specified more than once in the FROM clause.");
            }
            sources.add(source);
        }
        return new CosmosFromClause(List.copyOf(sources));
    }

    Source first() {
        return sources.getFirst();
    }

    List<Source> joined() {
        return sources.subList(1, sources.size());
    }

    /** Whether the query reads whole documents under one name, which needs no rows of its own. */
    boolean isContainer() {
        return sources.size() == 1 && first().subquery() == null && !first().iterated() && first().steps().isEmpty();
    }

    /** Whether {@code alias} names something other than what the query starts from, which has no order in an index. */
    boolean isCorrelated(String alias) {
        return sources.stream().anyMatch(source -> alias.equals(source.alias())
                && (source.iterated() || source != first()));
    }

    boolean declares(String alias) {
        return sources.stream().anyMatch(source -> alias.equals(source.alias()));
    }

    private static List<String> splitJoins(String text) {
        List<String> parts = new ArrayList<>();
        String upper = text.toUpperCase();
        int start = 0;
        int join = CosmosQueryEngine.indexOfKeyword(upper, "JOIN", 0);
        while (join >= 0) {
            parts.add(text.substring(start, join).trim());
            start = join + 4;
            join = CosmosQueryEngine.indexOfKeyword(upper, "JOIN", start);
        }
        parts.add(text.substring(start).trim());
        return parts;
    }

    private static Source parseSource(String text, Function<String, CosmosQueryEngine.ParsedQuery> subqueries) {
        Matcher iterated = ITERATED.matcher(text);
        if (iterated.matches()) {
            return parseExpression(iterated.group(2), iterated.group(1), subqueries);
        }
        return parseExpression(text, null, subqueries);
    }

    private static Source parseExpression(String text, String iteratedAlias,
                                          Function<String, CosmosQueryEngine.ParsedQuery> subqueries) {
        if (text.startsWith("(")) {
            int close = CosmosQueryEngine.matchingCloseParen(text, 0);
            if (close < 0 || !SELECT.matcher(text.substring(1, close)).matches()) {
                throw syntaxError(text);
            }
            CosmosQueryEngine.ParsedQuery subquery = subqueries.apply(text.substring(1, close).trim());
            return source(null, List.of(), subquery, text.substring(close + 1), iteratedAlias, null);
        }
        Matcher root = ROOT.matcher(text);
        if (!root.lookingAt()) {
            throw syntaxError(text);
        }
        List<Object> steps = new ArrayList<>();
        int end = root.end();
        Matcher step = STEP.matcher(text);
        while (step.find(end) && step.start() == end) {
            if (step.group(2) != null) {
                steps.add(index(step.group(2)));
            } else {
                steps.add(step.group(1) != null ? step.group(1) : name(step.group(3)));
            }
            end = step.end();
        }
        Object last = steps.isEmpty() ? root.group() : steps.getLast();
        return source(root.group(), List.copyOf(steps), null, text.substring(end), iteratedAlias,
                last instanceof String name ? name : null);
    }

    private static Source source(String root, List<Object> steps, CosmosQueryEngine.ParsedQuery subquery,
                                 String rest, String iteratedAlias, String inferredAlias) {
        if (rest.isBlank()) {
            boolean iterated = iteratedAlias != null;
            return new Source(iterated ? iteratedAlias : inferredAlias, root, steps, subquery, iterated);
        }
        Matcher alias = ALIAS.matcher(rest);
        if (iteratedAlias != null || !alias.matches()) {
            throw syntaxError(rest.trim());
        }
        return new Source(alias.group(1), root, steps, subquery, false);
    }

    private static String name(String literal) {
        try {
            return CosmosQueryEngine.stringLiteral(literal);
        } catch (JacksonException e) {
            throw syntaxError(literal);
        }
    }

    private static Integer index(String digits) {
        try {
            return Integer.valueOf(digits);
        } catch (NumberFormatException e) {
            throw syntaxError(digits);
        }
    }

    private static IllegalArgumentException syntaxError(String near) {
        return CosmosQueryEngine.refused("SC1001", "Syntax error, incorrect syntax near '" + near + "'.");
    }
}
