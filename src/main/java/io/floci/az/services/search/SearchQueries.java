package io.floci.az.services.search;

import io.floci.az.core.AzureRequest;
import io.floci.az.core.JacksonConfig;
import io.floci.az.services.search.SearchDocuments.Refused;
import io.floci.az.services.search.SearchOData.Params;
import io.floci.az.services.search.SearchSolrSchema.Layout;
import io.floci.az.services.search.SearchSolrSchema.TextField;
import io.floci.az.services.search.SearchSolrSchema.VectorField;
import io.floci.az.services.search.SearchVectors.Fused;
import io.floci.az.services.search.SearchVectors.Match;
import io.floci.az.services.search.SearchVectors.Ranked;
import io.floci.az.services.search.SearchVectors.VectorQuery;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.MissingNode;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Searching an index: {@code Documents_SearchPost} and {@code Documents_SearchGet} of the data-plane spec
 * ({@code searchindex.json}), run by the Solr sidecar.
 *
 * <pre>
 *   POST /indexes('{index}')/docs/search.post.search   (a SearchRequest body)
 *   GET  /indexes('{index}')/docs?search=...            (the same, as query parameters)
 * </pre>
 *
 * <p>The simple syntax runs on Solr's {@code simple} parser, which is Lucene's {@code SimpleQueryParser}, as Azure's
 * is, limited to the operators Azure documents. {@code queryType=full} runs on {@code edismax}, the classic Lucene
 * syntax over several fields: fielded terms, fuzzy, proximity, boosts, wildcards and regular expressions. Both search
 * the searchable fields, or those {@code searchFields} names, weighted by the scoring profile's text weights, and add
 * up a term's score over the fields. {@code searchMode} sets the default operator. Highlights come from Solr's unified
 * highlighter. The hits are read from storage, so they carry exactly what a lookup answers.
 *
 * <p>{@code filter} ({@link SearchFilter}), {@code orderby} ({@link SearchOrderBy}), {@code facets}
 * ({@link SearchFacets}) and a scoring profile's functions ({@link SearchScoring}) run on the value fields and child
 * documents of {@link SearchSolrSchema}; the query goes to Solr as a JSON query with the filter, so its parts never
 * need escaping. {@code vectorQueries} ({@link SearchVectors}) run as Solr k-nearest-neighbour queries, one per field
 * of each query, fused with the text query's matches when there is text. A property this api-version does not know
 * is ignored, so a newer SDK's request still runs.
 *
 * <p>Paging follows the spec and Microsoft Learn: with no {@code top}, a page holds 50 results; a page never holds more
 * than 1000. When a query has more results than its page holds, the answer carries {@code @search.nextPageParameters}
 * (the request with {@code skip} moved on) and {@code @odata.nextLink}, which the SDKs follow.
 */
@ApplicationScoped
public class SearchQueries {

    private static final Logger LOG = Logger.getLogger(SearchQueries.class);
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private static final String DOCS = "docs";
    private static final String POST_OPERATION = "search.post.search";

    static final int DEFAULT_PAGE = 50;
    static final int MAX_PAGE = 1000;
    static final int MAX_SKIP = 100000;

    private static final String INT32 = "Edm.Int32";
    private static final String BOOLEAN = "Edm.Boolean";
    private static final String DOUBLE = "Edm.Double";
    private static final String STRING = "Edm.String";
    private static final String COLLECTION = "Collection(Edm.String)";
    private static final String UNAVAILABLE = "ServiceUnavailable";

    /** Azure's simple syntax: Lucene's simple parser without the fuzzy and proximity operators. */
    private static final String SIMPLE_OPERATORS = "AND,OR,NOT,PREFIX,PHRASE,PRECEDENCE,ESCAPE,WHITESPACE";
    /**
     * What the full syntax keeps as it is, a quoted phrase, an escaped character or a fielded regular expression, and
     * what it rewrites, a regular expression without a field. Field paths are added per index.
     */
    private static final String FULL_SYNTAX_TOKENS = "(?<keep>\"(?:[^\"\\\\]|\\\\.)*\"|\\\\.|(?<=:)/(?:[^/\\\\]|\\\\.)+/)"
            + "|(?<regex>(?<=^|[\\s(+\\-!])/(?:[^/\\\\]|\\\\.)+/)";
    private static final String DEFAULT_PRE_TAG = "<em>";
    private static final String DEFAULT_POST_TAG = "</em>";
    /** How many highlights a field answers at most, unless the request says otherwise (Learn: five). */
    private static final int HIGHLIGHT_SNIPPETS = 5;
    /**
     * A {@code highlight} entry with its own limit, {@code description-10} (Learn, "Hit highlighting"). A field name
     * has no dash, so a dash and a number can only be the limit.
     */
    private static final Pattern HIGHLIGHT_LIMIT = Pattern.compile("(.+)-([1-9][0-9]{0,8})");

    /** The {@code SearchRequest} properties and the EDM type each must have. */
    private static final Map<String, String> TYPES = types();

    /** The query-string parameters of the GET form, by the {@code SearchRequest} property they stand for. */
    private static final Map<String, String> GET_PARAMETERS = Map.ofEntries(
            Map.entry("search", "search"), Map.entry("$count", "count"), Map.entry("$top", "top"),
            Map.entry("$skip", "skip"), Map.entry("$select", "select"), Map.entry("$filter", "filter"),
            Map.entry("$orderby", "orderby"), Map.entry("facet", "facets"), Map.entry("highlight", "highlight"),
            Map.entry("highlightPreTag", "highlightPreTag"), Map.entry("highlightPostTag", "highlightPostTag"),
            Map.entry("minimumCoverage", "minimumCoverage"), Map.entry("scoringProfile", "scoringProfile"),
            Map.entry("scoringParameter", "scoringParameters"), Map.entry("searchFields", "searchFields"),
            Map.entry("searchMode", "searchMode"), Map.entry("queryType", "queryType"),
            Map.entry("sessionId", "sessionId"), Map.entry("scoringStatistics", "scoringStatistics"),
            Map.entry("semanticConfiguration", "semanticConfiguration"),
            Map.entry("semanticErrorHandling", "semanticErrorHandling"),
            Map.entry("semanticMaxWaitInMilliseconds", "semanticMaxWaitInMilliseconds"),
            Map.entry("answers", "answers"), Map.entry("captions", "captions"),
            Map.entry("semanticQuery", "semanticQuery"), Map.entry("debug", "debug"));

    /** The enumerations of {@code SearchRequest} this class reads, with their values. */
    private static final Map<String, List<String>> ENUMS = Map.of(
            "searchMode", List.of("any", "all"),
            "queryType", List.of("simple", "full", "semantic"),
            "vectorFilterMode", List.of(SearchVectors.POST_FILTER, SearchVectors.PRE_FILTER,
                    SearchVectors.STRICT_POST_FILTER));
    /** The most documents an exact vector comparison reads. */
    private static final int MAX_EXACT = 100000;
    /** The values of {@code debug} (QueryDebugMode), lower-cased. */
    private static final List<String> DEBUG_MODES = List.of("disabled", "semantic", "vector", "queryrewrites",
            "innerhits", "all");
    /** The tag of the request's filter in a vector query that applies it after the nearest neighbours. */
    private static final String POST_FILTER_TAG = "azf";

    /**
     * What a search asks Solr, read and checked from the request.
     *
     * @param params    the Solr parameters, but for {@code json}
     * @param json      the JSON request: the query and its filters
     * @param facets    the facets, or null when the request asks for none
     * @param fields    the searched fields
     * @param highlight the highlighted fields, in the order the request names them
     * @param skip      the results to skip
     * @param top       the results wanted, or null for no limit
     */
    record Plan(List<Map.Entry<String, String>> params, Map<String, Object> json, SearchFacets.Plan facets,
                List<TextField> fields, List<TextField> highlight, int skip, Integer top) {
    }

    private final SearchIndexes indexes;
    private final SearchDocuments documents;
    private final SearchIndexSync sync;
    private final SearchSynonymMaps synonymMaps;
    private final SearchSolrClient client;
    private final SearchVectorizer vectorizer;

    @Inject
    public SearchQueries(SearchIndexes indexes, SearchDocuments documents, SearchIndexSync sync,
                         SearchSolrClient client, SearchSynonymMaps synonymMaps, SearchVectorizer vectorizer) {
        this.indexes = indexes;
        this.documents = documents;
        this.sync = sync;
        this.client = client;
        this.synonymMaps = synonymMaps;
        this.vectorizer = vectorizer;
    }

    /** Whether the path after the index is a search: {@code docs} alone, or {@code docs/search.post.search}. */
    static boolean addresses(List<String> rest) {
        return rest.size() == 1 && DOCS.equalsIgnoreCase(rest.getFirst())
                || rest.size() == 2 && DOCS.equalsIgnoreCase(rest.getFirst())
                && POST_OPERATION.equalsIgnoreCase(rest.get(1));
    }

    /** Serves a search of {@code index}; {@link #addresses} said the path is one. */
    public Response handle(AzureRequest req, String cloud, String service, String index, List<String> rest,
                           String serviceUrl, BooleanSupplier semanticEnabled) {
        boolean post = rest.size() == 2;
        String method = req.method().toUpperCase(Locale.ROOT);
        if (!method.equals(post ? "POST" : "GET")) {
            return SearchErrors.methodNotAllowed();
        }
        try {
            Map<String, Object> request = read(req, post, TYPES, GET_PARAMETERS, ENUMS);
            debugModes(request);
            // Calls to embedding endpoints and image URLs may be slow: they are made before the index is locked.
            Map<String, List<Number>> embedded = embedded(request, cloud, service, index, semanticEnabled);
            // The definition is read under the index's lock, so the collection is built from the current one.
            return sync.locked(cloud, service, index, () -> {
                Map<String, Object> definition = indexes.find(cloud, service, index)
                        .orElseThrow(() -> new Refused(SearchErrors.indexNotFound(service, index)));
                return search(req, request, definition, cloud, service, index, post, serviceUrl, semanticEnabled,
                        embedded);
            });
        } catch (Refused refused) {
            return refused.response();
        }
    }

    /**
     * The vectors of the request's {@code text} and image queries, by {@link #embedKey}, vectorized outside the
     * index's lock. Empty when there are none, or when the index does not exist (the search then says so).
     */
    private Map<String, List<Number>> embedded(Map<String, Object> request, String cloud, String service,
                                               String index, BooleanSupplier semanticEnabled) {
        if (!(request.get("vectorQueries") instanceof List<?> sent) || sent.isEmpty()) {
            return Map.of();
        }
        Optional<Map<String, Object>> definition = indexes.find(cloud, service, index);
        if (definition.isEmpty()) {
            return Map.of();
        }
        List<VectorQuery> queries = SearchVectors.read(sent, SearchSolrSchema.layout(definition.get()));
        if (queries.stream().noneMatch(query -> query.input() != null)) {
            return Map.of();
        }
        // The rest of the request is checked first: one it refuses calls no endpoint.
        if (SearchSemantic.asked(request)) {
            SearchSemantic.read(request, definition.get(), semanticEnabled.getAsBoolean());
        }
        Plan plan = plan(request, definition.get());
        if (!matchesAll(request)) {
            refuseMissingSynonymMaps(plan.fields(), cloud, service);
        }
        SearchDocuments.selection((String) request.get("select"), SearchDocuments.fields(definition.get()));
        Map<String, List<Number>> embedded = new HashMap<>();
        for (int i = 0; i < queries.size(); i++) {
            VectorQuery query = queries.get(i);
            if (query.input() == null) {
                continue;
            }
            for (VectorField field : query.fields()) {
                embedded.computeIfAbsent(embedKey(i, field),
                        ignored -> vectorizer.embed(definition.get(), field, query.input()));
            }
        }
        return embedded;
    }

    /** The key of a query's vector for a field: fields with the same profile and shape share one. */
    private static String embedKey(int query, VectorField field) {
        return query + "\0" + field.profile() + "\0" + field.dimensions() + "\0" + field.element();
    }

    /** The modes {@code debug} names, lower-cased: one, or several joined by {@code |}. */
    static Set<String> debugModes(Map<String, Object> request) {
        if (!(request.get("debug") instanceof String sent) || sent.isBlank()) {
            return Set.of();
        }
        Set<String> modes = new HashSet<>();
        for (String mode : sent.split("\\|")) {
            String named = mode.trim().toLowerCase(Locale.ROOT);
            if (!DEBUG_MODES.contains(named)) {
                throw new Refused(SearchErrors.invalid("Requested value '" + mode.trim() + "' was not found."));
            }
            modes.add(named);
        }
        return modes;
    }

    private Response search(AzureRequest req, Map<String, Object> request, Map<String, Object> definition,
                            String cloud, String service, String index, boolean post, String serviceUrl,
                            BooleanSupplier semanticEnabled, Map<String, List<Number>> embedded) {
        SearchSemantic.Request semantic = SearchSemantic.asked(request)
                ? SearchSemantic.read(request, definition, semanticEnabled.getAsBoolean()) : null;
        Plan plan = plan(request, definition);
        if (!matchesAll(request)) {
            refuseMissingSynonymMaps(plan.fields(), cloud, service);
        }
        Optional<Map<String, Object>> selection = SearchDocuments.selection((String) request.get("select"),
                SearchDocuments.fields(definition));
        // The semantic ranker reranks the query's first matches; the page is taken from what it answers.
        Map<String, Object> matched = request;
        Plan matching = plan;
        if (semantic != null) {
            matched = new LinkedHashMap<>(request);
            matched.put("skip", 0);
            matched.put("top", SearchSemantic.RERANKED);
            matching = plan(matched, definition);
        }

        Hits hits;
        if (matched.get("vectorQueries") instanceof List<?> vectorQueries && !vectorQueries.isEmpty()) {
            hits = vectorHits(matched, vectorQueries, matching, definition, cloud, service, index, embedded,
                    apiVersion(req));
        } else if (matching.fields().isEmpty() && !matchesAll(matched)) {
            // Nothing to match text in, but a search still needs the engine, as every other one does.
            available();
            hits = new Hits(0, List.of(), Map.of(), List.of(), matching.facets() == null ? null
                    : matching.facets().read(MissingNode.getInstance(), Map.of()), Map.of());
        } else {
            hits = run(matching, cloud, service, index, definition);
        }
        long reachable = hits.total();
        Map<String, SearchSemantic.Reranked> reranked = Map.of();
        List<Map<String, Object>> answers = null;
        Map<String, Map<String, Object>> stored = null;
        if (semantic != null) {
            stored = documents.stored(cloud, service, index, hits.keys());
            SearchSemantic.Result result = SearchSemantic.rerank(semantic, hits.keys(), hits.scores(), stored);
            answers = result.answers();
            int rows = plan.top() == null ? DEFAULT_PAGE : Math.min(plan.top(), MAX_PAGE);
            List<SearchSemantic.Reranked> page = result.documents().subList(
                    Math.min(plan.skip(), result.documents().size()),
                    Math.min(result.documents().size(), plan.skip() + rows));
            reranked = new LinkedHashMap<>();
            for (SearchSemantic.Reranked document : page) {
                reranked.put(document.key(), document);
            }
            hits = new Hits(hits.total(), List.copyOf(reranked.keySet()), hits.highlights(),
                    page.stream().map(SearchSemantic.Reranked::score).toList(), hits.facets(), hits.debug());
            reachable = Math.min(hits.total(), SearchSemantic.RERANKED);
        }

        int wanted = plan.top() == null ? Integer.MAX_VALUE : plan.top();
        int available = (int) Math.max(0, reachable - plan.skip());
        int shown = hits.keys().size();
        // No next page past the skip limit: a request for it would be refused.
        boolean more = Math.min(available, wanted) > shown && plan.skip() + shown <= MAX_SKIP;

        String indexUrl = serviceUrl + "/indexes('" + definition.get("name") + "')";
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("@odata.context", indexUrl + "/$metadata#docs(*)");
        if (Boolean.TRUE.equals(request.get("count"))) {
            body.put("@odata.count", hits.total());
        }
        if (request.get("minimumCoverage") != null) {
            body.put("@search.coverage", 100.0);
        }
        if (hits.facets() != null) {
            body.put("@search.facets", hits.facets());
        }
        if (answers != null) {
            body.put("@search.answers", answers);
        }
        Map<String, Object> next = null;
        if (more) {
            next = new LinkedHashMap<>(request);
            next.put("skip", plan.skip() + shown);
            if (plan.top() != null) {
                next.put("top", plan.top() - shown);
            }
            body.put("@search.nextPageParameters", next);
        }
        List<Map<String, Object>> fields = SearchDocuments.fields(definition);
        if (stored == null) {
            stored = documents.stored(cloud, service, index, hits.keys());
        }
        List<Map<String, Object>> value = new ArrayList<>();
        for (int i = 0; i < hits.keys().size(); i++) {
            String key = hits.keys().get(i);
            Map<String, Object> document = stored.get(key);
            if (document == null) {
                // Deleted after Solr caught up; the next query no longer finds it.
                continue;
            }
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("@search.score", hits.scores().get(i));
            SearchSemantic.Reranked ranked = reranked.get(key);
            if (ranked != null) {
                if (ranked.reranker() != null) {
                    result.put("@search.rerankerScore", ranked.reranker());
                }
                if (ranked.captions() != null) {
                    result.put("@search.captions", ranked.captions());
                }
            }
            Map<String, List<String>> highlights = hits.highlights().getOrDefault(key, Map.of());
            if (!plan.highlight().isEmpty() && !highlights.isEmpty()) {
                result.put("@search.highlights", highlights);
            }
            Map<String, Object> debug = new LinkedHashMap<>();
            if (ranked != null && ranked.debug() != null) {
                debug.put("semantic", ranked.debug());
                debug.put("vectors", null);
            }
            if (hits.debug().containsKey(key)) {
                debug.putAll(hits.debug().get(key));
            }
            if (!debug.isEmpty()) {
                result.put("@search.documentDebugInfo", debug);
            }
            result.putAll(SearchDocuments.project(document, fields, selection));
            value.add(result);
        }
        body.put("value", value);
        if (next != null) {
            body.put("@odata.nextLink", post
                    ? indexUrl + "/docs/" + POST_OPERATION + "?api-version=" + encode(apiVersion(req))
                    : indexUrl + "/docs?" + nextQuery(req, next));
        }
        return SearchErrors.json(200, body).build();
    }

    // ── Running the query ────────────────────────────────────────────────────

    /**
     * The hits of a page: the total, the keys and scores in rank order, each key's highlights, the facets, or null
     * when none were asked for, and each key's debug information when the request asks for it.
     */
    private record Hits(long total, List<String> keys, Map<String, Map<String, List<String>>> highlights,
                        List<Double> scores, Map<String, Object> facets, Map<String, Map<String, Object>> debug) {
    }

    private void available() {
        try {
            sync.available();
        } catch (SearchIndexSync.Unavailable e) {
            throw new Refused(SearchErrors.error(503, UNAVAILABLE, e.getMessage()));
        }
    }

    /**
     * Runs one Solr query on the index's collection, brought up to date first, with what goes wrong answered as Azure
     * answers it: {@code 503} for an engine that is not there, {@code 400} for a query Solr cannot parse.
     */
    JsonNode select(String cloud, String service, String index, Map<String, Object> definition,
                    List<Map.Entry<String, String>> params) {
        SearchIndexSync.Target target = target(cloud, service, index, definition);
        try {
            return client.select(target.engine().baseUrl(), target.collection(), params);
        } catch (SearchSolrClient.SolrUnreachable e) {
            throw unreachable(target);
        } catch (SearchSolrClient.SolrError e) {
            throw refusal(e, index);
        }
    }

    private SearchIndexSync.Target target(String cloud, String service, String index, Map<String, Object> definition) {
        try {
            return sync.current(cloud, service, index, definition);
        } catch (SearchIndexSync.Unavailable e) {
            throw new Refused(SearchErrors.error(503, UNAVAILABLE, e.getMessage()));
        }
    }

    private Refused unreachable(SearchIndexSync.Target target) {
        sync.lost(target.engine());
        return new Refused(SearchErrors.error(503, UNAVAILABLE, "The Solr sidecar stopped answering."));
    }

    private static Refused refusal(SearchSolrClient.SolrError e, String index) {
        if (e.status() == 400) {
            return new Refused(SearchErrors.invalid("Failed to parse query string: " + e.getMessage()));
        }
        LOG.warnv("Search: Solr answered {0} to a query of index {1}: {2}", e.status(), index, e.getMessage());
        return new Refused(SearchErrors.error(503, UNAVAILABLE, "The Solr sidecar could not run the query."));
    }

    private Hits run(Plan plan, String cloud, String service, String index, Map<String, Object> definition) {
        SearchIndexSync.Target target = target(cloud, service, index, definition);
        JsonNode answer;
        Map<Integer, List<Object[]>> intervals = Map.of();
        try {
            if (plan.facets() != null && plan.facets().needsIntervals()) {
                // The lowest and highest values first; the distinct values only of a facet whose range is too wide.
                JsonNode bounds = facetsOnly(plan, target, plan.facets().boundsRequest());
                Map<String, Object> wide = plan.facets().distinctRequest(bounds);
                JsonNode distinct = wide.isEmpty() ? MissingNode.getInstance() : facetsOnly(plan, target, wide);
                intervals = plan.facets().intervals(bounds, distinct);
            }
            List<Map.Entry<String, String>> params = new ArrayList<>(plan.params());
            params.add(param("json", json(plan.json(), plan.facets() == null ? null : plan.facets().solr(intervals))));
            answer = client.select(target.engine().baseUrl(), target.collection(), params);
        } catch (SearchSolrClient.SolrUnreachable e) {
            throw unreachable(target);
        } catch (SearchSolrClient.SolrError e) {
            throw refusal(e, index);
        }
        List<String> keys = new ArrayList<>();
        List<Double> scores = new ArrayList<>();
        for (JsonNode doc : answer.path("response").path("docs")) {
            keys.add(doc.path(SearchSolrSchema.KEY).asString());
            scores.add(doc.path("score").asDouble());
        }
        Map<String, Map<String, List<String>>> highlights = new LinkedHashMap<>();
        JsonNode marked = answer.path("highlighting");
        for (String key : keys) {
            Map<String, List<String>> byField = new LinkedHashMap<>();
            for (TextField field : plan.highlight()) {
                List<String> fragments = new ArrayList<>();
                marked.path(key).path(field.solrName()).forEach(fragment -> fragments.add(fragment.asString()));
                if (!fragments.isEmpty()) {
                    byField.put(field.path(), fragments);
                }
            }
            highlights.put(key, byField);
        }
        Map<String, Object> facets = plan.facets() == null ? null
                : plan.facets().read(answer.path("facets"), intervals);
        return new Hits(answer.path("response").path("numFound").asLong(), keys, highlights, scores, facets,
                Map.of());
    }

    /** Runs the search's filter and query with no rows and no highlights, answering only {@code facets}. */
    private JsonNode facetsOnly(Plan plan, SearchIndexSync.Target target, Map<String, Object> facets) {
        List<Map.Entry<String, String>> params = new ArrayList<>(plan.params().stream()
                .filter(param -> !"rows".equals(param.getKey()) && !param.getKey().startsWith("hl")).toList());
        params.add(param("rows", "0"));
        params.add(param("json", json(plan.json(), facets)));
        return client.select(target.engine().baseUrl(), target.collection(), params).path("facets");
    }

    // ── Vector and hybrid queries ────────────────────────────────────────────

    /**
     * The hits of a request with vector queries: each field of each query is a ranked list, and so is the text query
     * when the request has text; the lists are fused ({@link SearchVectors#fuse}), ordered by {@code orderby} when
     * it is set, and paged. Facets count the fused documents, and highlights mark the text query's terms in the page.
     */
    private Hits vectorHits(Map<String, Object> request, List<?> sent, Plan plan, Map<String, Object> definition,
                            String cloud, String service, String index, Map<String, List<Number>> embedded,
                            String apiVersion) {
        Layout layout = SearchSolrSchema.layout(definition);
        List<VectorQuery> queries = SearchVectors.read(sent, layout);
        boolean post = SearchVectors.POST_FILTER.equals(SearchVectors.filterMode(request.get("vectorFilterMode"),
                apiVersion));
        String filter = request.get("filter") instanceof String text && !text.isBlank() ? text : null;

        List<Ranked> lists = new ArrayList<>();
        boolean text = !matchesAll(request);
        if (text) {
            List<Match> matches = new ArrayList<>();
            if (!plan.fields().isEmpty()) {
                Hits found = run(page(plan, SearchVectors.TEXT_RECALL, Part.RANKS), cloud, service, index,
                        definition);
                for (int i = 0; i < found.keys().size(); i++) {
                    matches.add(new Match(found.keys().get(i), found.scores().get(i), found.scores().get(i)));
                }
            } else {
                available();
            }
            lists.add(new Ranked(null, List.copyOf(matches), 1));
        }
        Candidates candidates = new Candidates(definition, layout, cloud, service, index);
        // Each field of each query: Solr's nearest neighbours at once, or a heap the exact pass below fills.
        List<List<Slot>> found = new ArrayList<>();
        Map<String, List<Exact>> exactByCandidates = new LinkedHashMap<>();
        for (int i = 0; i < queries.size(); i++) {
            VectorQuery query = queries.get(i);
            List<Slot> own = new ArrayList<>();
            for (VectorField field : query.fields()) {
                List<Number> vector = query.vector() != null ? query.vector() : embedded.get(embedKey(i, field));
                if (vector == null || vector.size() != (SearchVectors.packed(field) ? field.dimensions() / Byte.SIZE
                        : field.dimensions())) {
                    // The index changed after the query was vectorized: vectorized again for the field it has now.
                    vector = vectorizer.embed(definition, field, query.input());
                }
                String ownFilter = query.filterOverride() != null ? query.filterOverride() : filter;
                if (field.indexed() && !query.exhaustive()) {
                    own.add(new Slot(knn(field, vector, query.k(), ownFilter, post, definition, layout, cloud,
                            service, index), null));
                } else {
                    Exact exact = new Exact(field, new SearchVectors.Nearest(field, vector, query.k()), ownFilter);
                    String compared = post || ownFilter == null ? "" : "$" + ownFilter;
                    exactByCandidates.computeIfAbsent(compared, ignored -> new ArrayList<>()).add(exact);
                    own.add(new Slot(null, exact));
                }
            }
            found.add(own);
        }
        // One pass over the documents each filter keeps, however many fields and queries compare them.
        exactByCandidates.forEach((compared, exacts) -> candidates.each(compared.isEmpty() ? null
                : compared.substring(1), (key, document) -> {
                    for (Exact exact : exacts) {
                        SearchSolrSchema.vector(document, exact.field())
                                .ifPresent(stored -> exact.nearest().offer(key, stored));
                    }
                }));
        List<List<Ranked>> byQuery = new ArrayList<>();
        for (int i = 0; i < queries.size(); i++) {
            VectorQuery query = queries.get(i);
            List<Ranked> own = new ArrayList<>();
            for (int f = 0; f < query.fields().size(); f++) {
                VectorField field = query.fields().get(f);
                Slot slot = found.get(i).get(f);
                List<Match> matches = slot.exact() != null ? postFiltered(slot.exact(), post, candidates)
                        : slot.matches();
                own.add(new Ranked(field.path(), SearchVectors.above(matches, query.threshold(), field.metric()),
                        query.weight()));
            }
            byQuery.add(own);
            lists.addAll(own);
        }
        List<Fused> fused = SearchVectors.fuse(lists);
        if (request.get("orderby") instanceof String orderby && !orderby.isBlank() && !fused.isEmpty()) {
            fused = ordered(fused, plan, cloud, service, index, definition);
        }

        int rows = plan.top() == null ? DEFAULT_PAGE : Math.min(plan.top(), MAX_PAGE);
        List<Fused> shown = fused.subList(Math.min(plan.skip(), fused.size()),
                Math.min(fused.size(), plan.skip() + rows));
        List<String> keys = shown.stream().map(Fused::key).toList();
        Map<String, Map<String, List<String>>> highlights = Map.of();
        if (text && !plan.highlight().isEmpty() && !keys.isEmpty()) {
            highlights = run(withKeys(page(plan, keys.size(), Part.HIGHLIGHTS), keys, false), cloud, service, index,
                    definition).highlights();
        }
        Map<String, Object> facets = null;
        if (plan.facets() != null) {
            facets = fused.isEmpty() ? plan.facets().read(MissingNode.getInstance(), Map.of())
                    : run(withKeys(page(plan, 0, Part.FACETS), fused.stream().map(Fused::key).toList(), true), cloud,
                    service, index, definition).facets();
        }
        Map<String, Map<String, Object>> debug = Map.of();
        Set<String> modes = debugModes(request);
        if (modes.contains("vector") || modes.contains("all")) {
            debug = vectorDebug(keys, text ? lists.getFirst() : null, byQuery);
        }
        return new Hits(fused.size(), keys, highlights, shown.stream().map(Fused::score).toList(), facets, debug);
    }

    /**
     * The {@code k} nearest neighbours of one field, from Solr: its k-nearest-neighbour query, which filters first,
     * or, for {@code postFilter}, filters the {@code k} it found. Lucene's scores are turned into Azure's.
     */
    private List<Match> knn(VectorField field, List<Number> vector, int k, String filter, boolean post,
                            Map<String, Object> definition, Layout layout, String cloud, String service,
                            String index) {
        Params refs = new Params();
        List<Object> filters = vectorFilters(filter, post, definition, layout, refs);
        List<Map.Entry<String, String>> params = new ArrayList<>(refs.entries());
        // Lucene sizes its queue by k: no more than an index's documents are asked for.
        int topK = Math.min(k, MAX_EXACT);
        params.add(param("azv", vector.toString()));
        params.add(param("fl", SearchSolrSchema.KEY + ",score"));
        params.add(param("start", "0"));
        params.add(param("rows", Integer.toString(topK)));
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("query", "{!knn f=" + field.solrName() + " topK=" + topK + " v=$azv"
                + (post && filter != null ? " excludeTags=" + POST_FILTER_TAG : "") + "}");
        json.put("filter", filters);
        params.add(param("json", json(json, null)));
        JsonNode answer = select(cloud, service, index, definition, params);
        List<Match> matches = new ArrayList<>();
        for (JsonNode doc : answer.path("response").path("docs")) {
            double similarity = SearchVectors.similarityFromLucene(field.metric(), doc.path("score").asDouble());
            matches.add(new Match(doc.path(SearchSolrSchema.KEY).asString(),
                    SearchVectors.score(field.metric(), similarity), similarity));
        }
        return matches;
    }

    /** One field of one query: Solr's matches, or an exact comparison still to be filled. */
    private record Slot(List<Match> matches, Exact exact) {
    }

    /** One field of one query compared exactly: the best {@code k} kept so far, and the filter it applies. */
    private record Exact(VectorField field, SearchVectors.Nearest nearest, String filter) {
    }

    /**
     * An exact comparison's nearest neighbours; for {@code postFilter}, those of every document, kept when the
     * filter keeps them, which only their keys are asked of Solr for.
     */
    private static List<Match> postFiltered(Exact exact, boolean post, Candidates candidates) {
        List<Match> matches = exact.nearest().matches();
        if (!post || exact.filter() == null || matches.isEmpty()) {
            return matches;
        }
        Set<String> kept = candidates.keys(exact.filter(), matches.stream().map(Match::key).toList());
        return matches.stream().filter(match -> kept.contains(match.key())).toList();
    }

    /**
     * The documents exact comparisons read in one request, page by page from Solr in key order, so every document a
     * filter keeps is compared however many there are, and no more than a page is held at a time.
     */
    private final class Candidates {
        /** The documents read in one page. */
        private static final int PAGE = 1000;

        private final Map<String, Object> definition;
        private final Layout layout;
        private final String cloud;
        private final String service;
        private final String index;

        Candidates(Map<String, Object> definition, Layout layout, String cloud, String service, String index) {
            this.definition = definition;
            this.layout = layout;
            this.cloud = cloud;
            this.service = service;
            this.index = index;
        }

        /** Visits each stored document the filter keeps, or every document when there is none. */
        void each(String filter, BiConsumer<String, Map<String, Object>> visit) {
            pages(filter, null, keys -> documents.stored(cloud, service, index, keys).forEach(visit));
        }

        /** Which of {@code among} the filter keeps: keys only, no documents read. */
        Set<String> keys(String filter, List<String> among) {
            Set<String> kept = new HashSet<>();
            pages(filter, among, kept::addAll);
            return kept;
        }

        /** The keys a filter keeps, a page at a time, in key order, optionally only among some keys. */
        private void pages(String filter, List<String> among, Consumer<List<String>> page) {
            String cursor = "*";
            while (true) {
                Params refs = new Params();
                List<Object> filters = new ArrayList<>(vectorFilters(filter, false, definition, layout, refs));
                List<Map.Entry<String, String>> params = new ArrayList<>(refs.entries());
                if (among != null) {
                    params.add(param("azk", String.join(",", among)));
                    filters.add("{!terms f=" + SearchSolrSchema.KEY + " v=$azk}");
                }
                params.add(param("fl", SearchSolrSchema.KEY));
                params.add(param("rows", Integer.toString(PAGE)));
                params.add(param("sort", SearchSolrSchema.KEY + " asc"));
                params.add(param("cursorMark", cursor));
                Map<String, Object> json = new LinkedHashMap<>();
                json.put("query", "*:*");
                json.put("filter", filters);
                params.add(param("json", json(json, null)));
                JsonNode answer = select(cloud, service, index, definition, params);
                List<String> keys = new ArrayList<>();
                answer.path("response").path("docs").forEach(doc -> keys.add(doc.path(SearchSolrSchema.KEY)
                        .asString()));
                if (!keys.isEmpty()) {
                    page.accept(keys);
                }
                String next = answer.path("nextCursorMark").asString();
                if (keys.size() < PAGE || next.isEmpty() || next.equals(cursor)) {
                    return;
                }
                cursor = next;
            }
        }
    }

    /**
     * The filters of a vector query: the documents themselves, and the request's filter, tagged when it applies after
     * the nearest neighbours are found.
     */
    private static List<Object> vectorFilters(String filter, boolean post, Map<String, Object> definition,
                                              Layout layout, Params refs) {
        List<Object> filters = new ArrayList<>();
        filters.add(SearchSolrSchema.DEPTH + ":0");
        if (filter != null) {
            List<TextField> searchable = layout.textFields();
            Object query = SearchFilter.translate(filter, definition, layout,
                    (search, searchFields, queryType, searchMode, sink) -> textQuery(search, searchFields, queryType,
                            searchMode, definition, searchable, sink), refs).query();
            filters.add(post ? Map.of("#" + POST_FILTER_TAG, query) : query);
        }
        return filters;
    }

    /** The fused documents in {@code orderby}'s order, each keeping its score. */
    private List<Fused> ordered(List<Fused> fused, Plan plan, String cloud, String service, String index,
                                Map<String, Object> definition) {
        Map<String, Fused> byKey = new LinkedHashMap<>();
        fused.forEach(document -> byKey.put(document.key(), document));
        Plan sorted = withKeys(page(plan, fused.size(), Part.ORDER), byKey.keySet(), true);
        List<Fused> ordered = new ArrayList<>();
        for (String key : run(sorted, cloud, service, index, definition).keys()) {
            if (byKey.containsKey(key)) {
                ordered.add(byKey.get(key));
            }
        }
        return ordered;
    }

    /** A ranked list's matches by key. */
    private static Map<String, Match> byKey(Ranked list) {
        Map<String, Match> matches = new HashMap<>();
        list.matches().forEach(match -> matches.putIfAbsent(match.key(), match));
        return matches;
    }

    /** What a part of a vector search keeps of the request's plan. */
    private enum Part { RANKS, HIGHLIGHTS, FACETS, ORDER }

    /**
     * The plan for one part of a vector search, {@code rows} results from the first: the text query's own ranking
     * ({@code RANKS}, by relevance, with no {@code orderby}), its highlights, its facets, or its {@code orderby}.
     */
    private static Plan page(Plan plan, int rows, Part part) {
        List<Map.Entry<String, String>> params = new ArrayList<>();
        for (Map.Entry<String, String> param : plan.params()) {
            String name = param.getKey();
            boolean highlight = name.startsWith("hl") || name.startsWith("f.");
            if (!"start".equals(name) && !"rows".equals(name) && (part == Part.HIGHLIGHTS || !highlight)
                    && (part == Part.ORDER || !"sort".equals(name))) {
                params.add(param);
            }
        }
        params.add(param("start", "0"));
        params.add(param("rows", Integer.toString(rows)));
        return new Plan(List.copyOf(params), plan.json(), part == Part.FACETS ? plan.facets() : null, plan.fields(),
                part == Part.HIGHLIGHTS ? plan.highlight() : List.of(), 0, rows);
    }

    /**
     * The plan kept to the documents with {@code keys}. {@code everything} replaces the text query by one that
     * matches every document, as facets and ordering count the fused documents however they were found; the
     * facets come back when they are kept.
     */
    private static Plan withKeys(Plan plan, Collection<String> keys, boolean everything) {
        List<Map.Entry<String, String>> params = new ArrayList<>(plan.params());
        params.add(param("azk", String.join(",", keys)));
        Map<String, Object> json = new LinkedHashMap<>(plan.json());
        List<Object> filters = new ArrayList<>();
        if (everything) {
            // The fused documents were already admitted, each vector query by its own filter or filterOverride:
            // facets and orderby take them as they are, with no filter of the request's again.
            json.put("query", "*:*");
            filters.add(SearchSolrSchema.DEPTH + ":0");
        } else {
            filters.addAll((List<?>) plan.json().get("filter"));
        }
        filters.add("{!terms f=" + SearchSolrSchema.KEY + " v=$azk}");
        json.put("filter", List.copyOf(filters));
        return new Plan(List.copyOf(params), json, plan.facets(), plan.fields(), plan.highlight(), plan.skip(),
                plan.top());
    }

    /**
     * The {@code vectors} debug information of each document of the page: its text score and, for each vector query,
     * the score and similarity of each field that found it (the spec's {@code QueryResultDocumentSubscores}).
     */
    private static Map<String, Map<String, Object>> vectorDebug(List<String> keys, Ranked text,
                                                                 List<List<Ranked>> byQuery) {
        Map<String, Match> textMatches = text == null ? Map.of() : byKey(text);
        List<List<Map<String, Match>>> vectorMatches = byQuery.stream()
                .map(query -> query.stream().map(SearchQueries::byKey).toList()).toList();
        Map<String, Map<String, Object>> debug = new LinkedHashMap<>();
        for (String key : keys) {
            Map<String, Object> subscores = new LinkedHashMap<>();
            if (textMatches.containsKey(key)) {
                subscores.put("text", Map.of("searchScore", textMatches.get(key).score()));
            }
            List<Map<String, Object>> vectors = new ArrayList<>();
            for (int q = 0; q < byQuery.size(); q++) {
                Map<String, Object> fields = new LinkedHashMap<>();
                for (int f = 0; f < byQuery.get(q).size(); f++) {
                    Match match = vectorMatches.get(q).get(f).get(key);
                    if (match != null) {
                        Map<String, Object> result = new LinkedHashMap<>();
                        result.put("searchScore", match.score());
                        result.put("vectorSimilarity", match.similarity());
                        fields.put(byQuery.get(q).get(f).field(), result);
                    }
                }
                vectors.add(fields);
            }
            subscores.put("vectors", vectors);
            subscores.put("documentBoost", 1.0);
            Map<String, Object> info = new LinkedHashMap<>();
            info.put("vectors", Map.of("subscores", subscores));
            debug.put(key, info);
        }
        return debug;
    }

    /** The {@code json} parameter: the query, its filters and the facets, if any. */
    static String json(Map<String, Object> request, Map<String, Object> facets) {
        Map<String, Object> json = new LinkedHashMap<>(request);
        if (facets != null && !facets.isEmpty()) {
            json.put("facet", facets);
        }
        try {
            return MAPPER.writeValueAsString(json);
        } catch (JacksonException e) {
            throw new IllegalStateException("A Solr query could not be written as JSON", e);
        }
    }

    /**
     * Learn: "if you then delete a synonym map, any query that includes the fields in question fails with a 404
     * error." So does a search of a field whose map was never created, as nothing records Azure telling the two
     * apart. The words are floci-az's.
     */
    private void refuseMissingSynonymMaps(List<TextField> fields, String cloud, String service) {
        for (TextField field : fields) {
            if (field.synonymMap() != null && synonymMaps.etag(cloud, service, field.synonymMap()).isEmpty()) {
                throw new Refused(SearchErrors.error(404, SearchErrors.NO_CODE, "The synonym map '"
                        + field.synonymMap() + "' of field '" + field.path() + "' was not found in service '"
                        + service + "'."));
            }
        }
    }

    /**
     * The Solr parameters of a search, and what the answer needs to read it back. The user's text is passed by
     * reference ({@code v=$azq}), so it is never read as Solr local parameters.
     */
    static Plan plan(Map<String, Object> request, Map<String, Object> definition) {
        Layout layout = SearchSolrSchema.layout(definition);
        List<TextField> searchable = layout.textFields();
        List<TextField> fields = chosen((String) request.get("searchFields"), searchable,
                SearchDocuments.fields(definition), "searchFields");
        Map<String, Integer> highlightLimits = request.get("highlight") instanceof String names && !names.isBlank()
                ? highlightLimits(names) : Map.of();
        List<TextField> highlight = highlightLimits.isEmpty() ? List.of()
                : chosen(String.join(",", highlightLimits.keySet()), searchable, SearchDocuments.fields(definition),
                "highlight");
        Map<String, Object> profile = profile(request, definition);
        Map<String, Double> weights = weights(profile);
        Integer top = (Integer) request.get("top");
        int skip = request.get("skip") instanceof Integer value ? value : 0;
        if (top != null && top < 0) {
            throw new Refused(SearchErrors.invalid("The value of 'top' must be zero or greater."));
        }
        if (skip < 0 || skip > MAX_SKIP) {
            throw new Refused(SearchErrors.invalid("The value of 'skip' must be between 0 and " + MAX_SKIP + "."));
        }
        // The contract's constraints; Azure's wording of both errors is not checked (verify).
        if (request.get("minimumCoverage") instanceof Number coverage
                && (coverage.doubleValue() < 0 || coverage.doubleValue() > 100)) {
            throw new Refused(SearchErrors.invalid("The value of 'minimumCoverage' must be between 0 and 100."));
        }
        if ((request.get("highlightPreTag") == null) != (request.get("highlightPostTag") == null)) {
            throw new Refused(SearchErrors.invalid(
                    "'highlightPreTag' and 'highlightPostTag' must be set together."));
        }

        List<Map.Entry<String, String>> params = new ArrayList<>();
        Params refs = new Params();
        boolean all = "all".equalsIgnoreCase((String) request.get("searchMode"));
        boolean full = "full".equalsIgnoreCase((String) request.get("queryType"));
        Object query;
        if (matchesAll(request)) {
            query = "*:*";
        } else {
            String text = (String) request.get("search");
            query = full ? "{!edismax v=$azq}" : "{!simple v=$azq}";
            params.add(param("azq", full ? fullText(text, searchable, fields) : text));
            params.add(param("qf", String.join(" ", fields.stream()
                    .map(field -> boosted(field, weights)).toList())));
            params.add(param("q.op", all ? "AND" : "OR"));
            if (full) {
                // Fielded terms may name the searchable fields only; a term's scores over the fields add up.
                params.add(param("uf", String.join(" ", searchable.stream().map(TextField::solrName).toList())));
                params.add(param("tie", "1.0"));
                params.add(param("sow", "true"));
            } else {
                params.add(param("q.operators", SIMPLE_OPERATORS));
            }
        }
        // Only the documents themselves, not the child documents of their complex collections' elements.
        List<Object> filters = new ArrayList<>();
        filters.add(SearchSolrSchema.DEPTH + ":0");
        if (request.get("filter") instanceof String filter && !filter.isBlank()) {
            SearchFilter.Translated translated = SearchFilter.translate(filter, definition, layout,
                    (search, searchFields, queryType, searchMode, sink) -> textQuery(search, searchFields, queryType,
                            searchMode, definition, searchable, sink), refs);
            if (translated.scoring()) {
                // search.ismatchscoring adds to the score, so the filter is part of the query.
                query = matchesAll(request) ? translated.query()
                        : Map.of("bool", Map.of("must", List.of(query, translated.query())));
            } else {
                filters.add(translated.query());
            }
        }
        Optional<String> boost = SearchScoring.boost(profile, (List<?>) request.get("scoringParameters"), layout,
                refs);
        if (boost.isPresent()) {
            Map<String, Object> boosted = new LinkedHashMap<>();
            boosted.put("b", boost.get());
            boosted.put("query", query);
            query = Map.of("boost", boosted);
        }
        SearchOrderBy.sort((String) request.get("orderby"), definition, layout)
                .ifPresent(sort -> params.add(param("sort", sort)));
        SearchFacets.Plan facets = request.get("facets") instanceof List<?> expressions && !expressions.isEmpty()
                ? SearchFacets.parse(expressions, definition, layout) : null;

        params.add(param("fl", SearchSolrSchema.KEY + ",score"));
        params.add(param("start", Integer.toString(skip)));
        params.add(param("rows", Integer.toString(top == null ? DEFAULT_PAGE : Math.min(top, MAX_PAGE))));
        if (!highlight.isEmpty()) {
            params.add(param("hl", "true"));
            params.add(param("hl.method", "unified"));
            params.add(param("hl.fl", String.join(",", highlight.stream().map(TextField::solrName).toList())));
            params.add(param("hl.requireFieldMatch", "true"));
            params.add(param("hl.snippets", Integer.toString(HIGHLIGHT_SNIPPETS)));
            for (TextField field : highlight) {
                Integer limit = highlightLimits.get(field.path());
                if (limit != null) {
                    params.add(param("f." + field.solrName() + ".hl.snippets", Integer.toString(limit)));
                }
            }
            params.add(param("hl.tag.pre", (String) request.getOrDefault("highlightPreTag", DEFAULT_PRE_TAG)));
            params.add(param("hl.tag.post", (String) request.getOrDefault("highlightPostTag", DEFAULT_POST_TAG)));
        }
        params.addAll(refs.entries());
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("query", query);
        json.put("filter", List.copyOf(filters));
        return new Plan(List.copyOf(params), json, facets, fields, highlight, skip, top);
    }

    /**
     * The Solr query of {@code search.ismatch} and {@code search.ismatchscoring}: the request's syntax over the
     * fields they name, every parameter passed by reference.
     */
    static Object textQuery(String search, String searchFields, String queryType, String searchMode,
                                    Map<String, Object> definition, List<TextField> searchable, Params refs) {
        if (queryType != null && !"simple".equals(queryType) && !"full".equals(queryType)) {
            throw new Refused(SearchErrors.invalid("The queryType of search.ismatch must be 'simple' or 'full'."));
        }
        if (searchMode != null && !"any".equals(searchMode) && !"all".equals(searchMode)) {
            throw new Refused(SearchErrors.invalid("The searchMode of search.ismatch must be 'any' or 'all'."));
        }
        List<TextField> fields = chosen(searchFields, searchable, SearchDocuments.fields(definition), "searchFields");
        if (fields.isEmpty()) {
            return Map.of("bool", Map.of("must_not", List.of("*:*")));
        }
        if (search.isBlank() || "*".equals(search.trim())) {
            return "*:*";
        }
        String qf = refs.ref(String.join(" ", fields.stream().map(TextField::solrName).toList()));
        String operator = refs.ref("all".equals(searchMode) ? "AND" : "OR");
        if ("full".equals(queryType)) {
            return "{!edismax v=" + refs.ref(fullText(search, searchable, fields)) + " qf=" + qf + " q.op=" + operator
                    + " uf=" + refs.ref(String.join(" ", searchable.stream().map(TextField::solrName).toList()))
                    + " tie=1.0 sow=true}";
        }
        return "{!simple v=" + refs.ref(search) + " qf=" + qf + " q.op=" + operator + " q.operators="
                + refs.ref(SIMPLE_OPERATORS) + "}";
    }

    /** Whether the search matches every document: no text, or {@code *}. */
    private static boolean matchesAll(Map<String, Object> request) {
        String text = (String) request.get("search");
        return text == null || text.isBlank() || "*".equals(text.trim());
    }

    /**
     * The full syntax, with each field path written as its Solr name ({@code address/city:} as
     * {@code address.city:}) and a regular expression without a field searched over the searched fields, as the
     * classic parser alone would search it in one default field. A fielded term may name any searchable field, not
     * only the searched ones. Quoted phrases, escaped characters and the bodies of regular expressions are left
     * alone.
     */
    static String fullText(String text, List<TextField> searchable, List<TextField> fields) {
        Map<String, String> paths = new LinkedHashMap<>();
        searchable.stream().filter(field -> field.path().contains("/"))
                // Longest first, so a path is not read as the start of a longer one.
                .sorted(Comparator.comparingInt((TextField field) -> field.path().length()).reversed())
                .forEach(field -> paths.put(field.path(), field.solrName()));
        String tokens = FULL_SYNTAX_TOKENS;
        if (!paths.isEmpty()) {
            tokens += "|(?<![A-Za-z0-9_./])(?<path>" + String.join("|", paths.keySet().stream().map(Pattern::quote)
                    .toList()) + "):";
        }
        Matcher token = Pattern.compile(tokens).matcher(text);
        StringBuilder out = new StringBuilder();
        while (token.find()) {
            String replacement;
            if (token.group("keep") != null) {
                replacement = token.group();
            } else if (token.group("regex") != null) {
                String expression = token.group();
                replacement = fields.isEmpty() ? expression : "(" + String.join(" OR ", fields.stream()
                        .map(field -> field.solrName() + ":" + expression).toList()) + ")";
            } else {
                replacement = paths.get(token.group("path")) + ":";
            }
            token.appendReplacement(out, Matcher.quoteReplacement(replacement));
        }
        token.appendTail(out);
        return out.toString();
    }

    private static String boosted(TextField field, Map<String, Double> weights) {
        Double weight = weights.get(field.path());
        return weight == null ? field.solrName() : field.solrName() + "^" + weight;
    }

    /** The scoring profile the request names, or the index's default one, or null for none. */
    private static Map<String, Object> profile(Map<String, Object> request, Map<String, Object> definition) {
        String name = request.get("scoringProfile") instanceof String sent ? sent
                : definition.get("defaultScoringProfile") instanceof String chosen ? chosen : null;
        if (name == null || name.isBlank()) {
            return null;
        }
        if (definition.get("scoringProfiles") instanceof List<?> profiles) {
            for (Object candidate : profiles) {
                if (candidate instanceof Map<?, ?> map && name.equals(map.get("name"))) {
                    return cast(map);
                }
            }
        }
        throw new Refused(SearchErrors.invalid("Unknown scoring profile '" + name + "'."));
    }

    /** The text weights of a scoring profile, by field path. */
    private static Map<String, Double> weights(Map<String, Object> profile) {
        Map<String, Double> weights = new LinkedHashMap<>();
        if (profile != null && profile.get("text") instanceof Map<?, ?> text
                && text.get("weights") instanceof Map<?, ?> sent) {
            for (Map.Entry<?, ?> weight : sent.entrySet()) {
                if (weight.getValue() instanceof Number number) {
                    weights.put(String.valueOf(weight.getKey()), number.doubleValue());
                }
            }
        }
        return weights;
    }

    // ── Reading the request ──────────────────────────────────────────────────

    /**
     * A request of a query operation, from its body or, for the GET form, its query parameters, each known property
     * checked for its type.
     *
     * @param types         the request's properties and the EDM type each must have
     * @param getParameters the query parameters of the GET form, by the property they stand for
     * @param enums         the properties that are enumerations, with their values
     */
    static Map<String, Object> read(AzureRequest req, boolean post, Map<String, String> types,
                                    Map<String, String> getParameters, Map<String, List<String>> enums) {
        return post ? fromBody(req, types, enums) : fromQuery(req, types, getParameters, enums);
    }

    private static Map<String, Object> fromBody(AzureRequest req, Map<String, String> types,
                                                Map<String, List<String>> enums) {
        Object parsed = SearchDocuments.parse(SearchDocuments.body(req));
        if (!(parsed instanceof Map<?, ?> sent)) {
            throw new Refused(SearchErrors.invalid("An unexpected 'PrimitiveValue' node was found when reading from"
                    + " the JSON reader. A 'StartObject' node was expected."));
        }
        Map<String, Object> request = new LinkedHashMap<>();
        for (Map.Entry<?, ?> property : sent.entrySet()) {
            String name = String.valueOf(property.getKey());
            String type = types.get(name);
            Object value = property.getValue();
            if (type == null || value == null) {
                continue;
            }
            request.put(name, checked(name, type, value, enums));
        }
        return request;
    }

    private static Object checked(String name, String type, Object value, Map<String, List<String>> enums) {
        boolean fits = switch (type) {
            case INT32 -> value instanceof Integer;
            case BOOLEAN -> value instanceof Boolean;
            case DOUBLE -> value instanceof Number;
            case STRING -> value instanceof String;
            default -> value instanceof List<?>;
        };
        if (!fits) {
            throw new Refused(SearchErrors.cannotConvert(literal(value), type));
        }
        if (enums.containsKey(name) && enums.get(name).stream().noneMatch(((String) value)::equalsIgnoreCase)) {
            throw new Refused(SearchErrors.invalid("Requested value '" + value + "' was not found."));
        }
        return value instanceof Number number && DOUBLE.equals(type) ? number.doubleValue() : value;
    }

    /** The query parameters of the GET form, read as the request they stand for. */
    private static Map<String, Object> fromQuery(AzureRequest req, Map<String, String> types,
                                                 Map<String, String> getParameters, Map<String, List<String>> enums) {
        Map<String, Object> request = new LinkedHashMap<>();
        for (Map.Entry<String, String> parameter : req.queryParams().entrySet()) {
            String name = getParameters.get(parameter.getKey());
            if (name == null || parameter.getValue() == null) {
                continue;
            }
            String text = parameter.getValue();
            String type = types.get(name);
            Object value = switch (type) {
                case INT32 -> parseInt(text);
                case BOOLEAN -> parseBoolean(text);
                case DOUBLE -> parseDouble(text);
                case COLLECTION -> multi(req, parameter.getKey());
                default -> text;
            };
            request.put(name, checked(name, type, value, enums));
        }
        return request;
    }

    private static Object parseInt(String text) {
        try {
            return Integer.parseInt(text.trim());
        } catch (NumberFormatException e) {
            throw new Refused(SearchErrors.cannotConvert(text, INT32));
        }
    }

    private static Object parseBoolean(String text) {
        if ("true".equalsIgnoreCase(text.trim()) || "false".equalsIgnoreCase(text.trim())) {
            return Boolean.parseBoolean(text.trim());
        }
        throw new Refused(SearchErrors.cannotConvert(text, BOOLEAN));
    }

    private static Object parseDouble(String text) {
        try {
            return Double.parseDouble(text.trim());
        } catch (NumberFormatException e) {
            throw new Refused(SearchErrors.cannotConvert(text, DOUBLE));
        }
    }

    private static List<String> multi(AzureRequest req, String parameter) {
        List<String> values = req.queryParamsMulti() == null ? null : req.queryParamsMulti().get(parameter);
        return values == null ? List.of(req.queryParams().get(parameter)) : values;
    }

    /**
     * The fields a {@code highlight} list names, in order, each with its own limit or null for the default. A field
     * named twice keeps the last limit.
     */
    private static Map<String, Integer> highlightLimits(String names) {
        Map<String, Integer> limits = new LinkedHashMap<>();
        for (String entry : Arrays.stream(names.split(",")).map(String::trim).filter(p -> !p.isEmpty()).toList()) {
            Matcher limited = HIGHLIGHT_LIMIT.matcher(entry);
            if (limited.matches()) {
                limits.put(limited.group(1), Integer.valueOf(limited.group(2)));
            } else {
                limits.put(entry, null);
            }
        }
        return limits;
    }

    /**
     * The fields a comma-separated list names, each a searchable string field or sub-field, or every searchable one
     * when the list is empty.
     *
     * @param parameter the request property, for the message
     */
    static List<TextField> chosen(String names, List<TextField> searchable,
                                          List<Map<String, Object>> fields, String parameter) {
        if (names == null || names.isBlank()) {
            return searchable;
        }
        List<TextField> chosen = new ArrayList<>();
        for (String path : Arrays.stream(names.split(",")).map(String::trim).filter(p -> !p.isEmpty()).toList()) {
            if (fieldAt(fields, path) == null) {
                throw new Refused(SearchErrors.error(400, SearchErrors.NO_CODE, "Invalid expression: Could not find"
                        + " a property named '" + path + "' on type 'search.document'.\r\nParameter name: "
                        + parameter));
            }
            Optional<TextField> text = searchable.stream().filter(field -> field.path().equals(path)).findFirst();
            if (text.isEmpty()) {
                throw new Refused(SearchErrors.error(400, SearchErrors.NO_CODE, "Invalid expression: '" + path
                        + "' is not a searchable field. Only searchable string fields can be used in " + parameter
                        + ".\r\nParameter name: " + parameter));
            }
            if (!chosen.contains(text.get())) {
                chosen.add(text.get());
            }
        }
        return chosen;
    }

    static Map<String, Object> fieldAt(List<Map<String, Object>> fields, String path) {
        Map<String, Object> field = null;
        List<Map<String, Object>> candidates = fields;
        for (String part : path.split("/")) {
            field = candidates.stream().filter(f -> part.equals(f.get("name"))).findFirst().orElse(null);
            if (field == null) {
                return null;
            }
            candidates = SearchDocuments.fields(field);
        }
        return field;
    }

    // ── Small helpers ────────────────────────────────────────────────────────

    /** The query string of the next page of a GET search: the request's own, with the new skip and top. */
    private static String nextQuery(AzureRequest req, Map<String, Object> next) {
        List<String> parts = new ArrayList<>();
        parts.add("api-version=" + encode(apiVersion(req)));
        for (String key : req.queryParams().keySet()) {
            if (!"api-version".equals(key) && !"$skip".equals(key) && !"$top".equals(key)) {
                for (String value : multi(req, key)) {
                    parts.add(encode(key) + "=" + encode(value));
                }
            }
        }
        if (next.get("top") != null) {
            parts.add("$top=" + next.get("top"));
        }
        parts.add("$skip=" + next.get("skip"));
        return String.join("&", parts);
    }

    static Map.Entry<String, String> param(String name, String value) {
        return new AbstractMap.SimpleImmutableEntry<>(name, value);
    }

    private static String apiVersion(AzureRequest req) {
        return req.queryParams().get("api-version");
    }

    private static String encode(String value) {
        return URLEncoder.encode(value == null ? "" : value, StandardCharsets.UTF_8).replace("+", "%20")
                .replace("%24", "$");
    }

    private static String literal(Object value) {
        return value instanceof String text ? text : String.valueOf(value);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> cast(Map<?, ?> map) {
        return (Map<String, Object>) map;
    }

    private static Map<String, String> types() {
        Map<String, String> types = new LinkedHashMap<>();
        for (String name : List.of("search", "searchFields", "searchMode", "queryType", "select", "filter",
                "orderby", "highlight", "highlightPreTag", "highlightPostTag", "scoringProfile", "sessionId",
                "scoringStatistics", "semanticConfiguration", "semanticErrorHandling", "semanticQuery", "answers",
                "captions", "debug", "vectorFilterMode")) {
            types.put(name, STRING);
        }
        types.put("top", INT32);
        types.put("skip", INT32);
        types.put("semanticMaxWaitInMilliseconds", INT32);
        types.put("count", BOOLEAN);
        types.put("minimumCoverage", DOUBLE);
        types.put("facets", COLLECTION);
        types.put("scoringParameters", COLLECTION);
        types.put("vectorQueries", "Collection(search.vectorQuery)");
        return Map.copyOf(types);
    }
}
