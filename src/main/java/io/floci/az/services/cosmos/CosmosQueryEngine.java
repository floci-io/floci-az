package io.floci.az.services.cosmos;

import io.floci.core.json.CoreJackson;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * In-process query engine for the Cosmos DB SQL dialect.
 *
 * <p>Implements a substantial subset of the
 * <a href="https://learn.microsoft.com/en-us/azure/cosmos-db/nosql/query/overview">
 * Azure Cosmos DB NoSQL SQL grammar</a>, sufficient for the vast majority of
 * application queries:
 *
 * <ul>
 *   <li>SELECT * / SELECT c.field1, c.field2 / SELECT VALUE c.field</li>
 *   <li>SELECT TOP n</li>
 *   <li>FROM c.items i, FROM i IN c.items, FROM (SELECT ...) AS i, and JOIN of any of them</li>
 *   <li>Subqueries as values: (SELECT ...), EXISTS(SELECT ...) and ARRAY(SELECT ...)</li>
 *   <li>SELECT VALUE COUNT(1) / SUM / AVG / MIN / MAX — scalar aggregates</li>
 *   <li>SELECT DISTINCT c.field</li>
 *   <li>SELECT c.field, COUNT(1) AS alias FROM c GROUP BY c.field</li>
 *   <li>WHERE with =, !=, &lt;&gt;, &gt;, &gt;=, &lt;, &lt;=, IN, BETWEEN, NOT, AND, OR, parentheses, LIKE</li>
 *   <li>WHERE functions: IS_DEFINED, IS_NULL, IS_STRING, IS_NUMBER, IS_BOOL, IS_ARRAY, IS_OBJECT,
 *       IS_INTEGER, IS_PRIMITIVE, CONTAINS, STARTSWITH, ENDSWITH, ARRAY_CONTAINS,
 *       STRINGEQUALS, REGEXMATCH</li>
 *   <li>IIF(condition, trueVal, falseVal) — conditional expression</li>
 *   <li>ORDER BY field [ASC|DESC], multiple fields</li>
 *   <li>OFFSET n LIMIT m</li>
 *   <li>String functions: LOWER, UPPER, LENGTH, CONCAT, SUBSTRING, TRIM, LTRIM, RTRIM,
 *       REPLACE, REVERSE, INDEX_OF, LEFT, RIGHT, TOSTRING, STRINGJOIN, STRINGSPLIT</li>
 *   <li>Math functions: ABS, CEILING, FLOOR, ROUND, SQRT, POWER, LOG, LOG10, EXP,
 *       SIGN, TRUNC, PI, RAND</li>
 *   <li>Array functions: ARRAY_LENGTH, ARRAY_SLICE, ARRAY_CONCAT</li>
 *   <li>Named parameters (@name)</li>
 * </ul>
 */
public class CosmosQueryEngine {

    private static final Logger LOG = Logger.getLogger(CosmosQueryEngine.class);
    private static final ObjectMapper MAPPER = CoreJackson.jsonMapper();
    private static final ObjectReader STRING_READER = MAPPER.readerFor(String.class)
            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    /** A property that is not there, as opposed to one set to null. */
    private static final Object UNDEFINED = new Object();
    static final String QUOTED_STRING = "'(?:\\\\.|''|[^'\\\\])*'|\"(?:\\\\.|\"\"|[^\"\\\\])*\"";

    public record OrderByField(String path, boolean asc) {}

    /** Parsed components of a SELECT aggregate expression in the SELECT list. */
    record AggregateExpr(String type, String field, String alias) {}

    public record ParsedQuery(
            boolean countQuery,
            boolean selectValue,
            List<String> selectFields,   // null = SELECT *
            String whereClause,          // null = no filter
            List<OrderByField> orderBy,
            int top,                     // -1 = none
            int offset,
            int limit,                   // -1 = none
            String aggregateType,        // "SUM","AVG","MIN","MAX" — scalar aggregate without GROUP BY
            String aggregateField,       // field path for the aggregate (already alias-stripped)
            boolean distinct,            // SELECT DISTINCT
            List<String> groupBy,        // GROUP BY field expressions (empty = no GROUP BY)
            boolean wrappedCountProjection,
            String rootAlias,
            boolean aggregateObject,     // SELECT COUNT(1) AS n, MAX(c.x) AS m (no VALUE, no GROUP BY)
            CosmosFromClause from,       // null = no FROM clause
            Map<String, CosmosSubquery> subqueries // by the name that stands for each in the expressions
    ) {}

    public record QueryResult(List<Object> items, int count) {}

    record QueryContinuation(long consumed, String rid, List<Object> orderValues) {}

    record QueryPage(QueryResult result, QueryContinuation continuation) {}

    // -----------------------------------------------------------------------
    // Entry point
    // -----------------------------------------------------------------------

    /**
     * Substitute parameters and parse the query once.  The result can be
     * inspected (e.g. composite-index ORDER BY validation) and then passed to
     * {@link #execute(ParsedQuery, List)} without re-parsing.
     */
    public ParsedQuery prepare(String sql, List<Map<String, Object>> params) {
        ParsedQuery query = parse(normalizeWhitespace(substituteParams(sql, params)));
        requireDeclaredNames(query, null);
        return query;
    }

    public QueryResult execute(String sql, List<Map<String, Object>> params, List<Map<String, Object>> documents) {
        return execute(prepare(sql, params), documents);
    }

    public QueryResult execute(ParsedQuery q, List<Map<String, Object>> documents) {
        return executeRows(q, sourceRows(q.from(), documents));
    }

    private QueryResult executeRows(ParsedQuery q, List<Map<String, Object>> rows) {
        return evaluating(q, () -> evaluateRows(q, rows));
    }

    /** Runs {@code evaluation} of {@code q}, whose refusals then quote its subqueries as the client wrote them. */
    private static <T> T evaluating(ParsedQuery q, Supplier<T> evaluation) {
        try {
            return evaluation.get();
        } catch (IllegalArgumentException e) {
            if (e.getMessage() == null || !CosmosSubquery.isReadBy(e.getMessage(), q.subqueries())) {
                throw e;
            }
            throw new IllegalArgumentException(CosmosSubquery.restore(e.getMessage(), q.subqueries()), e);
        }
    }

    private QueryResult evaluateRows(ParsedQuery q, List<Map<String, Object>> rows) {
        List<Map<String, Object>> filtered = rows.stream()
                .map(row -> withSubqueries(q, row))
                .filter(doc -> q.whereClause() == null || evalExpr(doc, q.whereClause()))
                .collect(Collectors.toCollection(ArrayList::new));

        // Aggregates in an object projection — one row, keyed by alias
        if (q.aggregateObject()) {
            Map<String, Object> row = new LinkedHashMap<>();
            for (int i = 0; i < q.selectFields().size(); i++) {
                String expr = q.selectFields().get(i);
                AggregateExpr agg = parseAggregateExpr(expr);
                String alias = ALIAS_PATTERN.matcher(expr).find() ? agg.alias() : "$" + (i + 1);
                Object value = computeAggregate(agg.type(), agg.field(), filtered);
                if (value != UNDEFINED && (value != null || isMinMax(agg.type()))) {
                    row.put(alias, value);
                }
            }
            return new QueryResult(List.of(row), 1);
        }

        // COUNT(1) / COUNT(*) — scalar
        if (q.countQuery()) {
            Object count = (long) filtered.size();
            if (q.wrappedCountProjection()) {
                count = List.of(Map.of("item", count));
            }
            return new QueryResult(List.of(count), 1);
        }

        // SUM / AVG / MIN / MAX without GROUP BY — scalar aggregate
        if (q.aggregateType() != null && q.groupBy().isEmpty()) {
            Object value = computeAggregate(q.aggregateType(), q.aggregateField(), filtered);
            if (value == UNDEFINED) {
                return new QueryResult(List.of(), 0); // MIN / MAX of no values is undefined
            }
            Object item = value == null && !isMinMax(q.aggregateType()) ? 0L : value;
            return new QueryResult(Collections.singletonList(item), 1);
        }

        // GROUP BY — group and aggregate
        if (!q.groupBy().isEmpty()) {
            List<Object> grouped = limited(applyGroupBy(filtered, q), q);
            return new QueryResult(grouped, grouped.size());
        }

        if (!q.orderBy().isEmpty()) {
            filtered.sort(buildComparator(q.orderBy()));
        }

        if (q.distinct()) {
            List<Object> distinct = limited(projectResults(q, filtered).items(), q);
            return new QueryResult(distinct, distinct.size());
        }
        return projectResults(q, limited(filtered, q));
    }

    /** What TOP and OFFSET LIMIT leave of {@code results}. */
    private static <T> List<T> limited(List<T> results, ParsedQuery q) {
        Stream<T> stream = results.stream();
        if (q.top() >= 0) {
            stream = stream.limit(q.top());
        }
        stream = stream.skip(q.offset());
        if (q.limit() >= 0) {
            stream = stream.limit(q.limit());
        }
        return stream.collect(Collectors.toCollection(ArrayList::new));
    }

    /** The documents themselves, or one row for each combination of values when FROM names more than the container. */
    private List<Map<String, Object>> sourceRows(CosmosFromClause from, List<Map<String, Object>> documents) {
        if (from == null || from.isContainer()) {
            return documents;
        }
        CosmosFromClause.Source first = from.first();
        List<Object> values = first.subquery() != null
                ? execute(first.subquery(), documents).items()
                : documents.stream().flatMap(document -> first.walk(document).stream()).toList();
        return joinRows(from.joined(), bindRows(first, values, new QueryScope()))
                .collect(Collectors.toCollection(ArrayList::new));
    }

    /** The rows of a subquery, whose FROM clause starts from a name the outer row declares. */
    private Stream<QueryScope> subqueryRows(ParsedQuery q, QueryScope outer) {
        return q.from() == null ? Stream.of(outer) : joinRows(q.from().sources(), Stream.of(outer));
    }

    private Stream<QueryScope> joinRows(List<CosmosFromClause.Source> sources, Stream<QueryScope> rows) {
        Stream<QueryScope> joined = rows;
        for (CosmosFromClause.Source source : sources) {
            joined = joined.flatMap(row -> bindRows(source, sourceValues(source, row), row));
        }
        return joined;
    }

    private List<Object> subqueryValues(ParsedQuery q, QueryScope outer) {
        return executeRows(q, subqueryRows(q, outer).collect(Collectors.toCollection(ArrayList::new))).items();
    }

    /** Whether a subquery gives any result, which the first row that gives one settles. */
    private boolean hasResult(ParsedQuery q, QueryScope outer) {
        if (q.countQuery() || q.aggregateObject() || q.aggregateType() != null || !q.groupBy().isEmpty()) {
            return !subqueryValues(q, outer).isEmpty();
        }
        return evaluating(q, () -> subqueryRows(q, outer)
                .map(row -> withSubqueries(q, row))
                .filter(row -> q.whereClause() == null || evalExpr(row, q.whereClause()))
                .anyMatch(row -> !projectResults(q, List.of(row)).items().isEmpty()));
    }

    /** The row with the value of each subquery its expressions read, which runs only once it is read. */
    private Map<String, Object> withSubqueries(ParsedQuery q, Map<String, Object> row) {
        if (q.subqueries().isEmpty()) {
            return row;
        }
        QueryScope outer = row instanceof QueryScope scope ? scope : new QueryScope().with(q.rootAlias(), row);
        QueryScope scope = outer;
        for (Map.Entry<String, CosmosSubquery> subquery : q.subqueries().entrySet()) {
            scope = scope.with(subquery.getKey(), new LazyValue(() -> subqueryValue(subquery.getValue(), outer)));
        }
        return scope;
    }

    private Object subqueryValue(CosmosSubquery subquery, QueryScope outer) {
        return switch (subquery.kind()) {
            case EXISTS -> hasResult(subquery.query(), outer);
            case ARRAY -> subqueryValues(subquery.query(), outer);
            case SCALAR -> {
                List<Object> values = subqueryValues(subquery.query(), outer);
                if (values.size() > 1) {
                    throw refused(null, "The cardinality of a scalar subquery result set cannot be greater than one.");
                }
                yield values.isEmpty() ? UNDEFINED : values.getFirst();
            }
        };
    }

    private List<Object> sourceValues(CosmosFromClause.Source source, QueryScope row) {
        if (source.subquery() != null) {
            return subqueryValues(source.subquery(), row);
        }
        if (!row.hasBinding(source.root())) {
            throw unresolved(source.root());
        }
        return source.walk(row.binding(source.root()));
    }

    private Stream<QueryScope> bindRows(CosmosFromClause.Source source, List<Object> values, QueryScope row) {
        Stream<?> bound = source.iterated()
                ? values.stream().flatMap(value -> value instanceof List<?> list ? list.stream() : Stream.empty())
                : values.stream();
        return bound.map(value -> row.with(source.alias(), value));
    }

    QueryPage executePage(ParsedQuery q, List<Map<String, Object>> documents,
                          QueryContinuation continuation, int maxItemCount) {
        return evaluating(q, () -> evaluatePage(q, documents, continuation, maxItemCount));
    }

    private QueryPage evaluatePage(ParsedQuery q, List<Map<String, Object>> documents,
                                   QueryContinuation continuation, int maxItemCount) {
        long consumed = continuation == null ? 0 : continuation.consumed();
        if (q.from() != null && !q.from().isContainer()) {
            return rowPage(q, documents, consumed, maxItemCount);
        }
        // Legacy tokens must keep their original ordering, including ties, until the query completes.
        boolean legacyOffset = continuation != null && continuation.rid() == null;
        // Documents written by an older build, or stripped by a patch, may carry no _rid. Rid bookmarks
        // cannot address those, so the whole query falls back to offset paging rather than failing.
        // Only the documents the predicate keeps can reach the comparator, so only those are counted:
        // a poisoned document elsewhere in the container never influenced this query's order.
        List<Map<String, Object>> matching = documents.stream()
                .filter(doc -> q.whereClause() == null || evalExpr(withSubqueries(q, doc), q.whereClause()))
                .toList();
        long ridless = matching.stream().filter(doc -> ridOf(doc).isEmpty()).count();
        if (ridless > 0) {
            LOG.warnf("%d of %d matching documents have no _rid; paging this query by offset instead of a bookmark",
                    ridless, matching.size());
        }
        if (ridless > 0 && continuation != null && continuation.rid() != null) {
            // The earlier pages were ordered with an _rid tiebreak that this document set can no
            // longer reproduce. Falling back to offset paging here would index a differently ordered
            // list and silently skip or repeat documents, so the token is refused instead.
            throw new IllegalArgumentException(
                    "Continuation cannot be resumed: " + ridless + " document(s) have no _rid");
        }
        if (legacyOffset || ridless > 0
                || q.countQuery() || q.aggregateObject() || q.aggregateType() != null
                || !q.groupBy().isEmpty() || q.distinct()) {
            return offsetPage(execute(q, documents).items(), consumed, maxItemCount);
        }

        // Keep source identities and sort values until after pagination, even for scalar projections.
        Comparator<Map<String, Object>> comparator = buildComparator(q.orderBy())
                .thenComparing(CosmosQueryEngine::ridOf);
        Stream<Map<String, Object>> remaining = matching.stream().sorted(comparator);
        if (continuation != null && continuation.rid() != null) {
            remaining = remaining.filter(doc -> compareContinuation(q, doc, continuation) > 0);
        } else {
            remaining = remaining.skip(q.offset());
        }
        long available = q.top() < 0 ? Long.MAX_VALUE : Math.max(0L, (long) q.top() - q.offset());
        if (q.limit() >= 0) {
            available = Math.min(available, q.limit());
        }
        List<Map<String, Object>> rows = remaining.limit(Math.max(0L, available - consumed)).toList();
        int size = pageSize(rows.size(), maxItemCount);
        QueryContinuation next = null;
        if (size < rows.size()) {
            Map<String, Object> last = rows.get(size - 1);
            List<Object> values = q.orderBy().stream().map(order -> resolve(last, order.path())).toList();
            next = new QueryContinuation(consumed + size, ridOf(last), values);
        }
        List<Map<String, Object>> page = rows.subList(0, size).stream().map(row -> withSubqueries(q, row)).toList();
        return new QueryPage(projectResults(q, page), next);
    }

    /** One document can give many rows, so its {@code _rid} cannot say where the next page starts and a count does. */
    private QueryPage rowPage(ParsedQuery q, List<Map<String, Object>> documents, long consumed, int maxItemCount) {
        List<Map<String, Object>> ordered = documents.stream()
                .sorted(Comparator.comparing(CosmosQueryEngine::ridOf)).toList();
        return offsetPage(execute(q, ordered).items(), consumed, maxItemCount);
    }

    private QueryPage offsetPage(List<Object> items, long consumed, int maxItemCount) {
        int start = (int) Math.min(consumed, items.size());
        int size = pageSize(items.size() - start, maxItemCount);
        List<Object> page = items.subList(start, start + size);
        QueryContinuation next = start + size < items.size()
                ? new QueryContinuation(consumed + size, null, List.of()) : null;
        return new QueryPage(new QueryResult(page, size), next);
    }

    private int pageSize(int available, int maxItemCount) {
        return maxItemCount > 0 ? Math.min(available, maxItemCount) : available;
    }

    private int compareContinuation(ParsedQuery q, Map<String, Object> doc, QueryContinuation continuation) {
        for (int i = 0; i < q.orderBy().size(); i++) {
            OrderByField order = q.orderBy().get(i);
            int comparison = compareSortValues(resolve(doc, order.path()), continuation.orderValues().get(i));
            if (comparison != 0) {
                return order.asc() ? comparison : -comparison;
            }
        }
        return ridOf(doc).compareTo(continuation.rid());
    }

    /** The document's {@code _rid}, or an empty string when it carries none. */
    private static String ridOf(Map<String, Object> doc) {
        return doc.get("_rid") instanceof String rid ? rid : "";
    }

    private QueryResult projectResults(ParsedQuery q, List<Map<String, Object>> filtered) {
        List<Object> results;
        if (q.selectValue() && q.selectFields() != null && q.selectFields().size() == 1) {
            String expr = q.selectFields().get(0);
            results = filtered.stream()
                    .map(doc -> selectsDocument(doc, expr, q.rootAlias()) ? doc : resolveExprOrUndefined(doc, expr))
                    .filter(value -> value != UNDEFINED)
                    .collect(Collectors.toCollection(ArrayList::new));
        } else if (q.selectFields() == null) {
            results = filtered.stream()
                    .map(doc -> doc instanceof QueryScope row ? row.binding(q.rootAlias()) : doc)
                    .collect(Collectors.toCollection(ArrayList::new));
        } else {
            results = filtered.stream()
                    .map(doc -> (Object) projectDoc(doc, q.selectFields(), q.rootAlias()))
                    .collect(Collectors.toCollection(ArrayList::new));
        }

        // DISTINCT — deduplicate results after projection
        if (q.distinct()) {
            results = applyDistinct(results);
        }

        return new QueryResult(results, results.size());
    }

    // -----------------------------------------------------------------------
    // SQL parsing
    // -----------------------------------------------------------------------

    private static final Pattern TOP_PATTERN =
            Pattern.compile("(?i)\\s*SELECT\\s+TOP\\s+(\\d+)");
    private static final Pattern SELECT_VALUE_PATTERN = Pattern.compile(
            "(?i)\\s*SELECT\\s+(?:DISTINCT\\s+)?(?:TOP\\s+\\S+\\s+)?VALUE\\b");
    private static final Pattern LEADING_IDENTIFIER = Pattern.compile("^[a-zA-Z_][a-zA-Z0-9_]*");
    private static final Pattern NAME = Pattern.compile("(?U)(?<![\\w@])[a-zA-Z_]\\w*");
    /** What an expression spells as a name and is not one, besides the functions, which their parenthesis tells. */
    private static final Set<String> RESERVED = Set.of(
            "AND", "OR", "NOT", "IN", "BETWEEN", "LIKE", "ESCAPE", "NULL", "TRUE", "FALSE", "UNDEFINED", "UDF");
    private static final Pattern OFFSET_LIMIT_PATTERN =
            Pattern.compile("(?i)\\bOFFSET\\s+(\\d+)\\s+LIMIT\\s+(\\d+)");
    private static final Pattern ALIAS_PATTERN = Pattern.compile("(?i)\\)\\s+AS\\s+\\S+$");
    private static final Pattern DOTNET_WRAPPED_COUNT_PATTERN = Pattern.compile(
            "(?i)^SELECT\\s+VALUE\\s+\\[\\{\\s*\"item\"\\s*:\\s*COUNT\\s*\\((?:1|\\*)\\)\\s*}]\\s+FROM\\b");

    /** Whether the query, and not one of its subqueries, projects bare values ({@code SELECT VALUE}). */
    static boolean selectsValue(String sql) {
        return SELECT_VALUE_PATTERN.matcher(sql).lookingAt();
    }

    /** A query the service refuses, in the shape its SDKs read; {@code code} is null when it is not known. */
    static IllegalArgumentException refused(String code, String message) {
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("severity", "Error");
        if (code != null) {
            error.put("code", code);
        }
        error.put("message", message);
        return new IllegalArgumentException(
                "Message: " + MAPPER.writeValueAsString(Map.of("errors", List.of(error))));
    }

    private static IllegalArgumentException unresolved(String identifier) {
        return refused("SC2001", "Identifier '" + identifier + "' could not be resolved.");
    }

    private ParsedQuery parseSubquery(String sql) {
        if (Clauses.of(sql).orderBy() >= 0) {
            throw refused("SC2202", "'ORDER BY' is not supported in subqueries.");
        }
        ParsedQuery subquery = parse(sql);
        if (subquery.top() >= 0) {
            throw refused("SC2203", "'TOP' is not supported in subqueries.");
        }
        if (subquery.offset() > 0 || subquery.limit() >= 0) {
            throw refused("SC2204", "'OFFSET LIMIT' clause is not supported in subqueries.");
        }
        if (subquery.from() == null) {
            validateSources(null, subquery);
        }
        return subquery;
    }

    /** Refuses what a FROM clause with rows of its own cannot serve. */
    private static void validateSources(CosmosFromClause from, ParsedQuery q) {
        boolean selectsAll = q.selectFields() == null && !q.countQuery() && q.aggregateType() == null;
        if (selectsAll && (from == null || from.sources().size() > 1 || from.first().alias() == null)) {
            throw refused("SC2042", "'SELECT *' is only valid with a single input set.");
        }
        if (!q.groupBy().isEmpty() && !q.orderBy().isEmpty()) {
            throw refused(null, "'ORDER BY' is not supported with 'GROUP BY'.");
        }
        for (OrderByField field : q.orderBy()) {
            Matcher identifier = LEADING_IDENTIFIER.matcher(field.path());
            if (!identifier.find()) {
                continue;
            }
            if (!from.declares(identifier.group())) {
                throw unresolved(identifier.group());
            }
            if (from.isCorrelated(identifier.group())) {
                throw refused(null, "Order-by over correlated collections is not supported.");
            }
        }
    }

    /**
     * Refuses a name that no FROM clause in reach declares, whether or not there are rows to evaluate it for.
     *
     * @param outer the names the enclosing query declares, or {@code null} for a query that reads the container
     */
    private void requireDeclaredNames(ParsedQuery q, Set<String> outer) {
        if (outer == null && q.subqueries().isEmpty() && (q.from() == null || q.from().isContainer())) {
            return;
        }
        Set<String> declared = outer == null ? new HashSet<>() : new HashSet<>(outer);
        List<CosmosFromClause.Source> sources = q.from() == null ? List.of() : q.from().sources();
        for (CosmosFromClause.Source source : sources) {
            boolean readsContainer = outer == null && source == sources.getFirst();
            if (source.subquery() != null) {
                requireDeclaredNames(source.subquery(), readsContainer ? null : declared);
            } else if (!readsContainer && !declared.contains(source.root())) {
                throw unresolved(source.root());
            }
            if (source.alias() != null) {
                declared.add(source.alias());
            }
        }
        List<String> expressions = new ArrayList<>(q.groupBy());
        if (q.selectFields() != null) {
            expressions.addAll(q.selectFields());
        }
        if (q.aggregateField() != null) {
            expressions.add(q.aggregateField());
        }
        if (q.whereClause() != null) {
            expressions.add(q.whereClause());
        }
        q.subqueries().values().forEach(subquery -> requireDeclaredNames(subquery.query(), declared));
        declared.addAll(q.subqueries().keySet());
        expressions.forEach(expression -> requireDeclaredNames(expression, declared));
    }

    private static void requireDeclaredNames(String expression, Set<String> declared) {
        String text = CosmosSubquery.maskStrings(expression);
        Matcher name = NAME.matcher(text);
        while (name.find()) {
            String before = text.substring(0, name.start()).stripTrailing();
            String after = text.substring(name.end()).stripLeading();
            if ("AS".equalsIgnoreCase(name.group())) {
                return;
            }
            boolean member = before.endsWith(".");
            boolean function = after.startsWith("(");
            boolean key = after.startsWith(":") && (before.endsWith("{") || before.endsWith(","));
            if (!member && !function && !key && !declared.contains(name.group())
                    && !RESERVED.contains(name.group().toUpperCase(Locale.ROOT))) {
                throw unresolved(name.group());
            }
        }
    }

    /** Where each clause of a query starts, -1 for one it does not have. */
    private record Clauses(int from, int where, int groupBy, int orderBy, int offset, int end) {

        static Clauses of(String sql) {
            String upper = sql.toUpperCase();
            int from = indexOfKeyword(upper, "FROM", 0);
            int where = indexOfKeyword(upper, "WHERE", Math.max(from, 0));
            int groupBy = from >= 0 ? indexOfKeyword(upper, "GROUP BY", from) : -1;
            int orderBy = indexOfKeyword(upper, "ORDER BY", Math.max(from, 0));
            int offset = indexOfKeyword(upper, "OFFSET", Math.max(Math.max(orderBy, groupBy), 0));
            return new Clauses(from, where, groupBy, orderBy, offset, sql.length());
        }

        int fromEnd() {
            return from < 0 ? from : minPositive(where, groupBy, orderBy, offset, end);
        }
    }

    ParsedQuery parse(String text) {
        Map<String, CosmosSubquery> subqueries = new LinkedHashMap<>();
        Clauses written = Clauses.of(text);
        String sql = CosmosSubquery.extract(text, written.from(), written.fromEnd(), this::parseSubquery, subqueries);
        String upper = sql.toUpperCase();

        // TOP
        int top = -1;
        Matcher topM = TOP_PATTERN.matcher(sql);
        if (topM.lookingAt()) top = Integer.parseInt(topM.group(1));

        Clauses clauses = Clauses.of(sql);
        int fromIdx    = clauses.from();
        int whereIdx   = clauses.where();
        int groupByIdx = clauses.groupBy();
        int orderIdx   = clauses.orderBy();
        int offsetIdx  = clauses.offset();
        int selectEnd  = minPositive(fromIdx, whereIdx, sql.length());

        // OFFSET … LIMIT …
        int offset = 0, limit = -1;
        Matcher olM = OFFSET_LIMIT_PATTERN.matcher(sql);
        if (offsetIdx >= 0 && olM.find(offsetIdx)) {
            offset = Integer.parseInt(olM.group(1));
            limit  = Integer.parseInt(olM.group(2));
        }

        CosmosFromClause from = null;
        String rootAlias = "c";
        if (fromIdx >= 0) {
            from = CosmosFromClause.parse(sql.substring(fromIdx + 4, clauses.fromEnd()).trim(), this::parseSubquery);
            rootAlias = from.first().alias();
        }

        // WHERE clause text — ends at the first of: GROUP BY, ORDER BY, OFFSET, or end
        String where = null;
        if (whereIdx >= 0) {
            int end = minPositive(groupByIdx, orderIdx, offsetIdx, sql.length());
            where = sql.substring(whereIdx + 6, end).trim();
        }

        // ORDER BY fields — ends at OFFSET or end
        List<OrderByField> orderBy = new ArrayList<>();
        if (orderIdx >= 0) {
            int end = offsetIdx >= 0 ? offsetIdx : sql.length();
            String orderClause = sql.substring(orderIdx + 8, end).trim();
            for (String part : splitTopLevel(orderClause, ',')) {
                part = part.trim();
                if (part.isEmpty()) continue;
                boolean asc = !part.toUpperCase().endsWith(" DESC");
                String path = part.replaceAll("(?i)\\s+(ASC|DESC)$", "").trim();
                orderBy.add(new OrderByField(path, asc));
            }
        }

        // GROUP BY fields — ends at ORDER BY, OFFSET, or end
        List<String> groupBy = new ArrayList<>();
        if (groupByIdx >= 0) {
            int end = minPositive(orderIdx, offsetIdx, sql.length());
            String groupClause = sql.substring(groupByIdx + 8, end).trim();
            for (String g : splitTopLevel(groupClause, ',')) {
                String g2 = g.trim();
                if (!g2.isEmpty()) groupBy.add(g2);
            }
        }

        List<String> aggregateItems = groupBy.isEmpty() ? aggregateSelectItems(sql, upper, selectEnd) : null;

        // COUNT query: only true when there is no GROUP BY
        boolean countQuery = groupBy.isEmpty() && aggregateItems == null
                && selectsCount(upper.substring(0, selectEnd));
        if (countQuery && CosmosSubquery.isReadBy(sql.substring(0, selectEnd), subqueries)) {
            throw unsupported(CosmosSubquery.restore(sql.substring(0, selectEnd).trim(), subqueries));
        }
        boolean wrappedCountProjection = countQuery && DOTNET_WRAPPED_COUNT_PATTERN.matcher(sql).find();

        // SELECT clause
        boolean selectValue   = false;
        boolean distinct      = false;
        List<String> selectFields = null;
        String aggregateType  = null;
        String aggregateField = null;

        if (aggregateItems != null) {
            selectFields = aggregateItems;
        } else if (!countQuery) {
            int selectKw = indexOfKeyword(upper, "SELECT", 0);
            if (selectKw >= 0) {
                String selectClause = sql.substring(selectKw + 6, selectEnd).trim();
                // Strip TOP n
                selectClause = selectClause.replaceFirst("(?i)^TOP\\s+\\d+\\s+", "");

                // DISTINCT
                if (selectClause.toUpperCase().startsWith("DISTINCT ")) {
                    distinct = true;
                    selectClause = selectClause.substring(9).trim();
                }

                // VALUE — scalar expression
                if (selectClause.toUpperCase().startsWith("VALUE ")) {
                    selectValue = true;
                    selectClause = selectClause.substring(6).trim();

                    // SUM / AVG / MIN / MAX scalar aggregate
                    Matcher aggM = Pattern.compile("(?i)(SUM|AVG|MIN|MAX)\\s*\\(([^)]+)\\)").matcher(selectClause);
                    if (aggM.matches()) {
                        aggregateType  = aggM.group(1).toUpperCase();
                        aggregateField = aggM.group(2).trim();
                    } else if (!"*".equals(selectClause)) {
                        selectFields = splitTopLevel(selectClause, ',').stream()
                                .map(String::trim).filter(s -> !s.isEmpty()).toList();
                    }
                } else if (!"*".equals(selectClause)) {
                    selectFields = splitTopLevel(selectClause, ',').stream()
                            .map(String::trim).filter(s -> !s.isEmpty()).toList();
                }
            }
        }

        ParsedQuery parsed = new ParsedQuery(countQuery, selectValue, selectFields, where, orderBy, top, offset, limit,
                aggregateType, aggregateField, distinct, groupBy, wrappedCountProjection, rootAlias,
                aggregateItems != null, from, subqueries);
        requireServedSubqueries(parsed);
        if (from != null && !from.isContainer()) {
            validateSources(from, parsed);
        }
        return parsed;
    }

    /** Refuses a subquery where the engine reads a property, which would otherwise be left out of the results. */
    private void requireServedSubqueries(ParsedQuery q) {
        Stream<String> properties = Stream.concat(q.orderBy().stream().map(OrderByField::path), q.groupBy().stream());
        if (!q.groupBy().isEmpty() && q.selectFields() != null) {
            properties = Stream.concat(properties,
                    q.selectFields().stream().filter(field -> parseAggregateExpr(field) == null));
        }
        properties.filter(property -> CosmosSubquery.isReadBy(property, q.subqueries())).findFirst().ifPresent(property -> {
            throw unsupported(CosmosSubquery.restore(property, q.subqueries()));
        });
    }

    /** Whether the SELECT list counts rows itself, rather than in a subquery. */
    private static boolean selectsCount(String upperSelect) {
        return indexOfKeyword(upperSelect, "COUNT(1)", 0) >= 0 || indexOfKeyword(upperSelect, "COUNT(*)", 0) >= 0;
    }

    /** The SELECT items when every one of them is an aggregate and there is no VALUE, else null. */
    private List<String> aggregateSelectItems(String sql, String upper, int selectEnd) {
        int selectKw = indexOfKeyword(upper, "SELECT", 0);
        if (selectKw < 0) return null;
        String selectClause = sql.substring(selectKw + 6, selectEnd).trim();
        if (selectClause.toUpperCase().startsWith("VALUE ")) return null;
        List<String> items = splitTopLevel(selectClause, ',').stream()
                .map(String::trim).filter(s -> !s.isEmpty()).toList();
        if (items.isEmpty() || !items.stream().allMatch(item -> parseAggregateExpr(item) != null)) return null;
        return items;
    }

    // -----------------------------------------------------------------------
    // WHERE evaluation — recursive descent
    // -----------------------------------------------------------------------

    boolean evalExpr(Map<String, Object> doc, String expr) {
        expr = expr.trim();
        if (expr.isEmpty()) return true;
        if ("true".equalsIgnoreCase(expr)) return true;
        if ("false".equalsIgnoreCase(expr)) return false;

        // Strip balanced outer parens
        if (expr.startsWith("(") && matchingCloseParen(expr, 0) == expr.length() - 1) {
            return evalExpr(doc, expr.substring(1, expr.length() - 1));
        }

        // OR  (lower precedence → split first)
        int orIdx = findTopLevelKeyword(expr, "OR");
        if (orIdx >= 0) {
            return evalExpr(doc, expr.substring(0, orIdx).trim())
                    || evalExpr(doc, expr.substring(orIdx + 2).trim());
        }

        // AND
        int andIdx = findTopLevelKeyword(expr, "AND");
        if (andIdx >= 0) {
            return evalExpr(doc, expr.substring(0, andIdx).trim())
                    && evalExpr(doc, expr.substring(andIdx + 3).trim());
        }

        // NOT binds more tightly than AND and OR.
        boolean negatesGroup = expr.regionMatches(true, 0, "NOT(", 0, 4)
                && matchingCloseParen(expr, 3) == expr.length() - 1;
        if (negatesGroup || expr.toUpperCase().startsWith("NOT ")) {
            return !evalExpr(doc, expr.substring(3));
        }

        return evalPredicate(doc, expr);
    }

    private boolean evalPredicate(Map<String, Object> doc, String pred) {
        pred = pred.trim();
        Matcher m;

        // IS_DEFINED(c.field)
        m = Pattern.compile("(?i)IS_DEFINED\\s*\\(([^)]+)\\)").matcher(pred);
        if (m.matches()) return resolve(doc, m.group(1).trim()) != null;

        // IS_NULL(c.field)
        m = Pattern.compile("(?i)IS_NULL\\s*\\(([^)]+)\\)").matcher(pred);
        if (m.matches()) return resolve(doc, m.group(1).trim()) == null;

        // IS_INTEGER(c.field)
        m = Pattern.compile("(?i)IS_INTEGER\\s*\\(([^)]+)\\)").matcher(pred);
        if (m.matches()) {
            Object val = resolve(doc, m.group(1).trim());
            return val instanceof Long || val instanceof Integer;
        }

        // IS_PRIMITIVE(c.field)
        m = Pattern.compile("(?i)IS_PRIMITIVE\\s*\\(([^)]+)\\)").matcher(pred);
        if (m.matches()) {
            Object val = resolve(doc, m.group(1).trim());
            return val instanceof String || val instanceof Number || val instanceof Boolean || val == null;
        }

        // IS_STRING / IS_NUMBER / IS_BOOL / IS_ARRAY / IS_OBJECT
        m = Pattern.compile("(?i)(IS_STRING|IS_NUMBER|IS_BOOL|IS_ARRAY|IS_OBJECT)\\s*\\(([^)]+)\\)").matcher(pred);
        if (m.matches()) {
            Object val = resolve(doc, m.group(2).trim());
            return switch (m.group(1).toUpperCase()) {
                case "IS_STRING" -> val instanceof String;
                case "IS_NUMBER" -> val instanceof Number;
                case "IS_BOOL"   -> val instanceof Boolean;
                case "IS_ARRAY"  -> val instanceof List;
                case "IS_OBJECT" -> val instanceof Map;
                default          -> false;
            };
        }

        // CONTAINS(field, str [, ignoreCase])
        m = Pattern.compile("(?i)CONTAINS\\s*\\(([^,]+),\\s*(.+?)(?:,\\s*(true|false))?\\s*\\)").matcher(pred);
        if (m.matches()) {
            Object val  = resolve(doc, m.group(1).trim());
            String srch = textOperand(doc, m.group(2).trim());
            boolean ci  = "true".equalsIgnoreCase(m.group(3));
            if (!(val instanceof String s) || srch == null) return false;
            return ci ? s.toLowerCase().contains(srch.toLowerCase()) : s.contains(srch);
        }

        // STARTSWITH(field, str [, ignoreCase])
        m = Pattern.compile("(?i)STARTSWITH\\s*\\(([^,]+),\\s*(.+?)(?:,\\s*(true|false))?\\s*\\)").matcher(pred);
        if (m.matches()) {
            Object val = resolve(doc, m.group(1).trim());
            String srch = textOperand(doc, m.group(2).trim());
            boolean ci  = "true".equalsIgnoreCase(m.group(3));
            if (!(val instanceof String s) || srch == null) return false;
            return ci ? s.toLowerCase().startsWith(srch.toLowerCase()) : s.startsWith(srch);
        }

        // ENDSWITH(field, str [, ignoreCase])
        m = Pattern.compile("(?i)ENDSWITH\\s*\\(([^,]+),\\s*(.+?)(?:,\\s*(true|false))?\\s*\\)").matcher(pred);
        if (m.matches()) {
            Object val = resolve(doc, m.group(1).trim());
            String srch = textOperand(doc, m.group(2).trim());
            boolean ci  = "true".equalsIgnoreCase(m.group(3));
            if (!(val instanceof String s) || srch == null) return false;
            return ci ? s.toLowerCase().endsWith(srch.toLowerCase()) : s.endsWith(srch);
        }

        // STRINGEQUALS(field, str [, ignoreCase])
        m = Pattern.compile("(?i)STRINGEQUALS\\s*\\(([^,]+),\\s*(.+?)(?:,\\s*(true|false))?\\s*\\)").matcher(pred);
        if (m.matches()) {
            Object val  = resolve(doc, m.group(1).trim());
            String srch = textOperand(doc, m.group(2).trim());
            boolean ci  = "true".equalsIgnoreCase(m.group(3));
            if (!(val instanceof String s) || srch == null) return false;
            return ci ? s.equalsIgnoreCase(srch) : s.equals(srch);
        }

        // REGEXMATCH(field, regex [, flags])
        m = Pattern.compile("(?i)REGEXMATCH\\s*\\(([^,]+),\\s*(.+?)(?:,\\s*'([^']*)')?\\s*\\)").matcher(pred);
        if (m.matches()) {
            Object val   = resolve(doc, m.group(1).trim());
            String regex = textOperand(doc, m.group(2).trim());
            String flags = m.group(3) != null ? m.group(3) : "";
            if (!(val instanceof String s) || regex == null) return false;
            int pFlags = 0;
            if (flags.contains("i")) pFlags |= Pattern.CASE_INSENSITIVE;
            if (flags.contains("m")) pFlags |= Pattern.MULTILINE;
            if (flags.contains("s")) pFlags |= Pattern.DOTALL;
            return Pattern.compile(regex, pFlags).matcher(s).find();
        }

        // Both arguments are expressions: the array may itself be a parameter or literal.
        m = Pattern.compile("(?i)ARRAY_CONTAINS\\s*\\(.*\\)").matcher(pred);
        if (m.matches()) {
            return Boolean.TRUE.equals(resolveExpr(doc, pred));
        }

        // field IN (val1, val2, …)
        m = Pattern.compile("(?i)(.+?)\\s+IN\\s*\\((.+)\\)").matcher(pred);
        if (m.matches()) {
            Object val = resolve(doc, m.group(1).trim());
            for (String raw : splitTopLevel(m.group(2), ',')) {
                if (objectEquals(val, operand(doc, raw.trim()))) return true;
            }
            return false;
        }

        // field BETWEEN low AND high
        m = Pattern.compile("(?i)(.+?)\\s+BETWEEN\\s+(.+?)\\s+AND\\s+(.+)").matcher(pred);
        if (m.matches()) {
            Object val  = resolve(doc, m.group(1).trim());
            Object low  = operand(doc, m.group(2).trim());
            Object high = operand(doc, m.group(3).trim());
            return compareValues(val, low) >= 0 && compareValues(val, high) <= 0;
        }

        // field LIKE pattern
        m = Pattern.compile("(?i)(.+?)\\s+LIKE\\s+(.+)").matcher(pred);
        if (m.matches()) {
            Object val = resolveExpr(doc, m.group(1).trim());
            String pattern = textOperand(doc, m.group(2).trim());
            if (!(val instanceof String s) || pattern == null) return false;
            return likeMatches(s, pattern);
        }

        // expr OP expr  (supports function calls on either side)
        m = Pattern.compile("(.+?)\\s*(=|!=|<>|>=|<=|>|<)\\s*(.+)").matcher(pred);
        if (m.matches()) {
            Object lhs = resolveExpr(doc, m.group(1).trim());
            Object rhs = resolveExpr(doc, m.group(3).trim());
            return compare(lhs, m.group(2).trim(), rhs);
        }

        return Boolean.TRUE.equals(resolveExpr(doc, pred));
    }

    private static boolean readsSubquery(Map<String, Object> doc, String expr) {
        return doc instanceof QueryScope scope && scope.subqueries().anyMatch(expr::contains);
    }

    private static boolean isSubquery(Map<String, Object> doc, String expr) {
        return doc instanceof QueryScope scope && scope.subqueries().anyMatch(expr::equals);
    }

    /** The operand of a predicate that reads literals, which a subquery can take the place of. */
    private Object operand(Map<String, Object> doc, String text) {
        return readsSubquery(doc, text) ? resolveExpr(doc, text) : parseLiteral(text);
    }

    /** Like operand, for a predicate that searches for text: null when a subquery gives something else. */
    private String textOperand(Map<String, Object> doc, String text) {
        if (readsSubquery(doc, text)) {
            return resolveExpr(doc, text) instanceof String value ? value : null;
        }
        return stripQuotes(text);
    }

    /** Convert a SQL LIKE pattern (% and _ wildcards) to a regex and match. */
    private boolean likeMatches(String value, String pattern) {
        StringBuilder sb = new StringBuilder("^");
        for (int i = 0; i < pattern.length(); i++) {
            char c = pattern.charAt(i);
            if (c == '%') sb.append(".*");
            else if (c == '_') sb.append('.');
            else sb.append(Pattern.quote(String.valueOf(c)));
        }
        sb.append('$');
        return Pattern.compile(sb.toString(), Pattern.CASE_INSENSITIVE).matcher(value).matches();
    }

    // -----------------------------------------------------------------------
    // Field resolution
    // -----------------------------------------------------------------------

    private static final Pattern PROPERTY_ALIAS = Pattern.compile("^[a-zA-Z_][a-zA-Z0-9_]*(?=[.\\[])");
    private static final Pattern PROPERTY_MEMBER = Pattern.compile(
            "(?:^|\\.)([a-zA-Z_][a-zA-Z0-9_-]*)|\\[\\s*(\"(?:\\\\.|[^\"\\\\])*\"|'(?:\\\\.|''|[^'\\\\])*')\\s*]");

    /** Strips the FROM alias, preserving quoted member names for property resolution. */
    static String stripAlias(String path) {
        Matcher alias = PROPERTY_ALIAS.matcher(path);
        if (alias.find()) {
            int end = alias.end();
            return path.substring(path.charAt(end) == '.' ? end + 1 : end);
        }
        return path;
    }

    Object resolve(Map<String, Object> doc, String path) {
        Object value = resolveOrUndefined(doc, path);
        return value == UNDEFINED ? null : value;
    }

    /** Like resolve, but a property that is not there is UNDEFINED, not null. */
    private Object resolveOrUndefined(Map<String, Object> doc, String path) {
        if (doc instanceof QueryScope scope && scope.hasBinding(path)) {
            return scope.binding(path);
        }
        Matcher alias = PROPERTY_ALIAS.matcher(path);
        Object current = doc;
        if (alias.find() && doc instanceof QueryScope scope && scope.hasBinding(alias.group())) {
            current = scope.binding(alias.group());
        } else if (doc instanceof QueryScope) {
            return unboundInRow(path);
        }
        List<String> names = propertyNames(path);
        if (names.isEmpty() && doc instanceof QueryScope) {
            throw unsupported(path);
        }
        for (String name : names) {
            if (!(current instanceof Map<?, ?> map) || !map.containsKey(name)) {
                return UNDEFINED;
            }
            current = map.get(name);
        }
        return names.isEmpty() ? UNDEFINED : current;
    }

    /** A row has no properties of its own, so a name it does not declare is an error and not a missing property. */
    private static Object unboundInRow(String path) {
        if ("undefined".equalsIgnoreCase(path)) {
            return UNDEFINED;
        }
        Matcher identifier = LEADING_IDENTIFIER.matcher(path);
        if (identifier.find() && (identifier.end() == path.length() || !propertyNames(path).isEmpty())) {
            throw unresolved(identifier.group());
        }
        throw unsupported(path);
    }

    private static IllegalArgumentException unsupported(String expression) {
        return new IllegalArgumentException("The expression is not supported by floci-az: " + expression);
    }

    /** Shared by evaluation and composite-index validation so quoted dots stay within a member. */
    static List<String> propertyNames(String path) {
        String members = stripAlias(path);
        Matcher member = PROPERTY_MEMBER.matcher(members);
        List<String> names = new ArrayList<>();
        int end = 0;
        while (member.find()) {
            if (member.start() != end) {
                return List.of();
            }
            String key = member.group(1);
            if (key == null) {
                String literal = member.group(2);
                try {
                    key = stringLiteral(literal);
                } catch (JacksonException e) {
                    return List.of();
                }
            }
            names.add(key);
            end = member.end();
        }
        return end == members.length() ? names : List.of();
    }

    static String stringLiteral(String literal) {
        return literal.startsWith("\"") ? STRING_READER.readValue(literal) : stripQuotes(literal);
    }

    /** A row of the query: only the aliases it declares can be read. */
    private static final class QueryScope extends LinkedHashMap<String, Object> {
        private final Map<String, Object> bindings = new HashMap<>();

        private QueryScope with(String alias, Object value) {
            QueryScope next = new QueryScope();
            next.bindings.putAll(bindings);
            if (alias != null) {
                next.bind(alias, value);
            }
            return next;
        }

        private void bind(String alias, Object value) {
            bindings.put(alias, value);
        }

        private boolean hasBinding(String alias) {
            return bindings.containsKey(alias);
        }

        private Object binding(String alias) {
            Object value = bindings.get(alias);
            return value instanceof LazyValue lazy ? lazy.get() : value;
        }

        /** The names that stand for subqueries, whose values are the lazy ones. */
        private Stream<String> subqueries() {
            return bindings.entrySet().stream().filter(binding -> binding.getValue() instanceof LazyValue)
                    .map(Map.Entry::getKey);
        }
    }

    /** A value computed when it is first read, and once. */
    private static final class LazyValue {
        private final Supplier<Object> source;
        private Object value;
        private boolean computed;

        private LazyValue(Supplier<Object> source) {
            this.source = source;
        }

        private Object get() {
            if (!computed) {
                value = source.get();
                computed = true;
            }
            return value;
        }
    }

    // -----------------------------------------------------------------------
    // Projection
    // -----------------------------------------------------------------------

    /** Whether {@code expr} is the whole document; a row holds its documents under their aliases instead. */
    private static boolean selectsDocument(Map<String, Object> doc, String expr, String rootAlias) {
        return !(doc instanceof QueryScope) && expr.equals(rootAlias);
    }

    private Map<String, Object> projectDoc(Map<String, Object> doc, List<String> fields, String rootAlias) {
        Map<String, Object> result = new LinkedHashMap<>();
        int unnamed = 0;
        for (String field : fields) {
            if (isSubquery(doc, field)) {
                unnamed++;
            }
            int asIdx = findTopLevelKeyword(field, "AS");
            String expr, alias;
            if (asIdx >= 0) {
                expr  = field.substring(0, asIdx).trim();
                alias = field.substring(asIdx + 2).trim();
            } else {
                expr = field;
                if (isSubqueryWithoutValue(doc, expr)) {
                    continue;
                }
                List<String> members = propertyNames(expr);
                if (expr.contains("[") && !members.isEmpty()) {
                    result.put(members.getLast(), resolveExpr(doc, expr));
                    continue;
                }
                if (isSubquery(doc, expr)) {
                    alias = "$" + unnamed;
                } else if (expr.contains("(")) {
                    Matcher fm = Pattern.compile("(?i)(\\w+)\\s*\\(").matcher(expr);
                    alias = fm.find() ? fm.group(1).toLowerCase() : expr;
                } else {
                    alias = expr.contains(".") ? expr.substring(expr.indexOf('.') + 1) : expr;
                }
            }
            if (isSubqueryWithoutValue(doc, expr)) {
                continue;
            }
            Object val = selectsDocument(doc, expr, rootAlias) ? doc : resolveExpr(doc, expr);
            setNested(result, alias, val);
        }
        return result;
    }

    /** Whether a subquery leaves {@code expr} undefined, which gives no property and no array element. */
    private boolean isSubqueryWithoutValue(Map<String, Object> doc, String expr) {
        return readsSubquery(doc, expr) && resolveExprOrUndefined(doc, expr) == UNDEFINED;
    }

    @SuppressWarnings("unchecked")
    private void setNested(Map<String, Object> target, String path, Object value) {
        String[] parts = path.split("\\.", 2);
        if (parts.length == 1) {
            target.put(parts[0], value);
        } else {
            Map<String, Object> child = (Map<String, Object>)
                    target.computeIfAbsent(parts[0], k -> new LinkedHashMap<>());
            setNested(child, parts[1], value);
        }
    }

    // -----------------------------------------------------------------------
    // Comparison
    // -----------------------------------------------------------------------

    private boolean compare(Object docVal, String op, Object lit) {
        if (docVal == null && lit == null) return "=".equals(op);
        if (docVal == null || lit == null)  return "!=".equals(op) || "<>".equals(op);
        int cmp = compareValues(docVal, lit);
        return switch (op) {
            case "="        -> cmp == 0;
            case "!=", "<>" -> cmp != 0;
            case ">"        -> cmp > 0;
            case ">="       -> cmp >= 0;
            case "<"        -> cmp < 0;
            case "<="       -> cmp <= 0;
            default         -> false;
        };
    }

    int compareValues(Object a, Object b) {
        if (a instanceof Number na && b instanceof Number nb) {
            return Double.compare(na.doubleValue(), nb.doubleValue());
        }
        if (a instanceof String sa && b instanceof String sb) return sa.compareTo(sb);
        if (a instanceof Boolean ba && b instanceof Boolean bb) return Boolean.compare(ba, bb);
        try {
            double da = Double.parseDouble(String.valueOf(a));
            double db = Double.parseDouble(String.valueOf(b));
            return Double.compare(da, db);
        } catch (NumberFormatException ignored) {}
        return String.valueOf(a).compareTo(String.valueOf(b));
    }

    private boolean objectEquals(Object a, Object b) {
        if (a == null && b == null) return true;
        if (a == null || b == null) return false;
        if (a instanceof Number na && b instanceof Number nb)
            return Double.compare(na.doubleValue(), nb.doubleValue()) == 0;
        return a.equals(b);
    }

    // -----------------------------------------------------------------------
    // Sorting
    // -----------------------------------------------------------------------

    private Comparator<Map<String, Object>> buildComparator(List<OrderByField> orderBy) {
        Comparator<Map<String, Object>> comp = null;
        for (OrderByField ob : orderBy) {
            final String path = ob.path();
            Comparator<Map<String, Object>> single = (a, b) -> {
                Object va = resolve(a, path);
                Object vb = resolve(b, path);
                return compareSortValues(va, vb);
            };
            if (!ob.asc()) single = single.reversed();
            comp = comp == null ? single : comp.thenComparing(single);
        }
        return comp != null ? comp : (a, b) -> 0;
    }

    private int compareSortValues(Object a, Object b) {
        if (a == null && b == null) {
            return 0;
        }
        if (a == null) {
            return -1;
        }
        if (b == null) {
            return 1;
        }
        return compareValues(a, b);
    }

    // -----------------------------------------------------------------------
    // Parsing utilities
    // -----------------------------------------------------------------------

    private String substituteParams(String sql, List<Map<String, Object>> params) {
        if (params == null || params.isEmpty()) return sql;
        Map<String, String> literals = new HashMap<>();
        for (Map<String, Object> p : params) {
            String name  = (String) p.get("name");
            if (name != null) {
                literals.put(name, toLiteral(p.get("value")));
            }
        }
        // Match complete parameter tokens, never text within literals or replacement values.
        Matcher tokens = Pattern.compile(QUOTED_STRING + "|@[A-Za-z_][A-Za-z0-9_]*")
                .matcher(sql);
        return tokens.replaceAll(match -> Matcher.quoteReplacement(
                literals.getOrDefault(match.group(), match.group())));
    }

    private String toLiteral(Object value) {
        if (value == null)             return "null";
        if (value instanceof List<?> list) {
            return list.stream().map(this::toLiteral).collect(Collectors.joining(",", "[", "]"));
        }
        if (value instanceof Map<?, ?> map) {
            return map.entrySet().stream()
                    .map(entry -> toLiteral(String.valueOf(entry.getKey())) + ":" + toLiteral(entry.getValue()))
                    .collect(Collectors.joining(",", "{", "}"));
        }
        // Escape embedded quotes with SQL-standard doubling ('') rather than a
        // backslash escape.  A doubled quote keeps the string scanners' state
        // balanced across the literal boundary (they exit then immediately
        // re-enter string mode), so keyword detection — ORDER BY, AND/OR, IN —
        // is not swallowed by a value such as "Alice's".  A backslash escape
        // ('\'') would leave the scanners stuck inside a phantom string.
        if (value instanceof String s) return "'" + s.replace("\\", "\\\\").replace("'", "''") + "'";
        if (value instanceof Boolean b) return b.toString();
        return String.valueOf(value);
    }

    Object parseLiteral(String s) {
        if (s == null || s.isEmpty() || "null".equalsIgnoreCase(s)) return null;
        if ("true".equalsIgnoreCase(s))  return Boolean.TRUE;
        if ("false".equalsIgnoreCase(s)) return Boolean.FALSE;
        if ((s.startsWith("'") && s.endsWith("'")) || (s.startsWith("\"") && s.endsWith("\"")))
            return stripQuotes(s);
        try { return Long.parseLong(s); }   catch (NumberFormatException ignored) {}
        try { return Double.parseDouble(s); } catch (NumberFormatException ignored) {}
        return s;
    }

    /**
     * Strip matching outer quotes and unescape the string-literal content:
     * SQL-standard doubled quotes ({@code ''} → {@code '}) plus backslash
     * escapes ({@code \'}, {@code \"}) for hand-written SQL.  Inverse of the
     * escaping in {@link #toLiteral}.
     */
    private static String stripQuotes(String s) {
        if (s == null || s.length() < 2) return s;
        char f = s.charAt(0), l = s.charAt(s.length() - 1);
        if ((f == '\'' && l == '\'') || (f == '"' && l == '"')) {
            StringBuilder decoded = new StringBuilder();
            for (int i = 1; i < s.length() - 1; i++) {
                char current = s.charAt(i);
                if (i + 1 < s.length() - 1) {
                    char next = s.charAt(i + 1);
                    if ((current == f && next == f)
                            || (current == '\\' && (next == '\\' || next == '\'' || next == '"'))) {
                        decoded.append(next);
                        i++;
                        continue;
                    }
                }
                decoded.append(current);
            }
            return decoded.toString();
        }
        return s;
    }

    private String normalizeWhitespace(String s) {
        Matcher tokens = Pattern.compile(QUOTED_STRING + "|\\s+").matcher(s.trim());
        return tokens.replaceAll(match -> Matcher.quoteReplacement(
                Character.isWhitespace(match.group().charAt(0)) ? " " : match.group()));
    }

    // -----------------------------------------------------------------------
    // String scanning helpers
    // -----------------------------------------------------------------------

    int findTopLevelKeyword(String expr, String keyword) {
        int depth = 0;
        boolean inStr = false;
        boolean betweenRange = false;
        char strCh = 0;
        String upper = expr.toUpperCase();

        for (int i = 0; i < expr.length(); i++) {
            char c = expr.charAt(i);
            if (inStr) {
                if (c == '\\') { i++; } else if (c == strCh) { inStr = false; }
                continue;
            }
            if (c == '\'' || c == '"') { inStr = true; strCh = c; continue; }
            if (c == '(') { depth++; continue; }
            if (c == ')') { depth--; continue; }

            if (depth == 0 && keyword.equals("AND") && upper.regionMatches(i, "BETWEEN", 0, 7)
                    && i > 0 && Character.isWhitespace(expr.charAt(i - 1))
                    && i + 7 < expr.length() && Character.isWhitespace(expr.charAt(i + 7))) {
                betweenRange = true;
                i += 6;
                continue;
            }
            if (depth == 0 && upper.regionMatches(i, keyword, 0, keyword.length())) {
                int end = i + keyword.length();
                boolean beforeOk = i == 0 || !Character.isLetterOrDigit(expr.charAt(i - 1));
                boolean afterOk  = end >= expr.length() || !Character.isLetterOrDigit(expr.charAt(end));
                if (beforeOk && afterOk) {
                    // BETWEEN consumes one AND as a range separator, not a logical conjunction.
                    if (betweenRange) {
                        betweenRange = false;
                        i = end - 1;
                        continue;
                    }
                    return i;
                }
            }
        }
        return -1;
    }

    /** The first {@code keyword} at or after {@code from} that is outside string literals and parentheses, or -1. */
    static int indexOfKeyword(String upperSql, String keyword, int from) {
        // String-literal state must be tracked from position 0 — `from` may
        // otherwise land inside a quoted value (e.g. WHERE c.x = 'order by').
        int depth = 0;
        boolean inStr = false;
        char strCh = 0;
        for (int i = 0; i < upperSql.length(); i++) {
            char c = upperSql.charAt(i);
            if (inStr) {
                if (c == '\\') { i++; } else if (c == strCh) { inStr = false; }
                continue;
            }
            if (c == '\'' || c == '"') { inStr = true; strCh = c; continue; }
            if (depth == 0 && i >= from && upperSql.regionMatches(i, keyword, 0, keyword.length())) {
                int end = i + keyword.length();
                boolean beforeOk = i == 0 || !isNamePart(upperSql.charAt(i - 1)) && upperSql.charAt(i - 1) != '.';
                boolean afterOk  = end >= upperSql.length() || !isNamePart(upperSql.charAt(end));
                if (beforeOk && afterOk) return i;
            }
            if (c == '(') { depth++; } else if (c == ')') { depth = Math.max(0, depth - 1); }
        }
        return -1;
    }

    static boolean isNamePart(char c) {
        return Character.isLetterOrDigit(c) || c == '_';
    }

    static int matchingCloseParen(String s, int start) {
        int depth = 0;
        boolean inStr = false;
        char strCh = 0;
        for (int i = start; i < s.length(); i++) {
            char c = s.charAt(i);
            if (inStr) {
                if (c == '\\') { i++; } else if (c == strCh) { inStr = false; }
            } else if (c == '\'' || c == '"') {
                inStr = true;
                strCh = c;
            } else if (c == '(') {
                depth++;
            } else if (c == ')' && --depth == 0) {
                return i;
            }
        }
        return -1;
    }

    List<String> splitTopLevel(String s, char delim) {
        List<String> result = new ArrayList<>();
        int parenthesisDepth = 0;
        int bracketDepth = 0;
        int braceDepth = 0;
        boolean inStr = false;
        char strCh = 0;
        int start = 0;

        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (inStr) {
                if (c == '\\') { i++; } else if (c == strCh) { inStr = false; }
            } else if (c == '\'' || c == '"') {
                inStr = true; strCh = c;
            } else if (c == '(') { parenthesisDepth++;
            } else if (c == ')') { parenthesisDepth--;
            } else if (c == '[') { bracketDepth++;
            } else if (c == ']') { bracketDepth--;
            } else if (c == '{') { braceDepth++;
            } else if (c == '}') { braceDepth--;
            } else if (c == delim && parenthesisDepth == 0 && bracketDepth == 0 && braceDepth == 0) {
                result.add(s.substring(start, i));
                start = i + 1;
            }
        }
        result.add(s.substring(start));
        return result;
    }

    // -----------------------------------------------------------------------
    // Expression evaluation (field path, literal, or function call)
    // -----------------------------------------------------------------------

    /**
     * Evaluate any SQL expression against a document:
     * string/null/boolean/numeric literals, function calls, IIF, field paths.
     */
    Object resolveExpr(Map<String, Object> doc, String expr) {
        Object value = resolveExprOrUndefined(doc, expr);
        return value == UNDEFINED ? null : value;
    }

    /** Like resolveExpr, but a property that is not there is UNDEFINED, not null. */
    private Object resolveExprOrUndefined(Map<String, Object> doc, String expr) {
        expr = expr.trim();
        if (expr.isEmpty()) return null;
        if (expr.startsWith("(") && matchingCloseParen(expr, 0) == expr.length() - 1) {
            return resolveExprOrUndefined(doc, expr.substring(1, expr.length() - 1));
        }

        // String literal
        if ((expr.startsWith("'") && expr.endsWith("'"))
                || (expr.startsWith("\"") && expr.endsWith("\""))) {
            return stripQuotes(expr);
        }

        // null / boolean keyword literals
        if ("null".equalsIgnoreCase(expr))  return null;
        if ("true".equalsIgnoreCase(expr))  return Boolean.TRUE;
        if ("false".equalsIgnoreCase(expr)) return Boolean.FALSE;

        if (expr.startsWith("[") && expr.endsWith("]")) {
            String content = expr.substring(1, expr.length() - 1).trim();
            if (content.isEmpty()) {
                return List.of();
            }
            return splitTopLevel(content, ',').stream()
                    .filter(item -> !isSubqueryWithoutValue(doc, item))
                    .map(item -> resolveExpr(doc, item)).toList();
        }
        if (expr.startsWith("{") && expr.endsWith("}")) {
            Map<String, Object> object = new LinkedHashMap<>();
            String content = expr.substring(1, expr.length() - 1).trim();
            if (!content.isEmpty()) {
                for (String property : splitTopLevel(content, ',')) {
                    List<String> pair = splitTopLevel(property, ':');
                    if (pair.size() != 2) {
                        throw new IllegalArgumentException("Invalid object expression: " + expr);
                    }
                    if (!isSubqueryWithoutValue(doc, pair.get(1))) {
                        object.put(stripQuotes(pair.get(0).trim()), resolveExpr(doc, pair.get(1)));
                    }
                }
            }
            return object;
        }

        // Numeric literal
        if (expr.matches("-?\\d+(\\.\\d+)?([eE][+-]?\\d+)?")) {
            try { return Long.parseLong(expr); }   catch (NumberFormatException ignored) {}
            try { return Double.parseDouble(expr); } catch (NumberFormatException ignored) {}
        }

        // Function call: NAME(args…)
        int parenIdx = -1;
        boolean inStr = false;
        char strCh = 0;
        for (int i = 0; i < expr.length(); i++) {
            char c = expr.charAt(i);
            if (inStr) { if (c == '\\') { i++; } else if (c == strCh) { inStr = false; } continue; }
            if (c == '\'' || c == '"') { inStr = true; strCh = c; continue; }
            if (c == '(') { parenIdx = i; break; }
        }
        if (parenIdx > 0 && expr.endsWith(")")) {
            String fname   = expr.substring(0, parenIdx).trim().toUpperCase();
            String argsStr = expr.substring(parenIdx + 1, expr.length() - 1);

            // IIF(condition, trueVal, falseVal) — special handling
            if ("IIF".equals(fname)) {
                List<String> parts = splitTopLevel(argsStr, ',');
                if (parts.size() == 3) {
                    boolean cond = evalExpr(doc, parts.get(0).trim());
                    return resolveExprOrUndefined(doc, cond ? parts.get(1) : parts.get(2));
                }
                return null;
            }

            List<String> argExprs = splitTopLevel(argsStr, ',');
            if (!acceptsUndefined(fname)
                    && argExprs.stream().anyMatch(argument -> resolveExprOrUndefined(doc, argument) == UNDEFINED)) {
                return UNDEFINED;
            }
            return applyFunction(fname, argExprs, doc);
        }

        // Field path (default)
        return resolveOrUndefined(doc, expr);
    }

    /**
     * Whether the function has a value for an argument that is not there. For any other it is undefined too, as in
     * <a href="https://github.com/Azure/azure-cosmos-dotnet-v3/blob/dddf3cbc510a2f0f3c801248fcd1e29bb549808c/Microsoft.Azure.Cosmos/tests/Microsoft.Azure.Cosmos.Tests/Query/OfflineEngine/BuiltinFunctionEvaluator.cs#L96">
     * the query evaluator of the .NET SDK's tests</a>.
     */
    private static boolean acceptsUndefined(String function) {
        return function.startsWith("IS_") || "ARRAY_CONTAINS".equals(function);
    }

    /**
     * Evaluate a named Cosmos DB scalar function.
     * Covers string, math, and array functions from the official SQL reference.
     */
    private Object applyFunction(String fname, List<String> argExprs, Map<String, Object> doc) {
        Object a0 = argExprs.isEmpty()  ? null : resolveExpr(doc, argExprs.get(0).trim());
        Object a1 = argExprs.size() < 2 ? null : resolveExpr(doc, argExprs.get(1).trim());
        Object a2 = argExprs.size() < 3 ? null : resolveExpr(doc, argExprs.get(2).trim());

        return switch (fname) {
            // ── String functions ──────────────────────────────────────────
            case "LOWER"     -> a0 instanceof String s ? s.toLowerCase()  : a0;
            case "UPPER"     -> a0 instanceof String s ? s.toUpperCase()  : a0;
            case "LENGTH"    -> a0 instanceof String s ? (long) s.length(): null;
            case "TRIM"      -> a0 instanceof String s ? s.trim()         : a0;
            case "LTRIM"     -> a0 instanceof String s ? s.stripLeading() : a0;
            case "RTRIM"     -> a0 instanceof String s ? s.stripTrailing(): a0;
            case "REVERSE"   -> a0 instanceof String s ? new StringBuilder(s).reverse().toString() : a0;
            case "TOSTRING"  -> a0 == null ? null : String.valueOf(a0);

            case "CONCAT" -> {
                StringBuilder sb = new StringBuilder();
                for (String arg : argExprs) {
                    Object v = resolveExpr(doc, arg.trim());
                    if (v != null) sb.append(v);
                }
                yield sb.toString();
            }

            case "SUBSTRING" -> {
                if (!(a0 instanceof String s) || !(a1 instanceof Number startN)) yield null;
                int start = startN.intValue();
                if (a2 instanceof Number lenN) {
                    int end = Math.min(start + lenN.intValue(), s.length());
                    yield start < s.length() ? s.substring(start, Math.max(start, end)) : "";
                }
                yield start < s.length() ? s.substring(start) : "";
            }

            case "REPLACE" -> {
                if (!(a0 instanceof String s) || !(a1 instanceof String srch)
                        || !(a2 instanceof String repl)) yield a0;
                yield s.replace(srch, repl);
            }

            case "INDEX_OF" -> {
                if (!(a0 instanceof String s) || !(a1 instanceof String srch)) yield -1L;
                yield (long) s.indexOf(srch);
            }

            case "LEFT" -> {
                if (!(a0 instanceof String s) || !(a1 instanceof Number n)) yield a0;
                yield s.substring(0, Math.min(n.intValue(), s.length()));
            }

            case "RIGHT" -> {
                if (!(a0 instanceof String s) || !(a1 instanceof Number n)) yield a0;
                int from = Math.max(0, s.length() - n.intValue());
                yield s.substring(from);
            }

            case "STRINGEQUALS" -> {
                if (a0 == null || a1 == null) yield a0 == null && a1 == null;
                boolean ci = Boolean.TRUE.equals(a2);
                yield a0 instanceof String s0 && a1 instanceof String s1
                        ? (ci ? s0.equalsIgnoreCase(s1) : s0.equals(s1)) : a0.equals(a1);
            }

            case "STRINGJOIN" -> {
                // STRINGJOIN(separator, array)
                if (!(a1 instanceof List<?> list)) yield null;
                String sep = a0 instanceof String s ? s : "";
                yield list.stream().map(String::valueOf)
                        .collect(Collectors.joining(sep));
            }

            case "STRINGSPLIT" -> {
                // STRINGSPLIT(str, separator)
                if (!(a0 instanceof String s)) yield null;
                String sep = a1 instanceof String sep2 ? sep2 : " ";
                yield Arrays.asList(s.split(Pattern.quote(sep), -1));
            }

            // ── Math functions ────────────────────────────────────────────
            case "ABS"   -> a0 instanceof Number n ? Math.abs(n.doubleValue())   : null;
            case "CEILING" -> a0 instanceof Number n ? (long) Math.ceil(n.doubleValue())  : null;
            case "FLOOR"   -> a0 instanceof Number n ? (long) Math.floor(n.doubleValue()) : null;
            case "ROUND"   -> a0 instanceof Number n ? (long) Math.round(n.doubleValue()) : null;
            case "TRUNC"   -> a0 instanceof Number n ? (long) n.longValue() : null;
            case "SQRT"    -> a0 instanceof Number n ? Math.sqrt(n.doubleValue()) : null;
            case "POWER"   -> (a0 instanceof Number b && a1 instanceof Number e)
                    ? Math.pow(b.doubleValue(), e.doubleValue()) : null;
            case "LOG"     -> a0 instanceof Number n
                    ? (a1 instanceof Number base
                        ? Math.log(n.doubleValue()) / Math.log(base.doubleValue())
                        : Math.log(n.doubleValue()))
                    : null;
            case "LOG10"   -> a0 instanceof Number n ? Math.log10(n.doubleValue()) : null;
            case "EXP"     -> a0 instanceof Number n ? Math.exp(n.doubleValue())   : null;
            case "SIGN"    -> a0 instanceof Number n ? (long) (int) Math.signum(n.doubleValue()) : null;
            case "PI"      -> Math.PI;
            case "RAND"    -> Math.random();

            // ── Array functions ───────────────────────────────────────────
            case "ARRAY_CONTAINS" -> a0 instanceof List<?> list
                    && list.stream().anyMatch(item -> objectEquals(item, a1));
            case "ARRAY_LENGTH" -> a0 instanceof List<?> list ? (long) list.size() : null;

            case "ARRAY_SLICE" -> {
                if (!(a0 instanceof List<?> list) || !(a1 instanceof Number startN)) yield null;
                int start = startN.intValue();
                if (start < 0) start = Math.max(0, list.size() + start);
                int end = a2 instanceof Number lenN
                        ? Math.min(start + lenN.intValue(), list.size())
                        : list.size();
                yield start < list.size() ? new ArrayList<>(list.subList(start, Math.min(end, list.size()))) : List.of();
            }

            case "ARRAY_CONCAT" -> {
                List<Object> result = new ArrayList<>();
                for (String arg : argExprs) {
                    Object v = resolveExpr(doc, arg.trim());
                    if (v instanceof List<?> list) result.addAll((List<?>) list);
                }
                yield result;
            }

            default -> null;
        };
    }

    private static int minPositive(int... candidates) {
        int min = Integer.MAX_VALUE;
        for (int c : candidates) if (c >= 0) min = Math.min(min, c);
        return min == Integer.MAX_VALUE ? candidates[candidates.length - 1] : min;
    }

    // -----------------------------------------------------------------------
    // Aggregate helpers
    // -----------------------------------------------------------------------

    private Object computeAggregate(String type, String field, List<Map<String, Object>> docs) {
        if ("COUNT".equals(type)) return (long) docs.size();
        if ("MIN".equals(type) || "MAX".equals(type)) return minMax(type, field, docs);

        List<Double> values = docs.stream()
                .map(doc -> resolve(doc, field))
                .filter(v -> v instanceof Number)
                .map(v -> ((Number) v).doubleValue())
                .toList();

        if (values.isEmpty()) return null;

        return switch (type) {
            case "SUM" -> {
                double sum = values.stream().mapToDouble(Double::doubleValue).sum();
                if (isWholeNumber(sum)) {
                    yield (long) sum;
                }
                yield sum;
            }
            case "AVG" -> values.stream().mapToDouble(Double::doubleValue).average().orElse(0.0);
            default -> null;
        };
    }

    // MIN / MAX take null, booleans and strings too; across types: null < boolean < number < string.
    // A missing property is skipped, and no values at all give UNDEFINED.
    private Object minMax(String type, String field, List<Map<String, Object>> docs) {
        Comparator<Object> order = Comparator.comparingInt(this::minMaxTypeRank).thenComparing(this::compareValues);
        List<Object> values = docs.stream()
                .map(doc -> resolveOrUndefined(doc, field))
                .filter(v -> minMaxTypeRank(v) >= 0)
                .toList();
        if (values.isEmpty()) return UNDEFINED;
        Object result = "MIN".equals(type) ? Collections.min(values, order) : Collections.max(values, order);
        return result instanceof Number n && isWholeNumber(n.doubleValue()) ? n.longValue() : result;
    }

    private int minMaxTypeRank(Object v) {
        if (v == null) return 0;
        if (v instanceof Boolean) return 1;
        if (v instanceof Number) return 2;
        if (v instanceof String) return 3;
        return -1;
    }

    private static boolean isMinMax(String type) {
        return "MIN".equals(type) || "MAX".equals(type);
    }

    private boolean isWholeNumber(double d) {
        return !Double.isInfinite(d) && !Double.isNaN(d) && d == Math.floor(d);
    }

    private AggregateExpr parseAggregateExpr(String expr) {
        Matcher m = Pattern.compile(
                "(?i)(COUNT|SUM|AVG|MIN|MAX)\\s*\\(([^)]+)\\)(?:\\s+[Aa][Ss]\\s+(\\S+))?")
                .matcher(expr.trim());
        if (m.matches()) {
            String type  = m.group(1).toUpperCase();
            String field = m.group(2).trim();
            String alias = m.group(3) != null ? m.group(3) : type.toLowerCase();
            return new AggregateExpr(type, field, alias);
        }
        return null;
    }

    private List<Object> applyGroupBy(List<Map<String, Object>> docs, ParsedQuery q) {
        Map<String, List<Map<String, Object>>> groups = new LinkedHashMap<>();
        for (Map<String, Object> doc : docs) {
            StringBuilder key = new StringBuilder();
            for (String gbField : q.groupBy()) {
                Object val = resolve(doc, gbField);
                key.append(val == null ? "\0null\0" : val).append(' ');
            }
            groups.computeIfAbsent(key.toString(), k -> new ArrayList<>()).add(doc);
        }

        List<Object> results = new ArrayList<>();
        for (List<Map<String, Object>> group : groups.values()) {
            Map<String, Object> row = new LinkedHashMap<>();

            for (String gbField : q.groupBy()) {
                Object val = resolve(group.get(0), gbField);
                String key = gbField.contains(".")
                        ? gbField.substring(gbField.lastIndexOf('.') + 1)
                        : gbField;
                row.put(key, val);
            }

            if (q.selectFields() != null) {
                for (String expr : q.selectFields()) {
                    AggregateExpr agg = parseAggregateExpr(expr);
                    if (agg != null) {
                        Object val = computeAggregate(agg.type(), agg.field(), group);
                        if (val != UNDEFINED) {
                            row.put(agg.alias(), val == null && !isMinMax(agg.type()) ? 0L : val);
                        }
                    }
                }
            }

            results.add(row);
        }
        return results;
    }

    private List<Object> applyDistinct(List<Object> items) {
        List<Object> result = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (Object item : items) {
            try {
                String key = MAPPER.writeValueAsString(item);
                if (seen.add(key)) result.add(item);
            } catch (JacksonException e) {
                result.add(item);
            }
        }
        return result;
    }
}
