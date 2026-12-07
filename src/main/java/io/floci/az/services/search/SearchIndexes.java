package io.floci.az.services.search;

import io.floci.az.core.AzureRequest;
import io.floci.az.core.JacksonConfig;
import io.floci.az.core.StoredObject;
import io.floci.az.core.arm.ArmJson;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageBatch;
import io.floci.core.storage.StorageFactory;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * The index definitions of the search services: the {@code /indexes} operations of the data-plane spec
 * ({@code searchservice.json}).
 *
 * <pre>
 *   POST   /indexes
 *   GET    /indexes                       ($select)
 *   PUT    /indexes('{name}')             (If-Match, If-None-Match)
 *   GET    /indexes('{name}')
 *   DELETE /indexes('{name}')             (If-Match, If-None-Match)
 *   GET    /indexes('{name}')/search.stats
 * </pre>
 *
 * <p>A definition is stored as the JSON the service answers, not as a typed record: the sections floci-az does not
 * act on yet (semantic and vector configuration) must come back as they were sent, whatever the api-version added
 * to them. The fields are the exception: they are validated, and their attributes are filled with the defaults Azure
 * answers. Suggesters are checked against Microsoft Learn's rules and stored as sent.
 *
 * <p>The definitions share the {@code search} backend with the ARM resources and the documents. Their keys are
 * {@code idx}, the cloud, the service and the index, separated by null bytes; no ARM id starts that way. Deleting
 * an index deletes its documents ({@link SearchDocuments}) in the same step.
 */
@ApplicationScoped
public class SearchIndexes {

    private static final Logger LOG = Logger.getLogger(SearchIndexes.class);

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private static final String STORE = "search";
    /** A null byte cannot appear in a service or index name, so it separates the parts of a key safely. */
    private static final char SEP = '\0';
    private static final String KEY_PREFIX = "idx" + SEP;

    /**
     * Index names, from Microsoft's naming rules: 2 to 128 lowercase letters, digits, dashes and underscores, the
     * first a letter or digit, and no consecutive dashes or underscores.
     */
    private static final int MIN_NAME_LENGTH = 2;
    private static final int MAX_NAME_LENGTH = 128;
    private static final Pattern INDEX_NAME = Pattern.compile("[a-z0-9](?:[-_]?[a-z0-9])*[-_]?");
    /** Field names are reserved with this prefix. */
    private static final String RESERVED_FIELD_PREFIX = "azureSearch";
    private static final Pattern FIELD_NAME = Pattern.compile("[A-Za-z][A-Za-z0-9_]*");
    private static final Pattern COLLECTION = Pattern.compile("Collection\\((.+)\\)");

    private static final String STRING = "Edm.String";
    private static final String GEOGRAPHY_POINT = "Edm.GeographyPoint";
    private static final String COMPLEX = "Edm.ComplexType";
    private static final List<String> SIMPLE_TYPES = List.of(STRING, "Edm.Int32", "Edm.Int64", "Edm.Double",
            "Edm.Boolean", "Edm.DateTimeOffset", GEOGRAPHY_POINT);
    /** The element types of a vector field, which the spec allows inside a collection only. */
    private static final List<String> VECTOR_TYPES = List.of("Edm.Single", "Edm.Half", "Edm.Int16", "Edm.SByte",
            "Edm.Byte");
    private static final int MIN_DIMENSIONS = 2;
    private static final int MAX_DIMENSIONS = 4096;

    /** The boolean attributes of a simple field, in the order Azure answers them. */
    private static final List<String> FLAGS = List.of("searchable", "filterable", "retrievable", "stored", "sortable",
            "facetable", "key");
    private static final List<String> STRING_ATTRIBUTES = List.of("analyzer", "searchAnalyzer", "indexAnalyzer",
            "normalizer", "vectorSearchProfile", "vectorEncoding");
    /** The attributes Azure answers on every simple field after the flags, null when unset, in its order. */
    private static final List<String> NULLABLE_ATTRIBUTES = List.of("indexAnalyzer", "searchAnalyzer", "analyzer",
            "normalizer", "dimensions", "vectorSearchProfile", "vectorEncoding");
    /**
     * What a complex field may not set: the spec says each of these "must be null for complex fields", and
     * {@code synonymMaps} null or empty.
     */
    private static final List<String> SIMPLE_ONLY = List.of("key", "searchable", "filterable", "retrievable", "stored",
            "sortable", "facetable", "analyzer", "searchAnalyzer", "indexAnalyzer", "normalizer");
    /** What an update may not change on a field that exists: the attributes that decide how it was indexed. */
    private static final List<String> IMMUTABLE = List.of("type", "key", "searchable", "filterable", "sortable",
            "facetable", "stored", "analyzer", "indexAnalyzer", "normalizer", "dimensions", "vectorSearchProfile",
            "vectorEncoding");

    private static final List<String> LIST_SECTIONS = List.of("scoringProfiles", "suggesters", "analyzers",
            "tokenizers", "tokenFilters", "charFilters", "normalizers");
    /** The analysis sections an update can add to only with {@code allowIndexDowntime=true}, as Azure lists them. */
    private static final List<String> DOWNTIME_SECTIONS = List.of("analyzers", "normalizers", "tokenizers",
            "tokenFilters", "charFilters");
    private static final List<String> OBJECT_SECTIONS = List.of("corsOptions", "encryptionKey", "similarity",
            "semantic", "vectorSearch");
    private static final List<String> STRING_SECTIONS = List.of("description", "defaultScoringProfile");
    private static final String BM25 = "#Microsoft.Azure.Search.BM25Similarity";
    private static final String CUSTOM_ANALYZER = "#Microsoft.Azure.Search.CustomAnalyzer";
    /** What Azure fills into an {@code hnsw} algorithm's parameters. */
    private static final Map<String, Object> HNSW_DEFAULTS = orderedMap("metric", "cosine", "m", 4,
            "efConstruction", 400, "efSearch", 500);
    private static final Map<String, Object> EXHAUSTIVE_KNN_DEFAULTS = orderedMap("metric", "cosine");
    private static final List<String> VECTOR_ALGORITHMS = List.of("hnsw", "exhaustiveKnn");
    /**
     * The vectorizer kinds of the spec, each with the property that holds its parameters, and the preview
     * {@code openAICompatible} a newer SDK sends.
     */
    private static final Map<String, String> VECTORIZER_PARAMETERS = orderedStrings("azureOpenAI",
            "azureOpenAIParameters", "customWebApi", "customWebApiParameters", "aiServicesVision",
            "aiServicesVisionParameters", "aml", "amlParameters", "openAICompatible", "openAICompatibleParameters");

    /** The one {@code searchMode} of a suggester. */
    private static final String INFIX_MATCHING = "analyzingInfixMatching";

    private static final String ETAG = "@odata.etag";
    private static final AtomicLong ETAG_SEQUENCE = new AtomicLong();
    private static final String CONTEXT = "@odata.context";

    /**
     * The search service that owns an index: its name, and the cloud the request addressed, since the same name
     * can be taken in two clouds.
     */
    private record Service(String cloud, String name) {
    }

    /** A stored definition with its ETag. */
    private record Entry(Map<String, Object> definition, String etag) {
    }

    /** A refused request, thrown from the validation of a definition and carrying the answer. */
    private static final class Refused extends RuntimeException {
        private final transient Response response;

        Refused(Response response) {
            super(null, null, false, false);
            this.response = response;
        }

        Response response() {
            return response;
        }
    }

    private final StorageBackend<String, StoredObject> storage;
    private final SearchChanges changes;
    /** Guards a read of an index followed by its write, so the ETag conditions and the write are one step. */
    private final Object writeLock = new Object();

    @Inject
    public SearchIndexes(StorageFactory storageFactory, SearchChanges changes) {
        this.storage = storageFactory.create(STORE);
        this.changes = changes;
    }

    /**
     * Serves a request under {@code /indexes}.
     *
     * @param cloud      the name of the cloud the request addresses
     * @param serviceName the search service the request addresses
     * @param index      the index it names, or empty for the collection
     * @param rest       the path segments after the index
     * @param serviceUrl the service's URL as the caller addressed it, for the links in the answer
     */
    public Response handle(AzureRequest req, String cloud, String serviceName, Optional<String> index,
                           List<String> rest, String serviceUrl) {
        Service service = new Service(cloud, serviceName);
        String method = req.method().toUpperCase(Locale.ROOT);
        Links links = new Links(serviceUrl, req.queryParams().get("api-version"));
        try {
            if (index.isEmpty()) {
                return switch (method) {
                    case "POST" -> create(req, service, links);
                    case "GET" -> list(req, service, serviceUrl);
                    default -> SearchErrors.methodNotAllowed();
                };
            }
            if (rest.isEmpty()) {
                return switch (method) {
                    case "PUT" -> createOrUpdate(req, service, index.get(), links);
                    case "GET" -> read(service, index.get())
                            .map(entry -> answer(200, entry, serviceUrl))
                            .orElseGet(() -> SearchErrors.indexNotFound(service.name(), index.get()));
                    case "DELETE" -> delete(req, service, index.get());
                    default -> SearchErrors.methodNotAllowed();
                };
            }
            if (rest.size() == 1 && rest.getFirst().equalsIgnoreCase("search.stats")) {
                return "GET".equals(method) ? statistics(service, index.get(), links)
                        : SearchErrors.methodNotAllowed();
            }
            return SearchErrors.notFound("This index operation is not served yet: " + String.join("/", rest));
        } catch (Refused refused) {
            return refused.response();
        } catch (SearchDocuments.Refused refused) {
            return refused.response();
        } catch (ArmJson.InvalidBodyException e) {
            return SearchErrors.invalid(nullLiteral(e)
                    ? "An unexpected 'PrimitiveValue' node was found when reading from the JSON reader. A"
                            + " 'StartObject' node was expected."
                    : "The request body is not a valid JSON object.");
        }
    }

    /** The links an answer carries: the service's URL as the caller addressed it, and the api-version it used. */
    private record Links(String serviceUrl, String apiVersion) {
    }

    // ── Operations ───────────────────────────────────────────────────────────

    /** {@code Indexes_Create}: {@code 201}, or {@code 400} for a name that is taken (Azure does not answer 409). */
    private Response create(AzureRequest req, Service service, Links links) {
        // A new index has no stored secrets: a placeholder for one is refused.
        Map<String, Object> definition = normalise(SearchVectorizerSecrets.resolved(ArmJson.parseBodyStrict(req),
                null));
        String name = (String) definition.get("name");
        synchronized (writeLock) {
            if (read(service, name).isPresent()) {
                String message = "Cannot create index '" + name + "' because it already exists.";
                return SearchErrors.error(400, "ResourceNameAlreadyInUse", message, "CannotCreateExistingIndex",
                        message);
            }
            Entry stored = write(service, definition);
            LOG.infov("Search: created index {0} in service {1}", name, service.name());
            return created(stored, links);
        }
    }

    /**
     * {@code Indexes_CreateOrUpdate}: {@code 201} for a new index and {@code 200} for one that exists. The spec
     * requires {@code Prefer: return=representation}, so the definition is always answered. An update that changes
     * nothing writes nothing: the ETag stays, and Azure answers such an update without one.
     */
    private Response createOrUpdate(AzureRequest req, Service service, String name, Links links) {
        Map<String, Object> body = ArmJson.parseBodyStrict(req);
        if (body.get("name") instanceof String sent && !sent.equals(name)) {
            // Azure's code for this refusal is the status, as a string.
            throw new Refused(SearchErrors.error(400, "400", "The index name '" + sent
                    + "' in the request payload does not match the name '" + name + "' in the request URL."));
        }
        normalise(body);
        synchronized (writeLock) {
            Optional<Entry> existing = read(service, name);
            if (conditionsFail(req, existing.map(Entry::etag))) {
                return SearchErrors.preconditionFailed();
            }
            // The secrets an index read answered as placeholders are the ones stored, for the same vectorizer.
            Map<String, Object> definition = normalise(SearchVectorizerSecrets.resolved(body,
                    existing.map(Entry::definition).orElse(null)));
            if (existing.isPresent()) {
                refuseIndexChanges(service, existing.get().definition(), body, definition, downtimeAllowed(req));
                if (sameJson(existing.get().definition(), definition)) {
                    return unchanged(existing.get(), links.serviceUrl());
                }
            }
            Entry stored = write(service, definition);
            if (existing.isPresent()) {
                return answer(200, stored, links.serviceUrl());
            }
            LOG.infov("Search: created index {0} in service {1}", name, service.name());
            return created(stored, links);
        }
    }

    /**
     * {@code Indexes_Delete}: {@code 204}. An index that does not exist is {@code 404}, unless the request carries
     * {@code If-Match}, which no missing index can meet: Azure answers {@code 412} then, even for {@code *}.
     */
    private Response delete(AzureRequest req, Service service, String name) {
        synchronized (writeLock) {
            Optional<Entry> existing = read(service, name);
            if (existing.isEmpty() && req.headers().getHeaderString("If-Match") == null) {
                String message = "No index with the name '" + name + "' was found in a service named '"
                        + service.name() + "'.";
                return SearchErrors.error(404, SearchErrors.OPERATION_NOT_ALLOWED, message, "IndexNotFoundInService",
                        message);
            }
            if (conditionsFail(req, existing.map(Entry::etag))) {
                return SearchErrors.preconditionFailed();
            }
            List<String> aliases = SearchAliases.mappingTo(storage, service.cloud(), service.name(), name);
            if (!aliases.isEmpty()) {
                // Recorded (Java SearchAliasTests); several aliases are joined as floci-az's guess.
                String message = "The index '" + name + "' in service '" + service.name() + "' cannot be deleted"
                        + " because the following alias(es) map to it: '" + String.join("', '", aliases) + "'. Please"
                        + " update the alias(es) to map to a different index or delete them before trying again.";
                return SearchErrors.error(400, SearchErrors.OPERATION_NOT_ALLOWED, message, "CannotDeleteIndex",
                        message);
            }
            String documents = SearchDocuments.indexPrefix(service.cloud(), service.name(), name);
            Set<String> doomed = storage.keys().stream()
                    .filter(key -> key.startsWith(documents))
                    .collect(Collectors.toCollection(HashSet::new));
            doomed.add(key(service, name));
            // The index and its documents go in one step, so a new index of the same name starts empty.
            storage.apply(StorageBatch.of(Map.of(), doomed));
            changes.indexesDropped(List.of(SearchChanges.indexId(service.cloud(), service.name(), name)));
        }
        LOG.infov("Search: deleted index {0} of service {1}", name, service.name());
        return Response.noContent().build();
    }

    /** {@code Indexes_List}: every index by name, or the properties {@code $select} names. */
    private Response list(AzureRequest req, Service service, String serviceUrl) {
        Optional<List<String>> select = select(req.queryParams().get("$select"));
        List<Map<String, Object>> value = new ArrayList<>();
        for (Entry entry : entries(service)) {
            Map<String, Object> full = body(entry);
            if (select.isEmpty()) {
                value.add(full);
                continue;
            }
            Map<String, Object> chosen = new LinkedHashMap<>();
            for (String property : select.get()) {
                if (full.containsKey(property)) {
                    chosen.put(property, full.get(property));
                }
            }
            value.add(chosen);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put(CONTEXT, serviceUrl + "/$metadata#indexes"
                + select.map(properties -> "(" + String.join(",", properties) + ")").orElse(""));
        body.put("value", value);
        return SearchErrors.json(200, body).build();
    }

    /**
     * {@code Indexes_GetStatistics}: the documents are counted at once, where Azure counts them a little later, and
     * their size is an approximation (see {@link SearchDocuments#usage}).
     */
    private Response statistics(Service service, String name, Links links) {
        if (read(service, name).isEmpty()) {
            return SearchErrors.indexNotFound(service.name(), name);
        }
        SearchDocuments.Usage usage = SearchDocuments.usage(storage,
                SearchDocuments.indexPrefix(service.cloud(), service.name(), name));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put(CONTEXT, links.serviceUrl() + "/$metadata#" + modelType(links.apiVersion(), "IndexStatistics"));
        body.put("documentCount", usage.documents());
        body.put("storageSize", usage.storageBytes());
        body.put("vectorIndexSize", usage.vectorBytes());
        return SearchErrors.json(200, body).build();
    }

    // ── For the handler and the ARM service ──────────────────────────────────

    /** The definition of {@code index} in {@code service}, without its ETag. */
    public Optional<Map<String, Object>> find(String cloud, String service, String index) {
        return read(new Service(cloud, service), index).map(Entry::definition);
    }

    /** How many indexes {@code service} has. */
    public int count(String cloud, String service) {
        String prefix = prefix(new Service(cloud, service));
        return (int) storage.keys().stream().filter(key -> key.startsWith(prefix)).count();
    }

    /** Whether any service, declared through ARM or not, has an index. */
    public boolean any() {
        return storage.keys().stream().anyMatch(key -> key.startsWith(KEY_PREFIX));
    }

    /**
     * Forgets the indexes, documents and aliases ({@link SearchAliases}) of {@code service} in {@code cloud}: its ARM
     * resource was deleted.
     */
    public void deleteAll(String cloud, String service) {
        deleteKeysStartingWith(prefix(new Service(cloud, service)), SearchDocuments.servicePrefix(cloud, service),
                SearchAliases.prefix(cloud, service));
    }

    /** Forgets every index, document and alias: {@code POST /_floci/state/reset}. */
    public void clear() {
        deleteKeysStartingWith(KEY_PREFIX, SearchDocuments.KEY_PREFIX, SearchAliases.KEY_PREFIX);
    }

    /**
     * The lock every write of an index or of its documents takes, so a batch of documents and the delete of their
     * index are never interleaved.
     */
    Object writeLock() {
        return writeLock;
    }

    /** Deletes in one batch, so a persistent backend saves once rather than once per index. */
    private void deleteKeysStartingWith(String indexPrefix, String documentPrefix, String aliasPrefix) {
        synchronized (writeLock) {
            Set<String> doomed = storage.keys().stream()
                    .filter(key -> key.startsWith(indexPrefix) || key.startsWith(documentPrefix)
                            || key.startsWith(aliasPrefix))
                    .collect(Collectors.toSet());
            if (!doomed.isEmpty()) {
                storage.apply(StorageBatch.of(Map.of(), doomed));
            }
            changes.indexesDropped(doomed.stream().filter(key -> key.startsWith(KEY_PREFIX))
                    .map(key -> key.substring(KEY_PREFIX.length())).toList());
        }
    }

    // ── Validation ───────────────────────────────────────────────────────────

    /** Whether {@code name} follows the naming rules of an index, which floci-az applies to synonym maps too. */
    static boolean validName(String name) {
        return name.length() >= MIN_NAME_LENGTH && name.length() <= MAX_NAME_LENGTH
                && INDEX_NAME.matcher(name).matches();
    }

    /**
     * The definition as it is stored and answered: checked, with the field attributes and the top-level sections
     * filled in. The JSON type of a value is checked before anything is defaulted, so a wrong type is refused
     * rather than read as absent.
     */
    private static Map<String, Object> normalise(Map<String, Object> body) {
        if (body.get("name") == null) {
            throw refuse("The index needs a 'name'.");
        }
        if (!(body.get("name") instanceof String)) {
            throw new Refused(SearchErrors.cannotConvert(body.get("name"), STRING));
        }
        if (body.get("fields") != null && !(body.get("fields") instanceof List<?>)) {
            throw refuseType("'fields' must be a list of field definitions.");
        }
        if (!(body.get("name") instanceof String name) || !validName(name)) {
            throw refuse("Index name must be " + MIN_NAME_LENGTH + " to " + MAX_NAME_LENGTH + " lowercase letters,"
                    + " digits, dashes or underscores, start with a letter or digit, and have no consecutive dashes"
                    + " or underscores.");
        }
        if (!(body.get("fields") instanceof List<?> sentFields)) {
            throw refuse("The index needs 'fields', a list of field definitions.");
        }
        refuseMistypedSections(body);

        List<Map<String, Object>> fields = normaliseFields(sentFields, true, false, vectorProfiles(body), "");
        long keys = fields.stream().filter(field -> Boolean.TRUE.equals(field.get("key"))).count();
        if (keys != 1) {
            String rule = "Found " + keys + " key fields in index '" + name + "'. Each index must have exactly one"
                    + " key field.";
            throw new Refused(SearchErrors.error(400, SearchErrors.OPERATION_NOT_ALLOWED,
                    SearchErrors.INVALID_PREFIX + "index : " + rule, "MissingKeyField", rule + " Parameters: index"));
        }

        // The order Azure answers the properties in.
        Map<String, Object> definition = new LinkedHashMap<>();
        definition.put("name", name);
        definition.put("description", body.get("description"));
        definition.put("defaultScoringProfile", body.get("defaultScoringProfile"));
        definition.put("fields", fields);
        definition.put("scoringProfiles", listOrEmpty(body, "scoringProfiles"));
        definition.put("corsOptions", body.get("corsOptions"));
        definition.put("suggesters", listOrEmpty(body, "suggesters"));
        definition.put("analyzers", analyzers(listOrEmpty(body, "analyzers")));
        definition.put("normalizers", listOrEmpty(body, "normalizers"));
        definition.put("tokenizers", listOrEmpty(body, "tokenizers"));
        definition.put("tokenFilters", listOrEmpty(body, "tokenFilters"));
        definition.put("charFilters", listOrEmpty(body, "charFilters"));
        SearchAnalysis.invalidOption(definition).ifPresent(problem -> {
            throw refuseType(problem);
        });
        refuseInvalidSuggesters(definition);
        definition.put("encryptionKey", body.get("encryptionKey"));
        definition.put("similarity", body.get("similarity") == null ? defaultSimilarity() : body.get("similarity"));
        definition.put("semantic", body.get("semantic"));
        definition.put("vectorSearch", vectorSearch(body.get("vectorSearch")));
        refuseInvalidVectorSearch(definition);
        // What a newer api-version adds comes back as it was sent, so its SDK model still deserialises.
        for (Map.Entry<String, Object> sent : body.entrySet()) {
            if (!sent.getKey().startsWith("@odata.")) {
                definition.putIfAbsent(sent.getKey(), sent.getValue());
            }
        }
        return definition;
    }

    /**
     * Refuses suggesters that break Microsoft Learn's rules ("Add suggesters"): one per index, with a name, the
     * {@code analyzingInfixMatching} mode and source fields, each a searchable {@code Edm.String} field, or sub-field,
     * read with the standard analyzer or a language one. The rules are Learn's; the words are floci-az's, as no
     * recording shows Azure's.
     */
    private static void refuseInvalidSuggesters(Map<String, Object> definition) {
        List<?> suggesters = (List<?>) definition.get("suggesters");
        if (suggesters.size() > 1) {
            throw refuse("An index can have only one suggester.");
        }
        for (Object item : suggesters) {
            if (!(item instanceof Map<?, ?>)) {
                throw refuseType("Every entry of 'suggesters' must be a suggester definition.");
            }
            Map<String, Object> suggester = ArmJson.cast(item);
            for (String property : List.of("name", "searchMode")) {
                if (suggester.get(property) != null && !(suggester.get(property) instanceof String)) {
                    throw new Refused(SearchErrors.cannotConvert(suggester.get(property), STRING));
                }
            }
            if (suggester.get("sourceFields") != null && !(suggester.get("sourceFields") instanceof List<?>)) {
                throw refuseType("'sourceFields' of a suggester must be a list of field names.");
            }
            if (!(suggester.get("name") instanceof String name) || name.isBlank()) {
                throw refuse("A suggester needs a 'name'.");
            }
            if (!(suggester.get("searchMode") instanceof String mode)) {
                throw refuse("The suggester '" + name + "' needs a 'searchMode'.");
            }
            if (!INFIX_MATCHING.equalsIgnoreCase(mode)) {
                throw refuseType("Requested value '" + mode + "' was not found.");
            }
            if (!(suggester.get("sourceFields") instanceof List<?> sources) || sources.isEmpty()) {
                throw refuse("The suggester '" + name + "' needs 'sourceFields', a list of field names.");
            }
            for (Object source : sources) {
                if (!(source instanceof String path)) {
                    throw new Refused(SearchErrors.cannotConvert(source, STRING));
                }
                refuseInvalidSourceField(definition, name, path);
            }
        }
    }

    private static void refuseInvalidSourceField(Map<String, Object> definition, String suggester, String path) {
        Map<String, Object> field = SearchSolrSchema.definitionField(definition, path);
        if (field == null) {
            throw refuse("The suggester '" + suggester + "' names the field '" + path + "', which the index does not"
                    + " have.");
        }
        if (!STRING.equals(field.get("type")) || !Boolean.TRUE.equals(field.get("searchable"))) {
            throw refuse("The field '" + path + "' of suggester '" + suggester + "' must be a searchable field of type "
                    + STRING + ".");
        }
        for (String attribute : List.of("analyzer", "indexAnalyzer", "searchAnalyzer")) {
            if (field.get(attribute) instanceof String analyzer && !suggestableAnalyzer(analyzer, definition)) {
                throw refuse("The field '" + path + "' of suggester '" + suggester + "' uses the analyzer '" + analyzer
                        + "'. A suggester's fields must use the standard Lucene analyzer or a language analyzer.");
            }
        }
    }

    /**
     * Whether a source field may use {@code analyzer}: the standard Lucene one or a language one, not one the index
     * defines.
     */
    private static boolean suggestableAnalyzer(String analyzer, Map<String, Object> definition) {
        if (SearchAnalysis.component(definition, "analyzers", analyzer).isPresent()) {
            return false;
        }
        String lower = analyzer.toLowerCase(Locale.ROOT);
        return "standard.lucene".equals(lower) || !"standardasciifolding.lucene".equals(lower)
                && (lower.endsWith(".lucene") || lower.endsWith(".microsoft"));
    }

    /**
     * Refuses an update whose new suggester, or a suggester given new source fields, names a field the index already
     * had: its terms were indexed without the suggester's. Recorded (Java {@code IndexManagementTests}); a list of
     * several fields is joined by floci-az.
     */
    private static void refuseSuggestersOnExistingFields(Map<String, Object> stored, Map<String, Object> definition) {
        Map<Object, Set<Object>> before = new LinkedHashMap<>();
        if (stored.get("suggesters") instanceof List<?> suggesters) {
            for (Object suggester : suggesters) {
                Map<String, Object> map = ArmJson.cast(suggester);
                before.put(map.get("name"), new HashSet<>(map.get("sourceFields") instanceof List<?> sources
                        ? sources : List.of()));
            }
        }
        for (Object suggester : (List<?>) definition.get("suggesters")) {
            Map<String, Object> map = ArmJson.cast(suggester);
            Set<Object> had = before.getOrDefault(map.get("name"), Set.of());
            List<String> existing = new ArrayList<>();
            for (Object source : (List<?>) map.get("sourceFields")) {
                if (!had.contains(source) && SearchSolrSchema.definitionField(stored, (String) source) != null) {
                    existing.add((String) source);
                }
            }
            if (!existing.isEmpty()) {
                String message = "Fields that were already present in an index (" + String.join(", ", existing)
                        + ") cannot be referenced by a new suggester. Only new fields added in the same index update"
                        + " operation are allowed.";
                throw new Refused(SearchErrors.error(400, SearchErrors.OPERATION_NOT_ALLOWED, message,
                        "InvalidSuggesterUpdate", message));
            }
        }
    }

    /** The analyzers with what Azure fills in: a custom analyzer's {@code tokenFilters} and {@code charFilters}. */
    private static Object analyzers(Object sent) {
        if (!(sent instanceof List<?> analyzers)) {
            return sent;
        }
        List<Object> filled = new ArrayList<>();
        for (Object analyzer : analyzers) {
            if (analyzer instanceof Map<?, ?> && CUSTOM_ANALYZER.equals(ArmJson.cast(analyzer).get("@odata.type"))) {
                Map<String, Object> custom = new LinkedHashMap<>(ArmJson.cast(analyzer));
                custom.putIfAbsent("tokenFilters", List.of());
                custom.putIfAbsent("charFilters", List.of());
                filled.add(custom);
            } else {
                filled.add(analyzer);
            }
        }
        return filled;
    }

    /**
     * The {@code vectorSearch} section with what Azure fills in, in the order it answers: {@code algorithms},
     * {@code profiles}, {@code vectorizers}, {@code compressions}. A profile gains a null {@code vectorizer} and
     * {@code compression}; an {@code hnsw} algorithm gains its default parameters (recorded, and in the spec's
     * create example) and a null {@code exhaustiveKnnParameters}; an {@code exhaustiveKnn} one gains the default
     * metric and a null {@code hnswParameters} (by symmetry, not recorded).
     */
    private static Object vectorSearch(Object sent) {
        if (!(sent instanceof Map<?, ?>)) {
            return sent;
        }
        Map<String, Object> section = ArmJson.cast(sent);
        Map<String, Object> filled = new LinkedHashMap<>();
        filled.put("algorithms", fillEach(section.get("algorithms"), SearchIndexes::fillAlgorithm));
        filled.put("profiles", fillEach(section.get("profiles"), profile -> {
            profile.putIfAbsent("vectorizer", null);
            profile.putIfAbsent("compression", null);
        }));
        filled.put("vectorizers", section.get("vectorizers") == null ? List.of() : section.get("vectorizers"));
        filled.put("compressions", section.get("compressions") == null ? List.of() : section.get("compressions"));
        section.forEach(filled::putIfAbsent);
        return filled;
    }

    private static void fillAlgorithm(Map<String, Object> algorithm) {
        Object kind = algorithm.get("kind");
        if ("hnsw".equals(kind)) {
            Map<String, Object> parameters = new LinkedHashMap<>(HNSW_DEFAULTS);
            parameters.putAll(ArmJson.cast(algorithm.get("hnswParameters")));
            algorithm.put("hnswParameters", parameters);
            algorithm.putIfAbsent("exhaustiveKnnParameters", null);
        } else if ("exhaustiveKnn".equals(kind)) {
            Map<String, Object> parameters = new LinkedHashMap<>(EXHAUSTIVE_KNN_DEFAULTS);
            parameters.putAll(ArmJson.cast(algorithm.get("exhaustiveKnnParameters")));
            algorithm.putIfAbsent("hnswParameters", null);
            algorithm.put("exhaustiveKnnParameters", parameters);
        }
    }

    /** A copy of {@code sent} with {@code fill} applied to each object in it; anything else is kept as sent. */
    private static Object fillEach(Object sent, Consumer<Map<String, Object>> fill) {
        if (sent == null) {
            return List.of();
        }
        if (!(sent instanceof List<?> items)) {
            return sent;
        }
        List<Object> filled = new ArrayList<>();
        for (Object item : items) {
            if (item instanceof Map<?, ?>) {
                Map<String, Object> copy = new LinkedHashMap<>(ArmJson.cast(item));
                fill.accept(copy);
                filled.add(copy);
            } else {
                filled.add(item);
            }
        }
        return filled;
    }

    private static void refuseMistypedSections(Map<String, Object> body) {
        for (String section : LIST_SECTIONS) {
            if (body.get(section) != null && !(body.get(section) instanceof List<?>)) {
                throw refuseType("'" + section + "' must be a list.");
            }
        }
        for (String section : OBJECT_SECTIONS) {
            if (body.get(section) != null && !(body.get(section) instanceof Map<?, ?>)) {
                throw refuseType("'" + section + "' must be an object.");
            }
        }
        for (String section : STRING_SECTIONS) {
            if (body.get(section) != null && !(body.get(section) instanceof String)) {
                throw refuseType("'" + section + "' must be a string.");
            }
        }
    }

    /**
     * Refuses a {@code vectorSearch} section whose profiles name an algorithm, vectorizer or compression it does not
     * declare, a vectorizer of a kind the spec does not list or without its parameters, and a vector field whose
     * encoding does not fit its metric: Learn's rules for binary vectors are {@code Edm.Byte} elements packed as
     * bits ({@code vectorEncoding: packedBit}), a whole number of bytes of them, compared by {@code hamming}, which
     * nothing else uses. The words are floci-az's, as no recording shows Azure's.
     */
    private static void refuseInvalidVectorSearch(Map<String, Object> definition) {
        Map<String, Object> section = definition.get("vectorSearch") instanceof Map<?, ?> map ? ArmJson.cast(map)
                : Map.of();
        Map<String, Map<String, Object>> algorithms = named(section.get("algorithms"), "algorithm");
        Map<String, Map<String, Object>> vectorizers = named(section.get("vectorizers"), "vectorizer");
        Map<String, Map<String, Object>> compressions = named(section.get("compressions"), "compression");
        algorithms.forEach((name, algorithm) -> {
            if (!(algorithm.get("kind") instanceof String kind) || !VECTOR_ALGORITHMS.contains(kind)) {
                throw refuseType("The vector search algorithm '" + name + "' needs a 'kind' of "
                        + String.join(", ", VECTOR_ALGORITHMS) + ".");
            }
        });
        vectorizers.forEach((name, vectorizer) -> {
            String parameters = VECTORIZER_PARAMETERS.get(String.valueOf(vectorizer.get("kind")));
            if (parameters == null) {
                throw refuseType("The vectorizer '" + name + "' needs a 'kind' of "
                        + String.join(", ", VECTORIZER_PARAMETERS.keySet()) + ".");
            }
            if (!(vectorizer.get(parameters) instanceof Map<?, ?>)) {
                throw refuse("The vectorizer '" + name + "' needs '" + parameters + "'.");
            }
        });
        for (Map<String, Object> profile : named(section.get("profiles"), "profile").values()) {
            String name = (String) profile.get("name");
            if (!(profile.get("algorithm") instanceof String algorithm) || !algorithms.containsKey(algorithm)) {
                throw refuse("The vector search profile '" + name + "' names the algorithm '"
                        + profile.get("algorithm") + "', which 'vectorSearch.algorithms' does not define.");
            }
            for (Map.Entry<String, Map<String, Map<String, Object>>> list : Map.of("vectorizer", vectorizers,
                    "compression", compressions).entrySet()) {
                if (profile.get(list.getKey()) instanceof String named && !list.getValue().containsKey(named)) {
                    throw refuse("The vector search profile '" + name + "' names the " + list.getKey() + " '" + named
                            + "', which 'vectorSearch." + list.getKey() + "s' does not define.");
                }
            }
        }
        for (SearchSolrSchema.VectorField field : SearchSolrSchema.layout(definition).vectorFields()) {
            Map<String, Object> sent = SearchSolrSchema.definitionField(definition, field.path());
            boolean packed = "packedBit".equals(sent.get("vectorEncoding"));
            boolean hamming = SearchSolrSchema.HAMMING.equals(field.metric());
            if (packed != "Edm.Byte".equals(field.element()) || packed != hamming
                    || packed && field.dimensions() % Byte.SIZE != 0) {
                throw refuse("The vector field '" + field.path() + "' must pack its bits as Edm.Byte elements"
                        + " (vectorEncoding 'packedBit'), a multiple of 8 dimensions, compared by the 'hamming' metric,"
                        + " or else use none of these.");
            }
        }
    }

    /** The objects of a list in the {@code vectorSearch} section by name; one without a name is refused. */
    private static Map<String, Map<String, Object>> named(Object list, String what) {
        Map<String, Map<String, Object>> named = new LinkedHashMap<>();
        if (!(list instanceof List<?> items)) {
            return named;
        }
        for (Object item : items) {
            if (!(item instanceof Map<?, ?> map) || !(map.get("name") instanceof String name) || name.isBlank()) {
                throw refuse("Every vector search " + what + " needs a 'name'.");
            }
            named.put(name, ArmJson.cast(map));
        }
        return named;
    }

    /** The names of the vector search profiles the definition declares. */
    private static Set<String> vectorProfiles(Map<String, Object> body) {
        Set<String> names = new HashSet<>();
        if (ArmJson.cast(body.get("vectorSearch")).get("profiles") instanceof List<?> profiles) {
            for (Object profile : profiles) {
                if (ArmJson.cast(profile).get("name") instanceof String name) {
                    names.add(name);
                }
            }
        }
        return names;
    }

    /**
     * @param multiValued whether a complex collection holds these fields, as parent or further up, which makes
     *                    each of them multi-valued
     */
    private static List<Map<String, Object>> normaliseFields(List<?> sent, boolean topLevel, boolean multiValued,
                                                             Set<String> profiles, String parent) {
        List<Map<String, Object>> fields = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (Object item : sent) {
            if (!(item instanceof Map<?, ?>)) {
                throw refuseType("Every entry of 'fields' must be a field definition.");
            }
            Map<String, Object> field = normaliseField(ArmJson.cast(item), topLevel, multiValued, profiles, parent);
            if (!seen.add((String) field.get("name"))) {
                throw refuse("The field name '" + parent + field.get("name") + "' is used more than once.");
            }
            fields.add(field);
        }
        return fields;
    }

    private static Map<String, Object> normaliseField(Map<String, Object> asSent, boolean topLevel,
                                                      boolean multiValued, Set<String> profiles, String parent) {
        Map<String, Object> sent = withBooleanLiterals(asSent);
        if (!(sent.get("name") instanceof String name) || name.length() > MAX_NAME_LENGTH
                || !FIELD_NAME.matcher(name).matches() || name.startsWith(RESERVED_FIELD_PREFIX)) {
            throw refuse("Invalid field name '" + sent.get("name") + "'. A field name must start with a letter,"
                    + " contain only letters, digits and underscores, be at most " + MAX_NAME_LENGTH
                    + " characters, and not begin with '" + RESERVED_FIELD_PREFIX + "'.");
        }
        String path = parent + name;
        if (!(sent.get("type") instanceof String type)) {
            throw refuse("The field '" + path + "' needs a 'type'.");
        }
        Matcher collectionOf = COLLECTION.matcher(type);
        boolean collection = collectionOf.matches();
        String element = collection ? collectionOf.group(1) : type;
        boolean complex = COMPLEX.equals(element);
        boolean vector = collection && VECTOR_TYPES.contains(element);
        if (!complex && !vector && !SIMPLE_TYPES.contains(element)) {
            throw refuse(VECTOR_TYPES.contains(element)
                    ? "The type '" + type + "' of field '" + path + "' is only valid as Collection(" + type + ")."
                    : "The type '" + type + "' of field '" + path + "' is not a supported data type.");
        }
        refuseMistypedAttributes(sent, path);

        Map<String, Object> field = new LinkedHashMap<>();
        field.put("name", name);
        field.put("type", type);
        boolean key = Boolean.TRUE.equals(sent.get("key"));
        if (key && (!topLevel || !STRING.equals(type))) {
            throw refuse("The key field '" + path + "' must be a top-level field of type " + STRING + ".");
        }
        if (complex) {
            refuseSimpleAttributes(sent, path);
            if (!(sent.get("fields") instanceof List<?> children) || children.isEmpty()) {
                throw refuse("The complex field '" + path + "' needs at least one sub-field in 'fields'.");
            }
            field.put("fields", normaliseFields(children, false, multiValued || collection, profiles, path + "/"));
            // What a newer api-version adds comes back as it was sent, as on a simple field.
            for (Map.Entry<String, Object> attribute : sent.entrySet()) {
                if (attribute.getValue() != null && !"fields".equals(attribute.getKey())
                        && !"synonymMaps".equals(attribute.getKey())) {
                    field.putIfAbsent(attribute.getKey(), attribute.getValue());
                }
            }
            return field;
        }
        if (sent.get("fields") instanceof List<?> children && !children.isEmpty()) {
            throw refuse("The field '" + path + "' is not a complex type, so it cannot have sub-fields.");
        }
        if (vector) {
            refuseIncompleteVector(sent, path, profiles);
        }
        boolean singleValued = !collection && !multiValued;
        refuseImpossibleAttributes(sent, path, element, vector, singleValued, key);

        boolean stored = flag(sent, "stored", true);
        field.put("searchable", flag(sent, "searchable", STRING.equals(element) || vector));
        field.put("filterable", flag(sent, "filterable", !vector));
        // The spec: "Default is true for simple fields, false for vector fields".
        field.put("retrievable", flag(sent, "retrievable", !vector));
        field.put("stored", stored);
        field.put("sortable", flag(sent, "sortable", !vector && singleValued));
        field.put("facetable", flag(sent, "facetable", !vector && !GEOGRAPHY_POINT.equals(element)));
        field.put("key", key);
        for (String attribute : NULLABLE_ATTRIBUTES) {
            field.put(attribute, sent.get(attribute));
        }
        field.put("synonymMaps", sent.get("synonymMaps") == null ? List.of() : sent.get("synonymMaps"));
        for (Map.Entry<String, Object> attribute : sent.entrySet()) {
            if (attribute.getValue() != null && !"fields".equals(attribute.getKey())) {
                field.putIfAbsent(attribute.getKey(), attribute.getValue());
            }
        }
        return field;
    }

    /**
     * The field with its flags' string literals read as booleans: Azure's OData reader takes {@code "true"} and
     * {@code "false"} for a boolean (recorded for {@code key}), and refuses any other string.
     */
    private static Map<String, Object> withBooleanLiterals(Map<String, Object> sent) {
        Map<String, Object> read = new LinkedHashMap<>(sent);
        for (String flag : FLAGS) {
            if (read.get(flag) instanceof String literal) {
                if (!"true".equals(literal) && !"false".equals(literal)) {
                    throw new Refused(SearchErrors.cannotConvert(literal, "Edm.Boolean"));
                }
                read.put(flag, Boolean.valueOf(literal));
            }
        }
        return read;
    }

    private static void refuseMistypedAttributes(Map<String, Object> sent, String path) {
        for (String flag : FLAGS) {
            if (sent.get(flag) != null && !(sent.get(flag) instanceof Boolean)) {
                throw new Refused(SearchErrors.cannotConvert(sent.get(flag), "Edm.Boolean"));
            }
        }
        for (String attribute : STRING_ATTRIBUTES) {
            if (sent.get(attribute) != null && !(sent.get(attribute) instanceof String)) {
                throw new Refused(SearchErrors.cannotConvert(sent.get(attribute), STRING));
            }
        }
        if (sent.get("fields") != null && !(sent.get("fields") instanceof List<?>)) {
            throw refuseType("'fields' of field '" + path + "' must be a list.");
        }
        if (sent.get("synonymMaps") != null && !(sent.get("synonymMaps") instanceof List<?>)) {
            throw refuseType("'synonymMaps' of field '" + path + "' must be a list of synonym map names.");
        }
        if (sent.get("synonymMaps") instanceof List<?> maps) {
            for (Object map : maps) {
                if (!(map instanceof String)) {
                    throw new Refused(SearchErrors.cannotConvert(map, STRING));
                }
            }
        }
    }

    /** Refuses an attribute on a complex field, which may only have a name, a type and sub-fields. */
    private static void refuseSimpleAttributes(Map<String, Object> sent, String path) {
        for (String attribute : SIMPLE_ONLY) {
            if (sent.get(attribute) != null) {
                throw refuse("The complex field '" + path + "' cannot set '" + attribute + "'.");
            }
        }
        if (sent.get("synonymMaps") instanceof List<?> maps && !maps.isEmpty()) {
            throw refuse("The complex field '" + path + "' cannot set 'synonymMaps'.");
        }
    }

    /** Refuses the attribute values the spec rules out for a simple field of this kind. */
    private static void refuseImpossibleAttributes(Map<String, Object> sent, String path, String element,
                                                   boolean vector, boolean singleValued, boolean key) {
        if (Boolean.TRUE.equals(sent.get("searchable")) && !vector && !STRING.equals(element)) {
            throw refuse("The field '" + path + "' cannot be searchable: only string and vector fields can.");
        }
        if (vector && Boolean.FALSE.equals(sent.get("searchable"))) {
            throw refuse("The vector field '" + path + "' must be searchable.");
        }
        if (vector) {
            for (String attribute : List.of("filterable", "sortable", "facetable")) {
                if (Boolean.TRUE.equals(sent.get(attribute))) {
                    throw refuse("The vector field '" + path + "' cannot be " + attribute + ".");
                }
            }
        }
        if (Boolean.TRUE.equals(sent.get("sortable")) && !singleValued) {
            throw refuse("The field '" + path + "' cannot be sortable: it is multi-valued.");
        }
        if (Boolean.TRUE.equals(sent.get("facetable")) && GEOGRAPHY_POINT.equals(element)) {
            throw refuse("The field '" + path + "' cannot be facetable: it is of type " + GEOGRAPHY_POINT + ".");
        }
        if (key && (Boolean.FALSE.equals(sent.get("retrievable")) || Boolean.FALSE.equals(sent.get("stored")))) {
            throw refuse("The key field '" + path + "' must be retrievable and stored.");
        }
        if (Boolean.FALSE.equals(sent.get("stored"))) {
            if (!vector) {
                throw refuse("The field '" + path + "' cannot have 'stored' set to false: only vector fields can.");
            }
            if (Boolean.TRUE.equals(sent.get("retrievable"))) {
                throw refuseDefinition("The field '" + path + "' is marked as not stored but is marked as"
                        + " retrievable. A retrievable field must be stored. Either set 'stored=false' and"
                        + " 'retrievable=false' or 'stored=true'.", "InvalidField");
            }
        }
    }

    private static void refuseIncompleteVector(Map<String, Object> sent, String path, Set<String> profiles) {
        if (!(sent.get("dimensions") instanceof Integer dimensions) || dimensions < MIN_DIMENSIONS
                || dimensions > MAX_DIMENSIONS) {
            throw refuse("The vector field '" + path + "' needs 'dimensions', a whole number from " + MIN_DIMENSIONS
                    + " to " + MAX_DIMENSIONS + ".");
        }
        if (!(sent.get("vectorSearchProfile") instanceof String profile)) {
            throw refuse("The vector field '" + path + "' needs a 'vectorSearchProfile'.");
        }
        if (!profiles.contains(profile)) {
            throw refuseDefinition("The field '" + path + "' uses a vector search algorithm configuration '" + profile
                    + "' which is not defined.", "UnknownVectorAlgorithmConfiguration");
        }
    }

    /**
     * Checks an update against the stored definition, and carries over what an update cannot clear. The
     * {@code similarity} algorithm cannot change; its parameters can, but only with
     * {@code allowIndexDowntime=true}, as for a new analysis component (both recorded). The spec says the service
     * "will ignore attempts to set [{@code encryptionKey}] to null". An update that leaves {@code similarity} out
     * keeps the stored one too.
     */
    private static void refuseIndexChanges(Service service, Map<String, Object> stored, Map<String, Object> sent,
                                           Map<String, Object> definition, boolean downtimeAllowed) {
        refuseFieldChanges(fields(stored), fields(definition), "");
        refuseUnstoredNewFields(fields(stored), fields(definition), "");
        refuseSuggestersOnExistingFields(stored, definition);
        if (sent.get("similarity") == null) {
            definition.put("similarity", stored.get("similarity"));
        } else {
            Map<String, Object> before = ArmJson.cast(stored.get("similarity"));
            Map<String, Object> after = ArmJson.cast(sent.get("similarity"));
            if (!Objects.equals(before.get("@odata.type"), after.get("@odata.type"))) {
                throw new Refused(SearchErrors.error(400, SearchErrors.NO_CODE,
                        "Similarity type cannot be changed on existing indexes."));
            }
            if (!downtimeAllowed && !sameSimilarity(before, after)) {
                throw new Refused(downtimeRefusal(service, (String) definition.get("name")));
            }
        }
        if (!downtimeAllowed && addsAnalysisComponent(stored, definition)) {
            throw new Refused(downtimeRefusal(service, (String) definition.get("name")));
        }
        if (sent.get("encryptionKey") == null) {
            definition.put("encryptionKey", stored.get("encryptionKey"));
        }
    }

    /**
     * Whether an update adds an analyzer, normalizer, tokenizer, token filter or char filter, which takes the index
     * offline and so needs {@code allowIndexDowntime=true}.
     */
    private static boolean addsAnalysisComponent(Map<String, Object> stored, Map<String, Object> definition) {
        for (String section : DOWNTIME_SECTIONS) {
            Set<Object> before = componentNames(stored.get(section));
            for (Object name : componentNames(definition.get(section))) {
                if (!before.contains(name)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Azure's refusal of an update that would take the index offline, word for word. */
    private static Response downtimeRefusal(Service service, String index) {
        return SearchErrors.error(400, SearchErrors.NO_CODE, "An index with the name '" + index + "' in service '"
                + service.name() + "' could not be updated. Index update not allowed because it would cause downtime."
                + " In order to add new analyzers, normalizers, tokenizers, token filters, or character filters to an"
                + " existing index, or modify its similarity settings, set the 'allowIndexDowntime' query parameter to"
                + " 'true' in the index update request. Note that this operation will put your index offline for at"
                + " least a few seconds, causing your indexing and query requests to fail. Performance and write"
                + " availability of the index can be impaired for several minutes after the index is updated, or"
                + " longer for very large indexes.");
    }

    private static Set<Object> componentNames(Object section) {
        Set<Object> names = new HashSet<>();
        if (section instanceof List<?> components) {
            components.forEach(component -> names.add(ArmJson.cast(component).get("name")));
        }
        return names;
    }

    /** Whether the request sends {@code allowIndexDowntime=true}. */
    private static boolean downtimeAllowed(AzureRequest req) {
        return "true".equalsIgnoreCase(req.queryParams().get("allowIndexDowntime"));
    }

    /** Whether two {@code similarity} sections name the same algorithm with the same parameters. */
    private static boolean sameSimilarity(Map<String, Object> stored, Map<String, Object> sent) {
        if (!Objects.equals(stored.get("@odata.type"), sent.get("@odata.type"))) {
            return false;
        }
        Set<String> parameters = new HashSet<>(stored.keySet());
        parameters.addAll(sent.keySet());
        parameters.remove("@odata.type");
        for (String parameter : parameters) {
            Object before = stored.get(parameter);
            Object after = sent.get(parameter);
            boolean same = before instanceof Number a && after instanceof Number b
                    ? Double.compare(a.doubleValue(), b.doubleValue()) == 0
                    : Objects.equals(before, after);
            if (!same) {
                return false;
            }
        }
        return true;
    }

    /**
     * Refuses a field an update adds with {@code stored: false}: the spec allows it "only during index creation"
     * and says it cannot be "set as false for new fields".
     */
    private static void refuseUnstoredNewFields(List<Map<String, Object>> stored, List<Map<String, Object>> sent,
                                                String parent) {
        Map<String, Map<String, Object>> storedByName = new LinkedHashMap<>();
        stored.forEach(field -> storedByName.put((String) field.get("name"), field));
        for (Map<String, Object> field : sent) {
            String path = parent + field.get("name");
            Map<String, Object> existing = storedByName.get((String) field.get("name"));
            if (existing == null && Boolean.FALSE.equals(field.get("stored"))) {
                throw refuse("The new field '" + path + "' cannot have 'stored' set to false: it can only be set"
                        + " when the index is created.");
            }
            if (field.containsKey("fields")) {
                refuseUnstoredNewFields(existing == null ? List.of() : fields(existing), fields(field), path + "/");
            }
        }
    }

    /**
     * Refuses an update that removes a field or changes how an existing one was indexed. New fields, and new
     * sub-fields of a complex field, are fine.
     */
    private static void refuseFieldChanges(List<Map<String, Object>> stored, List<Map<String, Object>> sent,
                                           String parent) {
        Map<String, Map<String, Object>> sentByName = new LinkedHashMap<>();
        sent.forEach(field -> sentByName.put((String) field.get("name"), field));
        List<String> removed = stored.stream().map(field -> parent + field.get("name"))
                .filter(path -> !sentByName.containsKey(path.substring(parent.length()))).toList();
        if (!removed.isEmpty()) {
            String message = "Existing field(s) '" + String.join("', '", removed) + "' cannot be deleted.";
            throw new Refused(SearchErrors.error(400, SearchErrors.OPERATION_NOT_ALLOWED, message,
                    "CannotDeleteExistingField", message));
        }
        for (Map<String, Object> existing : stored) {
            String path = parent + existing.get("name");
            Map<String, Object> updated = sentByName.get((String) existing.get("name"));
            for (String attribute : IMMUTABLE) {
                if (!Objects.equals(existing.get(attribute), updated.get(attribute))) {
                    String message = "Existing field '" + path + "' cannot be changed.";
                    throw new Refused(SearchErrors.error(400, SearchErrors.OPERATION_NOT_ALLOWED, message,
                            "CannotChangeExistingField", message));
                }
            }
            if (existing.containsKey("fields")) {
                refuseFieldChanges(fields(existing), fields(updated), path + "/");
            }
        }
    }

    // ── Conditions ───────────────────────────────────────────────────────────

    /**
     * Whether {@code If-Match} or {@code If-None-Match} rules the request out for a resource with {@code etag}, or for
     * one that does not exist when it is empty. Synonym maps take the same conditions.
     */
    static boolean conditionsFail(AzureRequest req, Optional<String> etag) {
        String ifMatch = req.headers().getHeaderString("If-Match");
        if (ifMatch != null && etag.filter(tag -> matches(ifMatch, tag)).isEmpty()) {
            return true;
        }
        String ifNoneMatch = req.headers().getHeaderString("If-None-Match");
        return ifNoneMatch != null && etag.filter(tag -> matches(ifNoneMatch, tag)).isPresent();
    }

    /** Whether a condition header names {@code etag}: {@code *}, or the tag itself, quoted, weak or bare. */
    private static boolean matches(String header, String etag) {
        return Arrays.stream(header.split(",")).map(SearchIndexes::bare)
                .anyMatch(tag -> "*".equals(tag) || tag.equals(etag));
    }

    private static String bare(String tag) {
        String bare = tag.trim();
        if (bare.startsWith("W/")) {
            bare = bare.substring(2);
        }
        if (bare.length() >= 2 && bare.startsWith("\"") && bare.endsWith("\"")) {
            bare = bare.substring(1, bare.length() - 1);
        }
        return bare;
    }

    // ── Storage ──────────────────────────────────────────────────────────────

    private static String prefix(Service service) {
        return KEY_PREFIX + service.cloud().toLowerCase(Locale.ROOT) + SEP + service.name().toLowerCase(Locale.ROOT)
                + SEP;
    }

    private static String key(Service service, String index) {
        return prefix(service) + index.toLowerCase(Locale.ROOT);
    }

    private Optional<Entry> read(Service service, String index) {
        return storage.get(key(service, index)).map(SearchIndexes::decode);
    }

    /** The indexes of {@code service}, by name. */
    private List<Entry> entries(Service service) {
        String prefix = prefix(service);
        return storage.scan(key -> key.startsWith(prefix)).stream()
                .map(SearchIndexes::decode)
                .sorted(Comparator.comparing(entry -> (String) entry.definition().get("name")))
                .toList();
    }

    private Entry write(Service service, Map<String, Object> definition) {
        String key = key(service, (String) definition.get("name"));
        String etag = newEtag();
        try {
            storage.put(key, new StoredObject(key, MAPPER.writeValueAsBytes(definition), Map.of(), Instant.now(),
                    etag));
        } catch (JacksonException e) {
            throw new IllegalStateException("An index definition could not be written as JSON", e);
        }
        return new Entry(definition, etag);
    }

    @SuppressWarnings("unchecked")
    private static Entry decode(StoredObject stored) {
        try {
            return new Entry(MAPPER.readValue(stored.data(), LinkedHashMap.class), stored.etag());
        } catch (JacksonException e) {
            throw new IllegalStateException("The stored index " + stored.key() + " is not readable", e);
        }
    }

    /**
     * An ETag in the shape of Azure's, {@code 0x} and hex digits, that is new on every write of an index or a
     * synonym map.
     */
    static String newEtag() {
        long stamp = (Instant.now().toEpochMilli() << 16) | (ETAG_SEQUENCE.incrementAndGet() & 0xFFFF);
        return "0x" + Long.toHexString(stamp).toUpperCase(Locale.ROOT);
    }

    // ── Answers ──────────────────────────────────────────────────────────────

    /** {@code 201}, with a {@code Location} that, as Azure's, carries the api-version of the request. */
    private static Response created(Entry entry, Links links) {
        String location = links.serviceUrl() + "/indexes('" + entry.definition().get("name") + "')";
        if (links.apiVersion() != null) {
            location += "?api-version=" + URLEncoder.encode(links.apiVersion(), StandardCharsets.UTF_8);
        }
        return respond(201, entry, links.serviceUrl()).header("Location", location).build();
    }

    private static Response answer(int status, Entry entry, String serviceUrl) {
        return respond(status, entry, serviceUrl).build();
    }

    private static Response.ResponseBuilder respond(int status, Entry entry, String serviceUrl) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put(CONTEXT, serviceUrl + "/$metadata#indexes/$entity");
        body.putAll(body(entry));
        return SearchErrors.json(status, body).header("ETag", "\"" + entry.etag() + "\"");
    }

    /** The answer to an update that changed nothing: Azure sends the definition with no ETag, in body or header. */
    private static Response unchanged(Entry entry, String serviceUrl) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put(CONTEXT, serviceUrl + "/$metadata#indexes/$entity");
        body.putAll(SearchVectorizerSecrets.redacted(entry.definition()));
        return SearchErrors.json(200, body).build();
    }

    /** The definition with its ETag, which Azure answers as a quoted string inside the JSON. */
    private static Map<String, Object> body(Entry entry) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put(ETAG, "\"" + entry.etag() + "\"");
        body.putAll(SearchVectorizerSecrets.redacted(entry.definition()));
        return body;
    }

    /** A definition the service refuses to carry out. */
    private static Refused refuse(String detail) {
        return new Refused(SearchErrors.notAllowed(detail));
    }

    /** A definition Azure refuses with a code of its own, as recorded: {@code InvalidRequestParameter}. */
    private static Refused refuseDefinition(String message, String detailCode) {
        return new Refused(SearchErrors.error(400, "InvalidRequestParameter", SearchErrors.INVALID_PREFIX
                + "definition : " + message, detailCode, message + " Parameters: definition"));
    }

    /** A definition whose JSON does not fit the model, which Azure refuses while reading it. */
    private static Refused refuseType(String detail) {
        return new Refused(SearchErrors.invalid(detail));
    }

    /**
     * The OData name of a response model, as Azure's {@code @odata.context} carries it:
     * {@code Microsoft.Azure.Search.V2025_09_01.IndexStatistics} for api-version {@code 2025-09-01}. A preview
     * version's suffix is written {@code _Preview} (not recorded).
     */
    static String modelType(String apiVersion, String model) {
        String version = apiVersion == null ? "" : apiVersion.trim();
        String preview = "-preview";
        boolean isPreview = version.toLowerCase(Locale.ROOT).endsWith(preview);
        if (isPreview) {
            version = version.substring(0, version.length() - preview.length());
        }
        return "Microsoft.Azure.Search.V" + version.replace('-', '_') + (isPreview ? "_Preview" : "") + "." + model;
    }

    /** Whether the body was the JSON literal {@code null}, which Azure's reader refuses in words of its own. */
    private static boolean nullLiteral(ArmJson.InvalidBodyException e) {
        return e.getCause() != null && ArmJson.NULL_BODY.equals(e.getCause().getMessage());
    }

    /** Whether two definitions are the same JSON, so an update would change nothing. */
    private static boolean sameJson(Map<String, Object> stored, Map<String, Object> updated) {
        return MAPPER.valueToTree(stored).equals(MAPPER.valueToTree(updated));
    }

    // ── Small helpers ────────────────────────────────────────────────────────

    /** The {@code $select} of a listing: empty for every property, else the property names it lists. */
    static Optional<List<String>> select(String select) {
        if (select == null || select.isBlank() || "*".equals(select.trim())) {
            return Optional.empty();
        }
        List<String> properties = Arrays.stream(select.split(",")).map(String::trim)
                .filter(property -> !property.isEmpty()).toList();
        return properties.contains("*") ? Optional.empty() : Optional.of(properties);
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> fields(Map<String, Object> holder) {
        return holder.get("fields") instanceof List<?> fields ? (List<Map<String, Object>>) fields : List.of();
    }

    private static boolean flag(Map<String, Object> sent, String name, boolean fallback) {
        return sent.get(name) instanceof Boolean value ? value : fallback;
    }

    private static Object listOrEmpty(Map<String, Object> body, String section) {
        return body.get(section) == null ? List.of() : body.get(section);
    }

    /** An unmodifiable map of the given keys and values, in their order. */
    private static Map<String, Object> orderedMap(Object... keysAndValues) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i < keysAndValues.length; i += 2) {
            map.put((String) keysAndValues[i], keysAndValues[i + 1]);
        }
        return Collections.unmodifiableMap(map);
    }

    private static Map<String, String> orderedStrings(String... keysAndValues) {
        Map<String, String> map = new LinkedHashMap<>();
        for (int i = 0; i < keysAndValues.length; i += 2) {
            map.put(keysAndValues[i], keysAndValues[i + 1]);
        }
        return Collections.unmodifiableMap(map);
    }

    private static Map<String, Object> defaultSimilarity() {
        Map<String, Object> similarity = new LinkedHashMap<>();
        similarity.put("@odata.type", BM25);
        similarity.put("k1", null);
        similarity.put("b", null);
        return similarity;
    }
}
