package io.floci.az.services.search;

import io.floci.az.core.AzureRequest;
import io.floci.az.core.JacksonConfig;
import io.floci.az.core.StoredObject;
import io.floci.az.core.arm.ArmJson;
import io.floci.az.services.search.SearchDocuments.Refused;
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
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * The synonym maps of the search services: the {@code /synonymmaps} operations of the data-plane spec
 * ({@code searchservice.json}).
 *
 * <pre>
 *   POST   /synonymmaps
 *   GET    /synonymmaps                   ($select)
 *   PUT    /synonymmaps('{name}')         (If-Match, If-None-Match)
 *   GET    /synonymmaps('{name}')
 *   DELETE /synonymmaps('{name}')         (If-Match, If-None-Match)
 * </pre>
 *
 * <p>A map holds its rules in the Apache Solr format, the only one the spec has: one rule a line, either equivalent
 * terms separated by commas ({@code wifi, internet}) or an explicit mapping ({@code motel, hostel => inn}). Lines
 * starting with {@code #} are comments. The answers, the codes and the texts of a missing map and of a rule with a
 * second {@code =>} are the ones the SDK test recordings show; the texts of the other refusals are floci-az's.
 *
 * <p>The maps share the {@code search} backend with the indexes. Their keys are {@code syn}, the cloud, the service
 * and the map, separated by null bytes. The quota of a tier is reported by {@code servicestats}, not enforced, and
 * neither are the limits on rules per map.
 */
@ApplicationScoped
public class SearchSynonymMaps {

    private static final Logger LOG = Logger.getLogger(SearchSynonymMaps.class);

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private static final String STORE = "search";
    private static final char SEP = '\0';
    private static final String KEY_PREFIX = "syn" + SEP;
    private static final String SOLR_FORMAT = "solr";
    private static final String ETAG = "@odata.etag";
    private static final String CONTEXT = "@odata.context";
    private static final String MAPPING = "=>";
    /** A letter or a digit, which a term needs to analyze to a token whatever the tokenizer. */
    private static final Pattern WORD = Pattern.compile("[\\p{L}\\p{N}]");
    /** A letter, which a term needs to analyze to a token under a letter tokenizer. */
    private static final Pattern LETTER = Pattern.compile("\\p{L}");
    /** Where Solr's line reader ends a line. */
    private static final Pattern LINE_END = Pattern.compile("\\r\\n|\\r|\\n");
    private static final String SYNTAX_CODE = "InvalidRequestParameter";
    private static final String SYNTAX_DETAIL_CODE = "InvalidSynonymMapSyntax";

    /** The search service that owns a map, and the cloud the request addressed. */
    private record Service(String cloud, String name) {
    }

    /** A stored synonym map with its ETag. */
    private record Entry(Map<String, Object> map, String etag) {
    }

    private final StorageBackend<String, StoredObject> storage;
    /** Guards a read of a map followed by its write, so the ETag conditions and the write are one step. */
    private final Object writeLock = new Object();

    @Inject
    public SearchSynonymMaps(StorageFactory storageFactory) {
        this.storage = storageFactory.create(STORE);
    }

    /**
     * Serves a request under {@code /synonymmaps}.
     *
     * @param map        the map it names, or empty for the collection
     * @param rest       the path segments after the map
     * @param serviceUrl the service's URL as the caller addressed it, for the links in the answer
     */
    public Response handle(AzureRequest req, String cloud, String serviceName, Optional<String> map,
                           List<String> rest, String serviceUrl) {
        Service service = new Service(cloud, serviceName);
        String method = req.method().toUpperCase(Locale.ROOT);
        String apiVersion = req.queryParams().get("api-version");
        try {
            if (map.isEmpty()) {
                return switch (method) {
                    case "POST" -> create(req, service, serviceUrl, apiVersion);
                    case "GET" -> list(req, service, serviceUrl);
                    default -> SearchErrors.methodNotAllowed();
                };
            }
            if (!rest.isEmpty()) {
                return SearchErrors.notFound("This synonym map operation is not served: " + String.join("/", rest));
            }
            return switch (method) {
                case "PUT" -> createOrUpdate(req, service, map.get(), serviceUrl, apiVersion);
                case "GET" -> read(service, map.get())
                        .map(entry -> respond(200, entry, serviceUrl).build())
                        .orElseGet(() -> SearchErrors.error(404, SearchErrors.NO_CODE, "No synonym map with the name '"
                                + map.get() + "' was found in service '" + service.name() + "'."));
                case "DELETE" -> delete(req, service, map.get());
                default -> SearchErrors.methodNotAllowed();
            };
        } catch (Refused refused) {
            return refused.response();
        } catch (ArmJson.InvalidBodyException e) {
            return SearchErrors.invalid("The request body is not a valid JSON object.");
        }
    }

    // ── Operations ───────────────────────────────────────────────────────────

    /** {@code SynonymMaps_Create}: {@code 201}, or {@code 400} for a name that is taken, as for an index. */
    private Response create(AzureRequest req, Service service, String serviceUrl, String apiVersion) {
        Map<String, Object> map = normalise(ArmJson.parseBodyStrict(req));
        String name = (String) map.get("name");
        synchronized (writeLock) {
            if (read(service, name).isPresent()) {
                String message = "Cannot create synonym map '" + name + "' because it already exists.";
                return SearchErrors.error(400, "ResourceNameAlreadyInUse", message);
            }
            Entry stored = write(service, map);
            LOG.infov("Search: created synonym map {0} in service {1}", name, service.name());
            return created(stored, serviceUrl, apiVersion);
        }
    }

    /** {@code SynonymMaps_CreateOrUpdate}: {@code 201} for a new map and {@code 200} for one that exists. */
    private Response createOrUpdate(AzureRequest req, Service service, String name, String serviceUrl,
                                    String apiVersion) {
        Map<String, Object> body = ArmJson.parseBodyStrict(req);
        if (body.get("name") instanceof String sent && !sent.equals(name)) {
            throw new Refused(SearchErrors.error(400, "400", "The synonym map name '" + sent
                    + "' in the request payload does not match the name '" + name + "' in the request URL."));
        }
        Map<String, Object> withName = new LinkedHashMap<>(body);
        withName.putIfAbsent("name", name);
        Map<String, Object> map = normalise(withName);
        synchronized (writeLock) {
            Optional<Entry> existing = read(service, name);
            if (SearchIndexes.conditionsFail(req, existing.map(Entry::etag))) {
                return SearchErrors.preconditionFailed();
            }
            Entry stored = write(service, map);
            if (existing.isPresent()) {
                return respond(200, stored, serviceUrl).build();
            }
            LOG.infov("Search: created synonym map {0} in service {1}", name, service.name());
            return created(stored, serviceUrl, apiVersion);
        }
    }

    /**
     * {@code SynonymMaps_Delete}: {@code 204}. A map that does not exist is {@code 404}, unless the request carries
     * {@code If-Match}, which no missing map can meet, as for an index.
     */
    private Response delete(AzureRequest req, Service service, String name) {
        synchronized (writeLock) {
            Optional<Entry> existing = read(service, name);
            if (existing.isEmpty() && req.headers().getHeaderString("If-Match") == null) {
                return SearchErrors.error(404, SearchErrors.NO_CODE, "No synonymMap with the name '" + name
                        + "' was found in a service named '" + service.name() + "'.");
            }
            if (SearchIndexes.conditionsFail(req, existing.map(Entry::etag))) {
                return SearchErrors.preconditionFailed();
            }
            storage.delete(key(service, name));
        }
        LOG.infov("Search: deleted synonym map {0} of service {1}", name, service.name());
        return Response.noContent().build();
    }

    /** {@code SynonymMaps_List}: every map by name, or the properties {@code $select} names. */
    private Response list(AzureRequest req, Service service, String serviceUrl) {
        Optional<List<String>> select = SearchIndexes.select(req.queryParams().get("$select"));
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
        body.put(CONTEXT, serviceUrl + "/$metadata#synonymmaps"
                + select.map(properties -> "(" + String.join(",", properties) + ")").orElse(""));
        body.put("value", value);
        return SearchErrors.json(200, body).build();
    }

    // ── For the data plane, the ARM service and the index sync ───────────────

    /** The rules of {@code map} in {@code service}, with the map's ETag, or empty when there is no such map. */
    public Optional<Rules> find(String cloud, String service, String map) {
        return read(new Service(cloud, service), map)
                .map(entry -> new Rules((String) entry.map().get("synonyms"), entry.etag()));
    }

    /** A map's ETag alone, read without decoding its rules: what a query compares with what was built. */
    public Optional<String> etag(String cloud, String service, String map) {
        return storage.get(key(new Service(cloud, service), map)).map(StoredObject::etag);
    }

    /**
     * A map's rules and its ETag.
     *
     * @param synonyms the rules in the Solr format, as they were sent
     */
    public record Rules(String synonyms, String etag) {
    }

    /** How many synonym maps {@code service} has. */
    public int count(String cloud, String service) {
        String prefix = prefix(new Service(cloud, service));
        return (int) storage.keys().stream().filter(key -> key.startsWith(prefix)).count();
    }

    /** Forgets the synonym maps of {@code service} in {@code cloud}: its ARM resource was deleted. */
    public void deleteAll(String cloud, String service) {
        deleteKeysStartingWith(prefix(new Service(cloud, service)));
    }

    /** Forgets every synonym map: {@code POST /_floci/state/reset}. */
    public void clear() {
        deleteKeysStartingWith(KEY_PREFIX);
    }

    private void deleteKeysStartingWith(String prefix) {
        synchronized (writeLock) {
            Set<String> doomed = storage.keys().stream().filter(key -> key.startsWith(prefix))
                    .collect(Collectors.toSet());
            if (!doomed.isEmpty()) {
                storage.apply(StorageBatch.of(Map.of(), doomed));
            }
        }
    }

    // ── Validation ───────────────────────────────────────────────────────────

    /** The map as it is stored and answered: {@code name}, {@code format}, {@code synonyms}, {@code encryptionKey}. */
    private static Map<String, Object> normalise(Map<String, Object> body) {
        if (body.get("name") == null) {
            throw refuse("The synonym map needs a 'name'.");
        }
        if (!(body.get("name") instanceof String name)) {
            throw new Refused(SearchErrors.cannotConvert(body.get("name"), "Edm.String"));
        }
        if (!SearchIndexes.validName(name)) {
            throw refuse("Synonym map name must be 2 to 128 lowercase letters, digits, dashes or underscores, start"
                    + " with a letter or digit, and have no consecutive dashes or underscores.");
        }
        if (!(body.get("format") instanceof String format) || !SOLR_FORMAT.equals(format)) {
            throw new Refused(SearchErrors.invalid("The synonym map format must be 'solr'."));
        }
        if (body.get("synonyms") != null && !(body.get("synonyms") instanceof String)) {
            throw new Refused(SearchErrors.cannotConvert(body.get("synonyms"), "Edm.String"));
        }
        if (!(body.get("synonyms") instanceof String synonyms)) {
            throw refuse("The synonym map needs 'synonyms', its rules in the Solr format.");
        }
        if (body.get("encryptionKey") != null && !(body.get("encryptionKey") instanceof Map<?, ?>)) {
            throw new Refused(SearchErrors.invalid("'encryptionKey' must be an object."));
        }
        checkSyntax(synonyms);
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("name", name);
        map.put("format", SOLR_FORMAT);
        map.put("synonyms", synonyms);
        map.put("encryptionKey", body.get("encryptionKey"));
        return map;
    }

    /**
     * Refuses a rule Solr's parser would not read: more than one {@code =>} (in Azure's words), or a term that is
     * only blanks (in floci-az's). As in Solr, a backslash escapes the next character, a line starting with
     * {@code #} is a comment, and empty parts are skipped, so {@code a,,b} is {@code a, b}. A blank line is skipped
     * too; Solr would refuse it, so it is left out of what Solr reads.
     */
    static void checkSyntax(String synonyms) {
        Optional<SyntaxProblem> problem = syntaxProblem(synonyms);
        if (problem.isPresent()) {
            throw syntaxError(problem.get().line(), problem.get().rule(), problem.get().reason());
        }
    }

    /** A rule Solr's parser would refuse: its line, counted from 1, the rule, and why. */
    record SyntaxProblem(int line, String rule, String reason) {
    }

    /**
     * The first rule Solr's parser would refuse, as its line number, the rule and the reason, or empty. Lines end as
     * Solr's reader ends them: at {@code \r\n}, {@code \n} or a lone {@code \r}.
     */
    static Optional<SyntaxProblem> syntaxProblem(String synonyms) {
        String[] lines = LINE_END.split(synonyms, -1);
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            if (line.isBlank() || line.startsWith("#")) {
                continue;
            }
            List<String> sides = split(line, MAPPING);
            if (sides.size() > 2) {
                return Optional.of(new SyntaxProblem(i + 1, line,
                        "Only one explicit mapping (=>) can be specified in a synonym rule."));
            }
            List<String> terms = new ArrayList<>();
            if (sides.size() == 2) {
                terms.addAll(split(sides.get(0), ","));
                terms.addAll(split(sides.get(1), ","));
            } else {
                terms.addAll(split(line, ","));
            }
            if (terms.stream().anyMatch(String::isBlank)) {
                return Optional.of(new SyntaxProblem(i + 1, line, "A synonym rule cannot have an empty term."));
            }
        }
        return Optional.empty();
    }

    /**
     * Rules as Solr's parser can load them, from rules {@link #checkSyntax} accepted. Blank lines go, which it would
     * refuse, and so do terms without a letter or a digit ({@code &}, {@code -}): the field's tokenizer may break
     * them into no token at all, and Solr then refuses the whole file, so no search of the index would run. A rule
     * left with nothing to map goes too. Every other line is kept as it was sent.
     */
    static List<String> solrLines(String synonyms) {
        return solrLines(synonyms, false);
    }

    /**
     * The same, for a field whose rules a letter tokenizer reads ({@code simple}, {@code stop}, {@code letter},
     * {@code lowercase}): a term needs a letter, as digits alone analyze to no token there.
     */
    static List<String> solrLines(String synonyms, boolean lettersOnly) {
        return solrLines(synonyms, lettersOnly, UnaryOperator.identity());
    }

    /** The same, with each term first passed through {@code charFilters} (see the next). */
    static List<String> solrLines(String synonyms, boolean lettersOnly, UnaryOperator<String> charFilters) {
        Pattern word = lettersOnly ? LETTER : WORD;
        return solrLines(synonyms, term -> word.matcher(term).find(), charFilters);
    }

    /**
     * The same, keeping a term only when {@code yieldsToken}, the field's tokenizer leaves a token of it, and with
     * each term first passed through {@code charFilters}, the field's char filters: the field's text
     * passes through them before its tokenizer, and so must the rules, or a rule would name tokens the field never
     * has. A term they change is written escaped, so a comma or an arrow they make stays inside it.
     */
    static List<String> solrLines(String synonyms, Predicate<String> yieldsToken, UnaryOperator<String> charFilters) {
        boolean filtering = charFilters != UnaryOperator.<String>identity();
        List<String> lines = new ArrayList<>();
        for (String line : LINE_END.split(synonyms)) {
            if (line.isBlank()) {
                continue;
            }
            if (line.startsWith("#")) {
                lines.add(line);
                continue;
            }
            List<String> sides = split(line, MAPPING);
            List<List<String>> kept = new ArrayList<>();
            boolean dropped = false;
            boolean changed = false;
            for (String side : sides) {
                List<String> terms = new ArrayList<>();
                for (String term : split(side, ",")) {
                    String trimmed = term.trim();
                    String filtered = filtering ? escape(charFilters.apply(unescape(trimmed))) : trimmed;
                    changed |= !filtered.equals(trimmed);
                    if (yieldsToken.test(unescape(filtered))) {
                        terms.add(filtered);
                    } else {
                        dropped = true;
                    }
                }
                kept.add(terms);
            }
            if (!dropped && !changed) {
                lines.add(line);
            } else if (kept.stream().noneMatch(List::isEmpty)) {
                lines.add(String.join(" => ", kept.stream().map(terms -> String.join(", ", terms)).toList()));
            }
        }
        return lines;
    }

    /** A term as Solr's parser reads it: each backslash escape is the character it escapes. */
    private static String unescape(String term) {
        StringBuilder out = new StringBuilder(term.length());
        for (int i = 0; i < term.length(); i++) {
            char c = term.charAt(i);
            if (c == '\\' && i + 1 < term.length()) {
                c = term.charAt(++i);
            }
            out.append(c);
        }
        return out.toString();
    }

    /** A term written so Solr's parser reads it back whole: a backslash before each character it would split on. */
    private static String escape(String term) {
        StringBuilder out = new StringBuilder(term.length());
        for (int i = 0; i < term.length(); i++) {
            char c = term.charAt(i);
            if (c == '\\' || c == ',' || c == '=' || c == '>') {
                out.append('\\');
            }
            out.append(c);
        }
        return out.toString();
    }

    /**
     * {@code text} split on each {@code separator} that no backslash escapes, as Solr's parser splits it: the parts
     * keep their escapes, and empty parts are left out.
     */
    private static List<String> split(String text, String separator) {
        List<String> parts = new ArrayList<>();
        StringBuilder part = new StringBuilder();
        int i = 0;
        while (i < text.length()) {
            if (text.startsWith(separator, i)) {
                if (!part.isEmpty()) {
                    parts.add(part.toString());
                    part.setLength(0);
                }
                i += separator.length();
                continue;
            }
            char c = text.charAt(i++);
            part.append(c);
            if (c == '\\' && i < text.length()) {
                part.append(text.charAt(i++));
            }
        }
        if (!part.isEmpty()) {
            parts.add(part.toString());
        }
        return parts;
    }

    private static Refused syntaxError(int line, String rule, String reason) {
        String message = "Syntax error in line " + line + ": '" + rule + "'. " + reason;
        return new Refused(SearchErrors.error(400, SYNTAX_CODE, message, SYNTAX_DETAIL_CODE, message));
    }

    private static Refused refuse(String detail) {
        return new Refused(SearchErrors.notAllowed(detail));
    }

    // ── Storage ──────────────────────────────────────────────────────────────

    private static String prefix(Service service) {
        return KEY_PREFIX + service.cloud().toLowerCase(Locale.ROOT) + SEP + service.name().toLowerCase(Locale.ROOT)
                + SEP;
    }

    private static String key(Service service, String map) {
        return prefix(service) + map.toLowerCase(Locale.ROOT);
    }

    private Optional<Entry> read(Service service, String map) {
        return storage.get(key(service, map)).map(SearchSynonymMaps::decode);
    }

    private List<Entry> entries(Service service) {
        String prefix = prefix(service);
        return storage.scan(key -> key.startsWith(prefix)).stream()
                .map(SearchSynonymMaps::decode)
                .sorted(Comparator.comparing(entry -> (String) entry.map().get("name")))
                .toList();
    }

    private Entry write(Service service, Map<String, Object> map) {
        String key = key(service, (String) map.get("name"));
        String etag = SearchIndexes.newEtag();
        try {
            storage.put(key, new StoredObject(key, MAPPER.writeValueAsBytes(map), Map.of(), Instant.now(), etag));
        } catch (JacksonException e) {
            throw new IllegalStateException("A synonym map could not be written as JSON", e);
        }
        return new Entry(map, etag);
    }

    @SuppressWarnings("unchecked")
    private static Entry decode(StoredObject stored) {
        try {
            return new Entry(MAPPER.readValue(stored.data(), LinkedHashMap.class), stored.etag());
        } catch (JacksonException e) {
            throw new IllegalStateException("The stored synonym map " + stored.key() + " is not readable", e);
        }
    }

    // ── Answers ──────────────────────────────────────────────────────────────

    /** {@code 201}, with a {@code Location} that carries the api-version of the request. */
    private static Response created(Entry entry, String serviceUrl, String apiVersion) {
        String location = serviceUrl + "/synonymmaps('" + entry.map().get("name") + "')";
        if (apiVersion != null) {
            location += "?api-version=" + URLEncoder.encode(apiVersion, StandardCharsets.UTF_8);
        }
        return respond(201, entry, serviceUrl).header("Location", location).build();
    }

    private static Response.ResponseBuilder respond(int status, Entry entry, String serviceUrl) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put(CONTEXT, serviceUrl + "/$metadata#synonymmaps/$entity");
        body.putAll(body(entry));
        return SearchErrors.json(status, body).header("ETag", "\"" + entry.etag() + "\"");
    }

    /** The map with its ETag, which Azure answers as a quoted string inside the JSON. */
    private static Map<String, Object> body(Entry entry) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put(ETAG, "\"" + entry.etag() + "\"");
        body.putAll(entry.map());
        return body;
    }
}
