package io.floci.az.services.cosmos;

import io.floci.az.config.EmulatorConfig;
import io.floci.az.core.AzureRequest;
import io.floci.az.core.AzureServiceHandler;
import io.floci.az.core.RequestUrls;
import io.floci.az.core.ServiceRoutes;
import io.floci.az.core.StoredObject;
import io.floci.az.core.arm.ArmJson;
import io.floci.az.core.arm.ArmPaths;
import io.floci.core.json.CoreJackson;
import io.floci.core.lifecycle.Resettable;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageBatch;
import io.floci.core.storage.StorageFactory;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.exc.StreamConstraintsException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Cosmos DB SQL API emulator.
 *
 * Routing suffix: {@code {account}-cosmos}
 *
 * Supported resources:
 *   Databases  — GET/POST /dbs, GET/DELETE /dbs/{dbId}
 *   Containers — GET/POST /dbs/{dbId}/colls, GET/DELETE /dbs/{dbId}/colls/{collId}
 *   Documents  — GET/POST/PUT/DELETE /dbs/{dbId}/colls/{collId}/docs[/{docId}]
 *   Queries    — POST /dbs/{dbId}/colls/{collId}/docs with x-ms-documentdb-isquery: True
 *   Scripts    : GET/POST /dbs/{dbId}/colls/{collId}/{sprocs|triggers|udfs}, GET/PUT/DELETE .../{id}
 *                (stored, never executed)
 */
@ApplicationScoped
public class CosmosHandler implements AzureServiceHandler, Resettable {

    private static final Logger LOG = Logger.getLogger(CosmosHandler.class);
    private static final ObjectMapper MAPPER = CoreJackson.jsonMapper();

    /** The storage backend of the data plane. */
    private static final String STORE = "cosmos";

    // Storage key separators — '|' is not a valid Cosmos DB resource-ID character
    private static final String K_DB   = "|db|";
    private static final String K_COLL = "|coll|";
    private static final String K_DOC  = "|doc|";
    /** The partition segment of every item in a container with no partition key path. */
    private static final String NO_PARTITION_SEGMENT = "_";
    private static final String K_SCRIPT = "|script|";
    /** A container's change feed position: the LSN of its last item write. */
    private static final String K_LSN = "|lsn|";

    /**
     * Configuration advertised by the Cosmos DB gateway for the SDK's client-side query planner.
     * The .NET SDK rejects an empty object before sending any query request.
     */
    private static final Map<String, Object> QUERY_ENGINE_CONFIGURATION = Map.ofEntries(
            Map.entry("maxSqlQueryInputLength", 262144),
            Map.entry("maxJoinsPerSqlQuery", 5),
            Map.entry("maxLogicalAndPerSqlQuery", 500),
            Map.entry("maxLogicalOrPerSqlQuery", 500),
            Map.entry("maxUdfRefPerSqlQuery", 10),
            Map.entry("maxInExpressionItemsCount", 16000),
            Map.entry("queryMaxInMemorySortDocumentCount", 500),
            Map.entry("maxQueryRequestTimeoutFraction", 0.9),
            Map.entry("sqlAllowNonFiniteNumbers", false),
            Map.entry("sqlAllowAggregateFunctions", true),
            Map.entry("sqlAllowSubQuery", true),
            Map.entry("sqlAllowScalarSubQuery", true),
            Map.entry("allowNewKeywords", true),
            Map.entry("sqlAllowLike", true),
            Map.entry("sqlAllowGroupByClause", true),
            Map.entry("maxSpatialQueryCells", 12),
            Map.entry("spatialMaxGeometryPointCount", 256),
            Map.entry("sqlDisableOptimizationFlags", 0),
            Map.entry("sqlAllowTop", true),
            Map.entry("enableSpatialIndexing", true));

    private final StorageBackend<String, StoredObject> store;
    private final CosmosQueryEngine queryEngine = new CosmosQueryEngine();

    private final EmulatorConfig config;
    /** The {@code Microsoft.DocumentDB} management plane; null in unit tests that build the handler by hand. */
    private final CosmosArmService arm;
    private volatile UnaryOperator<InputStream> bodyStreamDecorator;

    @Inject
    public CosmosHandler(StorageFactory factory, EmulatorConfig config, CosmosArmService arm) {
        this.config = config;
        this.store = factory.create(STORE);
        this.arm = arm;
        factory.afterLoad(this::rekeyLegacyDocuments);
    }

    CosmosHandler(StorageFactory factory, EmulatorConfig config) {
        this(factory, config, null);
    }

    /** Test hook: wraps document request body streams so tests can observe mid-stream blocking deterministically. */
    void setBodyStreamDecoratorForTest(UnaryOperator<InputStream> decorator) {
        this.bodyStreamDecorator = decorator;
    }

    private InputStream requestBodyStream(AzureRequest req) {
        InputStream raw = req.bodyStream() == null ? InputStream.nullInputStream() : req.bodyStream();
        UnaryOperator<InputStream> decorator = this.bodyStreamDecorator;
        return decorator == null ? raw : decorator.apply(raw);
    }

    @Override public String getServiceType()              { return "cosmos"; }

    @Override
    public boolean enabled(String serviceType) {
        return config.services().cosmos().enabled();
    }

    @Override
    public ServiceRoutes routes() {
        return ServiceRoutes.builder()
                .account("-cosmos", "cosmos")
                .provider(CosmosArmSurface.NAMESPACE)
                .build();
    }

    @Override
    public Response handle(AzureRequest req) {
        String path = req.resourcePath();
        LOG.debugf("Cosmos %s /%s", req.method(), path);

        // Only a request that passed the ARM request gate reaches the management plane: the data plane's account
        // route and root stage never set an ARM call, whatever their path. A tenant-rooted ARM path
        // (providers/Microsoft.DocumentDB/databaseAccountNames/...) arrives without its leading slash.
        if (arm != null && req.armCall() != null
                && ArmPaths.hasProvider("/" + path, CosmosArmSurface.NAMESPACE)) {
            return arm.handle(req);
        }

        String[] segs = path.isEmpty() ? new String[0] : path.split("/");
        if (segs.length == 0) {
            // GET / — database account info (called by SDKs on client init)
            return "GET".equalsIgnoreCase(req.method()) ? getAccountInfo(req) : notImplemented();
        }
        if (!"dbs".equals(segs[0])) return notImplemented();
        return routeDbs(req, segs);
    }

    // -----------------------------------------------------------------------
    // Routing
    // -----------------------------------------------------------------------

    private Response routeDbs(AzureRequest req, String[] segs) {
        String m = req.method().toUpperCase();
        if (segs.length == 1) return switch (m) {
            case "GET"  -> listDatabases(req);
            case "POST" -> createDatabase(req);
            default     -> notImplemented();
        };

        String dbId = segs[1];
        if (segs.length == 2) return switch (m) {
            case "GET"    -> getDatabase(req, dbId);
            case "DELETE" -> deleteDatabase(req, dbId);
            default       -> notImplemented();
        };

        if (segs.length >= 3 && "colls".equals(segs[2])) return routeColls(req, segs, dbId);
        return notImplemented();
    }

    private Response routeColls(AzureRequest req, String[] segs, String dbId) {
        String m = req.method().toUpperCase();
        if (segs.length == 3) return switch (m) {
            case "GET"  -> listContainers(req, dbId);
            case "POST" -> createContainer(req, dbId);
            default     -> notImplemented();
        };

        String collId = segs[3];
        if (segs.length == 4) return switch (m) {
            case "GET"    -> getContainer(req, dbId, collId);
            case "PUT"    -> replaceContainer(req, dbId, collId);
            case "DELETE" -> deleteContainer(req, dbId, collId);
            default       -> notImplemented();
        };

        if (segs.length >= 5 && "docs".equals(segs[4])) return routeDocs(req, segs, dbId, collId);
        if (segs.length == 5 && "pkranges".equals(segs[4])) return listPartitionKeyRanges(req, dbId, collId);
        CosmosScriptKind scriptKind = CosmosScriptKind.fromSegment(segs[4]);
        if (scriptKind != null) return routeScripts(req, segs, dbId, collId, scriptKind);
        return notImplemented();
    }

    private Response routeDocs(AzureRequest req, String[] segs, String dbId, String collId) {
        try {
            return documentOperation(req, segs, dbId, collId);
        } catch (Refusal refusal) {
            return errorResponse(refusal.status(), refusal.code(), refusal.getMessage());
        }
    }

    private Response documentOperation(AzureRequest req, String[] segs, String dbId, String collId) {
        String m      = req.method().toUpperCase();
        // Query plan requests use x-ms-cosmos-is-query-plan-request: True (no isquery header)
        boolean planRequest = "True".equalsIgnoreCase(
                req.headers().getHeaderString("x-ms-cosmos-is-query-plan-request"));
        boolean query = "True".equalsIgnoreCase(req.headers().getHeaderString("x-ms-documentdb-isquery"))
                || "application/query+json".equalsIgnoreCase(req.headers().getHeaderString("Content-Type"));
        // Transactional batch — all three SDKs use x-ms-cosmos-is-batch-request: true
        boolean batch = "true".equalsIgnoreCase(req.headers().getHeaderString("x-ms-cosmos-is-batch-request"));

        if (segs.length == 5) return switch (m) {
            case "GET"  -> CosmosChangeFeed.isChangeFeedRequest(req.headers().getHeaderString("A-IM"))
                         ? changeFeed(req, dbId, collId)
                         : listDocuments(req, dbId, collId);
            case "POST" -> planRequest ? getQueryPlan(req, dbId, collId)
                         : batch       ? executeBatch(req, dbId, collId)
                         : query       ? queryDocuments(req, dbId, collId)
                         :               createDocument(req, dbId, collId);
            default     -> notImplemented();
        };

        String docId = segs[5];
        if (segs.length == 6) return switch (m) {
            case "GET"    -> getDocument(req, dbId, collId, docId);
            case "PUT"    -> replaceDocument(req, dbId, collId, docId);
            case "PATCH"  -> patchDocument(req, dbId, collId, docId);
            case "DELETE" -> deleteDocument(req, dbId, collId, docId);
            default       -> notImplemented();
        };
        return notImplemented();
    }

    // -----------------------------------------------------------------------
    // Account info  (GET /)
    // -----------------------------------------------------------------------

    /**
     * The data-plane endpoint of {@code account} as the caller of {@code req} reaches floci-az:
     * {@code {scheme}://{host}/{account}-cosmos/}. The account info and the management plane's
     * {@code documentEndpoint} both answer it, so an SDK pointed at either lands on the same account.
     */
    public static String accountEndpoint(AzureRequest req, String account) {
        // Derive the scheme+host from the request authority and whether the connection is TLS.
        // The Java Cosmos SDK validates that the endpoint in writableLocations uses the
        // same transport it connected with.
        String host   = RequestUrls.resolveAuthority(req);
        if (host == null || host.isBlank()) {
            host = "localhost:4577";
        }
        String scheme = req.headers() == null ? null : req.headers().getHeaderString("X-Forwarded-Proto");
        if (scheme == null || scheme.isBlank()) {
            scheme = req.secure() ? "https" : "http";
        }
        return scheme + "://" + host + "/" + account + "-cosmos/";
    }

    private Response getAccountInfo(AzureRequest req) {
        String account = req.accountName();
        String endpoint = accountEndpoint(req, account);

        Map<String, Object> consistency = new LinkedHashMap<>();
        consistency.put("defaultConsistencyLevel", "Session");
        consistency.put("maxStalenessPrefix", 100);
        consistency.put("maxIntervalInSeconds", 5);

        // The Java cosmos SDK deserializer checks for "kind" to determine the account
        // type; without it the internal JsonDeserializer returns null and the SDK
        // throws a NullPointerException at client initialisation.
        Map<String, String> location = Map.of(
            "name",                    "South Central US",
            "databaseAccountEndpoint", endpoint
        );

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id",                           account);
        body.put("_rid",                         "");
        body.put("_self",                        "");
        body.put("_ts",                          Instant.now().getEpochSecond());
        body.put("databasesLink",                "dbs/");
        body.put("mediaLink",                    "media/");
        body.put("kind",                         "GlobalDocumentDB");
        body.put("storageQuotaInMB",             10240);
        body.put("currentMediaStorageUsageInMB", 0);
        body.put("consistencyPolicy",            consistency);
        body.put("userConsistencyPolicy",        Map.of("defaultConsistencyLevel", "Session"));
        body.put("writableLocations",            List.of(location));
        body.put("readableLocations",            List.of(location));
        body.put("enableMultipleWriteLocations", false);
        body.put("enableAutomaticFailover",      false);
        body.put("addresses",                    "//addresses/");
        body.put("userReplicationPolicy",        Map.of("asyncReplication", false, "minReplicaSetSize", 1, "maxReplicasetSize", 4));
        body.put("systemReplicationPolicy",      Map.of("minReplicaSetSize", 1, "maxReplicasetSize", 4));
        body.put("readPolicy",                   Map.of("primaryReadCoefficient", 1, "secondaryReadCoefficient", 1));

        try {
            body.put("queryEngineConfiguration", MAPPER.writeValueAsString(QUERY_ENGINE_CONFIGURATION));
            return Response.ok(MAPPER.writeValueAsString(body))
                    .type("application/json")
                    .header("x-ms-request-charge", "1")
                    .header("x-ms-activity-id",    UUID.randomUUID().toString())
                    .header("x-ms-version",        "2018-12-31")
                    .build();
        } catch (JacksonException e) {
            return Response.serverError().build();
        }
    }

    // -----------------------------------------------------------------------
    // Databases
    // -----------------------------------------------------------------------

    private Response listDatabases(AzureRequest req) {
        return listResponse("Databases", databases(req.accountName()), "");
    }

    private synchronized Response createDatabase(AzureRequest req) {
        Map<String, Object> body = parseBody(req);
        String id = (String) body.get("id");
        if (id == null || id.isBlank()) return errorResponse(400, "BadRequest", "'id' is required.");

        if (store.get(dbKey(req.accountName(), id)).isPresent()) {
            return errorResponse(409, "Conflict", "Database '" + id + "' already exists.");
        }
        StoredObject created = insertDatabase(req.accountName(), id);
        return cosmosResponse(parseData(created), Response.Status.CREATED, created.etag());
    }

    private StoredObject insertDatabase(String account, String id) {
        Instant now  = Instant.now();
        String  rid  = newRid(4);
        String  etag = newEtag();

        Map<String, Object> db = new LinkedHashMap<>();
        db.put("id",     id);
        db.put("_rid",   rid);
        db.put("_self",  "dbs/" + id + "/");
        db.put("_etag",  quoted(etag));
        db.put("_ts",    now.getEpochSecond());
        db.put("_colls", "colls/");
        db.put("_users", "users/");

        String key = dbKey(account, id);
        StoredObject stored = stored(key, db, now, etag);
        store.put(key, stored);
        return stored;
    }

    private Response getDatabase(AzureRequest req, String dbId) {
        Optional<StoredObject> found = store.get(dbKey(req.accountName(), dbId));
        if (found.isEmpty()) return notFound(dbId);
        return cosmosResponse(parseData(found.get()), Response.Status.OK, found.get().etag());
    }

    private Response deleteDatabase(AzureRequest req, String dbId) {
        return dropDatabase(req.accountName(), dbId) ? Response.noContent().build() : notFound(dbId);
    }

    // -----------------------------------------------------------------------
    // Containers (Collections)
    // -----------------------------------------------------------------------

    private Response listContainers(AzureRequest req, String dbId) {
        if (store.get(dbKey(req.accountName(), dbId)).isEmpty()) return notFound(dbId);
        String prefix = req.accountName() + K_COLL + dbId + "|";
        List<Map<String, Object>> items = store.scan(k -> k.startsWith(prefix))
                .stream().map(this::parseData).collect(Collectors.toList());
        return listResponse("DocumentCollections", items, dbRid(req.accountName(), dbId));
    }

    private synchronized Response createContainer(AzureRequest req, String dbId) {
        if (store.get(dbKey(req.accountName(), dbId)).isEmpty()) return notFound(dbId);

        Map<String, Object> body = parseBody(req);
        String id = (String) body.get("id");
        if (id == null || id.isBlank()) return errorResponse(400, "BadRequest", "'id' is required.");

        if (store.get(collKey(req.accountName(), dbId, id)).isPresent()) {
            return errorResponse(409, "Conflict", "Container '" + id + "' already exists.");
        }
        try {
            StoredObject created = insertContainer(req.accountName(), dbId, id, body);
            // x-ms-alt-content-path = parent database path (required by the Java SDK's SessionContainer)
            return cosmosResponse(parseData(created), Response.Status.CREATED, created.etag(), "dbs/" + dbId);
        } catch (Refusal refusal) {
            return errorResponse(refusal.status(), refusal.code(), refusal.getMessage());
        }
    }

    /** Writes a new container from a create body; the database is known to exist and the id to be free. */
    private StoredObject insertContainer(String account, String dbId, String id, Map<String, Object> body) {
        Map<String, Object> indexingPolicy;
        Integer defaultTtl;
        try {
            indexingPolicy = CosmosIndexingPolicy.normalize(body.get("indexingPolicy"));
            defaultTtl     = CosmosTtl.normalizeDefaultTtl(body.get("defaultTtl"));
        } catch (IllegalArgumentException e) {
            throw new Refusal(400, "BadRequest", e.getMessage());
        }

        Instant now  = Instant.now();
        String  rid  = newRid(8, dbRid(account, dbId));
        String  etag = newEtag();

        @SuppressWarnings("unchecked")
        Map<String, Object> pk = body.get("partitionKey") instanceof Map<?, ?> m
                ? new LinkedHashMap<>((Map<String, Object>) m)
                : new LinkedHashMap<>(Map.of("paths", List.of("/id"), "kind", "Hash"));
        pk.put("version", 2);

        Map<String, Object> coll = new LinkedHashMap<>();
        coll.put("id",             id);
        coll.put("_rid",           rid);
        coll.put("_self",          "dbs/" + dbId + "/colls/" + id + "/");
        coll.put("_etag",          quoted(etag));
        coll.put("_ts",            now.getEpochSecond());
        coll.put("partitionKey",   pk);
        coll.put("indexingPolicy", indexingPolicy);
        if (defaultTtl != null) coll.put("defaultTtl", defaultTtl);
        // Both are fixed at creation; kept as sent so a read answers what the create asked for.
        if (body.get("uniqueKeyPolicy") instanceof Map<?, ?> uniqueKeys) {
            coll.put("uniqueKeyPolicy", uniqueKeys);
        }
        if (body.get("conflictResolutionPolicy") instanceof Map<?, ?> conflicts) {
            coll.put("conflictResolutionPolicy", conflicts);
        }
        coll.put("_docs",          "docs/");
        coll.put("_sprocs",        "sprocs/");
        coll.put("_triggers",      "triggers/");
        coll.put("_udfs",          "udfs/");
        coll.put("_conflicts",     "conflicts/");

        String key = collKey(account, dbId, id);
        StoredObject stored = stored(key, coll, now, etag);
        store.put(key, stored);
        return stored;
    }

    /**
     * Reads a container by name or by resource id (the SDKs follow the {@code _rid} links the gateway hands
     * out). The owner path names the database, as on create and replace: the Java SDK builds the container's
     * alt link from it, and its change feed processor fails without one.
     */
    private Response getContainer(AzureRequest req, String dbId, String collId) {
        Optional<StoredObject> found = findContainer(req.accountName(), dbId, collId);
        Optional<String> databaseName = findDatabaseName(req.accountName(), dbId);
        if (found.isEmpty() || databaseName.isEmpty()) {
            return notFound(collId);
        }
        return cosmosResponse(parseData(found.get()), Response.Status.OK, found.get().etag(),
                "dbs/" + databaseName.get());
    }

    /**
     * PUT /dbs/{db}/colls/{coll} — replace container properties.
     *
     * <p>Azure only allows mutable settings to change on replace; the id and
     * partition key are immutable.  SDKs use this to update the indexing
     * policy of an existing container (e.g. to add composite indexes), and to
     * change {@code defaultTtl} — enable TTL, adjust it, or (by omitting the
     * property) switch it off.</p>
     */
    private synchronized Response replaceContainer(AzureRequest req, String dbId, String collId) {
        Optional<StoredObject> found = store.get(collKey(req.accountName(), dbId, collId));
        if (found.isEmpty()) return notFound(collId);

        Map<String, Object> body = parseBody(req);
        Object bodyId = body.get("id");
        if (bodyId != null && !collId.equals(String.valueOf(bodyId))) {
            return errorResponse(400, "BadRequest",
                    "The 'id' in the request body does not match the container being replaced.");
        }
        try {
            StoredObject replaced = updateContainer(found.get(), body);
            return cosmosResponse(parseData(replaced), Response.Status.OK, replaced.etag(), "dbs/" + dbId);
        } catch (Refusal refusal) {
            return errorResponse(refusal.status(), refusal.code(), refusal.getMessage());
        }
    }

    /** Applies a replace body to the stored container {@code found}: the id and partition key are immutable. */
    private StoredObject updateContainer(StoredObject found, Map<String, Object> body) {
        Map<String, Object> coll = parseData(found);
        if (body.get("partitionKey") instanceof Map<?, ?> newPk
                && coll.get("partitionKey") instanceof Map<?, ?> oldPk
                && newPk.get("paths") != null
                && !Objects.equals(newPk.get("paths"), oldPk.get("paths"))) {
            throw new Refusal(400, "BadRequest", "Changing the partition key of a container is not allowed.");
        }

        Map<String, Object> indexingPolicy;
        Integer defaultTtl;
        try {
            indexingPolicy = CosmosIndexingPolicy.normalize(body.get("indexingPolicy"));
            defaultTtl     = CosmosTtl.normalizeDefaultTtl(body.get("defaultTtl"));
        } catch (IllegalArgumentException e) {
            throw new Refusal(400, "BadRequest", e.getMessage());
        }

        Instant now  = Instant.now();
        String  etag = newEtag();
        coll.put("indexingPolicy", indexingPolicy);
        if (defaultTtl != null) coll.put("defaultTtl", defaultTtl);
        else                    coll.remove("defaultTtl");   // absent on replace switches TTL off
        coll.put("_etag", quoted(etag));
        coll.put("_ts",   now.getEpochSecond());

        StoredObject stored = stored(found.key(), coll, now, etag);
        store.put(found.key(), stored);
        return stored;
    }

    /**
     * Returns the single partition-key range for a container.
     *
     * <p>The Java Cosmos SDK calls {@code GET /dbs/{db}/colls/{coll}/pkranges}
     * before writing documents.  floci-az is always single-partition, so we
     * return one range covering the full hash space ("" … "FF").</p>
     */
    private Response listPartitionKeyRanges(AzureRequest req, String dbId, String collId) {
        Optional<StoredObject> coll = findContainer(req.accountName(), dbId, collId);
        if (coll.isEmpty()) return notFound(collId);

        String collRid = (String) parseData(coll.get()).getOrDefault("_rid", newRid(8));
        String etag    = coll.get().etag();
        long   ts      = coll.get().lastModified().getEpochSecond();
        String quotedEtag = quoted(etag);

        if (quotedEtag.equals(req.headers().getHeaderString("If-None-Match"))) {
            return Response.notModified()
                    .header("etag", quotedEtag)
                    .header("x-ms-activity-id", UUID.randomUUID().toString())
                    .header("x-ms-version", "2018-12-31")
                    .build();
        }

        Map<String, Object> range = new LinkedHashMap<>();
        range.put("id",           "0");
        range.put("_rid",         newRid(12));
        range.put("_self",        "dbs/" + dbId + "/colls/" + collId + "/pkranges/0");
        range.put("_etag",        quotedEtag);
        range.put("_ts",          ts);
        range.put("minInclusive", "");
        range.put("maxExclusive", "FF");
        range.put("ridPrefix",    0);
        range.put("_lsn",         1);
        range.put("parents",      List.of());

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("_rid",              collRid);
        body.put("PartitionKeyRanges", List.of(range));
        body.put("_count",            1);

        try {
            return Response.ok(MAPPER.writeValueAsString(body), "application/json")
                    .header("etag",                quotedEtag)
                    .header("x-ms-request-charge", "1")
                    .header("x-ms-item-count",     "1")
                    .header("x-ms-activity-id",    UUID.randomUUID().toString())
                    .header("x-ms-version",        "2018-12-31")
                    .build();
        } catch (JacksonException e) {
            return Response.serverError().build();
        }
    }

    private Optional<StoredObject> findContainer(String account, String dbId, String collId) {
        Optional<StoredObject> byName = store.get(collKey(account, dbId, collId));
        if (byName.isPresent()) {
            return byName;
        }

        // The .NET SDK reads partition ranges through the resource-ID link returned by the gateway.
        Optional<String> databaseName = findDatabaseName(account, dbId);
        if (databaseName.isEmpty()) {
            return Optional.empty();
        }

        String collectionPrefix = account + K_COLL + databaseName.get() + "|";
        return store.scan(key -> key.startsWith(collectionPrefix))
                .stream()
                .filter(stored -> collId.equals(parseData(stored).get("_rid")))
                .findFirst();
    }

    private Optional<String> findDatabaseName(String account, String dbId) {
        if (store.get(dbKey(account, dbId)).isPresent()) {
            return Optional.of(dbId);
        }

        return store.scan(key -> key.startsWith(account + K_DB))
                .stream()
                .map(this::parseData)
                .filter(database -> dbId.equals(database.get("_rid")))
                .map(database -> String.valueOf(database.get("id")))
                .findFirst();
    }

    /**
     * Returns a query execution plan for the Java Cosmos SDK.
     *
     * <p>The Java SDK (azure-cosmos ≥ 4.x) sends a dedicated
     * {@code POST /dbs/{db}/colls/{coll}/docs} request with the header
     * {@code x-ms-cosmos-is-query-plan-request: True} before executing any
     * query.  The server must respond with a {@code PartitionedQueryExecutionInfo}
     * JSON body so the SDK can set up its query execution context.  Without
     * this response the SDK's {@code DocumentQueryExecutionContextFactory}
     * gets a null {@code QueryInfo} and throws a NullPointerException.</p>
     *
     * <p>floci-az is always single-partition, so we return a minimal plan:
     * an empty {@code queryInfo} (no aggregates, no ORDER BY, no DISTINCT —
     * the server has already applied all of those) and a single partition
     * range covering the full hash space ({@code "" … "FF"}).</p>
     */
    private Response getQueryPlan(AzureRequest req, String dbId, String collId) {
        synchronized (this) {
            if (store.get(collKey(req.accountName(), dbId, collId)).isEmpty()) {
                return notFound(collId);
            }
        }

        // Read the SQL from the plan request body so we can set hasSelectValue correctly.
        // The Java SDK always wraps scalar Documents items in {"_value": N} before
        // deserialisation; it only unwraps them when hasSelectValue=true in the plan.
        // Without this, SELECT VALUE COUNT(1) returns LinkedHashMap{"_value"→4} instead of 4.
        Map<String, Object> planBody = parseQueryBody(req);
        synchronized (this) {
            if (store.get(collKey(req.accountName(), dbId, collId)).isEmpty()) {
                return notFound(collId);
            }
        }
        String planSql = (String) planBody.getOrDefault("query", "");
        boolean hasSelectValue = planSql.toUpperCase().contains("SELECT VALUE");
        LOG.infof("getQueryPlan: sql='%s' hasSelectValue=%s", planSql, hasSelectValue);

        // queryInfo: all fields null/default → SDK uses DefaultDocumentQueryExecutionContext
        // (pass-through: results come back from our single partition as-is)
        Map<String, Object> queryInfo = new LinkedHashMap<>();
        queryInfo.put("distinctType",                "None");
        queryInfo.put("top",                         null);
        queryInfo.put("offset",                      null);
        queryInfo.put("limit",                       null);
        queryInfo.put("orderBy",                     List.of());
        queryInfo.put("orderByExpressions",          List.of());
        queryInfo.put("groupByExpressions",          List.of());
        queryInfo.put("groupByAliases",              List.of());
        queryInfo.put("aggregates",                  List.of());
        queryInfo.put("groupByAliasToAggregateType", Map.of());
        queryInfo.put("aggregateAliasToAggregateType", Map.of());
        queryInfo.put("rewrittenQuery",              "");
        queryInfo.put("hasSelectValue",              hasSelectValue);
        queryInfo.put("hasNonStreamingOrderBy",      false);
        queryInfo.put("dCountInfo",                  null);

        Map<String, Object> range = new LinkedHashMap<>();
        range.put("min",            "");
        range.put("max",            "FF");
        range.put("isMinInclusive", true);
        range.put("isMaxInclusive", false);

        Map<String, Object> plan = new LinkedHashMap<>();
        plan.put("partitionedQueryExecutionInfoVersion", 1);
        plan.put("queryInfo",   queryInfo);
        plan.put("queryRanges", List.of(range));

        try {
            return Response.ok(MAPPER.writeValueAsString(plan), "application/json")
                    .header("x-ms-request-charge", "1")
                    .header("x-ms-activity-id",    UUID.randomUUID().toString())
                    .header("x-ms-version",        "2018-12-31")
                    .build();
        } catch (JacksonException e) {
            return Response.serverError().build();
        }
    }

    private Response deleteContainer(AzureRequest req, String dbId, String collId) {
        return dropContainer(req.accountName(), dbId, collId) ? Response.noContent().build() : notFound(collId);
    }

    // -----------------------------------------------------------------------
    // Account-keyed operations, shared with the Microsoft.DocumentDB management plane
    // -----------------------------------------------------------------------

    /**
     * A write Cosmos DB refuses, thrown by the account-keyed operations. The data plane and the management plane
     * each answer it in their own error envelope.
     */
    public static final class Refusal extends RuntimeException {
        private final int status;
        private final String code;

        Refusal(int status, String code, String message) {
            super(message, null, false, false);
            this.status = status;
            this.code = code;
        }

        public int status() {
            return status;
        }

        public String code() {
            return code;
        }
    }

    /** What {@link #putContainer} wrote, and whether the container was new. */
    public record ContainerWrite(Map<String, Object> container, boolean created) {
    }

    /** The database {@code dbId} of {@code account}, as the data plane answers it. */
    public Optional<Map<String, Object>> database(String account, String dbId) {
        return store.get(dbKey(account, dbId)).map(this::parseData);
    }

    /** The databases of {@code account}. */
    public List<Map<String, Object>> databases(String account) {
        String prefix = account + K_DB;
        return store.scan(k -> k.startsWith(prefix) && !k.substring(prefix.length()).contains("|"))
                .stream().map(this::parseData).collect(Collectors.toList());
    }

    /** The database {@code dbId} of {@code account}, created first when it does not exist. */
    public synchronized Map<String, Object> ensureDatabase(String account, String dbId) {
        return database(account, dbId).orElseGet(() -> parseData(insertDatabase(account, dbId)));
    }

    /** Deletes a database with its containers, documents and scripts; false when there was none. */
    public synchronized boolean dropDatabase(String account, String dbId) {
        String key = dbKey(account, dbId);
        if (store.get(key).isEmpty()) {
            return false;
        }

        store.scan(k -> k.startsWith(account + K_COLL + dbId + "|")).forEach(o -> store.delete(o.key()));
        store.scan(k -> k.startsWith(account + K_DOC  + dbId + "|")).forEach(o -> store.delete(o.key()));
        store.scan(k -> k.startsWith(account + K_LSN  + dbId + "|")).forEach(o -> store.delete(o.key()));
        String scriptPrefix = scriptPrefix(account, dbId);
        store.scan(k -> k.startsWith(scriptPrefix)).forEach(o -> store.delete(o.key()));
        store.delete(key);
        return true;
    }

    /** The container {@code collId} of database {@code dbId}, as the data plane answers it. */
    public Optional<Map<String, Object>> container(String account, String dbId, String collId) {
        return store.get(collKey(account, dbId, collId)).map(this::parseData);
    }

    /** The containers of database {@code dbId}. */
    public List<Map<String, Object>> containers(String account, String dbId) {
        String prefix = account + K_COLL + dbId + "|";
        return store.scan(k -> k.startsWith(prefix)).stream().map(this::parseData).collect(Collectors.toList());
    }

    /**
     * Creates the container {@code definition} describes, or replaces the one of that id as the data plane's replace
     * does. Refused with {@code 404} when the database does not exist and {@code 400} for an invalid definition or a
     * changed partition key.
     */
    public synchronized ContainerWrite putContainer(String account, String dbId, Map<String, Object> definition) {
        if (store.get(dbKey(account, dbId)).isEmpty()) {
            throw new Refusal(404, "NotFound", "Database '" + dbId + "' was not found.");
        }
        String id = definition.get("id") instanceof String text ? text : null;
        if (id == null || id.isBlank()) {
            throw new Refusal(400, "BadRequest", "'id' is required.");
        }
        Optional<StoredObject> existing = store.get(collKey(account, dbId, id));
        StoredObject written = existing.isPresent()
                ? updateContainer(existing.get(), definition)
                : insertContainer(account, dbId, id, definition);
        return new ContainerWrite(parseData(written), existing.isEmpty());
    }

    /** Deletes a container with its documents and scripts; false when there was none. */
    public synchronized boolean dropContainer(String account, String dbId, String collId) {
        String key = collKey(account, dbId, collId);
        if (store.get(key).isEmpty()) {
            return false;
        }

        store.scan(k -> k.startsWith(account + K_DOC + dbId + "|" + collId + "|"))
                .forEach(o -> store.delete(o.key()));
        String scriptPrefix = scriptPrefix(account, dbId, collId);
        store.scan(k -> k.startsWith(scriptPrefix)).forEach(o -> store.delete(o.key()));
        store.delete(lsnKey(account, dbId, collId));
        store.delete(key);
        return true;
    }

    /** What {@link #upsertDocument} wrote, with its system properties, and whether the item was new. */
    public record DocumentWrite(Map<String, Object> document, boolean created) {
    }

    /**
     * Creates or replaces the item {@code document} describes, as an upsert an SDK sends to the data plane does:
     * the partition is the value at the container's partition key paths, the change feed records a create or a
     * replace, and the system properties are set afresh. {@code document} itself is not changed.
     *
     * @throws Refusal 404 when the database or the container does not exist; 400 when {@code document} is null or not
     *                 serialisable as JSON, {@code id} is not a valid id ({@link #idViolation}) or a partition key
     *                 value is not a JSON scalar; and 413 when the item is over {@link #MAX_ITEM_BYTES}
     */
    public synchronized DocumentWrite upsertDocument(String account, String dbId, String collId,
                                                     Map<String, Object> document) {
        if (store.get(dbKey(account, dbId)).isEmpty()) {
            throw new Refusal(404, "NotFound", "Database '" + dbId + "' was not found.");
        }
        Optional<StoredObject> collFound = store.get(collKey(account, dbId, collId));
        if (collFound.isEmpty()) {
            throw new Refusal(404, "NotFound", "Container '" + collId + "' was not found.");
        }
        // A deep copy through JSON: the caller's map, nested values included, is never shared with what is stored
        // or returned, and a value JSON cannot hold is refused here rather than stored as an empty item.
        Map<String, Object> body;
        try {
            body = MAPPER.readValue(MAPPER.writeValueAsBytes(document), new TypeReference<>() {});
        } catch (JacksonException e) {
            throw new Refusal(400, "BadRequest", "The document is not valid JSON: " + e.getOriginalMessage());
        }
        if (body == null) {
            throw new Refusal(400, "BadRequest", "The document is required.");
        }
        String idProblem = idViolation(body.get("id"));
        if (idProblem != null) {
            throw new Refusal(400, "BadRequest", idProblem);
        }
        Map<String, Object> container = parseData(collFound.get());
        String partitionKeyHeader;
        try {
            partitionKeyHeader = CosmosQueryPartition.headerFor(body, container);
            CosmosQueryPartition.parse(partitionKeyHeader, container);
        } catch (IllegalArgumentException e) {
            throw new Refusal(400, "BadRequest", e.getMessage());
        }
        String key = documentKey(account, dbId, collId, container, body);
        Optional<StoredObject> existing = liveDoc(store.get(key), container.get("defaultTtl"));
        writeDocument(account, dbId, collId, key, body, existing);
        return new DocumentWrite(body, existing.isEmpty());
    }

    /**
     * Why {@code id} is not an id an in-process write may store, or {@code null} when it is. Azure's limits, from
     * <a href="https://learn.microsoft.com/en-us/azure/cosmos-db/concepts-limits">Azure Cosmos DB service quotas</a>,
     * "Per-item limits": "Maximum length of ID value: 1,023 bytes", and "all Unicode characters except for '/' and
     * '\' are allowed". The data plane's create does not check these yet; an item stored with a '/' in its id could
     * not be addressed by its URL.
     */
    private static String idViolation(Object id) {
        if (!(id instanceof String text) || text.isEmpty()) {
            return "'id' is required and must be a string.";
        }
        if (text.indexOf('/') >= 0 || text.indexOf('\\') >= 0) {
            return "The id must not contain '/' or '\\'.";
        }
        if (text.getBytes(StandardCharsets.UTF_8).length > MAX_ID_BYTES) {
            return "The id must not be longer than " + MAX_ID_BYTES + " bytes.";
        }
        return null;
    }

    private static final int MAX_ID_BYTES = 1023;

    /** Deletes everything the data plane holds for {@code account}. */
    public synchronized void dropAccount(String account) {
        String prefix = account + "|";
        store.scan(k -> k.startsWith(prefix)).forEach(o -> store.delete(o.key()));
    }

    // -----------------------------------------------------------------------
    // Documents
    // -----------------------------------------------------------------------

    /**
     * {@code GET .../docs} with {@code A-IM: Incremental Feed}: the container's change feed, see
     * {@link CosmosChangeFeed}. The container may be named by id or by resource id, as the SDK follows the
     * {@code _rid} links the gateway hands out.
     */
    private synchronized Response changeFeed(AzureRequest req, String dbId, String collId) {
        Optional<StoredObject> collFound = findContainer(req.accountName(), dbId, collId);
        if (collFound.isEmpty()) return notFound(collId);
        Map<String, Object> collMeta = parseData(collFound.get());
        String collKeyPrefix = req.accountName() + K_COLL;
        String names = collFound.get().key().substring(collKeyPrefix.length());
        String dbName = names.substring(0, names.indexOf('|'));
        String collName = names.substring(names.indexOf('|') + 1);

        Predicate<Map<String, Object>> partition;
        try {
            partition = CosmosQueryPartition.parse(
                    req.headers().getHeaderString("x-ms-documentdb-partitionkey"), collMeta);
        } catch (IllegalArgumentException e) {
            return errorResponse(400, "BadRequest", e.getMessage());
        }
        String prefix = req.accountName() + K_DOC + dbName + "|" + collName + "|";
        Object defaultTtl = collMeta.get("defaultTtl");
        long now = Instant.now().getEpochSecond();
        List<StoredObject> live = new ArrayList<>();
        for (StoredObject obj : store.scan(k -> k.startsWith(prefix))) {
            if (CosmosTtl.isExpired(parseData(obj), defaultTtl, now)) {
                store.delete(obj.key());
                continue;
            }
            live.add(obj);
        }
        live = withBackfilledLsns(req.accountName(), dbName, collName, live);

        List<CosmosChangeFeed.Change> changes = new ArrayList<>();
        for (StoredObject obj : live) {
            Map<String, Object> doc = parseData(obj);
            Map<String, String> meta = obj.metadata() == null ? Map.of() : obj.metadata();
            long lsn = parseLong(meta.get(CosmosChangeFeed.META_LSN));
            String operation = meta.getOrDefault(CosmosChangeFeed.META_OPERATION, CosmosChangeFeed.OPERATION_CREATE);
            changes.add(new CosmosChangeFeed.Change(doc, lsn, operation));
        }

        CosmosChangeFeed.Page page = CosmosChangeFeed.select(changes, currentLsn(req.accountName(), dbName, collName),
                req.headers().getHeaderString("If-None-Match"),
                req.headers().getHeaderString("If-Modified-Since"),
                partition,
                parseMaxItemCount(req.headers().getHeaderString("x-ms-max-item-count")),
                req.headers().getHeaderString(CosmosChangeFeed.WIRE_FORMAT_HEADER) != null);
        String etag = CosmosChangeFeed.etag(page.continuationLsn());
        if (page.notModified()) {
            return Response.notModified()
                    .header("etag", etag)
                    .header("x-ms-item-count", "0")
                    .header("x-ms-request-charge", "1")
                    .header("x-ms-activity-id", UUID.randomUUID().toString())
                    .header("x-ms-version", "2018-12-31")
                    .build();
        }
        Response feed = listResponse("Documents", page.items(), String.valueOf(collMeta.getOrDefault("_rid", "")));
        return Response.fromResponse(feed).header("etag", etag).build();
    }

    /**
     * Gives the items stored before change feed positions existed (no LSN in their metadata) the container's next
     * positions, oldest {@code _ts} first, and persists them before the feed is served, so every item has a distinct
     * position a continuation can resume after, and later writes land after them. Runs under the documents lock, as
     * every item write does.
     */
    private List<StoredObject> withBackfilledLsns(String account, String dbName, String collName,
                                                  List<StoredObject> live) {
        Map<String, StoredObject> unpositioned = new LinkedHashMap<>();
        live.stream()
                .filter(obj -> obj.metadata() == null || obj.metadata().get(CosmosChangeFeed.META_LSN) == null)
                .sorted(Comparator.comparingLong((StoredObject obj) -> parseData(obj).get("_ts") instanceof Number ts
                                ? ts.longValue() : 0L)
                        .thenComparing(StoredObject::key))
                .forEach(obj -> unpositioned.put(obj.key(), obj));
        if (unpositioned.isEmpty()) {
            return live;
        }
        Map<String, StoredObject> stamped = withLsns(account, dbName, collName, unpositioned,
                key -> CosmosChangeFeed.OPERATION_CREATE);
        store.apply(StorageBatch.of(stamped, Set.of()));
        LOG.debugv("Assigned change feed positions to {0} existing items of {1}/{2}", unpositioned.size(), dbName,
                collName);
        return live.stream().map(obj -> stamped.getOrDefault(obj.key(), obj)).toList();
    }

    /**
     * The storage key of {@code document} in its container: its whole partition key, read from the document at each
     * of the container's paths ({@link #documentPartition}), and its {@code id}. A request's partition key header
     * must already match the document ({@link #partitionKeyFailure}), so it names the same key.
     *
     * @throws Refusal 400 when a partition key path holds an object or an array
     */
    private String documentKey(String account, String dbId, String collId, Map<String, Object> container,
                               Map<String, Object> document) {
        return docKey(account, dbId, collId, partitionSegment(documentPartition(document, container), container),
                String.valueOf(document.get("id")));
    }

    /**
     * The partition key header that names {@code document}'s partition, or {@code null} when the container declares
     * no partition key path.
     *
     * @throws Refusal 400 when a partition key path holds an object or an array
     */
    private static String documentPartition(Map<String, Object> document, Map<String, Object> container) {
        try {
            return CosmosQueryPartition.headerFor(document, container);
        } catch (IllegalArgumentException e) {
            throw new Refusal(400, "BadRequest", e.getMessage());
        }
    }

    /**
     * The partition segment of the storage keys of the partition {@code header} names
     * ({@link CosmosQueryPartition#storageSegment}). A container with no partition key path keeps all its items under
     * {@code "_"}, as it always has.
     *
     * @throws Refusal 400 when {@code header} is not a valid partition key for the container
     */
    private static String partitionSegment(String header, Map<String, Object> container) {
        if (!hasPartitionKeyPaths(container)) {
            return NO_PARTITION_SEGMENT;
        }
        try {
            return CosmosQueryPartition.storageSegment(header, container);
        } catch (IllegalArgumentException e) {
            throw new Refusal(400, "BadRequest", e.getMessage());
        }
    }

    private static boolean hasPartitionKeyPaths(Map<String, Object> container) {
        return container.get("partitionKey") instanceof Map<?, ?> definition
                && definition.get("paths") instanceof List<?> paths && !paths.isEmpty();
    }

    /**
     * Moves each item stored before floci-az kept the whole partition key to its key ({@link #documentKey}), once, as
     * the store loads ({@link StorageFactory#afterLoad}). Old keys held the partition key's first value alone, as a
     * string, and every item of a transactional batch sent without a partition key header under {@code "_"}; new
     * partition segments start with {@code '~'}, which base64url never holds, so an item still to move is one of a
     * container with partition key paths whose segment does not. Each container's items move in one batch, with
     * their change feed positions; where two old items are one item now (an id stored as both {@code 1} and
     * {@code 1.0}), the later write is kept. An item whose partition key path holds an object or an array, which no
     * key can hold, stays where it is. Running again finds nothing to move.
     */
    synchronized void rekeyLegacyDocuments() {
        Map<String, StoredObject> containers = new LinkedHashMap<>();
        for (StoredObject container : store.scan(CosmosHandler::isContainerKey)) {
            String account = container.key().substring(0, container.key().indexOf(K_COLL));
            String names = container.key().substring(account.length() + K_COLL.length());
            int bar = names.indexOf('|');
            if (bar > 0) {
                containers.put(account + K_DOC + names.substring(0, bar) + "|" + names.substring(bar + 1) + "|",
                        container);
            }
        }
        containers.forEach((prefix, container) -> {
            // A container whose id extends this one's past a '|' (c and c|child) shares its key prefix: its items
            // are not this container's.
            List<String> nested = containers.keySet().stream()
                    .filter(other -> !other.equals(prefix) && other.startsWith(prefix)).toList();
            rekeyLegacyDocuments(prefix, nested, parseData(container));
        });
    }

    private static boolean isContainerKey(String key) {
        int bar = key.indexOf('|');
        return bar > 0 && key.startsWith(K_COLL, bar);
    }

    /**
     * Moves the items of the container whose item keys start with {@code prefix}, leaving those under the
     * {@code nested} prefixes of other containers alone.
     */
    private void rekeyLegacyDocuments(String prefix, List<String> nested, Map<String, Object> container) {
        if (!hasPartitionKeyPaths(container)) {
            return;
        }
        Map<String, StoredObject> puts = new LinkedHashMap<>();
        Set<String> deletes = new LinkedHashSet<>();
        for (StoredObject object : store.scan(key -> key.startsWith(prefix)
                && !key.startsWith(CosmosQueryPartition.SEGMENT_MARKER, prefix.length())
                && nested.stream().noneMatch(key::startsWith))) {
            String id = object.key().substring(object.key().indexOf('|', prefix.length()) + 1);
            String segment;
            try {
                segment = CosmosQueryPartition.storageSegment(
                        CosmosQueryPartition.headerFor(parseData(object), container), container);
            } catch (IllegalArgumentException e) {
                LOG.warnv("Left Cosmos DB item {0} under its old storage key: {1}", object.key(), e.getMessage());
                continue;
            }
            String key = prefix + segment + "|" + id;
            StoredObject moved = new StoredObject(key, object.data(), object.metadata(), object.lastModified(),
                    object.etag());
            StoredObject held = puts.containsKey(key) ? puts.get(key) : store.get(key).orElse(null);
            if (held == null || isLaterWrite(moved, held)) {
                puts.put(key, moved);
            }
            deletes.add(object.key());
        }
        if (!deletes.isEmpty()) {
            store.apply(StorageBatch.of(puts, deletes));
            LOG.infov("Moved {0} Cosmos DB items under {1} to storage keys that hold their whole partition key",
                    deletes.size(), prefix);
        }
    }

    /**
     * Whether {@code copy} of an item was written after {@code held}: it has the later change feed position, or, for
     * items stored before positions existed (which have none), the same position and the later {@code _ts}, then
     * the later stored time ({@code _ts} counts whole seconds).
     */
    private boolean isLaterWrite(StoredObject copy, StoredObject held) {
        return Comparator.comparingLong(CosmosHandler::storedLsn)
                .thenComparingLong(object -> parseData(object).get("_ts") instanceof Number ts ? ts.longValue() : 0L)
                .thenComparing(StoredObject::lastModified, Comparator.nullsFirst(Comparator.naturalOrder()))
                .compare(copy, held) > 0;
    }

    /** The change feed position in an item's metadata, or -1 for an item stored before positions existed. */
    private static long storedLsn(StoredObject object) {
        String lsn = object.metadata() == null ? null : object.metadata().get(CosmosChangeFeed.META_LSN);
        return lsn == null ? -1L : parseLong(lsn);
    }

    /**
     * Writes {@code document} as a new item at {@code key}, or over {@code existing}, the live item there, with
     * fresh system properties; an item written over keeps its {@code _rid}, as a replace does.
     *
     * @return the item's new ETag
     * @throws Refusal 413 when the item is over {@link #MAX_ITEM_BYTES}
     */
    private String writeDocument(String account, String dbId, String collId, String key,
                                 Map<String, Object> document, Optional<StoredObject> existing) {
        Instant now = Instant.now();
        String etag = newEtag();
        stampSystemProperties(document, dbId, collId, itemRid(existing), now, etag);
        putDocument(account, dbId, collId, storedDocument(key, document, now, etag), existing.isEmpty());
        return etag;
    }

    /** The {@code _rid} of a write over {@code existing}: the item's own, or a new one for a new item. */
    private String itemRid(Optional<StoredObject> existing) {
        return existing.map(stored -> parseData(stored).get("_rid"))
                .map(String::valueOf)
                .orElseGet(() -> newRid(12));
    }

    /** Sets the system properties a create or replace gives an item. */
    private void stampSystemProperties(Map<String, Object> document, String dbId, String collId, String rid,
                                       Instant now, String etag) {
        document.put("_rid",         rid);
        document.put("_self",        "dbs/" + dbId + "/colls/" + collId + "/docs/" + document.get("id"));
        document.put("_etag",        quoted(etag));
        document.put("_ts",          now.getEpochSecond());
        document.put("_attachments", "attachments/");
    }

    /**
     * Azure's per-item limit: "Maximum size of an item: 2 MB (UTF-8 length of JSON representation)", from
     * <a href="https://learn.microsoft.com/en-us/azure/cosmos-db/concepts-limits">Azure Cosmos DB service quotas</a>,
     * "Per-item limits". Neither that page nor the status code page says whether a megabyte is 10^6 or 2^20 bytes,
     * or whether the system properties count; floci-az counts 2^20 bytes and the item as stored, system properties
     * included. The error code, and a transactional batch failing as a whole, follow the Python SDK's
     * {@code test_transactional_batch.py} ("batch too large": status 413, message starting "(RequestEntityTooLarge)").
     */
    static final int MAX_ITEM_BYTES = 2 * 1024 * 1024;
    /** Wire limit for non-atomic bulk requests ({@code x-ms-cosmos-batch-atomic: false}). */
    static final int MAX_BULK_BODY_BYTES = 16 * 1024 * 1024;
    /** Wire limit for query and query-plan request bodies. */
    static final int MAX_QUERY_BODY_BYTES = MAX_ITEM_BYTES;
    private static final int BODY_READ_BUFFER_BYTES = 8 * 1024;

    /**
     * An item serialised for storage.
     *
     * @throws Refusal 413, as <a href="https://learn.microsoft.com/en-us/rest/api/cosmos-db/http-status-codes-for-cosmosdb">
     *                 HTTP status codes for Azure Cosmos DB</a> describes, when it is over {@link #MAX_ITEM_BYTES}
     */
    private StoredObject storedDocument(String key, Map<String, Object> document, Instant now, String etag) {
        StoredObject stored = stored(key, document, now, etag);
        if (stored.data().length > MAX_ITEM_BYTES) {
            throw itemTooLarge();
        }
        return stored;
    }

    private static Refusal itemTooLarge() {
        return new Refusal(413, "RequestEntityTooLarge",
                "The document size in the request exceeded the allowable document size for a request. "
                + "The max allowable document size is 2 MB.");
    }

    private static Refusal requestBodyTooLarge(int maxBytes) {
        if (maxBytes == MAX_ITEM_BYTES) {
            return itemTooLarge();
        }
        return new Refusal(413, "RequestEntityTooLarge",
                "The request body size exceeded the allowable limit of " + maxBytes + " bytes.");
    }

    /** Writes one item stamped with its container's next LSN, and the new position, in one batch. */
    private void putDocument(String account, String dbId, String collId, StoredObject document, boolean created) {
        Map<String, StoredObject> puts = new LinkedHashMap<>();
        puts.put(document.key(), document);
        String operation = created ? CosmosChangeFeed.OPERATION_CREATE : CosmosChangeFeed.OPERATION_REPLACE;
        store.apply(StorageBatch.of(withLsns(account, dbId, collId, puts, key -> operation), Set.of()));
    }

    /**
     * Stamps each written item with the container's next LSN, in write order, and adds the container's new position
     * to the same batch, so a position is never handed out twice, even across a restart. {@code operationOf} names
     * the change feed operation of each written key.
     */
    private Map<String, StoredObject> withLsns(String account, String dbId, String collId,
                                               Map<String, StoredObject> puts, Function<String, String> operationOf) {
        if (puts.isEmpty()) {
            return puts;
        }
        long lsn = currentLsn(account, dbId, collId);
        Map<String, StoredObject> stamped = new LinkedHashMap<>();
        for (StoredObject document : puts.values()) {
            lsn++;
            String operation = operationOf.apply(document.key());
            stamped.put(document.key(), new StoredObject(document.key(), document.data(),
                    Map.of(CosmosChangeFeed.META_LSN, Long.toString(lsn), CosmosChangeFeed.META_OPERATION, operation),
                    document.lastModified(), document.etag()));
        }
        String key = lsnKey(account, dbId, collId);
        stamped.put(key, new StoredObject(key, Long.toString(lsn).getBytes(StandardCharsets.UTF_8), Map.of(),
                Instant.now(), Long.toString(lsn)));
        return stamped;
    }

    private long currentLsn(String account, String dbId, String collId) {
        return store.get(lsnKey(account, dbId, collId))
                .map(o -> parseLong(new String(o.data(), StandardCharsets.UTF_8)))
                .orElse(0L);
    }

    private static String lsnKey(String account, String dbId, String collId) {
        return account + K_LSN + dbId + "|" + collId;
    }

    private static long parseLong(String value) {
        if (value == null) return 0;
        try { return Long.parseLong(value.trim()); }
        catch (NumberFormatException e) { return 0; }
    }

    private synchronized Response listDocuments(AzureRequest req, String dbId, String collId) {
        Optional<StoredObject> collFound = store.get(collKey(req.accountName(), dbId, collId));
        if (collFound.isEmpty()) {
            return notFound(collId);
        }
        List<Map<String, Object>> items =
                liveDocuments(req.accountName(), dbId, collId, containerDefaultTtl(collFound));
        return listResponse("Documents", items, collRid(req.accountName(), dbId, collId));
    }

    private Response createDocument(AzureRequest req, String dbId, String collId) {
        synchronized (this) {
            if (store.get(collKey(req.accountName(), dbId, collId)).isEmpty()) {
                return notFound(collId);
            }
        }
        Map<String, Object> body = parseDocumentBody(req);
        synchronized (this) {
            Optional<StoredObject> collFound = store.get(collKey(req.accountName(), dbId, collId));
            if (collFound.isEmpty()) {
                return notFound(collId);
            }

            String id = body.containsKey("id") ? String.valueOf(body.get("id")) : UUID.randomUUID().toString();
            body.put("id", id);

            boolean upsert = "True".equalsIgnoreCase(req.headers().getHeaderString("x-ms-documentdb-is-upsert"));

            Map<String, Object> collMeta = parseData(collFound.get());
            Response partitionFailure = partitionKeyFailure(req, collMeta, body);
            if (partitionFailure != null) {
                return partitionFailure;
            }
            String docKey = documentKey(req.accountName(), dbId, collId, collMeta, body);
            Optional<StoredObject> existing = liveDoc(store.get(docKey), collMeta.get("defaultTtl"));

            Response conditionFailure = itemPreconditionFailure(req, existing.orElse(null));
            if (conditionFailure != null) {
                return conditionFailure;
            }

            if (!upsert && existing.isPresent()) {
                return errorResponse(409, "Conflict", "Document with id '" + id + "' already exists.");
            }

            String etag = writeDocument(req.accountName(), dbId, collId, docKey, body, existing);
            // An upsert that replaced an item answers 200, as a replace does.
            Response.Status status = existing.isPresent() ? Response.Status.OK : Response.Status.CREATED;
            // x-ms-alt-content-path = parent container path (required by the Java SDK's SessionContainer)
            return cosmosResponse(body, status, etag, "dbs/" + dbId + "/colls/" + collId);
        }
    }

    private synchronized Response getDocument(AzureRequest req, String dbId, String collId, String docId) {
        StoredObject obj = findDoc(req, dbId, collId, docId);
        if (obj == null) {
            return notFound(docId);
        }
        return cosmosResponse(parseData(obj), Response.Status.OK, obj.etag(), "dbs/" + dbId + "/colls/" + collId);
    }

    private Response replaceDocument(AzureRequest req, String dbId, String collId, String docId) {
        synchronized (this) {
            if (store.get(collKey(req.accountName(), dbId, collId)).isEmpty()) {
                return notFound(collId);
            }
        }
        Map<String, Object> body = parseDocumentBody(req);
        synchronized (this) {
            Optional<StoredObject> collFound = store.get(collKey(req.accountName(), dbId, collId));
            if (collFound.isEmpty()) {
                return notFound(collId);
            }

            body.put("id", docId);

            Map<String, Object> collMeta = parseData(collFound.get());
            Response partitionFailure = partitionKeyFailure(req, collMeta, body);
            if (partitionFailure != null) {
                return partitionFailure;
            }
            String docKey = documentKey(req.accountName(), dbId, collId, collMeta, body);

            Optional<StoredObject> existing = liveDoc(store.get(docKey), collMeta.get("defaultTtl"));
            if (existing.isEmpty()) {
                return notFound(docId);
            }

            Response conditionFailure = itemPreconditionFailure(req, existing.get());
            if (conditionFailure != null) {
                return conditionFailure;
            }

            Instant now  = Instant.now();
            String  etag = newEtag();

            stampSystemProperties(body, dbId, collId, itemRid(existing), now, etag);
            putDocument(req.accountName(), dbId, collId, storedDocument(docKey, body, now, etag), false);
            return cosmosResponse(body, Response.Status.OK, etag, "dbs/" + dbId + "/colls/" + collId);
        }
    }

    /**
     * PATCH /dbs/{db}/colls/{coll}/docs/{id}
     *
     * <p>Applies a list of partial-update operations to a stored document.
     * The request body must be {@code {"operations": [...]}}, where each
     * entry has at least {@code "op"} and {@code "path"} fields.</p>
     *
     * <p>Supported operations: {@code add}, {@code set}, {@code replace},
     * {@code remove}, {@code incr}, {@code move}.</p>
     */
    @SuppressWarnings("unchecked")
    private Response patchDocument(AzureRequest req, String dbId, String collId, String docId) {
        synchronized (this) {
            Response earlyFailure = patchTargetFailure(req, dbId, collId, docId);
            if (earlyFailure != null) {
                return earlyFailure;
            }
        }

        // The Cosmos DB PATCH body can arrive in two forms:
        //   1. {"operations": [...]}  (Java / Python SDKs)
        //   2. [{op, path, value}, ...] (Node SDK sends the array directly)
        PatchRequest patch = parsePatchBody(req);
        synchronized (this) {
            StoredObject obj = findDoc(req, dbId, collId, docId);
            if (obj == null) {
                return notFound(docId);
            }

            Response conditionFailure = itemPreconditionFailure(req, obj);
            if (conditionFailure != null) {
                return conditionFailure;
            }

            Optional<StoredObject> collFound = store.get(collKey(req.accountName(), dbId, collId));
            if (collFound.isEmpty()) {
                return notFound(collId);
            }
            Map<String, Object> doc = parseData(obj);
            Map<String, Object> collMeta = parseData(collFound.get());
            Response partitionFailure = partitionKeyFailure(req, collMeta, doc);
            if (partitionFailure != null) {
                return partitionFailure;
            }

            if (patch.condition() != null && !patch.condition().isBlank()
                    && queryEngine.execute("SELECT * " + patch.condition(), List.of(), List.of(doc)).count() == 0) {
                return errorResponse(412, "PreconditionFailed", "The patch filter predicate was not satisfied.");
            }
            String systemPath = systemPathViolation(patch.operations());
            if (systemPath != null) {
                return errorResponse(400, "BadRequest",
                        "The system property '" + systemPath + "' cannot be changed by a patch.");
            }
            applyPatchOperations(doc, patch.operations());
            if (!CosmosQueryPartition.samePartition(parseData(obj), doc, collMeta)) {
                return errorResponse(400, "BadRequest", "The partition key cannot be changed by a patch.");
            }

            Instant now  = Instant.now();
            String  etag = newEtag();
            doc.put("_etag", quoted(etag));
            doc.put("_ts",   now.getEpochSecond());

            putDocument(req.accountName(), dbId, collId, storedDocument(obj.key(), doc, now, etag), false);
            return cosmosResponse(doc, Response.Status.OK, etag,
                    "dbs/" + dbId + "/colls/" + collId);
        }
    }

    /** Checks patch target existence, conditional headers, and partition key match under the handler monitor. */
    private Response patchTargetFailure(AzureRequest req, String dbId, String collId, String docId) {
        StoredObject obj = findDoc(req, dbId, collId, docId);
        if (obj == null) {
            return notFound(docId);
        }
        Response conditionFailure = itemPreconditionFailure(req, obj);
        if (conditionFailure != null) {
            return conditionFailure;
        }
        Optional<StoredObject> collFound = store.get(collKey(req.accountName(), dbId, collId));
        if (collFound.isEmpty()) {
            return notFound(collId);
        }
        return partitionKeyFailure(req, parseData(collFound.get()), parseData(obj));
    }

    /**
     * Root segments Cosmos owns and a patch may not touch. Removing {@code _rid} in particular strands
     * the document: it is the query engine's sort tiebreak and continuation bookmark.
     */
    private static final Set<String> IMMUTABLE_PATCH_ROOTS =
            Set.of("_rid", "_self", "_etag", "_ts", "_attachments", "id");

    /**
     * The first system property an operation targets, or {@code null} when every operation stays on user
     * data. Checked before any operation runs so a rejected patch leaves the document untouched.
     */
    private String systemPathViolation(List<Map<String, Object>> operations) {
        for (Map<String, Object> op : operations) {
            String path = op.get("path") instanceof String value ? value : null;
            String root = path == null ? null : patchPathParts(path)[0];
            if (root != null && IMMUTABLE_PATCH_ROOTS.contains(root)) {
                return root;
            }
            String from = op.get("from") instanceof String value ? value : null;
            String fromRoot = from == null ? null : patchPathParts(from)[0];
            if (fromRoot != null && IMMUTABLE_PATCH_ROOTS.contains(fromRoot)) {
                return fromRoot;
            }
        }
        return null;
    }

    private void applyPatchOperations(Map<String, Object> doc, List<Map<String, Object>> operations) {
        for (Map<String, Object> op : operations) {
            String opType = op.get("op") instanceof String value ? value.toLowerCase() : "";
            String path = op.get("path") instanceof String value ? value : null;
            if (path == null) {
                LOG.warnf("PATCH op '%s' missing 'path' — skipping", opType);
                continue;
            }

            switch (opType) {
                case "add", "set", "replace" -> patchSet(doc, path, op.get("value"));
                case "remove" -> patchRemove(doc, path);
                case "incr" -> patchIncr(doc, path, op.get("value"));
                case "move" -> {
                    String from = op.get("from") instanceof String value ? value : null;
                    if (from != null) {
                        Object moved = patchGet(doc, from);
                        patchRemove(doc, from);
                        patchSet(doc, path, moved);
                    }
                }
                default -> LOG.warnf("Unknown PATCH op '%s' — skipping", opType);
            }
        }
    }

    /** Set (or create) the field at {@code /a/b/…} to {@code value}. */
    private void patchSet(Map<String, Object> doc, String path, Object value) {
        String[] parts = patchPathParts(path);
        Map<String, Object> target = patchNavigate(doc, parts, true);
        if (target != null) target.put(parts[parts.length - 1], value);
    }

    /** Remove the field at {@code /a/b/…}. */
    private void patchRemove(Map<String, Object> doc, String path) {
        String[] parts = patchPathParts(path);
        if (parts.length == 1) { doc.remove(parts[0]); return; }
        Map<String, Object> target = patchNavigate(doc, parts, false);
        if (target != null) target.remove(parts[parts.length - 1]);
    }

    /** Increment the numeric field at {@code path} by {@code delta}. */
    private void patchIncr(Map<String, Object> doc, String path, Object delta) {
        String[] parts = patchPathParts(path);
        Map<String, Object> target = patchNavigate(doc, parts, true);
        if (target == null) return;
        String key     = parts[parts.length - 1];
        double current = toDouble(target.getOrDefault(key, 0));
        double result  = current + toDouble(delta);
        if (isWholeNum(result)) {
            target.put(key, (long) result);
        } else {
            target.put(key, result);
        }
    }

    /** Read the field at {@code path} (used by {@code move}). */
    private Object patchGet(Map<String, Object> doc, String path) {
        String[] parts = patchPathParts(path);
        Map<String, Object> target = patchNavigate(doc, parts, false);
        return target != null ? target.get(parts[parts.length - 1]) : null;
    }

    /** Split a JSON-Pointer-style path ({@code /a/b/c}) into segments. */
    private String[] patchPathParts(String path) {
        if (path.startsWith("/")) path = path.substring(1);
        return path.split("/");
    }

    /**
     * Navigate to the parent map of the last segment.
     *
     * @param create when {@code true}, missing intermediate maps are created.
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> patchNavigate(Map<String, Object> doc, String[] parts, boolean create) {
        Map<String, Object> current = doc;
        for (int i = 0; i < parts.length - 1; i++) {
            Object next = current.get(parts[i]);
            if (next instanceof Map<?, ?> m) {
                current = (Map<String, Object>) m;
            } else if (create) {
                Map<String, Object> child = new LinkedHashMap<>();
                current.put(parts[i], child);
                current = child;
            } else {
                return null;
            }
        }
        return current;
    }

    private double toDouble(Object val) {
        if (val instanceof Number n) return n.doubleValue();
        try { return Double.parseDouble(String.valueOf(val)); }
        catch (NumberFormatException e) { return 0; }
    }

    private boolean isWholeNum(double d) {
        return !Double.isInfinite(d) && !Double.isNaN(d) && d == Math.floor(d);
    }

    private synchronized Response deleteDocument(AzureRequest req, String dbId, String collId, String docId) {
        StoredObject obj = findDoc(req, dbId, collId, docId);
        if (obj == null) return notFound(docId);

        Response conditionFailure = itemPreconditionFailure(req, obj);
        if (conditionFailure != null) return conditionFailure;

        store.delete(obj.key());
        return Response.noContent().build();
    }

    // -----------------------------------------------------------------------
    // Server-side scripts  (/dbs/{db}/colls/{coll}/{sprocs|triggers|udfs}[/{id}])
    // -----------------------------------------------------------------------

    private static final Set<String> TRIGGER_TYPES = Set.of("pre", "post");
    private static final Set<String> TRIGGER_OPERATIONS = Set.of("all", "create", "update", "delete", "replace");

    private synchronized Response routeScripts(AzureRequest req, String[] segs, String dbId, String collId,
                                               CosmosScriptKind kind) {
        String m = req.method().toUpperCase();
        boolean query = "True".equalsIgnoreCase(req.headers().getHeaderString("x-ms-documentdb-isquery"))
                || "application/query+json".equalsIgnoreCase(req.headers().getHeaderString("Content-Type"));

        if (segs.length == 5) {
            return switch (m) {
                case "GET"  -> listScripts(req, dbId, collId, kind);
                case "POST" -> query ? queryScripts(req, dbId, collId, kind) : createScript(req, dbId, collId, kind);
                default     -> notImplemented();
            };
        }

        String scriptId = segs[5];
        if (segs.length == 6) {
            return switch (m) {
                case "GET"    -> getScript(req, dbId, collId, kind, scriptId);
                case "PUT"    -> replaceScript(req, dbId, collId, kind, scriptId);
                case "DELETE" -> deleteScript(req, dbId, collId, kind, scriptId);
                case "POST"   -> kind == CosmosScriptKind.STORED_PROCEDURE
                        ? executeStoredProcedure(req, dbId, collId, scriptId)
                        : notImplemented();
                default       -> notImplemented();
            };
        }
        return notImplemented();
    }

    private Response listScripts(AzureRequest req, String dbId, String collId, CosmosScriptKind kind) {
        if (store.get(collKey(req.accountName(), dbId, collId)).isEmpty()) return notFound(collId);
        return scriptPage(req, dbId, collId, kind, "SELECT * FROM root r", List.of());
    }

    private Response queryScripts(AzureRequest req, String dbId, String collId, CosmosScriptKind kind) {
        if (store.get(collKey(req.accountName(), dbId, collId)).isEmpty()) return notFound(collId);

        Map<String, Object> body = parseBody(req);
        String sql = body.get("query") instanceof String value ? value : "SELECT * FROM root r";
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> params = body.get("parameters") instanceof List<?> l
                ? (List<Map<String, Object>>) l : List.of();

        return scriptPage(req, dbId, collId, kind, sql, params);
    }

    /**
     * One page of a script feed or query, honouring {@code x-ms-max-item-count} and
     * {@code x-ms-continuation} the way document queries do. The continuation scope names the script
     * kind, so a token issued for one feed cannot resume another.
     */
    private Response scriptPage(AzureRequest req, String dbId, String collId, CosmosScriptKind kind,
                                String sql, List<Map<String, Object>> params) {
        String rid = collRid(req.accountName(), dbId, collId);
        final CosmosQueryEngine.QueryPage page;
        final String scope;
        try {
            CosmosQueryEngine.ParsedQuery parsed = queryEngine.prepare(sql, params);
            scope = continuationScope(req, dbId, collId + "/" + kind.segment(), Map.of("_rid", rid), sql, params);
            CosmosQueryEngine.QueryContinuation continuation =
                    decodeContinuationToken(req.headers().getHeaderString("x-ms-continuation"), scope);
            if (continuation != null && continuation.rid() != null
                    && continuation.orderValues().size() != parsed.orderBy().size()) {
                throw new IllegalArgumentException("Continuation does not match query ordering");
            }
            page = queryEngine.executePage(parsed, scripts(req.accountName(), dbId, collId, kind), continuation,
                    parseMaxItemCount(req.headers().getHeaderString("x-ms-max-item-count")));
        } catch (RuntimeException e) {
            LOG.debugf(e, "Query over %s of %s/%s rejected: %s", kind.segment(), dbId, collId, sql);
            return errorResponse(400, "BadRequest", "The query could not be executed: " + e.getMessage());
        }
        return listResponse(kind.feedKey(), page.result().items(), rid,
                encodeContinuationToken(page.continuation(), scope));
    }

    private List<Map<String, Object>> scripts(String account, String dbId, String collId, CosmosScriptKind kind) {
        String prefix = scriptPrefix(account, dbId, collId, kind);
        return store.scan(k -> k.startsWith(prefix)).stream().map(this::parseData).collect(Collectors.toList());
    }

    private Response createScript(AzureRequest req, String dbId, String collId, CosmosScriptKind kind) {
        if (store.get(collKey(req.accountName(), dbId, collId)).isEmpty()) return notFound(collId);

        Map<String, Object> body = parseBody(req);
        if (!(body.get("id") instanceof String id) || id.isBlank()) {
            return errorResponse(400, "BadRequest", "'id' is required.");
        }
        Response invalid = invalidScript(kind, body);
        if (invalid != null) return invalid;

        String key = scriptKey(req.accountName(), dbId, collId, kind, id);
        if (store.get(key).isPresent()) {
            return errorResponse(409, "Conflict",
                    "Resource with specified id or name already exists. ActivityId: " + UUID.randomUUID());
        }

        Instant now  = Instant.now();
        String  etag = newEtag();
        Map<String, Object> script = scriptResource(kind, body, id,
                scriptRid(collRid(req.accountName(), dbId, collId), kind), dbId, collId, now, etag);
        store.put(key, stored(key, script, now, etag));
        return cosmosResponse(script, Response.Status.CREATED, etag, "dbs/" + dbId + "/colls/" + collId);
    }

    private Response getScript(AzureRequest req, String dbId, String collId, CosmosScriptKind kind, String id) {
        Optional<StoredObject> found = store.get(scriptKey(req.accountName(), dbId, collId, kind, id));
        if (found.isEmpty()) return notFound(id);
        return cosmosResponse(parseData(found.get()), Response.Status.OK, found.get().etag(),
                "dbs/" + dbId + "/colls/" + collId);
    }

    private Response replaceScript(AzureRequest req, String dbId, String collId, CosmosScriptKind kind, String id) {
        String key = scriptKey(req.accountName(), dbId, collId, kind, id);
        Optional<StoredObject> found = store.get(key);
        if (found.isEmpty()) return notFound(id);

        Response conditionFailure = itemPreconditionFailure(req, found.get());
        if (conditionFailure != null) return conditionFailure;

        Map<String, Object> body = parseBody(req);
        if (!(body.get("id") instanceof String bodyId) || bodyId.isBlank()) {
            return errorResponse(400, "BadRequest", "'id' is required.");
        }
        if (!id.equals(bodyId)) {
            return errorResponse(400, "BadRequest",
                    "The 'id' in the request body does not match the " + kind.displayName() + " being replaced.");
        }
        Response invalid = invalidScript(kind, body);
        if (invalid != null) return invalid;

        Instant now  = Instant.now();
        String  etag = newEtag();
        Object  rid  = parseData(found.get()).get("_rid");
        Map<String, Object> script = scriptResource(kind, body, id, String.valueOf(rid), dbId, collId, now, etag);
        store.put(key, stored(key, script, now, etag));
        return cosmosResponse(script, Response.Status.OK, etag, "dbs/" + dbId + "/colls/" + collId);
    }

    private Response deleteScript(AzureRequest req, String dbId, String collId, CosmosScriptKind kind, String id) {
        String key = scriptKey(req.accountName(), dbId, collId, kind, id);
        Optional<StoredObject> found = store.get(key);
        if (found.isEmpty()) return notFound(id);

        Response conditionFailure = itemPreconditionFailure(req, found.get());
        if (conditionFailure != null) return conditionFailure;

        store.delete(key);
        return Response.noContent().build();
    }

    /**
     * Stored procedures are stored but never run: floci-az has no JavaScript runtime. An execution
     * of a stored procedure that exists fails in the Cosmos error envelope, with a 501 that no SDK
     * retries as a write; one that does not exist is a 404, as on Azure.
     */
    private Response executeStoredProcedure(AzureRequest req, String dbId, String collId, String id) {
        if (store.get(scriptKey(req.accountName(), dbId, collId, CosmosScriptKind.STORED_PROCEDURE, id)).isEmpty()) {
            return notFound(id);
        }
        return errorResponse(501, "NotImplemented",
                "Executing stored procedure '" + id + "' is not supported: the floci-az Cosmos DB emulator "
                        + "stores stored procedures, triggers and user defined functions but does not run them.");
    }

    private Response invalidScript(CosmosScriptKind kind, Map<String, Object> body) {
        if (!(body.get("body") instanceof String)) {
            return errorResponse(400, "BadRequest", "'body' is required.");
        }
        if (kind != CosmosScriptKind.TRIGGER) return null;
        if (!(body.get("triggerType") instanceof String type)
                || !TRIGGER_TYPES.contains(type.toLowerCase())) {
            return errorResponse(400, "BadRequest", "'triggerType' must be one of Pre or Post.");
        }
        if (!(body.get("triggerOperation") instanceof String operation)
                || !TRIGGER_OPERATIONS.contains(operation.toLowerCase())) {
            return errorResponse(400, "BadRequest",
                    "'triggerOperation' must be one of All, Create, Update, Delete or Replace.");
        }
        return null;
    }

    private Map<String, Object> scriptResource(CosmosScriptKind kind, Map<String, Object> body, String id,
                                               String rid, String dbId, String collId, Instant now, String etag) {
        Map<String, Object> script = new LinkedHashMap<>();
        script.put("body", body.get("body"));
        script.put("id",   id);
        if (kind == CosmosScriptKind.TRIGGER) {
            script.put("triggerOperation", body.get("triggerOperation"));
            script.put("triggerType",      body.get("triggerType"));
        }
        script.put("_rid",  rid);
        script.put("_ts",   now.getEpochSecond());
        script.put("_self", "dbs/" + dbId + "/colls/" + collId + "/" + kind.segment() + "/" + id + "/");
        script.put("_etag", quoted(etag));
        return script;
    }

    /**
     * A 16-byte collection child {@code _rid}: the container's 8 bytes, then 8 random bytes whose last
     * byte carries the script kind in its upper nibble, as {@code ResourceId.tryParse} in the Java SDK reads it.
     */
    private String scriptRid(String collRid, CosmosScriptKind kind) {
        byte[] b = new byte[16];
        new Random().nextBytes(b);
        if (collRid != null && !collRid.isBlank()) {
            byte[] parent = Base64.getDecoder().decode(collRid.replace('-', '/'));
            System.arraycopy(parent, 0, b, 0, Math.min(parent.length, 8));
        }
        b[15] = (byte) ((kind.ridTypeNibble() << 4) | (b[15] & 0x0F));
        return Base64.getEncoder().encodeToString(b).replace('/', '-');
    }

    // -----------------------------------------------------------------------
    // Transactional Batch  (POST /dbs/{db}/colls/{coll}/docs  x-ms-cosmos-is-batch-request: true)
    // -----------------------------------------------------------------------

    /**
     * Execute a transactional batch request.
     *
     * <p>The request body is a JSON array or the RecordIO/HybridRow payload used by the
     * .NET SDK. Each operation has at minimum
     * {@code "operationType"} and, depending on the type, {@code "id"} and/or
     * {@code "resourceBody"}.</p>
     *
     * <p>The response is a JSON array of result objects, one per operation, each
     * containing {@code "statusCode"}, {@code "requestCharge"}, and optionally
     * {@code "eTag"} and {@code "resourceBody"}.</p>
     *
     * <p>Supported operation types: {@code Create}, {@code Upsert}, {@code Read},
     * {@code Replace}, {@code Patch}, {@code Delete}.</p>
     */
    @SuppressWarnings("unchecked")
    private Response executeBatch(AzureRequest req, String dbId, String collId) {
        // A transactional batch works in the one logical partition the header names: without it, a container with
        // partition key paths refuses the batch. A bulk request (the SDKs' executeBulkOperations and
        // AllowBulkExecution) is not atomic: it sends no header, and each operation names its own partition.
        boolean atomic = !"false".equalsIgnoreCase(req.headers().getHeaderString("x-ms-cosmos-batch-atomic"));
        String partition = partitionKeyHeader(req);
        synchronized (this) {
            Optional<StoredObject> collFound = store.get(collKey(req.accountName(), dbId, collId));
            if (collFound.isEmpty()) {
                return notFound(collId);
            }
            if (atomic) {
                partitionSegment(partition, parseData(collFound.get()));
            }
        }

        int maxBytes = atomic ? MAX_ITEM_BYTES : MAX_BULK_BODY_BYTES;
        List<Map<String, Object>> operations;
        boolean hybridRow;
        try {
            byte[] raw = readBoundedBytes(req, maxBytes);
            hybridRow = CosmosHybridRowBatchCodec.isHybridRow(raw);
            operations = hybridRow
                    ? CosmosHybridRowBatchCodec.decodeOperations(raw)
                    : MAPPER.readValue(raw, new TypeReference<>() {});
        } catch (JacksonException | IOException e) {
            return errorResponse(400, "BadRequest", "Invalid batch request body.");
        }
        if (operations == null) {
            return errorResponse(400, "BadRequest", "Invalid batch request body.");
        }

        List<Map<String, Object>> results;
        synchronized (this) {
            Optional<StoredObject> collFound = store.get(collKey(req.accountName(), dbId, collId));
            if (collFound.isEmpty()) {
                return notFound(collId);
            }

            Object defaultTtl = containerDefaultTtl(collFound);
            Map<String, Object> collMeta = parseData(collFound.get());
            String pkEnc = atomic ? partitionSegment(partition, collMeta) : null;

            results = atomic
                    ? runBatchOperations(req.accountName(), dbId, collId, collMeta, defaultTtl, partition, pkEnc,
                            operations)
                    : runBulkOperations(req, dbId, collId, collMeta, defaultTtl, partition, operations);
        }
        boolean failed = results.stream().anyMatch(result -> ((Number) result.get("statusCode")).intValue() >= 400);

        try {
            Object responseBody = hybridRow
                    ? CosmosHybridRowBatchCodec.encodeResults(results)
                    : MAPPER.writeValueAsString(results);
            String contentType = hybridRow ? "application/octet-stream" : "application/json";
            int status = failed ? 207 : 200;
            return Response.status(status).entity(responseBody).type(contentType)
                    .header("x-ms-request-charge",  String.valueOf(results.size()))
                    .header("x-ms-session-token",   "0:0#1")
                    .header("x-ms-activity-id",     UUID.randomUUID().toString())
                    .header("x-ms-version",         "2018-12-31")
                    .build();
        } catch (JacksonException | IOException e) {
            return Response.serverError().build();
        }
    }

    /**
     * Runs {@code operations} as one transactional batch in the partition whose segment is {@code pkEnc}
     * ({@code partition} names it): when one fails, the others answer 424 and nothing is written.
     *
     * @return one result for each operation
     */
    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> runBatchOperations(String account, String dbId, String collId,
            Map<String, Object> collMeta, Object defaultTtl, String partition, String pkEnc,
            List<Map<String, Object>> operations) {
        String partitionPrefix = docKey(account, dbId, collId, pkEnc, "");
        Map<String, StoredObject> original = store.scan(k -> k.startsWith(partitionPrefix)).stream()
                .collect(Collectors.toMap(StoredObject::key, object -> object,
                        (left, right) -> left, LinkedHashMap::new));
        // Ordered by last write, so the change feed stamps the batch's writes in operation order.
        Map<String, StoredObject> staged = new WriteOrderedMap<>(original);

        List<Map<String, Object>> results = new ArrayList<>();
        boolean failed = false;
        // The change feed operation of each item's last write in this batch: a delete then a create is a create.
        Map<String, String> lastWriteOperation = new HashMap<>();
        for (Map<String, Object> op : operations) {
            String opType = op.get("operationType") instanceof String t ? t : "";
            String docId  = op.get("id") instanceof String s ? s : null;
            Map<String, Object> body = storedBatchBody(opType, docId, op.get("resourceBody") instanceof Map<?, ?> m
                    ? (Map<String, Object>) m : null);
            String ifMatch = op.get("ifMatch") instanceof String value ? value : null;
            String ifNoneMatch = op.get("ifNoneMatch") instanceof String value ? value : null;
            String targetId = docId != null ? docId
                    : body != null && body.get("id") != null ? String.valueOf(body.get("id")) : null;
            String targetKey = targetId == null ? null : docKey(account, dbId, collId, pkEnc, targetId);
            // An expired item counts as absent, as it does for the write itself: upserting it creates a new item.
            boolean targetExisted = targetKey != null && liveBatchDocument(staged, targetKey, defaultTtl).isPresent();

            StoredObject beforeWrite = staged.get(docKey(account, dbId, collId, pkEnc, docId));
            boolean partitionMismatch = body != null && Set.of("Create", "Upsert", "Replace").contains(opType)
                    && partitionKeyFailure(partition, collMeta, body) != null;
            // An item over the size limit throws a Refusal that refuses the whole request (routeDocs answers it):
            // Azure answers such a batch with 413 RequestEntityTooLarge, not a 207 with a failed operation. Nothing
            // staged so far is written.
            Map<String, Object> result = partitionMismatch ? batchResultError(400) : switch (opType) {
                case "Create"  -> batchCreate(staged, account, dbId, collId, pkEnc, body, false,
                        defaultTtl, ifMatch, ifNoneMatch);
                case "Upsert"  -> batchCreate(staged, account, dbId, collId, pkEnc, body, true,
                        defaultTtl, ifMatch, ifNoneMatch);
                case "Read"    -> batchRead(staged, account, dbId, collId, pkEnc, docId, defaultTtl);
                case "Replace" -> batchReplace(staged, account, dbId, collId, pkEnc, docId, body,
                        defaultTtl, ifMatch, ifNoneMatch);
                case "Patch"   -> batchPatch(staged, account, dbId, collId, pkEnc, docId, body,
                        defaultTtl, ifMatch, ifNoneMatch);
                case "Delete"  -> batchDelete(staged, account, dbId, collId, pkEnc, docId,
                        defaultTtl, ifMatch, ifNoneMatch);
                default        -> batchResultError(400);
            };
            // Patches must preserve the partition even when the request omits its partition header.
            if (((Number) result.get("statusCode")).intValue() < 400
                    && "Patch".equals(opType)) {
                Map<String, Object> written = (Map<String, Object>) result.get("resourceBody");
                if (partitionKeyFailure(partition, collMeta, written) != null
                        || (beforeWrite != null && !CosmosQueryPartition.samePartition(
                                parseData(beforeWrite), written, collMeta))) {
                    result = batchResultError(400);
                }
            }
            results.add(result);
            if (targetKey != null && ((Number) result.get("statusCode")).intValue() < 400) {
                switch (opType) {
                    case "Create" -> lastWriteOperation.put(targetKey, CosmosChangeFeed.OPERATION_CREATE);
                    case "Upsert" -> lastWriteOperation.put(targetKey, targetExisted
                            ? CosmosChangeFeed.OPERATION_REPLACE : CosmosChangeFeed.OPERATION_CREATE);
                    case "Replace", "Patch" -> lastWriteOperation.put(targetKey, CosmosChangeFeed.OPERATION_REPLACE);
                    case "Delete" -> lastWriteOperation.remove(targetKey);
                    default -> { }
                }
            }

            if (((Number) result.get("statusCode")).intValue() >= 400) {
                for (int previous = 0; previous < results.size() - 1; previous++) {
                    results.set(previous, batchResultError(424));
                }
                while (results.size() < operations.size()) {
                    results.add(batchResultError(424));
                }
                failed = true;
                break;
            }
        }

        if (!failed) {
            Set<String> deletes = original.keySet().stream()
                    .filter(key -> !staged.containsKey(key))
                    .collect(Collectors.toCollection(LinkedHashSet::new));
            Map<String, StoredObject> puts = staged.entrySet().stream()
                    .filter(entry -> !entry.getValue().equals(original.get(entry.getKey())))
                    .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue,
                            (left, right) -> left, LinkedHashMap::new));
            store.apply(StorageBatch.of(withLsns(account, dbId, collId, puts,
                    key -> lastWriteOperation.getOrDefault(key, original.containsKey(key)
                            ? CosmosChangeFeed.OPERATION_REPLACE : CosmosChangeFeed.OPERATION_CREATE)),
                    deletes));
        }
        return results;
    }

    /**
     * Runs the operations of a bulk request, each on its own, in its own partition: the header's, or else the one
     * its {@code partitionKey} names. One that fails does not undo the others; unless the request asks to continue
     * on an error ({@code x-ms-cosmos-batch-continue-on-error}, as the SDKs' bulk requests do), the operations after
     * it answer 424.
     *
     * @return one result for each operation
     */
    private List<Map<String, Object>> runBulkOperations(AzureRequest req, String dbId, String collId,
            Map<String, Object> collMeta, Object defaultTtl, String partition, List<Map<String, Object>> operations) {
        boolean continueOnError = "true".equalsIgnoreCase(
                req.headers().getHeaderString("x-ms-cosmos-batch-continue-on-error"));
        List<Map<String, Object>> results = new ArrayList<>();
        boolean stopped = false;
        for (Map<String, Object> operation : operations) {
            if (stopped) {
                results.add(batchResultError(424));
                continue;
            }
            String operationPartition = partition != null ? partition : operationPartition(operation);
            Map<String, Object> result;
            try {
                result = runBatchOperations(req.accountName(), dbId, collId, collMeta, defaultTtl, operationPartition,
                        partitionSegment(operationPartition, collMeta), List.of(operation)).getFirst();
            } catch (Refusal refusal) {
                result = batchResultError(refusal.status());
            }
            results.add(result);
            stopped = !continueOnError && ((Number) result.get("statusCode")).intValue() >= 400;
        }
        return results;
    }

    /** The partition key a bulk operation names, as a partition key header: the SDKs send it as JSON text. */
    private static String operationPartition(Map<String, Object> operation) {
        return operation.get("partitionKey") instanceof String partitionKey ? partitionKey : null;
    }

    /**
     * The document a batch write stores, with the id it is stored under: a create or upsert keeps its id as a string,
     * or gets a new one; a replace takes the operation's id. The partition is checked against this document, not the
     * body as sent, so a container partitioned on {@code /id} files the item under the partition it is stored with.
     * Any other operation's body is returned as it is.
     */
    private static Map<String, Object> storedBatchBody(String opType, String docId, Map<String, Object> body) {
        if (body == null) {
            return null;
        }
        Map<String, Object> stored = new LinkedHashMap<>(body);
        switch (opType) {
            case "Create", "Upsert" -> stored.put("id", body.containsKey("id")
                    ? String.valueOf(body.get("id")) : UUID.randomUUID().toString());
            case "Replace" -> {
                if (docId == null) {
                    return body;
                }
                stored.put("id", docId);
            }
            default -> {
                return body;
            }
        }
        return stored;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> batchCreate(Map<String, StoredObject> documents,
            String account, String dbId, String collId,
            String pkEnc, Map<String, Object> body, boolean upsert,
            Object defaultTtl, String ifMatch, String ifNoneMatch) {
        if (body == null) return batchResultError(400);

        body = new LinkedHashMap<>(body);
        String id = body.containsKey("id") ? String.valueOf(body.get("id")) : UUID.randomUUID().toString();
        body.put("id", id);

        String key = docKey(account, dbId, collId, pkEnc, id);
        Optional<StoredObject> existing = liveBatchDocument(documents, key, defaultTtl);
        boolean existed = existing.isPresent();
        if (itemPreconditionFailed(ifMatch, ifNoneMatch, existing.orElse(null))) {
            return batchResultError(412);
        }
        if (!upsert && existed) return batchResultError(409);

        Instant now  = Instant.now();
        String  etag = newEtag();

        stampSystemProperties(body, dbId, collId, itemRid(existing), now, etag);
        documents.put(key, storedDocument(key, body, now, etag));
        return batchResultOk(upsert && existed ? 200 : 201, etag, body);
    }

    private Map<String, Object> batchRead(Map<String, StoredObject> documents,
            String account, String dbId, String collId,
            String pkEnc, String docId, Object defaultTtl) {
        if (docId == null) return batchResultError(400);

        String key = docKey(account, dbId, collId, pkEnc, docId);
        Optional<StoredObject> found = liveBatchDocument(documents, key, defaultTtl);
        if (found.isEmpty()) return batchResultError(404);

        Map<String, Object> doc = parseData(found.get());
        return batchResultOk(200, found.get().etag(), doc);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> batchReplace(Map<String, StoredObject> documents,
            String account, String dbId, String collId,
            String pkEnc, String docId, Map<String, Object> body,
            Object defaultTtl, String ifMatch, String ifNoneMatch) {
        if (docId == null || body == null) return batchResultError(400);

        String key = docKey(account, dbId, collId, pkEnc, docId);
        Optional<StoredObject> found = liveBatchDocument(documents, key, defaultTtl);
        if (found.isEmpty()) return batchResultError(404);
        if (itemPreconditionFailed(ifMatch, ifNoneMatch, found.get())) return batchResultError(412);

        body = new LinkedHashMap<>(body);
        body.put("id", docId);

        Instant now  = Instant.now();
        String  etag = newEtag();

        stampSystemProperties(body, dbId, collId, itemRid(found), now, etag);
        documents.put(key, storedDocument(key, body, now, etag));
        return batchResultOk(200, etag, body);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> batchPatch(Map<String, StoredObject> documents,
            String account, String dbId, String collId,
            String pkEnc, String docId, Map<String, Object> body,
            Object defaultTtl, String ifMatch, String ifNoneMatch) {
        if (docId == null || body == null) return batchResultError(400);

        String key = docKey(account, dbId, collId, pkEnc, docId);
        Optional<StoredObject> found = liveBatchDocument(documents, key, defaultTtl);
        if (found.isEmpty()) return batchResultError(404);
        if (itemPreconditionFailed(ifMatch, ifNoneMatch, found.get())) return batchResultError(412);
        if (!(body.get("operations") instanceof List<?> rawOperations)) return batchResultError(400);

        List<Map<String, Object>> operations = new ArrayList<>(rawOperations.size());
        for (Object rawOperation : rawOperations) {
            if (!(rawOperation instanceof Map<?, ?> operation)) return batchResultError(400);
            operations.add((Map<String, Object>) operation);
        }
        Map<String, Object> document = parseData(found.get());
        String filterPredicate = body.get("condition") instanceof String value ? value : null;
        if (filterPredicate != null && !filterPredicate.isBlank()
                && queryEngine.execute("SELECT * " + filterPredicate, List.of(), List.of(document)).count() == 0) {
            return batchResultError(412);
        }
        if (systemPathViolation(operations) != null) {
            return batchResultError(400);
        }
        applyPatchOperations(document, operations);

        Instant now = Instant.now();
        String etag = newEtag();
        document.put("_etag", quoted(etag));
        document.put("_ts", now.getEpochSecond());
        documents.put(key, storedDocument(key, document, now, etag));
        return batchResultOk(200, etag, document);
    }

    private Map<String, Object> batchDelete(Map<String, StoredObject> documents,
            String account, String dbId, String collId,
            String pkEnc, String docId, Object defaultTtl, String ifMatch, String ifNoneMatch) {
        if (docId == null) return batchResultError(400);

        String key = docKey(account, dbId, collId, pkEnc, docId);
        Optional<StoredObject> found = liveBatchDocument(documents, key, defaultTtl);
        if (found.isEmpty()) return batchResultError(404);
        if (itemPreconditionFailed(ifMatch, ifNoneMatch, found.get())) return batchResultError(412);

        documents.remove(key);
        return batchResultOk(204, null, null);
    }

    private Optional<StoredObject> liveBatchDocument(Map<String, StoredObject> documents,
            String key, Object defaultTtl) {
        return liveDoc(Optional.ofNullable(documents.get(key)), defaultTtl);
    }

    private Response itemPreconditionFailure(AzureRequest req, StoredObject existing) {
        String ifMatch = req.headers().getHeaderString("If-Match");
        String ifNoneMatch = req.headers().getHeaderString("If-None-Match");
        if (!itemPreconditionFailed(ifMatch, ifNoneMatch, existing)) return null;
        return errorResponse(412, "PreconditionFailed",
                "The condition specified using HTTP conditional header(s) is not met.");
    }

    private boolean itemPreconditionFailed(String ifMatch, String ifNoneMatch, StoredObject existing) {
        if (ifMatch != null && !etagMatches(ifMatch, existing)) return true;
        return ifNoneMatch != null && etagMatches(ifNoneMatch, existing);
    }

    private boolean etagMatches(String condition, StoredObject existing) {
        if (existing == null) return false;
        String value = condition.trim();
        if ("*".equals(value)) return true;
        if (value.startsWith("W/")) value = value.substring(2).trim();
        if (value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
            value = value.substring(1, value.length() - 1);
        }
        return value.equals(existing.etag());
    }

    private Map<String, Object> batchResultOk(int statusCode, String etag, Map<String, Object> resourceBody) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("statusCode",    statusCode);
        r.put("subStatusCode", 0);
        r.put("requestCharge", 1.0);
        if (etag != null)          r.put("eTag",         quoted(etag));
        if (resourceBody != null)  r.put("resourceBody", resourceBody);
        return r;
    }

    private Map<String, Object> batchResultError(int statusCode) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("statusCode",    statusCode);
        r.put("subStatusCode", 0);
        r.put("requestCharge", 1.0);
        return r;
    }

    // -----------------------------------------------------------------------
    // Queries
    // -----------------------------------------------------------------------

    private Response queryDocuments(AzureRequest req, String dbId, String collId) {
        synchronized (this) {
            if (store.get(collKey(req.accountName(), dbId, collId)).isEmpty()) {
                return notFound(collId);
            }
        }
        Map<String, Object> body = parseQueryBody(req);
        synchronized (this) {
            Optional<StoredObject> collFound = store.get(collKey(req.accountName(), dbId, collId));
            if (collFound.isEmpty()) {
                return notFound(collId);
            }

            String sql = (String) body.getOrDefault("query", "SELECT * FROM c");

            @SuppressWarnings("unchecked")
            List<Map<String, Object>> params = body.get("parameters") instanceof List<?> l
                    ? (List<Map<String, Object>>) l : List.of();

            CosmosQueryEngine.ParsedQuery parsed = queryEngine.prepare(sql, params);

            // Azure parity: an ORDER BY over two or more properties is only served
            // when the container has a matching composite index; otherwise the
            // service rejects the query with 400 (error code SC2104).
            if (!servesOrderBy(parseData(collFound.get()), parsed)) {
                return errorResponse(400, "BadRequest", ORDER_BY_WITHOUT_INDEX);
            }

            List<Map<String, Object>> allDocs =
                    liveDocuments(req.accountName(), dbId, collId, containerDefaultTtl(collFound));

            final List<Map<String, Object>> scopedDocs;
            try {
                scopedDocs = allDocs.stream().filter(CosmosQueryPartition.parse(
                        req.headers().getHeaderString("x-ms-documentdb-partitionkey"),
                        parseData(collFound.get()))).toList();
            } catch (IllegalArgumentException e) {
                return errorResponse(400, "BadRequest", e.getMessage());
            }
            int maxItemCount = parseMaxItemCount(req.headers().getHeaderString("x-ms-max-item-count"));
            final CosmosQueryEngine.QueryContinuation continuation;
            final String scope;
            try {
                scope = continuationScope(req, dbId, collId, parseData(collFound.get()), sql, params);
                continuation = decodeContinuationToken(req.headers().getHeaderString("x-ms-continuation"), scope);
                if (continuation != null && continuation.rid() != null
                        && continuation.orderValues().size() != parsed.orderBy().size()) {
                    throw new IllegalArgumentException("Continuation does not match query ordering");
                }
            } catch (IllegalArgumentException e) {
                return errorResponse(400, "BadRequest", e.getMessage());
            }
            final CosmosQueryEngine.QueryPage page;
            try {
                page = queryEngine.executePage(parsed, scopedDocs, continuation, maxItemCount);
            } catch (IllegalArgumentException e) {
                // A continuation that cannot address this document set, same shape as a malformed token.
                return errorResponse(400, "BadRequest", e.getMessage());
            } catch (RuntimeException e) {
                // Defence in depth: a query must fail in the Cosmos envelope, never as a framework 500.
                LOG.errorf(e, "Query execution failed for %s/%s: %s", dbId, collId, sql);
                return errorResponse(500, "InternalServerError", "The query could not be executed.");
            }
            return queryResponse(page.result(),
                    collRid(req.accountName(), dbId, collId),
                    encodeContinuationToken(page.continuation(), scope));
        }
    }

    private Response queryResponse(CosmosQueryEngine.QueryResult result, String rid) {
        return queryResponse(result, rid, null);
    }

    private Response queryResponse(CosmosQueryEngine.QueryResult result, String rid,
                                   String continuationToken) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("_rid",      rid);
        body.put("_count",    result.count());
        body.put("Documents", result.items());
        try {
            Response.ResponseBuilder rb = Response.ok(MAPPER.writeValueAsString(body), "application/json")
                    .header("x-ms-request-charge", "1")
                    .header("x-ms-item-count",     String.valueOf(result.count()))
                    .header("x-ms-activity-id",    UUID.randomUUID().toString())
                    .header("x-ms-version",        "2018-12-31");
            if (continuationToken != null) {
                rb = rb.header("x-ms-continuation", continuationToken);
            }
            return rb.build();
        } catch (JacksonException e) {
            return Response.serverError().build();
        }
    }

    // -----------------------------------------------------------------------
    // Pagination helpers
    // -----------------------------------------------------------------------

    private int parseMaxItemCount(String header) {
        if (header == null || header.isBlank()) return -1;
        try { return Integer.parseInt(header.trim()); }
        catch (NumberFormatException e) { return -1; }
    }

    private String continuationScope(AzureRequest req, String dbId, String collId,
                                     Map<String, Object> container, String sql, List<Map<String, Object>> params) {
        String partitionHeader = req.headers().getHeaderString("x-ms-documentdb-partitionkey");
        try {
            Object partition = partitionHeader == null || partitionHeader.isBlank()
                    ? null : MAPPER.readValue(partitionHeader, Object.class);
            Map<String, Object> namedParameters = new TreeMap<>();
            for (Map<String, Object> parameter : params) {
                if (parameter.get("name") instanceof String name) {
                    namedParameters.put(name, parameter.get("value"));
                }
            }
            byte[] context = MAPPER.writeValueAsBytes(normalizeContinuationValue(Arrays.asList(
                    req.accountName(), dbId, collId, container.get("_rid"), sql, namedParameters, partition)));
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(context));
        } catch (JacksonException e) {
            throw new IllegalArgumentException("Invalid query continuation scope", e);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }

    private Object normalizeContinuationValue(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> sorted = new TreeMap<>();
            map.forEach((key, item) -> sorted.put((String) key, normalizeContinuationValue(item)));
            return sorted;
        }
        if (value instanceof List<?> list) {
            return list.stream().map(this::normalizeContinuationValue).toList();
        }
        if (value instanceof Number number) {
            return new BigDecimal(number.toString()).stripTrailingZeros();
        }
        return value;
    }

    private CosmosQueryEngine.QueryContinuation decodeContinuationToken(String token, String scope) {
        if (token == null || token.isBlank()) {
            return null;
        }
        try {
            String json = new String(Base64.getDecoder().decode(token), StandardCharsets.UTF_8);
            JsonNode map = MAPPER.readTree(json);
            if (map == null || !map.isObject()) {
                throw new IllegalArgumentException("Invalid continuation bookmark");
            }
            JsonNode skip = map.path("skip");
            if (!skip.isIntegralNumber() || !skip.canConvertToLong() || skip.longValue() < 0) {
                throw new IllegalArgumentException("Invalid continuation offset");
            }
            long consumed = skip.longValue();
            JsonNode rid = map.path("rid");
            if ((map.has("scope") || !rid.isMissingNode() && !rid.isNull())
                    && !scope.equals(map.path("scope").asString())) {
                throw new IllegalArgumentException("Continuation does not match query or resource scope");
            }
            if (rid.isMissingNode() || rid.isNull()) {
                return new CosmosQueryEngine.QueryContinuation(consumed, null, List.of());
            }
            if (!rid.isString() || rid.stringValue().isBlank() || !map.path("orderValues").isArray()) {
                throw new IllegalArgumentException("Invalid continuation bookmark");
            }
            List<Object> values = MAPPER.convertValue(map.get("orderValues"), new TypeReference<>() {});
            return new CosmosQueryEngine.QueryContinuation(consumed, rid.stringValue(), values);
        } catch (JacksonException | IllegalArgumentException e) {
            throw new IllegalArgumentException("Invalid query continuation token", e);
        }
    }

    private String encodeContinuationToken(CosmosQueryEngine.QueryContinuation continuation, String scope) {
        if (continuation == null) {
            return null;
        }
        try {
            Map<String, Object> bookmark = new LinkedHashMap<>();
            bookmark.put("skip", continuation.consumed());
            bookmark.put("scope", scope);
            if (continuation.rid() != null) {
                bookmark.put("rid", continuation.rid());
                bookmark.put("orderValues", continuation.orderValues());
            }
            String json = MAPPER.writeValueAsString(bookmark);
            return Base64.getEncoder().encodeToString(json.getBytes(StandardCharsets.UTF_8));
        } catch (JacksonException e) {
            throw new IllegalStateException("Cannot encode query continuation token", e);
        }
    }

    // -----------------------------------------------------------------------
    // Document lookup (with partition key awareness)
    // -----------------------------------------------------------------------

    private StoredObject findDoc(AzureRequest req, String dbId, String collId, String docId) {
        Optional<StoredObject> collFound = store.get(collKey(req.accountName(), dbId, collId));
        Object defaultTtl = containerDefaultTtl(collFound);
        String partitionHeader = req.headers().getHeaderString("x-ms-documentdb-partitionkey");
        if (partitionHeader != null) {
            if (collFound.isEmpty()) {
                return null;
            }
            try {
                Map<String, Object> container = parseData(collFound.get());
                // Refuses a header that does not name one value for each of the container's paths.
                CosmosQueryPartition.parse(partitionHeader, container);
                String exact = docKey(req.accountName(), dbId, collId, partitionSegment(partitionHeader, container),
                        docId);
                return liveDoc(store.get(exact), defaultTtl).orElse(null);
            } catch (IllegalArgumentException e) {
                throw new WebApplicationException(errorResponse(400, "BadRequest", e.getMessage()));
            }
        }
        // Fast path: a container with no partition key path keeps every item under one segment.
        if (collFound.isPresent()) {
            String exact = docKey(req.accountName(), dbId, collId, NO_PARTITION_SEGMENT, docId);
            Optional<StoredObject> found = liveDoc(store.get(exact), defaultTtl);
            if (found.isPresent()) return found.get();
        }
        // Only requests without a partition header may use the legacy unscoped lookup.
        String prefix = req.accountName() + K_DOC + dbId + "|" + collId + "|";
        return liveDoc(store.scan(k -> k.startsWith(prefix) && k.endsWith("|" + docId))
                .stream().findFirst(), defaultTtl).orElse(null);
    }

    // -----------------------------------------------------------------------
    // TTL enforcement (lazy: expired docs vanish from reads and are purged)
    // -----------------------------------------------------------------------

    /** The container's stored {@code defaultTtl} value, or {@code null} when TTL is off. */
    private Object containerDefaultTtl(Optional<StoredObject> collFound) {
        return collFound.map(o -> parseData(o).get("defaultTtl")).orElse(null);
    }

    /** Returns the doc when present and not expired; an expired doc is purged and treated as absent. */
    private Optional<StoredObject> liveDoc(Optional<StoredObject> found, Object defaultTtl) {
        if (found.isPresent()
                && CosmosTtl.isExpired(parseData(found.get()), defaultTtl, Instant.now().getEpochSecond())) {
            store.delete(found.get().key());
            return Optional.empty();
        }
        return found;
    }

    private static final Pattern SELECT_STATEMENT = Pattern.compile("(?i)\\s*SELECT\\b");

    private static final String ORDER_BY_WITHOUT_INDEX =
            "Message: {\"errors\":[{\"severity\":\"Error\",\"code\":\"SC2104\",\"message\":"
            + "\"The order by query does not have a corresponding composite index "
            + "that it can be served from.\"}]}";

    /**
     * Whether the container can serve the query's ORDER BY: one over two or more properties needs a matching
     * composite index (Azure answers 400, error code SC2104, otherwise).
     */
    private static boolean servesOrderBy(Map<String, Object> container, CosmosQueryEngine.ParsedQuery parsed) {
        return parsed.orderBy().size() <= 1
                || CosmosIndexingPolicy.supportsOrderBy(container.get("indexingPolicy"), parsed.orderBy());
    }

    /**
     * The results of a query over every partition of a container, in one list, for services that read documents
     * in-process. {@code params} has the wire shape ({@code [{"name": "@x", "value": 1}]}). Expired documents are
     * left out, as for a query sent to the data plane.
     *
     * @return empty when the container does not exist
     * @throws IllegalArgumentException when the query is not a SELECT statement or does not parse, or orders by two
     *                                  or more properties with no matching composite index
     */
    public Optional<List<Object>> query(String account, String dbId, String collId, String sql,
                                        List<Map<String, Object>> params) {
        Optional<StoredObject> collFound = store.get(collKey(account, dbId, collId));
        if (collFound.isEmpty()) {
            return Optional.empty();
        }
        // The data plane's parser is lenient and reads anything else as "every document".
        if (sql == null || !SELECT_STATEMENT.matcher(sql).lookingAt()) {
            throw new IllegalArgumentException("The query must be a SELECT statement.");
        }
        CosmosQueryEngine.ParsedQuery parsed;
        try {
            parsed = queryEngine.prepare(sql, params);
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("The query could not be parsed: " + e.getMessage(), e);
        }
        if (!servesOrderBy(parseData(collFound.get()), parsed)) {
            throw new IllegalArgumentException(ORDER_BY_WITHOUT_INDEX);
        }
        // Expired documents are left out but not purged: this read takes no write lock, so a purge could remove a
        // document a concurrent write has just stored under the same key.
        List<Map<String, Object>> documents =
                liveDocuments(account, dbId, collId, containerDefaultTtl(collFound), false);
        return Optional.of(queryEngine.execute(parsed, documents).items());
    }

    /** All non-expired docs of a container; expired docs encountered by the scan are purged. */
    private List<Map<String, Object>> liveDocuments(String account, String dbId, String collId,
            Object defaultTtl) {
        return liveDocuments(account, dbId, collId, defaultTtl, true);
    }

    /** All non-expired docs of a container; with {@code purge}, expired docs encountered by the scan are deleted. */
    private List<Map<String, Object>> liveDocuments(String account, String dbId, String collId,
            Object defaultTtl, boolean purge) {
        String prefix = account + K_DOC + dbId + "|" + collId + "|";
        long now = Instant.now().getEpochSecond();
        List<Map<String, Object>> live = new ArrayList<>();
        for (StoredObject obj : store.scan(k -> k.startsWith(prefix))) {
            Map<String, Object> doc = parseData(obj);
            if (!CosmosTtl.isExpired(doc, defaultTtl, now)) {
                live.add(doc);
            } else if (purge) {
                store.delete(obj.key());
            }
        }
        return live;
    }

    // -----------------------------------------------------------------------
    // Partition key helpers
    // -----------------------------------------------------------------------

    private Response partitionKeyFailure(AzureRequest req, Map<String, Object> container,
            Map<String, Object> document) {
        return partitionKeyFailure(partitionKeyHeader(req), container, document);
    }

    /** As {@link #partitionKeyFailure(AzureRequest, Map, Map)}, for the partition key header {@code partition}. */
    private Response partitionKeyFailure(String partition, Map<String, Object> container,
            Map<String, Object> document) {
        try {
            if (!CosmosQueryPartition.parse(partition, container).test(document)) {
                return Response.fromResponse(errorResponse(400, "BadRequest",
                        "PartitionKey extracted from document doesn't match the one specified in the header"))
                        .header("x-ms-substatus", "1001").build();
            }
        } catch (IllegalArgumentException e) {
            return errorResponse(400, "BadRequest", e.getMessage());
        }
        return null;
    }

    private static String partitionKeyHeader(AzureRequest req) {
        return req.headers().getHeaderString("x-ms-documentdb-partitionkey");
    }

    // -----------------------------------------------------------------------
    // Response builders
    // -----------------------------------------------------------------------

    private Response cosmosResponse(Map<String, Object> body, Response.Status status, String etag) {
        return cosmosResponse(body, status, etag, null);
    }

    /**
     * Builds a standard Cosmos DB response.
     *
     * @param altContentPath the parent resource full name returned as
     *   {@code x-ms-alt-content-path}.  The Java SDK reads this header to
     *   construct the alt-link of the created resource and derive the
     *   collection name for its session-token cache — without it the SDK
     *   throws a NullPointerException in {@code SessionContainer.setSessionToken}.
     *   <ul>
     *     <li>For a container response: {@code "dbs/{dbId}"}</li>
     *     <li>For a document response: {@code "dbs/{dbId}/colls/{collId}"}</li>
     *   </ul>
     *   Reads carry it too, as Azure's do: the SDK sets the alt link of every
     *   resource it reads from it. Pass {@code null} only for responses that
     *   need none (a database, a delete, a list).
     */
    private Response cosmosResponse(Map<String, Object> body, Response.Status status, String etag, String altContentPath) {
        try {
            Response.ResponseBuilder rb = Response.status(status)
                    .entity(MAPPER.writeValueAsString(body))
                    .type("application/json")
                    .header("etag",                  quoted(etag))
                    .header("x-ms-request-charge",   "1")
                    .header("x-ms-session-token",    "0:0#1")
                    .header("x-ms-activity-id",      UUID.randomUUID().toString())
                    .header("x-ms-version",          "2018-12-31");
            if (altContentPath != null && !altContentPath.isBlank()) {
                rb = rb.header("x-ms-alt-content-path", altContentPath);
            }
            return rb.build();
        } catch (JacksonException e) {
            return Response.serverError().build();
        }
    }

    private Response listResponse(String arrayKey, List<?> items, String rid) {
        return listResponse(arrayKey, items, rid, null);
    }

    private Response listResponse(String arrayKey, List<?> items, String rid, String continuationToken) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("_rid",   rid);
        body.put("_count", items.size());
        body.put(arrayKey, items);
        try {
            Response.ResponseBuilder rb = Response.ok(MAPPER.writeValueAsString(body), "application/json")
                    .header("x-ms-request-charge", "1")
                    .header("x-ms-item-count",     String.valueOf(items.size()))
                    .header("x-ms-activity-id",    UUID.randomUUID().toString())
                    .header("x-ms-version",        "2018-12-31");
            if (continuationToken != null) {
                rb = rb.header("x-ms-continuation", continuationToken);
            }
            return rb.build();
        } catch (JacksonException e) {
            return Response.serverError().build();
        }
    }

    private Response notFound(String id) {
        return errorResponse(404, "NotFound",
                "Resource Not Found. Learn more: https://aka.ms/cosmosdb-tshoot404. ActivityId: " + UUID.randomUUID());
    }

    private Response errorResponse(int status, String code, String message) {
        Map<String, Object> body = Map.of("code", code, "message", message);
        try {
            return Response.status(status)
                    .entity(MAPPER.writeValueAsString(body))
                    .type("application/json")
                    .header("x-ms-activity-id", UUID.randomUUID().toString())
                    .build();
        } catch (JacksonException e) {
            return Response.status(status).build();
        }
    }

    private Response notImplemented() {
        return errorResponse(501, "NotImplemented", "This operation is not supported by the floci-az Cosmos DB emulator.");
    }

    // -----------------------------------------------------------------------
    // Storage key helpers
    // -----------------------------------------------------------------------

    private String dbKey(String account, String dbId) {
        return account + K_DB + dbId;
    }

    private String collKey(String account, String dbId, String collId) {
        return account + K_COLL + dbId + "|" + collId;
    }

    private String docKey(String account, String dbId, String collId, String pkEncoded, String docId) {
        return account + K_DOC + dbId + "|" + collId + "|" + pkEncoded + "|" + docId;
    }

    private String scriptKey(String account, String dbId, String collId, CosmosScriptKind kind, String id) {
        return scriptPrefix(account, dbId, collId, kind) + encodeKey(id);
    }

    private String scriptPrefix(String account, String dbId, String collId, CosmosScriptKind kind) {
        return scriptPrefix(account, dbId, collId) + kind.segment() + "|";
    }

    private String scriptPrefix(String account, String dbId, String collId) {
        return scriptPrefix(account, dbId) + encodeKey(collId) + "|";
    }

    /**
     * Cosmos ids may contain {@code '|'}, so each id is encoded before it is joined: a raw join would
     * let one container's script keys, and its cascade prefix, reach into another container's.
     */
    private String scriptPrefix(String account, String dbId) {
        return account + K_SCRIPT + encodeKey(dbId) + "|";
    }

    private String encodeKey(String value) {
        if (value == null || value.isEmpty()) return "_";
        return Base64.getUrlEncoder().withoutPadding()
                .encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }

    // -----------------------------------------------------------------------
    // _rid helpers (read from stored metadata)
    // -----------------------------------------------------------------------

    private String dbRid(String account, String dbId) {
        return store.get(dbKey(account, dbId))
                .map(o -> (String) parseData(o).getOrDefault("_rid", ""))
                .orElse("");
    }

    private String collRid(String account, String dbId, String collId) {
        return store.get(collKey(account, dbId, collId))
                .map(o -> (String) parseData(o).getOrDefault("_rid", ""))
                .orElse("");
    }

    // -----------------------------------------------------------------------
    // Utilities
    // -----------------------------------------------------------------------

    /** A map that iterates in the order of each key's last {@code put}: a re-put moves the key to the end. */
    private static final class WriteOrderedMap<K, V> extends LinkedHashMap<K, V> {
        WriteOrderedMap(Map<K, V> initial) {
            super(initial);
        }

        @Override
        public V put(K key, V value) {
            V previous = remove(key);
            super.put(key, value);
            return previous;
        }
    }

    private StoredObject stored(String key, Map<String, Object> data, Instant now, String etag) {
        return new StoredObject(key, toBytes(data), Map.of(), now, etag);
    }

    private Map<String, Object> parseData(StoredObject obj) {
        try {
            return MAPPER.readValue(obj.data(), new TypeReference<>() {});
        } catch (JacksonException e) {
            return new LinkedHashMap<>();
        }
    }

    private Map<String, Object> parseBody(AzureRequest req) {
        return ArmJson.parseBodyMutable(req);
    }

    /**
     * Parses a query or query-plan JSON body while bounding the wire read to {@link #MAX_QUERY_BODY_BYTES}.
     *
     * @throws Refusal 413 when the declared or streamed body exceeds {@link #MAX_QUERY_BODY_BYTES}
     */
    private Map<String, Object> parseQueryBody(AzureRequest req) {
        if (declaredContentLength(req.headers()) > MAX_QUERY_BODY_BYTES) {
            throw requestBodyTooLarge(MAX_QUERY_BODY_BYTES);
        }
        BoundedInputStream body = new BoundedInputStream(requestBodyStream(req), MAX_QUERY_BODY_BYTES);
        try {
            Map<String, Object> parsed = MAPPER.readerFor(new TypeReference<Map<String, Object>>() {})
                    .without(StreamReadFeature.AUTO_CLOSE_SOURCE)
                    .readValue(body);
            if (body.exceeded()) {
                throw requestBodyTooLarge(MAX_QUERY_BODY_BYTES);
            }
            return parsed == null ? new LinkedHashMap<>() : parsed;
        } catch (JacksonException e) {
            if (body.exceeded()) {
                throw requestBodyTooLarge(MAX_QUERY_BODY_BYTES);
            }
            return new LinkedHashMap<>();
        }
    }

    /**
     * Reads at most {@code maxBytes} bytes from the request body without closing or draining the stream when the
     * limit is exceeded, covering both declared {@code Content-Length} and chunked uploads.
     *
     * @throws Refusal 413 when the body exceeds {@code maxBytes}
     */
    private byte[] readBoundedBytes(AzureRequest req, int maxBytes) throws IOException {
        if (declaredContentLength(req.headers()) > maxBytes) {
            throw requestBodyTooLarge(maxBytes);
        }
        InputStream stream = requestBodyStream(req);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        byte[] buffer = new byte[BODY_READ_BUFFER_BYTES];
        int count = stream.read(buffer, 0, Math.min(BODY_READ_BUFFER_BYTES, maxBytes + 1));
        while (count != -1) {
            bytes.write(buffer, 0, count);
            if (bytes.size() > maxBytes) {
                throw requestBodyTooLarge(maxBytes);
            }
            count = stream.read(buffer, 0, Math.min(BODY_READ_BUFFER_BYTES, maxBytes + 1 - bytes.size()));
        }
        return bytes.toByteArray();
    }

    private static long declaredContentLength(HttpHeaders headers) {
        String value = headers == null ? null : headers.getHeaderString(HttpHeaders.CONTENT_LENGTH);
        if (value == null) {
            return -1;
        }
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException ignored) {
            // Invalid Content-Length header; the streaming read still enforces the wire byte limit.
            return -1;
        }
    }

    /**
     * The item a create or replace sends.
     *
     * @throws Refusal as {@link #parseStrictly} does
     */
    private Map<String, Object> parseDocumentBody(AzureRequest req) {
        return parseStrictly(req, new TypeReference<>() {}, MAX_ITEM_BYTES);
    }

    /**
     * Parses the body of an item write, which must be one JSON value of the expected shape: anything else is
     * refused, so that it is never stored as an empty item. The body is parsed as it is read, capped at
     * {@code maxBytes} on the wire, and the stream is left open so an invalid or oversized upload is refused without
     * waiting for the rest of the upload.
     *
     * @throws Refusal 413 when the body exceeds {@code maxBytes} on the wire or went past a parser limit after
     *                 reading more than {@link #MAX_ITEM_BYTES}; 400 for any other body that does not parse, an empty
     *                 one and the JSON literal {@code null} included, and for one that could not be read
     */
    private <T> T parseStrictly(AzureRequest req, TypeReference<T> type, int maxBytes) {
        BoundedInputStream body = new BoundedInputStream(requestBodyStream(req), maxBytes);
        T parsed;
        try {
            // Jackson must not close the request stream: closing it reads the rest of the upload first, which would
            // hold the refusal until the client has sent all of it.
            parsed = MAPPER.readerFor(type).with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .without(StreamReadFeature.AUTO_CLOSE_SOURCE).readValue(body);
        } catch (StreamConstraintsException e) {
            // The parser also limits nesting, which a small body can exceed: that one is not too large.
            throw (body.exceeded() || body.count() > maxBytes) ? requestBodyTooLarge(maxBytes) : invalidBody();
        } catch (JacksonException e) {
            if (body.exceeded()) {
                throw requestBodyTooLarge(maxBytes);
            }
            throw invalidBody();
        }
        if (body.exceeded()) {
            throw requestBodyTooLarge(maxBytes);
        }
        if (parsed == null) {
            throw invalidBody();
        }
        return parsed;
    }

    /** Counts bytes read and stops reading once {@code maxBytes} is exceeded, without closing the underlying stream. */
    private static final class BoundedInputStream extends FilterInputStream {
        private final long maxBytes;
        private long count;
        private boolean exceeded;

        BoundedInputStream(InputStream in, long maxBytes) {
            super(in);
            this.maxBytes = maxBytes;
        }

        long count() {
            return count;
        }

        boolean exceeded() {
            return exceeded;
        }

        @Override
        public int read() throws IOException {
            if (count >= maxBytes) {
                int probe = super.read();
                if (probe >= 0) {
                    count++;
                    exceeded = true;
                    throw new IOException("Request body exceeded limit of " + maxBytes + " bytes");
                }
                return -1;
            }
            int b = super.read();
            if (b >= 0) {
                count++;
            }
            return b;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            if (length == 0) {
                return 0;
            }
            long remaining = (maxBytes + 1) - count;
            if (remaining <= 0) {
                exceeded = true;
                throw new IOException("Request body exceeded limit of " + maxBytes + " bytes");
            }
            int toRead = (int) Math.min(length, remaining);
            int n = super.read(buffer, offset, toRead);
            if (n > 0) {
                count += n;
                if (count > maxBytes) {
                    exceeded = true;
                    throw new IOException("Request body exceeded limit of " + maxBytes + " bytes");
                }
            }
            return n;
        }

        @Override
        public long skip(long n) throws IOException {
            if (n <= 0) {
                return 0;
            }
            long remaining = (maxBytes + 1) - count;
            if (remaining <= 0) {
                exceeded = true;
                throw new IOException("Request body exceeded limit of " + maxBytes + " bytes");
            }
            long skipped = super.skip(Math.min(n, remaining));
            if (skipped > 0) {
                count += skipped;
                if (count > maxBytes) {
                    exceeded = true;
                    throw new IOException("Request body exceeded limit of " + maxBytes + " bytes");
                }
            }
            return skipped;
        }
    }

    private static Refusal invalidBody() {
        return new Refusal(400, "BadRequest", "The request body is not valid JSON for this operation.");
    }

    /**
     * Parse the PATCH request body, accepting two forms:
     * <ul>
     *   <li>{@code {"operations": [...]}} (Java and Python SDKs)</li>
     *   <li>{@code [{op, path, value}, ...]} (Node SDK sends the array directly)</li>
     * </ul>
     * Either way the operations must be an array of objects.
     *
     * @throws Refusal as {@link #parseStrictly} does, and 400 when the operations are missing or not an array of
     *                 objects
     */
    private PatchRequest parsePatchBody(AzureRequest req) {
        Object body = parseStrictly(req, new TypeReference<>() {}, MAX_ITEM_BYTES);
        Object operations = body;
        String condition = null;
        if (body instanceof Map<?, ?> wrapper) {
            operations = wrapper.get("operations");
            condition = wrapper.get("condition") instanceof String value ? value : null;
        }
        if (!(operations instanceof List<?> list)) {
            throw invalidBody();
        }
        List<Map<String, Object>> typed = new ArrayList<>(list.size());
        for (Object operation : list) {
            if (!(operation instanceof Map<?, ?> map)) {
                throw invalidBody();
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> entry = (Map<String, Object>) map;
            typed.add(entry);
        }
        return new PatchRequest(typed, condition);
    }

    private record PatchRequest(List<Map<String, Object>> operations, String condition) {
    }

    private byte[] toBytes(Object obj) {
        try { return MAPPER.writeValueAsBytes(obj); }
        catch (JacksonException e) { return new byte[0]; }
    }

    /**
     * Generates a Cosmos DB–compatible resource ID string.
     *
     * <p>The Java SDK's {@code ResourceId.tryParse()} requires:
     * <ol>
     *   <li>Standard Base-64 WITH {@code '='} padding so {@code id.length() % 4 == 0}.</li>
     *   <li>The character {@code '/'} replaced by {@code '-'} (Cosmos-specific alphabet).</li>
     *   <li>For 8-byte (collection) IDs: {@code byte[4]} must have the high bit set
     *       ({@code 0x80}) so {@code isCollection} evaluates to {@code true}.</li>
     *   <li>For 16-byte (document) IDs: {@code byte[15] >> 4} must equal
     *       {@code CollectionChildResourceType.Document} (0x00), i.e. the upper nibble
     *       of the last byte must be zero.</li>
     * </ol>
     *
     * @param byteLen 4 (database), 8 (collection), or 16 (document)
     */
    private String newRid(int byteLen) {
        return newRid(byteLen, null);
    }

    private String newRid(int byteLen, String parentRid) {
        byte[] b = new byte[byteLen];
        new Random().nextBytes(b);

        if (parentRid != null && !parentRid.isBlank()) {
            byte[] parentBytes = Base64.getDecoder().decode(parentRid.replace('-', '/'));
            System.arraycopy(parentBytes, 0, b, 0, Math.min(parentBytes.length, b.length));
        }

        if (byteLen == 8) {
            // bit 7 of byte[4] must be 1 for the SDK to recognise this as a collection RID
            b[4] = (byte) (b[4] | 0x80);
        } else if (byteLen == 16) {
            // upper nibble of byte[15] must be 0x0 (Document child type)
            b[15] = (byte) (b[15] & 0x0F);
        }

        // Use standard Base-64 WITH padding, then replace '/' → '-' to match
        // the Cosmos DB resource-ID alphabet (decoded by the SDK via .replace('-','/'))
        return Base64.getEncoder().encodeToString(b).replace('/', '-');
    }

    private String newEtag() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 16);
    }

    private String quoted(String s) { return "\"" + s + "\""; }

    public synchronized void clear() { store.clear(); }
}
