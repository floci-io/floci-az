package io.floci.az.services.search;

import io.floci.az.core.AzureRequest;
import io.floci.az.core.JacksonConfig;
import io.floci.az.core.arm.ArmJson;
import io.floci.az.services.search.SearchDocuments.Refused;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * {@code POST /indexes('{name}')/search.analyze}: how an analyzer, a tokenizer with token and char filters, or a
 * normalizer breaks a text into tokens, with their offsets and positions.
 *
 * <p>An analyzer or a tokenizer runs in Solr, through its field analysis handler, in one collection of its own
 * ({@link #COLLECTION}) rather than the index's: analysis needs none of the index's documents, so it never waits for
 * the index's collection to be built or caught up, and runs even when Solr refused to build it. The analysis becomes
 * a field type of that collection, named by its chain, and the tokens are those of its last stage, with Lucene's
 * positions counted from 0 as Azure counts them. A normalizer runs in Java, as for filters
 * ({@link SearchNormalizers}), and gives the whole text as one token. The answers follow the SDK test recordings; the
 * texts of the refusals are floci-az's.
 */
@ApplicationScoped
public class SearchAnalyze {

    private static final Logger LOG = Logger.getLogger(SearchAnalyze.class);
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    static final String OPERATION = "search.analyze";
    private static final String UNAVAILABLE = "ServiceUnavailable";

    /** How many field types analysis keeps; past it, the least recently used goes. */
    static final int TYPES_KEPT = 32;
    /**
     * How many field types the analysis collection takes before it is made again. A deleted type leaves its word
     * lists (stopwords, mappings, synonyms) in the collection's configset, so making it afresh now and then is what
     * bounds them.
     */
    static final int TYPES_BEFORE_REMAKING = 4 * TYPES_KEPT;
    /** The collection every analysis runs in, one in each Solr container. */
    static final String COLLECTION = "floci-az-analysis";

    private final SearchIndexes indexes;
    private final SearchIndexSync sync;
    private final SearchSolrClient client;
    /** Guards the analysis collection: its making, its field types, and the analyses run in it. */
    private final Object analysisLock = new Object();
    /** The generation of the container the analysis collection was made in; guarded by the lock. */
    private long madeIn = -1;
    /** The field types added since the collection was made; guarded by the lock. */
    private int added;
    /** The field types analysis added to the collection, least recently used first; guarded by the lock. */
    private final LinkedHashMap<String, Boolean> types = new LinkedHashMap<>(16, 0.75f, true);

    @Inject
    public SearchAnalyze(SearchIndexes indexes, SearchIndexSync sync, SearchSolrClient client) {
        this.indexes = indexes;
        this.sync = sync;
        this.client = client;
    }

    /** Whether the path after the index is {@code search.analyze}. */
    static boolean addresses(List<String> rest) {
        return rest.size() == 1 && OPERATION.equalsIgnoreCase(rest.getFirst());
    }

    /** A normalizer's tokens, or the Solr analyzer to run and the files it reads. */
    private record Prepared(List<Map<String, Object>> tokens, Map<String, Object> analyzer,
                            SearchAnalysis.Files files) {
    }

    /** What a request asks to run. */
    private record Request(String text, String analyzer, String tokenizer, String normalizer,
                           List<String> tokenFilters, List<String> charFilters) {
    }

    public Response handle(AzureRequest req, String cloud, String service, String index, String serviceUrl) {
        if (!"POST".equalsIgnoreCase(req.method())) {
            return SearchErrors.methodNotAllowed();
        }
        try {
            Request request = request(req);
            // Only the definition is read under the index's lock: the analysis itself does not touch the index.
            Prepared prepared = sync.locked(cloud, service, index, () -> {
                Map<String, Object> definition = indexes.find(cloud, service, index)
                        .orElseThrow(() -> new Refused(SearchErrors.indexNotFound(service, index)));
                refuseUnknownNames(request, definition);
                if (request.normalizer() != null) {
                    return new Prepared(normalized(request, definition), null, null);
                }
                SearchAnalysis.Files files = new SearchAnalysis.Files();
                Map<String, Object> analyzer = request.analyzer() != null
                        ? SearchSolrSchema.analyzer(request.analyzer(), definition, files, true)
                        : SearchAnalysis.adHoc(request.tokenizer(), request.tokenFilters(), request.charFilters(),
                                definition, files).json(true);
                return new Prepared(null, analyzer, files);
            });
            List<Map<String, Object>> tokens = prepared.tokens() != null ? prepared.tokens()
                    : analyzed(prepared.analyzer(), prepared.files(), request.text(), index);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("@odata.context", serviceUrl + "/$metadata#"
                    + SearchIndexes.modelType(req.queryParams().get("api-version"), "AnalyzeResult"));
            body.put("tokens", tokens);
            return SearchErrors.json(200, body).build();
        } catch (Refused refused) {
            return refused.response();
        } catch (ArmJson.InvalidBodyException e) {
            return SearchErrors.invalid("The request body is not a valid JSON object.");
        }
    }

    // ── The request ──────────────────────────────────────────────────────────

    private static Request request(AzureRequest req) {
        Map<String, Object> body = ArmJson.parseBodyStrict(req);
        if (!(body.get("text") instanceof String text)) {
            throw refuse("The analyze request needs a 'text', the text to break into tokens.");
        }
        String analyzer = name(body, "analyzer");
        String tokenizer = name(body, "tokenizer");
        String normalizer = name(body, "normalizer");
        int chosen = (analyzer == null ? 0 : 1) + (tokenizer == null ? 0 : 1) + (normalizer == null ? 0 : 1);
        if (chosen != 1) {
            throw refuse("The analyze request needs exactly one of 'analyzer', 'tokenizer' and 'normalizer'.");
        }
        List<String> tokenFilters = names(body, "tokenFilters");
        List<String> charFilters = names(body, "charFilters");
        // The spec: the filters "can only be set when using the tokenizer parameter".
        if (tokenizer == null && !(tokenFilters.isEmpty() && charFilters.isEmpty())) {
            throw refuse("'tokenFilters' and 'charFilters' can only be set with a 'tokenizer'.");
        }
        return new Request(text, analyzer, tokenizer, normalizer, tokenFilters, charFilters);
    }

    private static void refuseUnknownNames(Request request, Map<String, Object> definition) {
        String index = String.valueOf(definition.get("name"));
        if (request.analyzer() != null && !SearchAnalysis.knowsAnalyzer(request.analyzer(), definition)) {
            throw unknown("analyzer", request.analyzer(), index);
        }
        if (request.tokenizer() != null && !SearchAnalysis.knowsTokenizer(request.tokenizer(), definition)) {
            throw unknown("tokenizer", request.tokenizer(), index);
        }
        if (request.normalizer() != null && !SearchNormalizers.exists(request.normalizer(), definition)) {
            throw unknown("normalizer", request.normalizer(), index);
        }
        for (String filter : request.tokenFilters()) {
            if (!SearchAnalysis.knowsTokenFilter(filter, definition)) {
                throw unknown("token filter", filter, index);
            }
        }
        for (String filter : request.charFilters()) {
            if (!SearchAnalysis.knowsCharFilter(filter, definition)) {
                throw unknown("char filter", filter, index);
            }
        }
    }

    // ── Running it ───────────────────────────────────────────────────────────

    /** A normalizer's one token: the whole text, normalized, with the offsets of the whole text. */
    private static List<Map<String, Object>> normalized(Request request, Map<String, Object> definition) {
        String normalized = SearchNormalizers.of(request.normalizer(), definition).apply(request.text());
        if (request.text().isEmpty()) {
            return List.of();
        }
        return List.of(token(normalized, 0, request.text().length(), 0));
    }

    private List<Map<String, Object>> analyzed(Map<String, Object> analyzer, SearchAnalysis.Files files, String text,
                                               String index) {
        SearchSolrManager.Engine engine;
        try {
            engine = sync.available();
        } catch (SearchIndexSync.Unavailable e) {
            throw new Refused(SearchErrors.error(503, UNAVAILABLE, e.getMessage()));
        }
        String type = typeName(analyzer);
        try {
            return tokens(analyzeIn(engine, type, analyzer, files, text), type);
        } catch (SearchSolrClient.SolrUnreachable e) {
            sync.lost(engine);
            throw new Refused(SearchErrors.error(503, UNAVAILABLE, "The Solr sidecar stopped answering."));
        } catch (SearchSolrClient.SolrError e) {
            if (e.status() == 400) {
                // Options Lucene refuses that the index's checks let through.
                throw refuse("The analysis components could not be built: " + e.getMessage());
            }
            LOG.warnv("Search: Solr answered {0} to an analysis in index {1}: {2}", e.status(), index,
                    e.getMessage());
            throw new Refused(SearchErrors.error(503, UNAVAILABLE, "The Solr sidecar could not run the analysis."));
        }
    }

    /**
     * Runs an analysis in the analysis collection, making the collection first in a new container, and adding the
     * analysis's field type unless the collection has it. Each add rewrites the schema and reloads the collection, so
     * at most {@link #TYPES_KEPT} are kept: past that, the least recently used is deleted.
     */
    JsonNode analyzeIn(SearchSolrManager.Engine engine, String type, Map<String, Object> analyzer,
                       SearchAnalysis.Files files, String text) {
        URI base = engine.baseUrl();
        synchronized (analysisLock) {
            if (madeIn != engine.generation() || added >= TYPES_BEFORE_REMAKING && types.get(type) == null) {
                // Perhaps left by an earlier run in the same container, or holding the word lists of many deleted
                // types: made afresh, with no types. Forgotten first, so a remake that fails half way is tried
                // again by the next request rather than taken for done.
                madeIn = -1;
                types.clear();
                added = 0;
                client.deleteCollection(base, COLLECTION);
                client.createCollection(base, COLLECTION, SearchSolrSchema.BASE_CONFIG_SET, Map.of());
                madeIn = engine.generation();
            }
            if (types.get(type) == null) {
                if (!client.hasFieldType(base, COLLECTION, type)) {
                    for (Map.Entry<String, String> file : files.byPath().entrySet()) {
                        client.uploadFile(base, COLLECTION, file.getKey(), file.getValue());
                    }
                    Map<String, Object> fieldType = new LinkedHashMap<>();
                    fieldType.put("name", type);
                    fieldType.put("class", "solr.TextField");
                    fieldType.put("analyzer", analyzer);
                    client.schema(base, COLLECTION, Map.of("add-field-type", fieldType));
                    added++;
                }
                types.put(type, Boolean.TRUE);
                if (types.size() > TYPES_KEPT) {
                    String eldest = types.keySet().iterator().next();
                    types.remove(eldest);
                    try {
                        client.schema(base, COLLECTION, Map.of("delete-field-type", Map.of("name", eldest)));
                    } catch (SearchSolrClient.SolrError e) {
                        // Left in the schema until the next container; analysis works either way.
                        LOG.warnv("Search: could not delete the analysis field type {0}: {1}", eldest,
                                e.getMessage());
                    }
                }
            }
            return client.analyze(base, COLLECTION, type, text);
        }
    }

    /**
     * The tokens of the last stage of Solr's analysis, which lists each stage's name followed by its output: the
     * text after a char filter, the tokens after the tokenizer and each token filter.
     */
    static List<Map<String, Object>> tokens(JsonNode analysis, String type) {
        JsonNode stages = analysis.path("analysis").path("field_types").path(type).path("index");
        JsonNode last = null;
        for (JsonNode stage : stages) {
            if (stage.isArray()) {
                last = stage;
            }
        }
        List<Map<String, Object>> tokens = new ArrayList<>();
        if (last == null) {
            return tokens;
        }
        for (JsonNode token : last) {
            tokens.add(token(token.path("text").asString(), token.path("start").asInt(), token.path("end").asInt(),
                    token.path("position").asInt() - 1));
        }
        return tokens;
    }

    private static Map<String, Object> token(String text, int start, int end, int position) {
        Map<String, Object> token = new LinkedHashMap<>();
        token.put("token", text);
        token.put("startOffset", start);
        token.put("endOffset", end);
        token.put("position", position);
        return token;
    }

    /** The field type of an analysis, named by its chain, so the same analysis is added to a collection once. */
    private static String typeName(Map<String, Object> analyzer) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(MAPPER.writeValueAsString(analyzer).getBytes(StandardCharsets.UTF_8));
            return "x_" + HexFormat.of().formatHex(digest, 0, 12);
        } catch (NoSuchAlgorithmException | JacksonException e) {
            throw new IllegalStateException("An analysis could not be named", e);
        }
    }

    // ── Small helpers ────────────────────────────────────────────────────────

    private static String name(Map<String, Object> body, String key) {
        Object value = body.get(key);
        if (value == null) {
            return null;
        }
        if (!(value instanceof String text)) {
            throw new Refused(SearchErrors.cannotConvert(value, "Edm.String"));
        }
        return text;
    }

    private static List<String> names(Map<String, Object> body, String key) {
        Object value = body.get(key);
        if (value == null) {
            return List.of();
        }
        if (!(value instanceof List<?> list) || list.stream().anyMatch(item -> !(item instanceof String))) {
            throw refuse("'" + key + "' must be a list of names.");
        }
        return list.stream().map(String.class::cast).toList();
    }

    private static Refused unknown(String kind, String name, String index) {
        return refuse("The " + kind + " '" + name + "' is neither predefined nor defined in index '" + index + "'.");
    }

    private static Refused refuse(String detail) {
        return new Refused(SearchErrors.invalid(detail));
    }
}
