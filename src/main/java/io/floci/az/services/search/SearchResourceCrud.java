package io.floci.az.services.search;

import io.floci.az.core.AzureRequest;
import io.floci.az.core.JacksonConfig;
import io.floci.az.core.StoredObject;
import io.floci.az.core.arm.ArmJson;
import io.floci.az.services.search.SearchErrors.Refused;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageBatch;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;

/**
 * The create, read, update, delete and list operations that synonym maps, data sources, indexers and skillsets
 * share: {@code POST} and {@code GET} on the collection, and {@code PUT}, {@code GET} and {@code DELETE} on one
 * resource, with {@code If-Match} and {@code If-None-Match}.
 *
 * <p>Each resource is stored as JSON in the {@code search} backend under its prefix, the cloud, the service and its
 * name, separated by null bytes, with an ETag. What differs between them is in the {@link Kind}: how a body is
 * checked and completed, how a stored resource is answered, and the texts of a missing one.
 */
final class SearchResourceCrud {

    private static final Logger LOG = Logger.getLogger(SearchResourceCrud.class);
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final char SEP = '\0';
    private static final String ETAG = "@odata.etag";
    private static final String CONTEXT = "@odata.context";

    /** The search service a resource belongs to, the cloud the request addressed, and the request's api-version. */
    record Scope(String cloud, String service, String apiVersion) {
    }

    /** A stored resource with its ETag. */
    record Entry(Map<String, Object> resource, String etag) {

        String name() {
            return (String) resource.get("name");
        }
    }

    /** Checks a sent resource and completes it as it is stored. */
    @FunctionalInterface
    interface Normaliser {

        /**
         * @param scope    where the resource is written
         * @param sent     the request body, with the name from the URL when it had none
         * @param existing the resource it replaces, if any
         * @throws Refused for a resource that cannot be stored
         */
        Map<String, Object> normalise(Scope scope, Map<String, Object> sent, Optional<Map<String, Object>> existing);
    }

    /** Told of a resource that was written or deleted, under the write lock, so it sees the writes in order. */
    @FunctionalInterface
    interface Listener {

        /**
         * @param scope   where it was written
         * @param written the resource as stored, or empty when it was deleted
         * @param name    its name
         */
        void changed(Scope scope, Optional<Entry> written, String name);
    }

    /**
     * What makes one kind of resource.
     *
     * @param prefix     the first part of its storage keys
     * @param collection its path segment and the name in {@code @odata.context}: {@code datasources}
     * @param label      what a message calls one: {@code data source}
     * @param normaliser checks and completes a sent resource
     * @param answer     a stored resource as the api-version answers it: a data source hides its connection string
     * @param notFound   the text of a {@code GET} of a missing one, with the name and the service as {@code %1$s} and
     *                   {@code %2$s}
     * @param notDeleted the same, for a {@code DELETE}
     * @param listener   told of each write and delete
     * @param checksFirst whether a sent resource is checked before the stored one is read, so a body that is refused
     *                    is refused before a taken name or a failing condition: for a kind whose normaliser does not
     *                    use the stored resource, as synonym maps are checked
     */
    record Kind(String prefix, String collection, String label, Normaliser normaliser,
                BiFunction<Map<String, Object>, String, Map<String, Object>> answer, String notFound, String notDeleted,
                Listener listener, boolean checksFirst) {

        /** A kind whose sent resources are checked once the stored one is read. */
        Kind(String prefix, String collection, String label, Normaliser normaliser,
             BiFunction<Map<String, Object>, String, Map<String, Object>> answer, String notFound, String notDeleted,
             Listener listener) {
            this(prefix, collection, label, normaliser, answer, notFound, notDeleted, listener, false);
        }
    }

    private final StorageBackend<String, StoredObject> storage;
    private final Kind kind;
    /** Guards a read followed by a write, so the ETag conditions and the write are one step. */
    private final Object writeLock = new Object();

    SearchResourceCrud(StorageBackend<String, StoredObject> storage, Kind kind) {
        this.storage = storage;
        this.kind = kind;
    }

    /** Serves a request on the collection, or on the resource {@code name}. */
    Response handle(AzureRequest req, Scope scope, Optional<String> name, String serviceUrl) {
        String method = req.method().toUpperCase(Locale.ROOT);
        try {
            if (name.isEmpty()) {
                return switch (method) {
                    case "POST" -> create(req, scope, serviceUrl);
                    case "GET" -> list(req, scope, serviceUrl);
                    default -> SearchErrors.methodNotAllowed();
                };
            }
            return switch (method) {
                case "PUT" -> createOrUpdate(req, scope, name.get(), serviceUrl);
                case "GET" -> read(scope, name.get())
                        .map(entry -> respond(200, entry, serviceUrl, scope.apiVersion()).build())
                        .orElseGet(() -> notFound(scope, name.get()));
                case "DELETE" -> delete(req, scope, name.get());
                default -> SearchErrors.methodNotAllowed();
            };
        } catch (Refused refused) {
            return refused.response();
        } catch (ArmJson.InvalidBodyException e) {
            return SearchErrors.invalid("The request body is not a valid JSON object.");
        }
    }

    /** {@code 404} for a {@code GET} of a resource that does not exist, in the kind's words. */
    Response notFound(Scope scope, String name) {
        return SearchErrors.error(404, SearchErrors.NO_CODE, String.format(kind.notFound(), name, scope.service()));
    }

    // ── Operations ───────────────────────────────────────────────────────────

    /** {@code Create}: {@code 201}, or {@code 400} for a name that is taken. */
    private Response create(AzureRequest req, Scope scope, String serviceUrl) {
        Map<String, Object> body = ArmJson.parseBodyStrict(req);
        checkName(body.get("name"));
        String name = (String) body.get("name");
        Optional<Map<String, Object>> checked = checkedFirst(scope, body);
        Entry stored;
        synchronized (writeLock) {
            if (read(scope, name).isPresent()) {
                return SearchErrors.error(400, "ResourceNameAlreadyInUse", "Cannot create " + kind.label() + " '"
                        + name + "' because it already exists.");
            }
            stored = write(scope, checked.orElseGet(() -> kind.normaliser().normalise(scope, body,
                    Optional.empty())));
            kind.listener().changed(scope, Optional.of(stored), name);
        }
        LOG.infov("Search: created {0} {1} in service {2}", kind.label(), name, scope.service());
        return created(stored, serviceUrl, scope.apiVersion());
    }

    /** {@code CreateOrUpdate}: {@code 201} for a new resource and {@code 200} for one that exists. */
    private Response createOrUpdate(AzureRequest req, Scope scope, String name, String serviceUrl) {
        Map<String, Object> body = ArmJson.parseBodyStrict(req);
        if (body.get("name") instanceof String sent && !sent.equals(name)) {
            return SearchErrors.error(400, "400", "The " + kind.label() + " name '" + sent
                    + "' in the request payload does not match the name '" + name + "' in the request URL.");
        }
        Map<String, Object> withName = new LinkedHashMap<>(body);
        withName.putIfAbsent("name", name);
        checkName(withName.get("name"));
        Optional<Map<String, Object>> checked = checkedFirst(scope, withName);
        Optional<Entry> existing;
        Entry stored;
        synchronized (writeLock) {
            existing = read(scope, name);
            if (SearchEntities.conditionsFail(req, existing.map(Entry::etag))) {
                return SearchErrors.preconditionFailed();
            }
            Optional<Entry> replaced = existing;
            stored = write(scope, checked.orElseGet(() -> kind.normaliser().normalise(scope, withName,
                    replaced.map(Entry::resource))));
            kind.listener().changed(scope, Optional.of(stored), name);
        }
        if (existing.isPresent()) {
            return respond(200, stored, serviceUrl, scope.apiVersion()).build();
        }
        LOG.infov("Search: created {0} {1} in service {2}", kind.label(), name, scope.service());
        return created(stored, serviceUrl, scope.apiVersion());
    }

    /**
     * {@code Delete}: {@code 204}. A resource that does not exist is {@code 404}, unless the request carries
     * {@code If-Match}, which no missing resource can meet.
     */
    private Response delete(AzureRequest req, Scope scope, String name) {
        synchronized (writeLock) {
            Optional<Response> refused = SearchEntities.refuseDelete(req, read(scope, name).map(Entry::etag),
                    () -> SearchErrors.error(404, SearchErrors.NO_CODE,
                            String.format(kind.notDeleted(), name, scope.service())));
            if (refused.isPresent()) {
                return refused.get();
            }
            storage.delete(key(scope.cloud(), scope.service(), name));
            kind.listener().changed(scope, Optional.empty(), name);
        }
        LOG.infov("Search: deleted {0} {1} of service {2}", kind.label(), name, scope.service());
        return Response.noContent().build();
    }

    /** {@code List}: every resource by name, or the properties {@code $select} names. */
    private Response list(AzureRequest req, Scope scope, String serviceUrl) {
        return SearchEntities.listing(serviceUrl, kind.collection(), SearchEntities.select(req),
                entries(scope.cloud(), scope.service()).stream()
                        .map(entry -> body(entry, scope.apiVersion())).toList());
    }

    /** The sent resource checked and completed now, for a kind that {@link Kind#checksFirst}; else empty. */
    private Optional<Map<String, Object>> checkedFirst(Scope scope, Map<String, Object> sent) {
        return kind.checksFirst() ? Optional.of(kind.normaliser().normalise(scope, sent, Optional.empty()))
                : Optional.empty();
    }

    private void checkName(Object name) {
        if (name == null) {
            throw Refused.notAllowed("The " + kind.label() + " needs a 'name'.");
        }
        if (!(name instanceof String text)) {
            throw Refused.cannotConvert(name, "Edm.String");
        }
        if (!SearchIndexes.validName(text)) {
            throw Refused.notAllowed(capitalised(kind.label()) + " name must be 2 to 128 lowercase"
                    + " letters, digits, dashes or underscores, start with a letter or digit, and have no consecutive"
                    + " dashes or underscores.");
        }
    }

    private static String capitalised(String text) {
        return Character.toUpperCase(text.charAt(0)) + text.substring(1);
    }

    // ── For the other parts of the service ───────────────────────────────────

    /** The resource {@code name} of a service, or empty. */
    Optional<Entry> find(String cloud, String service, String name) {
        return storage.get(key(cloud, service, name)).map(SearchResourceCrud::decode);
    }

    /** The ETag of the resource {@code name} of a service, read without decoding the resource, or empty. */
    Optional<String> etag(String cloud, String service, String name) {
        return storage.get(key(cloud, service, name)).map(StoredObject::etag);
    }

    /**
     * Rewrites a stored resource as {@code change} makes it, with a new ETag, as Azure gives an indexer a new one
     * after each run. Nothing happens to a resource that is gone.
     */
    Optional<Entry> update(String cloud, String service, String name,
                           UnaryOperator<Map<String, Object>> change) {
        synchronized (writeLock) {
            return find(cloud, service, name).map(entry -> write(new Scope(cloud, service, null),
                    change.apply(new LinkedHashMap<>(entry.resource()))));
        }
    }

    /** Every resource of a service, by name. */
    List<Entry> entries(String cloud, String service) {
        String prefix = prefix(cloud, service);
        return storage.scan(key -> key.startsWith(prefix)).stream()
                .map(SearchResourceCrud::decode)
                .sorted(Comparator.comparing(Entry::name))
                .toList();
    }

    /** Every resource of every service, with the cloud and the service it belongs to. */
    List<Owned> all() {
        String start = kind.prefix() + SEP;
        List<Owned> owned = new ArrayList<>();
        for (StoredObject stored : storage.scan(key -> key.startsWith(start))) {
            String[] parts = stored.key().substring(start.length()).split(String.valueOf(SEP), -1);
            if (parts.length == 3) {
                owned.add(new Owned(parts[0], parts[1], decode(stored)));
            }
        }
        return owned;
    }

    /** A resource with the cloud and the service, as stored: lower-cased. */
    record Owned(String cloud, String service, Entry entry) {
    }

    /** How many resources a service has. */
    int count(String cloud, String service) {
        String prefix = prefix(cloud, service);
        return (int) storage.keys().stream().filter(key -> key.startsWith(prefix)).count();
    }

    /** Forgets the resources of a service. */
    void deleteAll(String cloud, String service) {
        deleteKeysStartingWith(prefix(cloud, service));
    }

    /** Forgets every resource of this kind. */
    void clear() {
        deleteKeysStartingWith(kind.prefix() + SEP);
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

    // ── Storage ──────────────────────────────────────────────────────────────

    private String prefix(String cloud, String service) {
        return kind.prefix() + SEP + cloud.toLowerCase(Locale.ROOT) + SEP + service.toLowerCase(Locale.ROOT) + SEP;
    }

    private String key(String cloud, String service, String name) {
        return prefix(cloud, service) + name.toLowerCase(Locale.ROOT);
    }

    private Optional<Entry> read(Scope scope, String name) {
        return find(scope.cloud(), scope.service(), name);
    }

    private Entry write(Scope scope, Map<String, Object> resource) {
        String key = key(scope.cloud(), scope.service(), (String) resource.get("name"));
        String etag = SearchIndexes.newEtag();
        try {
            storage.put(key, new StoredObject(key, MAPPER.writeValueAsBytes(resource), Map.of(), Instant.now(),
                    etag));
        } catch (JacksonException e) {
            throw new IllegalStateException("A search " + kind.label() + " could not be written as JSON", e);
        }
        return new Entry(resource, etag);
    }

    @SuppressWarnings("unchecked")
    private static Entry decode(StoredObject stored) {
        try {
            return new Entry(MAPPER.readValue(stored.data(), LinkedHashMap.class), stored.etag());
        } catch (JacksonException e) {
            throw new IllegalStateException("The stored search resource " + stored.key() + " is not readable", e);
        }
    }

    // ── Answers ──────────────────────────────────────────────────────────────

    /** {@code 201}, with a {@code Location} that carries the api-version of the request. */
    private Response created(Entry entry, String serviceUrl, String apiVersion) {
        String location = SearchEntities.location(serviceUrl, kind.collection(), entry.name(), apiVersion);
        return respond(201, entry, serviceUrl, apiVersion).header("Location", location).build();
    }

    private Response.ResponseBuilder respond(int status, Entry entry, String serviceUrl, String apiVersion) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put(CONTEXT, serviceUrl + "/$metadata#" + kind.collection() + "/$entity");
        body.putAll(body(entry, apiVersion));
        return SearchErrors.json(status, body).header("ETag", "\"" + entry.etag() + "\"");
    }

    /** The resource as answered, with its ETag as a quoted string inside the JSON. */
    private Map<String, Object> body(Entry entry, String apiVersion) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put(ETAG, "\"" + entry.etag() + "\"");
        body.putAll(kind.answer().apply(entry.resource(), apiVersion));
        return body;
    }
}
