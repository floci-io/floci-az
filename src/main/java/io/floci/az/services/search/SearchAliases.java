package io.floci.az.services.search;

import io.floci.az.core.AzureRequest;
import io.floci.az.core.JacksonConfig;
import io.floci.az.core.StoredObject;
import io.floci.az.core.arm.ArmJson;
import io.floci.az.core.storage.StorageBackend;
import io.floci.az.core.storage.StorageFactory;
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
import java.util.regex.Pattern;

/**
 * The index aliases of the search services: the {@code /aliases} operations of the data-plane spec (stable from
 * {@code 2026-04-01}, {@code search.json}).
 *
 * <pre>
 *   POST   /aliases
 *   GET    /aliases
 *   PUT    /aliases('{name}')         (If-Match, If-None-Match)
 *   GET    /aliases('{name}')
 *   DELETE /aliases('{name}')         (If-Match, If-None-Match)
 * </pre>
 *
 * <p>An alias maps its name to one index, and stands for that index on the document operations: lookup, count,
 * indexing, search, suggest and autocomplete. An index of the same name is served first. The answers, codes and texts
 * are the ones the SDK test recordings show, the en dashes of Azure's messages included: an alias is answered with
 * no ETag, in the body or a header, and an index cannot be deleted while an alias maps to it. The conditions of
 * {@code If-Match} and {@code If-None-Match} are kept, against an ETag that is never answered, so only {@code *}
 * matches.
 *
 * <p>The aliases share the {@code search} backend with the indexes. Their keys are {@code als}, the cloud, the
 * service and the alias, separated by null bytes. They are written under the indexes' lock, so an alias is never made
 * for an index that is being deleted.
 */
@ApplicationScoped
public class SearchAliases {

    private static final Logger LOG = Logger.getLogger(SearchAliases.class);

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private static final String STORE = "search";
    private static final char SEP = '\0';
    static final String KEY_PREFIX = "als" + SEP;
    private static final String CONTEXT = "@odata.context";
    /** Azure's words, as recorded: a dash between the subject and the name. */
    private static final String DASH = "–";
    private static final int MAX_NAME_LENGTH = 128;
    /** Lowercase letters, digits and dashes, not first or last (recorded). */
    private static final Pattern NAME = Pattern.compile("[a-z0-9](?:[a-z0-9-]*[a-z0-9])?");
    private static final String LEARN = "https://learn.microsoft.com/en-us/rest/api/searchservice/aliases/";

    /** A stored alias: its name, its index, and the ETag only the conditions read. */
    private record Alias(String name, String index, String etag) {
    }

    private final StorageBackend<String, StoredObject> storage;
    private final SearchIndexes indexes;

    @Inject
    public SearchAliases(StorageFactory storageFactory, SearchIndexes indexes) {
        this.storage = storageFactory.create(STORE);
        this.indexes = indexes;
    }

    /**
     * Serves a request under {@code /aliases}.
     *
     * @param alias      the alias it names, or empty for the collection
     * @param rest       the path segments after the alias
     * @param serviceUrl the service's URL as the caller addressed it, for the links in the answer
     */
    public Response handle(AzureRequest req, String cloud, String service, Optional<String> alias, List<String> rest,
                           String serviceUrl) {
        String method = req.method().toUpperCase(Locale.ROOT);
        if (!rest.isEmpty()) {
            return SearchErrors.notFound("This alias operation is not served: " + String.join("/", rest));
        }
        try {
            if (alias.isEmpty()) {
                return switch (method) {
                    case "POST" -> create(req, cloud, service, serviceUrl);
                    case "GET" -> list(cloud, service, serviceUrl);
                    default -> SearchErrors.methodNotAllowed();
                };
            }
            return switch (method) {
                case "PUT" -> createOrUpdate(req, cloud, service, alias.get(), serviceUrl);
                case "GET" -> read(cloud, service, alias.get()).map(found -> answer(200, found, serviceUrl).build())
                        .orElseGet(() -> notFound(service, alias.get(), "get"));
                case "DELETE" -> delete(req, cloud, service, alias.get());
                default -> SearchErrors.methodNotAllowed();
            };
        } catch (SearchDocuments.Refused refused) {
            return refused.response();
        } catch (ArmJson.InvalidBodyException e) {
            return SearchErrors.invalid("The request body is not a valid JSON object.");
        }
    }

    // ── Operations ───────────────────────────────────────────────────────────

    /** {@code Aliases_Create}: {@code 201}, or the recorded {@code 400} for a name that is taken. */
    private Response create(AzureRequest req, String cloud, String service, String serviceUrl) {
        Map<String, Object> body = ArmJson.parseBodyStrict(req);
        synchronized (indexes.writeLock()) {
            Alias alias = checked(body, cloud, service);
            if (read(cloud, service, alias.name()).isPresent()) {
                String message = "An index alias cannot have the same name as another alias within the search"
                        + " service. Alias " + DASH + " '" + alias.name() + "' already exists within the search service "
                        + DASH + " '" + service + "'. If this is intended to be an update request on an existing alias,"
                        + " use PUT. Learn more at " + LEARN + "create-or-update";
                return SearchErrors.error(400, "ResourceNameAlreadyInUse", message, "CannotCreateExistingIndexAlias",
                        message);
            }
            write(cloud, service, alias);
            LOG.infov("Search: created alias {0} of index {1} in service {2}", alias.name(), alias.index(), service);
            return created(alias, req, serviceUrl);
        }
    }

    /** {@code Aliases_CreateOrUpdate}: {@code 201} for a new alias and {@code 200} for one that exists. */
    private Response createOrUpdate(AzureRequest req, String cloud, String service, String name, String serviceUrl) {
        Map<String, Object> body = ArmJson.parseBodyStrict(req);
        if (body.get("name") instanceof String sent && !sent.equals(name)) {
            throw new SearchDocuments.Refused(SearchErrors.error(400, "400", "The alias name '" + sent
                    + "' in the request payload does not match the name '" + name + "' in the request URL."));
        }
        Map<String, Object> named = new LinkedHashMap<>(body);
        named.put("name", name);
        synchronized (indexes.writeLock()) {
            Optional<Alias> existing = read(cloud, service, name);
            if (SearchIndexes.conditionsFail(req, existing.map(Alias::etag))) {
                return SearchErrors.preconditionFailed();
            }
            Alias alias = checked(named, cloud, service);
            write(cloud, service, alias);
            if (existing.isPresent()) {
                return answer(200, alias, serviceUrl).build();
            }
            LOG.infov("Search: created alias {0} of index {1} in service {2}", alias.name(), alias.index(), service);
            return created(alias, req, serviceUrl);
        }
    }

    /**
     * {@code Aliases_Delete}: {@code 204}, or the recorded {@code 404}. A missing alias with {@code If-Match} is
     * {@code 412}, as for an index.
     */
    private Response delete(AzureRequest req, String cloud, String service, String name) {
        synchronized (indexes.writeLock()) {
            Optional<Alias> existing = read(cloud, service, name);
            if (existing.isEmpty() && req.headers().getHeaderString("If-Match") == null) {
                return notFound(service, name, "delete");
            }
            if (SearchIndexes.conditionsFail(req, existing.map(Alias::etag))) {
                return SearchErrors.preconditionFailed();
            }
            storage.delete(key(cloud, service, name));
        }
        LOG.infov("Search: deleted alias {0} of service {1}", name, service);
        return Response.noContent().build();
    }

    /** {@code Aliases_List}: every alias, by name. */
    private Response list(String cloud, String service, String serviceUrl) {
        List<Map<String, Object>> value = new ArrayList<>();
        String prefix = prefix(cloud, service);
        storage.scan(key -> key.startsWith(prefix)).stream().map(SearchAliases::decode)
                .sorted(Comparator.comparing(Alias::name)).forEach(alias -> value.add(entity(alias)));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put(CONTEXT, serviceUrl + "/$metadata#aliases");
        body.put("value", value);
        return SearchErrors.json(200, body).build();
    }

    // ── For the router and the indexes ───────────────────────────────────────

    /**
     * The index a document operation addresses as {@code name}: the index of that name when there is one, else the
     * index of the alias of that name, else {@code name} itself, which then answers the missing index.
     */
    public String resolve(String cloud, String service, String name) {
        if (indexes.find(cloud, service, name).isPresent()) {
            return name;
        }
        return read(cloud, service, name).map(Alias::index).orElse(name);
    }

    /**
     * How many aliases {@code service} has. They are forgotten with the service's indexes
     * ({@link SearchIndexes#deleteAll}, {@link SearchIndexes#clear}), whose backend and keys they share.
     */
    public int count(String cloud, String service) {
        String prefix = prefix(cloud, service);
        return (int) storage.keys().stream().filter(key -> key.startsWith(prefix)).count();
    }

    /**
     * The names of the aliases that map to {@code index}, from {@code storage}, the backend the aliases share with the
     * indexes. The indexes read it to refuse deleting an index with aliases.
     */
    static List<String> mappingTo(StorageBackend<String, StoredObject> storage, String cloud, String service,
                                  String index) {
        String prefix = prefix(cloud, service);
        return storage.scan(key -> key.startsWith(prefix)).stream().map(SearchAliases::decode)
                .filter(alias -> alias.index().equalsIgnoreCase(index)).map(Alias::name).sorted().toList();
    }

    // ── Validation ───────────────────────────────────────────────────────────

    /**
     * The alias a body defines, checked: a name of lowercase letters, digits and dashes, and one index that exists.
     * The recorded texts are Azure's; those for a missing name or no index are floci-az's.
     */
    private Alias checked(Map<String, Object> body, String cloud, String service) {
        if (body.get("name") != null && !(body.get("name") instanceof String)) {
            throw new SearchDocuments.Refused(SearchErrors.cannotConvert(body.get("name"), "Edm.String"));
        }
        if (!(body.get("name") instanceof String name) || name.isEmpty()) {
            throw new SearchDocuments.Refused(SearchErrors.invalid("The alias needs a 'name'."));
        }
        if (name.length() > MAX_NAME_LENGTH || !NAME.matcher(name).matches()) {
            String rule = "Index alias name must only contain lowercase letters, digits or dashes, cannot start or end"
                    + " with dashes and is limited to " + MAX_NAME_LENGTH + " characters.";
            throw new SearchDocuments.Refused(SearchErrors.error(400, "InvalidName", SearchErrors.INVALID_PREFIX
                    + "alias : " + rule, "InvalidIndexAliasName", rule + " Parameters: alias"));
        }
        if (!(body.get("indexes") instanceof List<?> named) || named.isEmpty()) {
            throw new SearchDocuments.Refused(SearchErrors.invalid("The alias needs 'indexes', a list of one index"
                    + " name."));
        }
        for (Object index : named) {
            if (!(index instanceof String)) {
                throw new SearchDocuments.Refused(SearchErrors.cannotConvert(index, "Edm.String"));
            }
        }
        if (named.size() > 1) {
            throw invalidMapping("An index alias can be mapped to a single index within the search service. Alias - '"
                    + name + "' is being mapped to more than one index within the search service - '" + service + "'.");
        }
        String index = (String) named.getFirst();
        if (indexes.find(cloud, service, index).isEmpty()) {
            throw invalidMapping("An index alias can be created on an existing index. Index " + DASH + " '" + index
                    + "' was not found within the search service " + DASH + " '" + service + "'.");
        }
        return new Alias(name, index, SearchIndexes.newEtag());
    }

    private static SearchDocuments.Refused invalidMapping(String detail) {
        return new SearchDocuments.Refused(SearchErrors.error(400, "InvalidRequestParameter",
                "Index alias was not valid for creation.", "InvalidIndexAliasMapping",
                detail + " Learn more at " + LEARN + "create-or-update"));
    }

    /** The recorded {@code 404} of a missing alias, which names the operation's page on Learn. */
    private static Response notFound(String service, String name, String operation) {
        String message = "The index alias needs to be a valid alias. Alias " + DASH + " '" + name + "' cannot be found"
                + " within the search service " + DASH + " '" + service + "'. Learn more at " + LEARN + operation;
        return SearchErrors.error(404, SearchErrors.OPERATION_NOT_ALLOWED, message, "IndexAliasNotFoundInService",
                message);
    }

    // ── Storage and answers ──────────────────────────────────────────────────

    static String prefix(String cloud, String service) {
        return KEY_PREFIX + cloud.toLowerCase(Locale.ROOT) + SEP + service.toLowerCase(Locale.ROOT) + SEP;
    }

    private static String key(String cloud, String service, String alias) {
        return prefix(cloud, service) + alias.toLowerCase(Locale.ROOT);
    }

    private Optional<Alias> read(String cloud, String service, String name) {
        return storage.get(key(cloud, service, name)).map(SearchAliases::decode);
    }

    private void write(String cloud, String service, Alias alias) {
        String key = key(cloud, service, alias.name());
        Map<String, Object> stored = new LinkedHashMap<>();
        stored.put("name", alias.name());
        stored.put("indexes", List.of(alias.index()));
        try {
            storage.put(key, new StoredObject(key, MAPPER.writeValueAsBytes(stored), Map.of(), Instant.now(),
                    alias.etag()));
        } catch (JacksonException e) {
            throw new IllegalStateException("An alias could not be written as JSON", e);
        }
    }

    @SuppressWarnings("unchecked")
    private static Alias decode(StoredObject stored) {
        try {
            Map<String, Object> alias = MAPPER.readValue(stored.data(), LinkedHashMap.class);
            return new Alias((String) alias.get("name"), (String) ((List<Object>) alias.get("indexes")).getFirst(),
                    stored.etag());
        } catch (JacksonException e) {
            throw new IllegalStateException("The stored alias " + stored.key() + " is not readable", e);
        }
    }

    private static Map<String, Object> entity(Alias alias) {
        Map<String, Object> entity = new LinkedHashMap<>();
        entity.put("name", alias.name());
        entity.put("indexes", List.of(alias.index()));
        return entity;
    }

    private static Response.ResponseBuilder answer(int status, Alias alias, String serviceUrl) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put(CONTEXT, serviceUrl + "/$metadata#aliases/$entity");
        body.putAll(entity(alias));
        return SearchErrors.json(status, body);
    }

    /** {@code 201}, with a {@code Location} that carries the api-version of the request, as recorded. */
    private static Response created(Alias alias, AzureRequest req, String serviceUrl) {
        String location = serviceUrl + "/aliases('" + alias.name() + "')";
        String apiVersion = req.queryParams().get("api-version");
        if (apiVersion != null) {
            location += "?api-version=" + URLEncoder.encode(apiVersion, StandardCharsets.UTF_8);
        }
        return answer(201, alias, serviceUrl).header("Location", location).build();
    }
}
