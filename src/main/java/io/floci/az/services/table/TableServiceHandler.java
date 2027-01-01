package io.floci.az.services.table;

import io.floci.az.config.EmulatorConfig;
import io.floci.az.core.AzureErrorResponse;
import io.floci.az.core.AzureRequest;
import io.floci.az.core.AzureServiceHandler;
import io.floci.az.core.ServiceRoutes;
import io.floci.az.core.SignedIdentifiers;
import io.floci.az.core.StorageControlBody;
import io.floci.az.core.StoredObject;
import io.floci.az.core.auth.AuthenticationFailed;
import io.floci.az.core.auth.StorageAccessRefusal;
import io.floci.az.core.auth.StorageAccountGate;
import io.floci.core.json.CoreJackson;
import io.floci.core.lifecycle.Resettable;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageFactory;
import io.floci.core.xml.XmlBuilder;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import javax.xml.stream.XMLStreamException;

import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@ApplicationScoped
public class TableServiceHandler implements AzureServiceHandler, Resettable {

    private static final Logger LOGGER = Logger.getLogger(TableServiceHandler.class);

    private static final String NS_PREFIX = "__ns__:";
    private static final DateTimeFormatter ISO_TIMESTAMP = DateTimeFormatter
            .ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
            .withZone(ZoneId.of("UTC"));
    private static final int DEFAULT_PAGE_SIZE = 1000;
    // Permission letters a table's stored access policy may grant: query, add, update, delete.
    private static final String TABLE_SAS_PERMISSIONS = "raud";
    private static final String X_HTTP_METHOD = "X-HTTP-Method";

    private final StorageBackend<String, StoredObject> store;
    private final ObjectMapper objectMapper = CoreJackson.jsonMapper();

    private final EmulatorConfig config;
    private final TableAccessGate accessGate;
    private final StorageAccountGate accountGate;
    private final Object writeLock = new Object();


    @Inject
    public TableServiceHandler(StorageFactory storageFactory, EmulatorConfig config, TableAccessGate accessGate,
                               StorageAccountGate accountGate) {
        this.config = config;
        this.accountGate = accountGate;
        this.accessGate = accessGate;
        this.store = storageFactory.create("table");
        TableEntityKeys.migrateLegacyKeys(store, NS_PREFIX, objectMapper);
        TableEntityKeys.migrateTableNameCase(store, NS_PREFIX);
    }

    @Override
    public String getServiceType() {
        return "table";
    }

    @Override
    public boolean enabled(String serviceType) {
        return config.services().table().enabled();
    }


    @Override

    public ServiceRoutes routes() {
        return ServiceRoutes.builder()
                .host(".table.core.windows.net")
                .account("-table", "table")
                .build();

    }

    @Override
    public Response handle(AzureRequest request) {
        return handleAdmitted(request.withStorageAdmission(accountGate.admit(request.accountName())));
    }

    private Response handleAdmitted(AzureRequest request) {
        String path = request.resourcePath();
        String method = request.method();
        Map<String, String> query = request.queryParams();

        LOGGER.infof("TableService handling: %s %s", method, path);

        // Behind the switch: without it, floci-az has always served a SAS outside its time window here.
        if (config.strictStorageKeys() && request.authContext() != null && !request.authContext().isValid()) {
            return Response.fromResponse(AuthenticationFailed.odata())
                    .header("x-ms-version", request.headers().getHeaderString("x-ms-version"))
                    .header("DataServiceVersion", "3.0;")
                    .build();
        }

        Optional<StorageAccessRefusal> refused = accessGate.refusal(request,
                table -> tableAcl(request.accountName(), table));
        if (refused.isPresent()) {
            return withRefusalHeaders(request, refused.get().toOData());
        }

        // Feature 6: $batch routing
        if ("$batch".equals(path) && "POST".equalsIgnoreCase(method)) {
            Response batchResponse = executeBatch(request);
            return Response.fromResponse(batchResponse)
                    .header("x-ms-request-id", UUID.randomUUID().toString())
                    .header("x-ms-version", request.headers().getHeaderString("x-ms-version"))
                    .header("DataServiceVersion", "3.0;")
                    .build();
        }

        Response response;
        if ((path.isEmpty() || path.equals("/"))
                && "service".equals(query.get("restype"))
                && "properties".equals(query.get("comp"))) {
            if ("GET".equalsIgnoreCase(method) || "HEAD".equalsIgnoreCase(method)) {
                response = getTableServiceProperties();
            } else if ("PUT".equalsIgnoreCase(method)) {
                response = Response.accepted().build();
            } else {
                response = new AzureErrorResponse(
                        "NotImplemented", "The requested operation is not implemented.")
                        .toXmlResponse(501);
            }
        } else if (isUnsupportedTablesMethod(path, method) && !"HEAD".equalsIgnoreCase(method)) {
            response = new AzureErrorResponse("MethodNotAllowed",
                    "The requested method is not allowed against this resource.").toODataResponse(405);
        } else if (TableAccessGate.isTablesCollection(path)) {
            if ("GET".equalsIgnoreCase(method)) {
                String tableName = extractTableNameFromTablesPath(path);
                response = tableName.isEmpty() ? listTables(request) : getTable(request, tableName);
            } else if ("POST".equalsIgnoreCase(method)) {
                response = createTable(request);
            } else if ("DELETE".equalsIgnoreCase(method)) {
                response = mutate(() -> deleteTable(request, extractTableNameFromTablesPath(path)));
            } else {
                response = new AzureErrorResponse("NotImplemented", "The requested operation is not implemented.")
                        .toODataResponse(501);
            }
        } else {
            String tableName;
            String pkRkPart = "";
            if (path.contains("(")) {
                tableName = path.substring(0, path.indexOf("("));
                pkRkPart = path.substring(path.indexOf("(") + 1, path.lastIndexOf(")"));
            } else {
                tableName = path;
            }
            if ("acl".equals(query.get("comp")) && !path.contains("(")) {
                response = handleTableAcl(request, tableName);
            } else if (isEntityMethod(method)) {
                response = handleEntity(request, tableName, pkRkPart);
            } else {
                response = new AzureErrorResponse("NotImplemented", "The requested operation is not implemented.")
                        .toODataResponse(501);
            }
        }

        return Response.fromResponse(response)
                .header("x-ms-request-id", UUID.randomUUID().toString())
                .header("x-ms-version", request.headers().getHeaderString("x-ms-version"))
                .header("DataServiceVersion", "3.0;")
                .build();
    }

    /** Whether a queried entity lies within the key range of the request's table service SAS, if it has one. */
    private boolean withinSasKeyRange(AzureRequest request, Map<String, Object> entity) {
        String pk = String.valueOf(entity.getOrDefault("PartitionKey", ""));
        String rk = String.valueOf(entity.getOrDefault("RowKey", ""));
        return accessGate.keyRangeRefusal(request, pk, rk).isEmpty();
    }

    /** A refusal with the headers every Table response carries; AuthenticationFailed has its own request id. */
    private static Response withRefusalHeaders(AzureRequest request, Response refusal) {
        Response.ResponseBuilder builder = Response.fromResponse(refusal)
                .header("x-ms-version", request.headers().getHeaderString("x-ms-version"))
                .header("DataServiceVersion", "3.0;");
        if (refusal.getHeaderString("x-ms-request-id") == null) {
            builder.header("x-ms-request-id", UUID.randomUUID().toString());
        }
        return builder.build();
    }

    /** The stored access policies of a table, empty when the table or its ACL is missing or unreadable. */
    private List<SignedIdentifiers.SignedIdentifier> tableAcl(String accountName, String tableName) {
        Optional<StoredObject> table = store.get(nsKey(accountName, tableName));
        if (table.isEmpty() || table.get().data().length == 0) {
            return List.of();
        }
        try {
            return SignedIdentifiers.parse(new String(table.get().data(), StandardCharsets.UTF_8));
        } catch (XMLStreamException e) {
            LOGGER.debugv("Ignoring unreadable ACL of table {0}: {1}", tableName, e.getMessage());
            return List.of();
        }
    }

    private static boolean isEntityMethod(String method) {
        return switch (method.toUpperCase(Locale.ROOT)) {
            case "POST", "GET", "DELETE", "PUT", "MERGE", "PATCH" -> true;
            default -> false;
        };
    }

    /** Query Entities or Get Entity, once the table is known to exist. */
    private Response readEntities(AzureRequest request, String tableName, String pkRkPart) {
        if (!tableExists(request.accountName(), tableName)) {
            return tableNotFound().toODataResponse(Response.Status.NOT_FOUND.getStatusCode());
        }
        if (pkRkPart.isEmpty()) {
            return queryEntities(request, tableName);
        }
        return getEntity(request, tableName, pkRkPart);
    }

    /**
     * Delete Entity, once the table is known to exist and the path keys are in the SAS key range; runs inside the
     * write lock.
     */
    private Response deleteEntityInTable(AzureRequest request, String tableName, String pkRkPart) {
        if (!tableExists(request.accountName(), tableName)) {
            return tableNotFound().toODataResponse(Response.Status.NOT_FOUND.getStatusCode());
        }
        Optional<StorageAccessRefusal> outsideRange = pathKeyRangeRefusal(request, pkRkPart);
        if (outsideRange.isPresent()) {
            return outsideRange.get().toOData();
        }
        return deleteEntity(request, tableName, pkRkPart);
    }

    /** Insert, Update, Merge or an upsert, once the table is known to exist; runs inside the write lock. */
    private Response writeEntityInTable(AzureRequest request, String tableName, String pkRkPart, String method,
                                        byte[] body) {
        if (!tableExists(request.accountName(), tableName)) {
            return tableNotFound().toODataResponse(Response.Status.NOT_FOUND.getStatusCode());
        }
        Optional<StorageAccessRefusal> outsideRange = writeKeyRangeRefusal(request, pkRkPart, body);
        if (outsideRange.isPresent()) {
            return outsideRange.get().toOData();
        }
        if ("POST".equalsIgnoreCase(method) && pkRkPart.isEmpty()) {
            return insertEntity(request, tableName, body);
        }
        return updateEntity(request, tableName, pkRkPart, method, body);
    }

    /**
     * Entity operations against a table that does not exist answer 404 TableNotFound, as Azure does, before the
     * SAS key range is checked: a live probe got 404 TableNotFound for writes outside the range on a missing table.
     * Writes check inside the write lock so a concurrent Delete Table cannot slip between the check and the write.
     */
    private Response handleEntity(AzureRequest request, String tableName, String pkRkPart) {
        String method = effectiveMethod(request.method(), request.headers().getHeaderString(X_HTTP_METHOD));
        if ("GET".equalsIgnoreCase(method)) {
            return readEntities(request, tableName, pkRkPart);
        }
        if ("DELETE".equalsIgnoreCase(method)) {
            return mutate(() -> deleteEntityInTable(request, tableName, pkRkPart));
        }
        byte[] body;
        try {
            body = StorageControlBody.read(request, StorageControlBody.TABLE_JSON_LIMIT);
        } catch (StorageControlBody.TooLargeException e) {
            return e.toODataResponse();
        } catch (IOException e) {
            LOGGER.debugv("Could not read the entity body: {0}", e.getMessage());
            return Response.serverError().build();
        }
        return mutate(() -> {
            if (!accountGate.admits(request.storageAdmission())) {
                return accountNotFound();
            }
            return writeEntityInTable(request, tableName, pkRkPart, method, body);
        });
    }

    /**
     * The key range refusal for a write. The keys checked are the keys the write stores under: the path's when the
     * path names an entity (Azure ignores the body's keys on Update and Merge Entity and keeps the path's), otherwise
     * the body's, as for Insert Entity.
     */
    private Optional<StorageAccessRefusal> writeKeyRangeRefusal(AzureRequest request, String pkRkPart, byte[] body) {
        if (!pathNamesEntity(pkRkPart)) {
            return bodyKeyRangeRefusal(request, body);
        }
        return pathKeyRangeRefusal(request, pkRkPart);
    }

    /** The key range refusal for the keys an entity path names, which Delete Entity always acts on. */
    private Optional<StorageAccessRefusal> pathKeyRangeRefusal(AzureRequest request, String pkRkPart) {
        if (pkRkPart.isEmpty()) {
            return Optional.empty();
        }
        BatchKeys path = pathKeys(pkRkPart);
        return accessGate.keyRangeRefusal(request, Objects.requireNonNullElse(path.partitionKey(), ""),
                Objects.requireNonNullElse(path.rowKey(), ""));
    }

    /**
     * Whether an entity path's parentheses name both a partition key and a row key. An empty literal names the empty
     * key, so {@code PartitionKey='',RowKey=''} names an entity and does not fall back to the body's keys.
     */
    private static boolean pathNamesEntity(String pkRkPart) {
        return pathKeys(pkRkPart).complete();
    }

    /**
     * The key range refusal for the partition and row keys an entity body names, for a write whose path names no
     * entity. A body that is not JSON or lacks either key is left for the operation to answer.
     */
    private Optional<StorageAccessRefusal> bodyKeyRangeRefusal(AzureRequest request, byte[] body) {
        // Only a service SAS with a key range can refuse here, so no other write pays for parsing the body twice.
        if (!accessGate.limitsKeyRange(request)) {
            return Optional.empty();
        }
        Map<?, ?> entity;
        try {
            entity = objectMapper.readValue(body, Map.class);
        } catch (JacksonException e) {
            LOGGER.debugv("Skipping the SAS key range check, entity body is not a JSON object: {0}", e.getMessage());
            return Optional.empty();
        }
        if (entity == null) {
            return Optional.empty();
        }
        if (!(entity.get("PartitionKey") instanceof String pk) || !(entity.get("RowKey") instanceof String rk)) {
            return Optional.empty();
        }
        return accessGate.keyRangeRefusal(request, pk, rk);
    }

    /**
     * The verb an entity request really carries. The Python Tables SDK treats any {@code localhost}
     * endpoint other than port 10002 as Cosmos and tunnels Merge through {@code POST} with
     * {@code X-HTTP-Method: MERGE}, inside {@code $batch} changesets too. Azurite honours the same
     * header for GET, MERGE, PATCH and DELETE.
     */
    static String effectiveMethod(String method, String xHttpMethod) {
        if (xHttpMethod == null) {
            return method;
        }
        String tunnelled = xHttpMethod.trim().toUpperCase(Locale.ROOT);
        return switch (tunnelled) {
            case "GET", "MERGE", "PATCH", "DELETE" -> tunnelled;
            default -> method;
        };
    }

    /** Whether {@code tableName} exists in {@code accountName}. */
    public boolean tableExists(String accountName, String tableName) {
        return store.get(nsKey(accountName, tableName)).isPresent();
    }

    /**
     * The entities of a table that match an OData {@code $filter} (all of them when it is null or blank), by
     * PartitionKey and RowKey, as Query Entities sees them, for services that read tables in-process. Each is the
     * stored entity: its properties, {@code PartitionKey}, {@code RowKey}, {@code Timestamp} and the
     * {@code @odata.type} annotations it was sent with. A filter that does not parse matches every entity, as it
     * does for Query Entities.
     */
    public List<Map<String, Object>> entities(String accountName, String tableName, String filter) {
        return filteredEntities(accountName, tableName, ODataFilter.compile(filter)).stream()
                .map(TableModel.EntityWithMeta::entity)
                .toList();
    }

    private List<TableModel.EntityWithMeta> filteredEntities(String accountName, String tableName,
                                                             Predicate<Map<String, Object>> filter) {
        String keyPrefix = objKey(accountName, tableName, "");
        return store.scan(k -> k.startsWith(keyPrefix)).stream()
                .map(so -> {
                    try {
                        @SuppressWarnings("unchecked")
                        Map<String, Object> entity = objectMapper.readValue(so.data(), Map.class);
                        return new TableModel.EntityWithMeta(entity, so);
                    } catch (JacksonException e) {
                        return null;
                    }
                })
                .filter(Objects::nonNull)
                .filter(em -> filter.test(em.entity()))
                .sorted(Comparator
                        .comparing((TableModel.EntityWithMeta em) ->
                                (String) em.entity().getOrDefault("PartitionKey", ""))
                        .thenComparing(em ->
                                (String) em.entity().getOrDefault("RowKey", "")))
                .collect(Collectors.toList());
    }

    /**
     * A method other than GET or POST on {@code /Tables} itself, naming no table. Azure answers {@code PUT},
     * {@code PATCH}, {@code MERGE} and {@code DELETE} with {@code 405 MethodNotAllowed} and {@code HEAD} with
     * {@code 501}, for a key and an account SAS alike (live probe 2026-12-13).
     */
    static boolean isUnsupportedTablesMethod(String path, String method) {
        if (!"Tables".equals(path) && !"Tables/".equals(path)) {
            return false;
        }
        return !"GET".equalsIgnoreCase(method) && !"POST".equalsIgnoreCase(method);
    }

    /**
     * Runs a write under the handler's write lock. Each write is a read-check-write against the
     * store (existence for Insert, ETag for If-Match), and the store offers no compare-and-set, so
     * concurrent writers must be serialised for those checks to hold. {@code $batch} takes the same
     * lock itself, after parsing, around its snapshot, execution and rollback. An account's sweep
     * takes it too, so a write that adds data asks the account gate inside it, and reads its body
     * before it, so a slow client does not hold up the sweep.
     */
    private Response mutate(Supplier<Response> write) {
        synchronized (writeLock) {
            return write.get();
        }
    }

    private Response getTableServiceProperties() {
        String xml = new XmlBuilder()
            .start("StorageServiceProperties")
                .start("Logging")
                    .elem("Version", "1.0")
                    .elem("Delete", "false")
                    .elem("Read", "false")
                    .elem("Write", "false")
                    .start("RetentionPolicy").elem("Enabled", "false").end("RetentionPolicy")
                .end("Logging")
                .start("HourMetrics")
                    .elem("Version", "1.0")
                    .elem("Enabled", "false")
                    .start("RetentionPolicy").elem("Enabled", "false").end("RetentionPolicy")
                .end("HourMetrics")
                .start("MinuteMetrics")
                    .elem("Version", "1.0")
                    .elem("Enabled", "false")
                    .start("RetentionPolicy").elem("Enabled", "false").end("RetentionPolicy")
                .end("MinuteMetrics")
                .selfClose("Cors")
            .end("StorageServiceProperties")
            .build();
        return Response.ok(xml, "application/xml").build();
    }

    // -------------------------------------------------------------------------
    // Table lifecycle
    // -------------------------------------------------------------------------

    private Response createTable(AzureRequest request) {
        byte[] body;
        try {
            body = StorageControlBody.read(request, StorageControlBody.TABLE_JSON_LIMIT);
        } catch (StorageControlBody.TooLargeException e) {
            return e.toODataResponse();
        } catch (IOException e) {
            LOGGER.debugv("Create Table body cannot be read: {0}", e.getMessage());
            return Response.serverError().build();
        }
        Optional<Map<String, Object>> parsed = parseWholeBody(body);
        if (parsed.isEmpty()) {
            return unreadableBody();
        }
        Map<String, Object> properties = parsed.get();
        if (!properties.keySet().stream().allMatch(TableServiceHandler::isCreateTableProperty)) {
            return invalidRequestInput();
        }
        Object tableName = properties.get("TableName");
        if (tableName == null) {
            return propertiesNeedValue();
        }
        // Azure answers a number with 500 InternalError; the emulator refuses it as a bad input instead.
        if (!(tableName instanceof String name) || name.isEmpty()) {
            return invalidRequestInput();
        }
        return mutate(() -> createTable(request, name));
    }

    /** Whether a Create Table body may hold the property: the table's name, or an OData annotation, which is ignored. */
    private static boolean isCreateTableProperty(String property) {
        return "TableName".equals(property) || property.startsWith("odata.") || property.contains("@odata.");
    }

    /** Create Table, once its body is read; runs inside the write lock. */
    private Response createTable(AzureRequest request, String tableName) {
        if (!accountGate.admits(request.storageAdmission())) {
            return accountNotFound();
        }
        String key = nsKey(request.accountName(), tableName);
        if (store.get(key).isPresent()) {
            return new AzureErrorResponse("TableAlreadyExists", "The table specified already exists.")
                    .toODataResponse(Response.Status.CONFLICT.getStatusCode());
        }
        // Azure table names "preserve the case with which they were created, but are case-insensitive when
        // used": the key is lowercase, and the record keeps the created spelling for Query Tables.
        store.put(key, new StoredObject(tableName, new byte[0], Map.of(), Instant.EPOCH, ""));
        // Create Table honours Prefer as Insert Entity does: return-no-content answers 204, which is what
        // azurerm's azurerm_storage_table asks for and accepts.
        String prefer = request.headers().getHeaderString("Prefer");
        if ("return-no-content".equalsIgnoreCase(prefer != null ? prefer.trim() : "")) {
            return Response.noContent()
                    .header("Preference-Applied", "return-no-content")
                    .build();
        }
        return Response.status(Response.Status.CREATED)
                .type(MediaType.APPLICATION_JSON)
                .entity(new TableModel.TableItem(tableName))
                .header("Preference-Applied", "return-content")
                .build();
    }

    /**
     * Query Tables for one table, {@code GET /Tables('name')}: the table in the spelling it was created with, or
     * {@code 404 ResourceNotFound} when there is none, as Azure and Azurite answer. azurerm reads it to check that
     * an {@code azurerm_storage_table} does not exist before creating it, and on every refresh.
     */
    private Response getTable(AzureRequest request, String tableName) {
        return store.get(nsKey(request.accountName(), tableName))
                .map(record -> Response.ok(new TableModel.TableItem(
                                record.key() == null || record.key().isEmpty() ? tableName : record.key()))
                        .type(MediaType.APPLICATION_JSON)
                        .build())
                .orElseGet(() -> new AzureErrorResponse("ResourceNotFound", "The specified resource does not exist.")
                        .toODataResponse(Response.Status.NOT_FOUND.getStatusCode()));
    }

    private Response listTables(AzureRequest request) {
        String nsFilter = NS_PREFIX + request.accountName() + "/";
        List<TableModel.TableItem> tables = new ArrayList<>();
        for (String key : store.keys()) {
            if (key.startsWith(nsFilter) && TableEntityKeys.isLiveTableSegment(key.substring(nsFilter.length()))) {
                store.get(key).ifPresent(record -> tables.add(new TableModel.TableItem(
                        record.key() == null || record.key().isEmpty() ? key.substring(nsFilter.length()) : record.key())));
            }
        }

        return Response.ok(new TableModel.TableListResponse(tables))
                .type(MediaType.APPLICATION_JSON)
                .build();
    }

    /**
     * Deleting a table that does not exist answers 404 ResourceNotFound, as Azure and Azurite do; the Java and Python
     * Tables SDKs rely on that 404 and swallow it in their delete-table calls.
     */
    private Response deleteTable(AzureRequest request, String tableName) {
        if (!tableExists(request.accountName(), tableName)) {
            return new AzureErrorResponse("ResourceNotFound", "The specified resource does not exist.")
                    .toODataResponse(Response.Status.NOT_FOUND.getStatusCode());
        }
        store.delete(nsKey(request.accountName(), tableName));
        String keyPrefix = objKey(request.accountName(), tableName, "");
        store.keys().stream()
                .filter(k -> k.startsWith(keyPrefix))
                .toList()
                .forEach(store::delete);
        return Response.noContent().build();
    }

    /** Deletes every table of an account and their entities, for an ARM delete of the storage account. */
    public void deleteTables(String accountName) {
        String namespacePrefix = NS_PREFIX + accountName + "/";
        String entityPrefix = accountName + "/";
        synchronized (writeLock) {
            List<String> keys = List.copyOf(store.keys());
            Set<String> tables = keys.stream()
                    .filter(k -> k.startsWith(namespacePrefix))
                    .map(k -> k.substring(namespacePrefix.length()))
                    .collect(Collectors.toSet());
            // Entities go before the table records, so a sweep that throws leaves the records for a retry to find.
            keys.stream()
                    .filter(k -> isEntityOfTable(k, entityPrefix, tables))
                    .forEach(store::delete);
            keys.stream()
                    .filter(k -> k.startsWith(namespacePrefix))
                    .forEach(store::delete);
        }
    }

    /** Whether a store key is an entity of one of the tables an account prefix ({@code account/}) owns. */
    private static boolean isEntityOfTable(String storeKey, String entityPrefix, Set<String> tables) {
        if (!storeKey.startsWith(entityPrefix)) {
            return false;
        }
        int tableEnd = storeKey.indexOf('/', entityPrefix.length());
        if (tableEnd < 0) {
            return false;
        }
        return tables.contains(storeKey.substring(entityPrefix.length(), tableEnd));
    }

    // -------------------------------------------------------------------------
    // Table ACL (stored access policies)
    // -------------------------------------------------------------------------

    private Response handleTableAcl(AzureRequest request, String tableName) {
        if ("GET".equalsIgnoreCase(request.method())) {
            return getTableAcl(request, tableName);
        }
        if ("PUT".equalsIgnoreCase(request.method())) {
            return setTableAcl(request, tableName);
        }
        return new AzureErrorResponse("NotImplemented", "The requested operation is not implemented.")
                .toXmlResponse(501);
    }

    private Response getTableAcl(AzureRequest request, String tableName) {
        Optional<StoredObject> table = store.get(nsKey(request.accountName(), tableName));
        if (table.isEmpty()) {
            return tableNotFound().toXmlResponse(Response.Status.NOT_FOUND.getStatusCode());
        }
        byte[] stored = table.get().data();
        String xml = stored.length == 0
                ? SignedIdentifiers.emptyXml()
                : new String(stored, StandardCharsets.UTF_8);
        return Response.ok(xml, MediaType.APPLICATION_XML).build();
    }

    private Response setTableAcl(AzureRequest request, String tableName) {
        List<SignedIdentifiers.SignedIdentifier> identifiers;
        try {
            identifiers = SignedIdentifiers.parse(new String(
                    StorageControlBody.read(request, StorageControlBody.ACL_LIMIT), StandardCharsets.UTF_8));
        } catch (StorageControlBody.TooLargeException e) {
            return e.toResponse();
        } catch (IOException | XMLStreamException | JacksonException e) {
            LOGGER.debugv("Rejecting table ACL body for {0}: {1}", tableName, e.getMessage());
            return SignedIdentifiers.invalidXmlDocument().toXmlResponse(Response.Status.BAD_REQUEST.getStatusCode());
        }
        if (!SignedIdentifiers.isValid(identifiers, TABLE_SAS_PERMISSIONS)) {
            return SignedIdentifiers.invalidXmlDocument().toXmlResponse(Response.Status.BAD_REQUEST.getStatusCode());
        }
        return mutate(() -> storeTableAcl(request, tableName, identifiers));
    }

    /** Set Table ACL, once its body is read and valid; runs inside the write lock. */
    private Response storeTableAcl(AzureRequest request, String tableName,
                                   List<SignedIdentifiers.SignedIdentifier> identifiers) {
        if (!accountGate.admits(request.storageAdmission())) {
            return StorageAccountGate.refusal().toXmlResponse(Response.Status.NOT_FOUND.getStatusCode());
        }
        String key = nsKey(request.accountName(), tableName);
        Optional<StoredObject> table = store.get(key);
        if (table.isEmpty()) {
            return tableNotFound().toXmlResponse(Response.Status.NOT_FOUND.getStatusCode());
        }
        byte[] acl = identifiers.isEmpty()
                ? new byte[0]
                : SignedIdentifiers.toXml(identifiers).getBytes(StandardCharsets.UTF_8);
        // The record's key is the table's created spelling, whatever casing this request used.
        store.put(key, new StoredObject(table.get().key(), acl, Map.of(), Instant.now(), ""));
        return Response.noContent().build();
    }

    private static Response accountNotFound() {
        return StorageAccountGate.refusal().toODataResponse(Response.Status.NOT_FOUND.getStatusCode());
    }

    /** Azure's answer to a table or entity body that is missing, not JSON or not a JSON object. */
    private static Response unreadableBody() {
        return new AzureErrorResponse("InvalidInput", "An error occurred while processing this request.")
                .toODataResponse(Response.Status.BAD_REQUEST.getStatusCode());
    }

    /** Azure's answer to a body it can parse that holds a property or value the operation does not take. */
    private static Response invalidRequestInput() {
        return new AzureErrorResponse("InvalidInput", "One of the request inputs is not valid.")
                .toODataResponse(Response.Status.BAD_REQUEST.getStatusCode());
    }

    /** Azure's answer to a new table without a name and to a new entity without any property. */
    private static Response propertiesNeedValue() {
        return new AzureErrorResponse("PropertiesNeedValue",
                "The values are not specified for all properties in the entity.")
                .toODataResponse(Response.Status.BAD_REQUEST.getStatusCode());
    }

    private static AzureErrorResponse tableNotFound() {
        return new AzureErrorResponse("TableNotFound", "The table specified does not exist.");
    }

    // -------------------------------------------------------------------------
    // Entity CRUD
    // -------------------------------------------------------------------------

    /** The entity a request body holds, or empty when the body is missing, malformed or not a JSON object. */
    private Optional<Map<String, Object>> parseEntityBody(byte[] body) {
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> entity = objectMapper.readValue(body, Map.class);
            return Optional.ofNullable(entity);
        } catch (JacksonException e) {
            LOGGER.debugv("Entity body cannot be parsed: {0}", e.getMessage());
            return Optional.empty();
        }
    }

    /** As {@link #parseEntityBody}, but empty too when anything but whitespace follows the JSON object. */
    private Optional<Map<String, Object>> parseWholeBody(byte[] body) {
        try {
            Map<String, Object> properties = objectMapper.readerFor(Map.class)
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readValue(body);
            return Optional.ofNullable(properties);
        } catch (JacksonException e) {
            LOGGER.debugv("Body cannot be parsed: {0}", e.getMessage());
            return Optional.empty();
        }
    }

    /** Whether an entity key is absent, null or a string; a key of any other JSON type is refused. */
    private static boolean isStringOrAbsent(Object key) {
        return key == null || key instanceof String;
    }

    private Response insertEntity(AzureRequest request, String tableName, byte[] body) {
        Optional<Map<String, Object>> parsed = parseWholeBody(body);
        if (parsed.isEmpty()) {
            return unreadableBody();
        }
        if (parsed.get().isEmpty()) {
            return propertiesNeedValue();
        }
        if (!isStringOrAbsent(parsed.get().get("PartitionKey")) || !isStringOrAbsent(parsed.get().get("RowKey"))) {
            return invalidRequestInput();
        }
        try {
            Map<String, Object> entity = new LinkedHashMap<>(parsed.get());
            String pk = (String) entity.get("PartitionKey");
            String rk = (String) entity.get("RowKey");
            if (pk == null || rk == null) {
                return new AzureErrorResponse("PropertiesNeedValue",
                        "PartitionKey and RowKey are required.")
                        .toODataResponse(Response.Status.BAD_REQUEST.getStatusCode());
            }
            String key = TableEntityKeys.entityKey(pk, rk);
            String storeKey = objKey(request.accountName(), tableName, key);
            if (store.get(storeKey).isPresent()) {
                return entityAlreadyExists();
            }
            String etag = UUID.randomUUID().toString();
            entity.put("Timestamp", ISO_TIMESTAMP.format(Instant.now()));

            store.put(storeKey,
                    new StoredObject(key, objectMapper.writeValueAsBytes(entity), Map.of(), Instant.now(), etag));

            // Feature 5: Prefer header handling
            String prefer = request.headers().getHeaderString("Prefer");
            if ("return-no-content".equalsIgnoreCase(prefer != null ? prefer.trim() : "")) {
                return Response.noContent()
                        .header("ETag", etag)
                        .header("Preference-Applied", "return-no-content")
                        .build();
            } else {
                return Response.status(Response.Status.CREATED)
                        .type(MediaType.APPLICATION_JSON)
                        .entity(entity)
                        .header("ETag", etag)
                        .header("Preference-Applied", "return-content")
                        .build();
            }
        } catch (JacksonException e) {
            return Response.serverError().build();
        }
    }

    private static Response entityAlreadyExists() {
        return new AzureErrorResponse("EntityAlreadyExists", "The specified entity already exists.")
                .toODataResponse(Response.Status.CONFLICT.getStatusCode());
    }

    private static Response entityNotFound() {
        return new AzureErrorResponse("ResourceNotFound", "The specified resource does not exist.")
                .toODataResponse(Response.Status.NOT_FOUND.getStatusCode());
    }

    private Response getEntity(AzureRequest request, String tableName, String pkRkPart) {
        BatchKeys path = pathKeys(pkRkPart);
        String pk = Objects.requireNonNullElse(path.partitionKey(), "");
        String rk = Objects.requireNonNullElse(path.rowKey(), "");
        // Azure answers a point read outside the SAS key range as it answers a missing entity (.NET Tables live
        // recording ValidateSasCredentialsWithRowKeyAndPartitionKeyRanges), not with AuthorizationFailure.
        if (accessGate.keyRangeRefusal(request, pk, rk).isPresent()) {
            return entityNotFound();
        }
        Optional<StoredObject> object = store.get(objKey(request.accountName(), tableName, TableEntityKeys.entityKey(pk, rk)));

        if (object.isEmpty()) {
            return entityNotFound();
        }

        try {
            Map<String, Object> entity = new LinkedHashMap<>(
                    objectMapper.readValue(object.get().data(), Map.class));
            String etag = object.get().etag();
            entity.put("odata.etag", etag);   // SDKs read etag from the response body
            return Response.ok(entity)
                    .type(MediaType.APPLICATION_JSON)
                    .header("ETag", etag)
                    .build();
        } catch (JacksonException e) {
            return Response.serverError().build();
        }
    }

    /**
     * Features 1, 2, 3: queryEntities with OData $filter, $select projection,
     * and $top + server-side pagination with continuation tokens.
     */
    private Response queryEntities(AzureRequest request, String tableName) {
        // Feature 1: compile $filter predicate
        String filterParam = request.queryParams().get("$filter");
        Predicate<Map<String, Object>> filterPred = ODataFilter.compile(filterParam);

        // Feature 2: parse $select fields
        String selectParam = request.queryParams().get("$select");
        Set<String> selectFields = null;
        if (selectParam != null && !selectParam.isBlank()) {
            selectFields = Arrays.stream(selectParam.split(","))
                    .map(String::trim)
                    .filter(s -> !s.isEmpty())
                    .collect(Collectors.toCollection(LinkedHashSet::new));
        }

        // Feature 3: parse $top and continuation token
        int pageSize = DEFAULT_PAGE_SIZE;
        String topParam = request.queryParams().get("$top");
        if (topParam != null) {
            try {
                int top = Integer.parseInt(topParam.trim());
                pageSize = Math.min(top, DEFAULT_PAGE_SIZE);
            } catch (NumberFormatException ignored) {
                // ignore, use default
            }
        }

        String nextPk = request.queryParams().get("NextPartitionKey");
        String nextRk = request.queryParams().get("NextRowKey");

        // Scan → deserialize keeping EntityWithMeta → filter → sort
        List<TableModel.EntityWithMeta> sorted;
        try {
            sorted = filteredEntities(request.accountName(), tableName,
                    entity -> withinSasKeyRange(request, entity) && filterPred.test(entity));
        } catch (Exception e) {
            return Response.serverError().build();
        }

        // Feature 3: find start index from continuation token
        int startIdx = 0;
        if (nextPk != null && nextRk != null) {
            final String fNextPk = nextPk;
            final String fNextRk = nextRk;
            for (int i = 0; i < sorted.size(); i++) {
                Map<String, Object> entity = sorted.get(i).entity();
                String epk = (String) entity.getOrDefault("PartitionKey", "");
                String erk = (String) entity.getOrDefault("RowKey", "");
                int pkCmp = epk.compareTo(fNextPk);
                if (pkCmp > 0 || (pkCmp == 0 && erk.compareTo(fNextRk) >= 0)) {
                    startIdx = i;
                    break;
                }
                // If we never find the position, startIdx stays 0 (or we can set it to size)
                if (i == sorted.size() - 1) {
                    startIdx = sorted.size(); // no matches
                }
            }
        }

        // Slice the page
        int endIdx = Math.min(startIdx + pageSize, sorted.size());
        List<TableModel.EntityWithMeta> page = sorted.subList(startIdx, endIdx);

        // Determine if there are more results and build continuation token
        boolean hasMore = endIdx < sorted.size();
        String continuationPk = null;
        String continuationRk = null;
        if (hasMore) {
            TableModel.EntityWithMeta nextEntity = sorted.get(endIdx);
            continuationPk = (String) nextEntity.entity().getOrDefault("PartitionKey", "");
            continuationRk = (String) nextEntity.entity().getOrDefault("RowKey", "");
        }

        // Feature 2: $select projection
        final Set<String> finalSelectFields = selectFields;
        List<Map<String, Object>> projected = page.stream()
                .map(em -> projectEntity(em.entity(), em.stored(), finalSelectFields))
                .collect(Collectors.toList());

        Response.ResponseBuilder rb = Response.ok(new TableModel.EntityListResponse(projected))
                .type(MediaType.APPLICATION_JSON);

        if (hasMore) {
            rb.header("x-ms-continuation-NextPartitionKey", continuationPk);
            rb.header("x-ms-continuation-NextRowKey", continuationRk);
        }

        return rb.build();
    }

    /**
     * Project an entity map according to $select rules (Feature 2).
     * Always includes PartitionKey, RowKey, Timestamp, and odata.etag.
     */
    private Map<String, Object> projectEntity(Map<String, Object> entity, StoredObject stored, Set<String> selectFields) {
        Map<String, Object> result = new LinkedHashMap<>();

        if (selectFields == null) {
            // Include all entity fields
            result.putAll(entity);
            // Inject odata.etag
            result.put("odata.etag", stored.etag());
        } else {
            // Always include system fields
            result.put("PartitionKey", entity.get("PartitionKey"));
            result.put("RowKey", entity.get("RowKey"));
            result.put("Timestamp", entity.get("Timestamp"));
            result.put("odata.etag", stored.etag());

            // Include selected fields
            for (String field : selectFields) {
                if (entity.containsKey(field)) {
                    result.put(field, entity.get(field));
                }
                // Include odata.type annotation if present
                String typeAnnotation = field + "@odata.type";
                if (entity.containsKey(typeAnnotation)) {
                    result.put(typeAnnotation, entity.get(typeAnnotation));
                }
            }
        }

        return result;
    }

    /**
     * Feature 4: deleteEntity with ETag checking and 404 when not found.
     */
    private Response deleteEntity(AzureRequest request, String tableName, String pkRkPart) {
        BatchKeys path = pathKeys(pkRkPart);
        String pk = Objects.requireNonNullElse(path.partitionKey(), "");
        String rk = Objects.requireNonNullElse(path.rowKey(), "");
        String storeKey = objKey(request.accountName(), tableName, TableEntityKeys.entityKey(pk, rk));

        Optional<StoredObject> existing = store.get(storeKey);
        if (existing.isEmpty()) {
            return new AzureErrorResponse("ResourceNotFound", "The specified resource does not exist.")
                    .toODataResponse(Response.Status.NOT_FOUND.getStatusCode());
        }

        String ifMatch = request.headers().getHeaderString("If-Match");
        Response etagCheck = checkEtag(ifMatch, existing.get());
        if (etagCheck != null) return etagCheck;

        store.delete(storeKey);
        return Response.noContent().build();
    }

    /**
     * Feature 4: updateEntity with ETag checking.
     * PUT = full replace; MERGE/PATCH = partial merge.
     */
    private Response updateEntity(AzureRequest request, String tableName, String pkRkPart, String method,
                                  byte[] body) {
        Optional<Map<String, Object>> parsed = parseEntityBody(body);
        if (parsed.isEmpty()) {
            return unreadableBody();
        }
        try {
            Map<String, Object> incoming = new LinkedHashMap<>(parsed.get());
            // Azure keeps the path's keys and ignores any the body names; the body's serve only a path without them.
            BatchKeys path = pathKeys(pkRkPart);
            String pk = Objects.requireNonNullElse(path.partitionKey(), "");
            String rk = Objects.requireNonNullElse(path.rowKey(), "");
            if (!path.complete()) {
                pk = Objects.requireNonNullElse(stringOrNull(incoming.get("PartitionKey")), "");
                rk = Objects.requireNonNullElse(stringOrNull(incoming.get("RowKey")), "");
            }
            incoming.put("PartitionKey", pk);
            incoming.put("RowKey", rk);
            if (pk.isEmpty() || rk.isEmpty()) {
                return new AzureErrorResponse("PropertiesNeedValue",
                        "PartitionKey and RowKey are required.")
                        .toODataResponse(Response.Status.BAD_REQUEST.getStatusCode());
            }
            String key = TableEntityKeys.entityKey(pk, rk);
            String storeKey = objKey(request.accountName(), tableName, key);

            Optional<StoredObject> existing = store.get(storeKey);

            // Feature 4: ETag check
            String ifMatch = request.headers().getHeaderString("If-Match");
            Response etagCheck = checkEtag(ifMatch, existing.orElse(null));
            if (etagCheck != null) return etagCheck;

            Map<String, Object> entity;
            if ("MERGE".equalsIgnoreCase(method) || "PATCH".equalsIgnoreCase(method)) {
                // Partial merge: read existing and overlay new fields
                if (existing.isPresent()) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> existingEntity = new LinkedHashMap<>(
                            objectMapper.readValue(existing.get().data(), Map.class));
                    existingEntity.putAll(incoming);
                    entity = existingEntity;
                } else {
                    entity = incoming;
                }
            } else {
                // PUT: full replace
                entity = incoming;
            }

            String etag = UUID.randomUUID().toString();
            entity.put("Timestamp", ISO_TIMESTAMP.format(Instant.now()));

            store.put(storeKey,
                    new StoredObject(key, objectMapper.writeValueAsBytes(entity), Map.of(), Instant.now(), etag));

            return Response.noContent()
                    .header("ETag", etag)
                    .build();
        } catch (JacksonException e) {
            // The request parsed, so this is the stored entity: the emulator's fault and not the client's.
            LOGGER.errorf(e, "Cannot read or write the stored entity in table %s", tableName);
            return Response.serverError().build();
        }
    }

    /**
     * Feature 4: Check If-Match header against a stored object's etag.
     * Returns a non-null Response if the check fails, null if it passes.
     */
    private Response checkEtag(String ifMatch, StoredObject stored) {
        if (ifMatch == null || ifMatch.isBlank()) {
            return null; // no check required
        }
        if ("*".equals(ifMatch.trim())) {
            // Entity must exist
            if (stored == null) {
                return new AzureErrorResponse("ResourceNotFound", "The specified resource does not exist.")
                        .toODataResponse(Response.Status.NOT_FOUND.getStatusCode());
            }
            return null; // exists, pass
        }
        // Specific etag comparison
        String requestedEtag = ifMatch.trim();
        if (requestedEtag.startsWith("\"") && requestedEtag.endsWith("\"")) {
            requestedEtag = requestedEtag.substring(1, requestedEtag.length() - 1);
        }
        if (stored == null || !requestedEtag.equals(stored.etag())) {
            // 412 Precondition Failed — raw OData error shape
            Map<String, Object> errorBody = Map.of(
                    "odata.error", Map.of(
                            "code", "UpdateConditionNotSatisfied",
                            "message", Map.of(
                                    "lang", "en-US",
                                    "value", "The update condition specified in the request was not satisfied."
                            )
                    )
            );
            try {
                return Response.status(412)
                        .type(MediaType.APPLICATION_JSON)
                        .entity(objectMapper.writeValueAsString(errorBody))
                        .build();
            } catch (JacksonException e) {
                return Response.status(412).build();
            }
        }
        return null; // etag matches, pass
    }

    // -------------------------------------------------------------------------
    // Feature 6: $batch — Entity Group Transactions
    // -------------------------------------------------------------------------

    private Response executeBatch(AzureRequest request) {
        try {
            byte[] bodyBytes = request.bodyStream().readAllBytes();
            String body = new String(bodyBytes, StandardCharsets.UTF_8);

            // Extract outer boundary from Content-Type header
            String contentType = request.headers().getHeaderString("Content-Type");
            String outerBoundary = extractBoundary(contentType);
            if (outerBoundary == null) {
                return new AzureErrorResponse("InvalidInput", "Missing or invalid Content-Type boundary.")
                        .toODataResponse(400);
            }

            // Split on outer boundary
            String[] outerParts = splitOnBoundary(body, outerBoundary);
            // outerParts[0] = preamble, outerParts[last] = terminator (or empty after --)
            // We process parts 1..n-1 (skip preamble and terminator)

            // Collect all batch operations
            record BatchOp(
                String accountName, String tableName, String method,
                String pkRkPart, Map<String, Object> entityBody, String ifMatch
            ) {}

            List<BatchOp> ops = new ArrayList<>();

            for (int i = 1; i < outerParts.length - 1; i++) {
                String outerPart = outerParts[i];

                // Parse inner Content-Type to get changeset boundary
                String innerContentType = extractHeaderFromPart(outerPart, "Content-Type");
                if (innerContentType == null) continue;
                String changesetBoundary = extractBoundary(innerContentType);
                if (changesetBoundary == null) continue;

                // Extract body of outer part (after blank line)
                String outerBody = extractBodyAfterHeaders(outerPart);
                if (outerBody == null) continue;

                // Split on changeset boundary
                String[] innerParts = splitOnBoundary(outerBody, changesetBoundary);

                for (int j = 1; j < innerParts.length - 1; j++) {
                    String innerPart = innerParts[j];

                    // Find double-blank-line separator to get embedded HTTP request
                    String embeddedHttp = extractBodyAfterHeaders(innerPart);
                    if (embeddedHttp == null) continue;

                    // Parse embedded HTTP request
                    // First line: METHOD /path HTTP/1.1
                    String[] lines = embeddedHttp.split("\r\n|\n", -1);
                    if (lines.length == 0) continue;

                    String requestLine = lines[0].trim();
                    String[] requestParts = requestLine.split("\\s+", 3);
                    if (requestParts.length < 2) continue;

                    String opPath = requestParts[1];

                    // Parse headers until blank line, then body
                    Map<String, String> embeddedHeaders = new LinkedHashMap<>();
                    int bodyStart = 1;
                    for (int k = 1; k < lines.length; k++) {
                        String line = lines[k];
                        if (line.isBlank()) {
                            bodyStart = k + 1;
                            break;
                        }
                        int colonIdx = line.indexOf(':');
                        if (colonIdx > 0) {
                            embeddedHeaders.put(
                                    line.substring(0, colonIdx).trim().toLowerCase(),
                                    line.substring(colonIdx + 1).trim()
                            );
                        }
                    }

                    // Collect body lines
                    StringBuilder embeddedBodySb = new StringBuilder();
                    for (int k = bodyStart; k < lines.length; k++) {
                        if (k > bodyStart) embeddedBodySb.append("\n");
                        embeddedBodySb.append(lines[k]);
                    }
                    String embeddedBody = embeddedBodySb.toString().trim();
                    String opMethod = effectiveMethod(requestParts[0], embeddedHeaders.get("x-http-method"));

                    // Parse path: strip scheme+host (for absolute URLs) + account prefix
                    // Handles both relative (/devstoreaccount1-table/Table) and
                    // absolute (http://host:port/devstoreaccount1-table/Table) URLs
                    String opAccountName = request.accountName();
                    String tablePortion = opPath;
                    if (tablePortion.contains("://")) {
                        // Absolute URL: extract path portion after host:port
                        int schemeEnd = tablePortion.indexOf("://");
                        int pathStart = tablePortion.indexOf('/', schemeEnd + 3);
                        tablePortion = (pathStart >= 0) ? tablePortion.substring(pathStart) : "/";
                    }
                    if (tablePortion.startsWith("/")) {
                        tablePortion = tablePortion.substring(1);
                    }
                    // Strip account-service prefix (e.g. "devstoreaccount1-table/")
                    int slashIdx = tablePortion.indexOf('/');
                    if (slashIdx > 0) {
                        tablePortion = tablePortion.substring(slashIdx + 1);
                    }
                    tablePortion = batchTargetPath(tablePortion);

                    // Parse tableName and pkRkPart (same logic as main routing)
                    String opTableName;
                    String opPkRkPart = "";
                    if (tablePortion.contains("(")) {
                        opTableName = tablePortion.substring(0, tablePortion.indexOf("("));
                        opPkRkPart = tablePortion.substring(
                                tablePortion.indexOf("(") + 1,
                                tablePortion.lastIndexOf(")"));
                    } else {
                        opTableName = tablePortion;
                    }

                    // Parse entity body if present
                    Map<String, Object> entityBody = null;
                    if (!embeddedBody.isEmpty()) {
                        try {
                            @SuppressWarnings("unchecked")
                            Map<String, Object> parsed = objectMapper.readValue(embeddedBody, Map.class);
                            entityBody = parsed;
                        } catch (Exception ignored) {
                            entityBody = new LinkedHashMap<>();
                        }
                    }

                    String ifMatch = embeddedHeaders.get("if-match");

                    ops.add(new BatchOp(opAccountName, opTableName, opMethod, opPkRkPart, entityBody, ifMatch));
                }
            }

            // Parsing above needs no lock; snapshot, execution and rollback must not interleave
            // with other writes, or a rollback could overwrite them.
            synchronized (writeLock) {
                // The whole request is refused, not one of its operations: they all address the request's account.
                if (!accountGate.admits(request.storageAdmission())) {
                    return accountNotFound();
                }
                // Execute atomically: save originals before starting
                Map<String, Optional<StoredObject>> originals = new LinkedHashMap<>();
                for (BatchOp op : ops) {
                    BatchKeys keys = batchOperationKeys(op.method(), op.pkRkPart(), op.entityBody());
                    if (keys.complete()) {
                        String storeKey = objKey(op.accountName(), op.tableName(),
                                TableEntityKeys.entityKey(keys.partitionKey(), keys.rowKey()));
                        originals.putIfAbsent(storeKey, store.get(storeKey));
                    }
                }

                // Execute all operations, collecting results
                List<Response> results = new ArrayList<>();
                boolean failed = false;
                int failedIdx = -1;
                Response failedResponse = null;

                // Azure authorizes every operation before it runs any, so a refusal wins over a missing table.
                for (int i = 0; i < ops.size(); i++) {
                    BatchOp op = ops.get(i);
                    Optional<StorageAccessRefusal> refusedOp = accessGate.batchOperationRefusal(request,
                            op.tableName(), op.method(), op.pkRkPart(), op.entityBody(), op.ifMatch(),
                            table -> tableAcl(op.accountName(), table));
                    if (refusedOp.isPresent()) {
                        return buildErrorBatchResponse(i, refusedOp.get().toOData());
                    }
                }

                for (int i = 0; i < ops.size(); i++) {
                    BatchOp op = ops.get(i);
                    Response opResponse = executeBatchOp(op.accountName(), op.tableName(),
                            op.method(), op.pkRkPart(), op.entityBody(), op.ifMatch());
                    results.add(opResponse);
                    if (opResponse.getStatus() >= 400) {
                        failed = true;
                        failedIdx = i;
                        failedResponse = opResponse;
                        break;
                    }
                }

                if (failed) {
                    // Restore all originals
                    for (Map.Entry<String, Optional<StoredObject>> entry : originals.entrySet()) {
                        if (entry.getValue().isPresent()) {
                            store.put(entry.getKey(), entry.getValue().get());
                        } else {
                            store.delete(entry.getKey());
                        }
                    }
                    // Return error batch response
                    return buildErrorBatchResponse(failedIdx, failedResponse);
                }

                // Build successful multipart response
                return buildBatchResponse(ops.stream().map(BatchOp::method).toList(), results);
            }

        } catch (Exception e) {
            LOGGER.errorf(e, "Error executing batch");
            return Response.serverError().build();
        }
    }

    /**
     * Execute a single batch operation using the direct overloads.
     */
    private Response executeBatchOp(String accountName, String tableName, String method,
                                     String pkRkPart, Map<String, Object> entityBody, String ifMatch) {
        if (!tableExists(accountName, tableName)) {
            return tableNotFound().toODataResponse(Response.Status.NOT_FOUND.getStatusCode());
        }
        if (isBatchInsert(method, pkRkPart)) {
            // INSERT
            return insertEntityDirect(accountName, tableName, entityBody);
        }
        // Checked before the store is touched: a target naming no entity was not snapshotted for rollback.
        Optional<Response> badTarget = batchTargetRefusal(accountName, tableName, method, pkRkPart);
        if (badTarget.isPresent()) {
            return badTarget.get();
        }
        if ("PUT".equalsIgnoreCase(method) || "MERGE".equalsIgnoreCase(method) || "PATCH".equalsIgnoreCase(method)) {
            return updateEntityDirect(accountName, tableName, method, pkRkPart, entityBody, ifMatch);
        } else if ("DELETE".equalsIgnoreCase(method)) {
            return deleteEntityDirect(accountName, tableName, pkRkPart, ifMatch);
        } else {
            return new AzureErrorResponse("NotImplemented", "The requested operation is not implemented.")
                    .toODataResponse(501);
        }
    }

    /**
     * Direct INSERT for batch — always returns 201 + body (Prefer: return-content behavior).
     */
    private Response insertEntityDirect(String accountName, String tableName, Map<String, Object> entityBody) {
        try {
            if (entityBody == null) {
                return new AzureErrorResponse("PropertiesNeedValue", "Entity body is required.")
                        .toODataResponse(400);
            }
            Map<String, Object> entity = new LinkedHashMap<>(entityBody);
            String pk = (String) entity.get("PartitionKey");
            String rk = (String) entity.get("RowKey");
            if (pk == null || rk == null) {
                return new AzureErrorResponse("PropertiesNeedValue", "PartitionKey and RowKey are required.")
                        .toODataResponse(400);
            }
            String key = TableEntityKeys.entityKey(pk, rk);
            String storeKey = objKey(accountName, tableName, key);
            if (store.get(storeKey).isPresent()) {
                return entityAlreadyExists();
            }
            String etag = UUID.randomUUID().toString();
            entity.put("Timestamp", ISO_TIMESTAMP.format(Instant.now()));

            store.put(storeKey,
                    new StoredObject(key, objectMapper.writeValueAsBytes(entity), Map.of(), Instant.now(), etag));

            return Response.status(201)
                    .type(MediaType.APPLICATION_JSON)
                    .entity(entity)
                    .header("ETag", etag)
                    .build();
        } catch (JacksonException e) {
            return Response.serverError().build();
        }
    }

    /**
     * Direct UPDATE/MERGE for batch — returns 204 on success.
     */
    private Response updateEntityDirect(String accountName, String tableName, String method,
                                         String pkRkPart, Map<String, Object> entityBody, String ifMatch) {
        try {
            if (entityBody == null) entityBody = new LinkedHashMap<>();
            Map<String, Object> incoming = new LinkedHashMap<>(entityBody);
            BatchKeys keys = batchOperationKeys(method, pkRkPart, incoming);
            String pk = keys.partitionKey();
            String rk = keys.rowKey();
            if (pk == null || pk.isEmpty() || rk == null || rk.isEmpty()) {
                return new AzureErrorResponse("PropertiesNeedValue", "PartitionKey and RowKey are required.")
                        .toODataResponse(400);
            }
            incoming.put("PartitionKey", pk);
            incoming.put("RowKey", rk);
            String key = TableEntityKeys.entityKey(pk, rk);
            String storeKey = objKey(accountName, tableName, key);
            Optional<StoredObject> existing = store.get(storeKey);

            Response etagCheck = checkEtag(ifMatch, existing.orElse(null));
            if (etagCheck != null) return etagCheck;

            Map<String, Object> entity;
            if ("MERGE".equalsIgnoreCase(method) || "PATCH".equalsIgnoreCase(method)) {
                if (existing.isPresent()) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> existingEntity = new LinkedHashMap<>(
                            objectMapper.readValue(existing.get().data(), Map.class));
                    existingEntity.putAll(incoming);
                    entity = existingEntity;
                } else {
                    entity = incoming;
                }
            } else {
                entity = incoming;
            }

            String etag = UUID.randomUUID().toString();
            entity.put("Timestamp", ISO_TIMESTAMP.format(Instant.now()));

            store.put(storeKey,
                    new StoredObject(key, objectMapper.writeValueAsBytes(entity), Map.of(), Instant.now(), etag));

            return Response.noContent().header("ETag", etag).build();
        } catch (JacksonException e) {
            return Response.serverError().build();
        }
    }

    /**
     * Direct DELETE for batch — returns 204 on success.
     */
    private Response deleteEntityDirect(String accountName, String tableName, String pkRkPart, String ifMatch) {
        BatchKeys keys = batchOperationKeys("DELETE", pkRkPart, null);
        String storeKey = objKey(accountName, tableName, TableEntityKeys.entityKey(keys.partitionKey(), keys.rowKey()));

        Optional<StoredObject> existing = store.get(storeKey);
        if (existing.isEmpty()) {
            return new AzureErrorResponse("ResourceNotFound", "The specified resource does not exist.")
                    .toODataResponse(404);
        }

        Response etagCheck = checkEtag(ifMatch, existing.get());
        if (etagCheck != null) return etagCheck;

        store.delete(storeKey);
        return Response.noContent().build();
    }

    /**
     * Build the multipart batch response for a set of successful operations.
     */
    private Response buildBatchResponse(List<String> methods, List<Response> results) {
        String batchId = UUID.randomUUID().toString().replace("-", "");
        String changesetId = UUID.randomUUID().toString().replace("-", "");
        String batchBoundary = "batchresponse_" + batchId;
        String changesetBoundary = "changesetresponse_" + changesetId;

        StringBuilder sb = new StringBuilder();

        sb.append("--").append(batchBoundary).append("\r\n");
        sb.append("Content-Type: multipart/mixed; boundary=").append(changesetBoundary).append("\r\n");
        sb.append("\r\n");

        for (int i = 0; i < results.size(); i++) {
            Response r = results.get(i);
            sb.append("--").append(changesetBoundary).append("\r\n");
            sb.append("Content-Type: application/http\r\n");
            sb.append("Content-Transfer-Encoding: binary\r\n");
            sb.append("\r\n");

            int status = r.getStatus();
            String statusText = statusText(status);
            sb.append("HTTP/1.1 ").append(status).append(" ").append(statusText).append("\r\n");

            // ETag header if present
            Object etagHdr = r.getHeaders().getFirst("ETag");
            if (etagHdr != null) {
                sb.append("ETag: ").append(etagHdr).append("\r\n");
            }

            // Body: only include for error responses (4xx/5xx).
            // Success sub-responses must NOT carry a JSON body — several SDKs
            // (Node @azure/data-tables) call their error handler on ANY JSON body
            // regardless of the HTTP status, so an entity payload in a 201 response
            // would be misinterpreted as a failure.
            Object entity = r.getEntity();
            if (entity != null && status >= 400) {
                String bodyStr;
                if (entity instanceof String s) {
                    bodyStr = s;
                } else {
                    try {
                        bodyStr = objectMapper.writeValueAsString(entity);
                    } catch (Exception e) {
                        bodyStr = entity.toString();
                    }
                }
                if (!bodyStr.isBlank()) {
                    sb.append("Content-Type: application/json\r\n");
                    sb.append("\r\n");
                    sb.append(bodyStr).append("\r\n");
                } else {
                    sb.append("\r\n");
                }
            } else {
                sb.append("\r\n");
            }
        }

        sb.append("--").append(changesetBoundary).append("--\r\n");
        sb.append("--").append(batchBoundary).append("--\r\n");

        return Response.status(202)
                .type("multipart/mixed; boundary=" + batchBoundary)
                .entity(sb.toString())
                .build();
    }

    /**
     * Build an error batch response for a failed operation.
     */
    /**
     * Azure prefixes the OData error message of a failed changeset with the failing operation's
     * index ("1:The specified entity already exists."); the SDKs parse it to report which action failed.
     */
    private String withFailedIndex(int failedIdx, Object entity) {
        if (entity == null) {
            return "";
        }
        try {
            JsonNode body = entity instanceof String s ? objectMapper.readTree(s) : objectMapper.valueToTree(entity);
            JsonNode message = body.path("odata.error").path("message");
            if (message instanceof ObjectNode messageNode && message.path("value").isString()) {
                messageNode.put("value", failedIdx + ":" + message.path("value").asString());
            }
            return objectMapper.writeValueAsString(body);
        } catch (JacksonException | IllegalArgumentException e) {
            LOGGER.debugv("Batch error body is not an OData error, returning it unchanged: {0}", e.getMessage());
            return entity.toString();
        }
    }

    private Response buildErrorBatchResponse(int failedIdx, Response failedResponse) {
        String batchId = UUID.randomUUID().toString().replace("-", "");
        String changesetId = UUID.randomUUID().toString().replace("-", "");
        String batchBoundary = "batchresponse_" + batchId;
        String changesetBoundary = "changesetresponse_" + changesetId;

        int status = failedResponse.getStatus();
        String statusText = statusText(status);

        String bodyStr = withFailedIndex(failedIdx, failedResponse.getEntity());

        StringBuilder sb = new StringBuilder();
        sb.append("--").append(batchBoundary).append("\r\n");
        sb.append("Content-Type: multipart/mixed; boundary=").append(changesetBoundary).append("\r\n");
        sb.append("\r\n");
        sb.append("--").append(changesetBoundary).append("\r\n");
        sb.append("Content-Type: application/http\r\n");
        sb.append("Content-Transfer-Encoding: binary\r\n");
        sb.append("\r\n");
        sb.append("HTTP/1.1 ").append(status).append(" ").append(statusText).append("\r\n");
        if (!bodyStr.isBlank()) {
            sb.append("Content-Type: application/json\r\n");
            sb.append("\r\n");
            sb.append(bodyStr).append("\r\n");
        } else {
            sb.append("\r\n");
        }
        sb.append("--").append(changesetBoundary).append("--\r\n");
        sb.append("--").append(batchBoundary).append("--\r\n");

        return Response.status(202)
                .type("multipart/mixed; boundary=" + batchBoundary)
                .entity(sb.toString())
                .build();
    }

    // -------------------------------------------------------------------------
    // MIME parsing helpers for $batch
    // -------------------------------------------------------------------------

    /**
     * Extract the boundary parameter from a Content-Type header value.
     * e.g. "multipart/mixed; boundary=abc123" → "abc123"
     */
    private String extractBoundary(String contentType) {
        if (contentType == null) return null;
        for (String part : contentType.split(";")) {
            String trimmed = part.trim();
            if (trimmed.toLowerCase().startsWith("boundary=")) {
                String boundary = trimmed.substring("boundary=".length()).trim();
                // Strip surrounding quotes if present
                if (boundary.startsWith("\"") && boundary.endsWith("\"")) {
                    boundary = boundary.substring(1, boundary.length() - 1);
                }
                return boundary;
            }
        }
        return null;
    }

    /**
     * Split a multipart body on the given boundary.
     * Splits on "--boundary" (RFC 2046: the first boundary has no preceding CRLF,
     * but subsequent ones do — we handle both by splitting on the bare delimiter
     * and stripping the leading CRLF/LF from each resulting part).
     */
    private String[] splitOnBoundary(String body, String boundary) {
        String[] parts = body.split(Pattern.quote("--" + boundary), -1);
        // Strip leading CRLF or LF from each part (artifact of the delimiter encoding)
        for (int i = 0; i < parts.length; i++) {
            String p = parts[i];
            if (p.startsWith("\r\n")) parts[i] = p.substring(2);
            else if (p.startsWith("\n")) parts[i] = p.substring(1);
        }
        return parts;
    }

    /**
     * Extract the value of a named header from a MIME part string.
     * The part starts with MIME headers, one per line.
     */
    private String extractHeaderFromPart(String part, String headerName) {
        String[] lines = part.split("\r\n|\n", -1);
        for (String line : lines) {
            if (line.isBlank()) break;
            int colonIdx = line.indexOf(':');
            if (colonIdx > 0) {
                String name = line.substring(0, colonIdx).trim();
                if (name.equalsIgnoreCase(headerName)) {
                    return line.substring(colonIdx + 1).trim();
                }
            }
        }
        return null;
    }

    /**
     * Extract the body of a MIME part (the content after the first blank line).
     */
    private String extractBodyAfterHeaders(String part) {
        // Try \r\n\r\n first
        int idx = part.indexOf("\r\n\r\n");
        if (idx >= 0) {
            return part.substring(idx + 4);
        }
        // Fallback to \n\n
        idx = part.indexOf("\n\n");
        if (idx >= 0) {
            return part.substring(idx + 2);
        }
        return null;
    }

    // -------------------------------------------------------------------------
    // Utility helpers
    // -------------------------------------------------------------------------

    public void clear() {
        store.clear();
    }

    private String statusText(int status) {
        return switch (status) {
            case 200 -> "OK";
            case 201 -> "Created";
            case 204 -> "No Content";
            case 400 -> "Bad Request";
            case 403 -> "Forbidden";
            case 404 -> "Not Found";
            case 405 -> "Method Not Allowed";
            case 409 -> "Conflict";
            case 412 -> "Precondition Failed";
            case 500 -> "Internal Server Error";
            case 501 -> "Not Implemented";
            default  -> "Unknown";
        };
    }

    private String extractTableNameFromTablesPath(String path) {
        int start = path.indexOf("'");
        int end = path.lastIndexOf("'");
        if (start != -1 && end != -1 && start < end) {
            return path.substring(start + 1, end);
        }
        return "";
    }

    /** The partition and row keys a {@code $batch} operation acts on; a key it does not name is null. */
    record BatchKeys(String partitionKey, String rowKey) {
        boolean complete() {
            return partitionKey != null && rowKey != null;
        }
    }

    /**
     * A {@code $batch} insert: a POST. A PUT with no keys in its target is not an insert: Azure answers it
     * {@code 405 MethodNotAllowed} (live probe 2026-12-14), see {@link #batchTargetRefusal}.
     */
    static boolean isBatchInsert(String method, String pkRkPart) {
        return "POST".equalsIgnoreCase(method);
    }

    /**
     * Azure's answer to a {@code $batch} update, merge or delete whose target does not name an entity (live probe
     * 2026-12-14, inside a changeset): with no key tuple, {@code /table} or {@code /table()}, {@code 405
     * MethodNotAllowed}; with a tuple that does not name both keys, {@code 400 InvalidInput}. Either fails the
     * changeset as any failed operation does.
     */
    static Optional<Response> batchTargetRefusal(String accountName, String tableName, String method,
                                                 String pkRkPart) {
        if (!isBatchEntityWrite(method)) {
            return Optional.empty();
        }
        if (pkRkPart.isBlank()) {
            return Optional.of(new AzureErrorResponse("MethodNotAllowed",
                    "The requested method is not allowed on the specified resource.").toODataResponse(405));
        }
        if (pathKeys(pkRkPart).complete()) {
            return Optional.empty();
        }
        return Optional.of(new AzureErrorResponse("InvalidInput",
                "The number of keys specified in the URI does not match number of key properties for the resource '"
                        + accountName + "." + tableName + "'.").toODataResponse(400));
    }

    private static boolean isBatchEntityWrite(String method) {
        return switch (method.toUpperCase(Locale.ROOT)) {
            case "PUT", "MERGE", "PATCH", "DELETE" -> true;
            default -> false;
        };
    }

    /**
     * The keys a {@code $batch} operation acts on, for the access gate, the rollback snapshot and the executors alike so
     * that all of them read the same entity: an insert takes the body's keys, and a delete, update or merge the path's.
     * Azure ignores the body's keys of an update or merge, in a batch as alone (live probe 2026-12-13), and never falls
     * back to them: a target that does not name both keys is refused before it runs (live probe 2026-12-14), see
     * {@link #batchTargetRefusal}.
     */
    static BatchKeys batchOperationKeys(String method, String pkRkPart, Map<String, Object> body) {
        if (isBatchInsert(method, pkRkPart)) {
            return bodyKeys(body);
        }
        return pathKeys(pkRkPart);
    }

    private static BatchKeys bodyKeys(Map<String, Object> body) {
        if (body == null) {
            return new BatchKeys(null, null);
        }
        return new BatchKeys(stringOrNull(body.get("PartitionKey")), stringOrNull(body.get("RowKey")));
    }

    private static String stringOrNull(Object value) {
        if (value instanceof String text) {
            return text;
        }
        return null;
    }

    /**
     * The keys an entity path's parentheses name ({@code PartitionKey='...',RowKey='...'}), read as an OData key
     * tuple: each literal runs to its closing quote, with a doubled quote ({@code ''}) read as one quote, so text
     * such as {@code RowKey=''x''} inside the PartitionKey literal belongs to that key and names nothing. Update and
     * Merge store under these keys, so {@code PartitionKey='O''Brien'} names the entity an insert stored as
     * {@code O'Brien}. A key the tuple does not name is null and an empty literal is the empty key; a tuple that does
     * not parse (an unclosed or unquoted literal, a key named twice) names neither key.
     */
    static BatchKeys pathKeys(String pkRkPart) {
        Map<String, String> keys = parseKeyTuple(pkRkPart);
        return new BatchKeys(keys.get("PartitionKey"), keys.get("RowKey"));
    }

    private static Map<String, String> parseKeyTuple(String part) {
        Map<String, String> keys = new LinkedHashMap<>();
        if (part.isBlank()) {
            return keys;
        }
        int i = 0;
        while (i <= part.length()) {
            int equals = part.indexOf('=', i);
            if (equals < 0) {
                return Map.of();
            }
            String name = part.substring(i, equals).trim();
            int open = skipSpaces(part, equals + 1);
            if (open >= part.length() || part.charAt(open) != '\'') {
                return Map.of();
            }
            StringBuilder value = new StringBuilder();
            int close = readQuotedLiteral(part, open + 1, value);
            if (close < 0) {
                return Map.of();
            }
            if (keys.putIfAbsent(name, value.toString()) != null) {
                return Map.of();
            }
            int next = skipSpaces(part, close + 1);
            if (next == part.length()) {
                return keys;
            }
            if (part.charAt(next) != ',') {
                return Map.of();
            }
            i = next + 1;
        }
        return Map.of();
    }

    /** Reads a quoted literal's text from {@code start} into {@code value}; the closing quote's index, or -1. */
    private static int readQuotedLiteral(String part, int start, StringBuilder value) {
        int i = start;
        while (i < part.length()) {
            char c = part.charAt(i);
            if (c != '\'') {
                value.append(c);
                i++;
                continue;
            }
            if (i + 1 < part.length() && part.charAt(i + 1) == '\'') {
                value.append('\'');
                i += 2;
                continue;
            }
            return i;
        }
        return -1;
    }

    private static int skipSpaces(String part, int start) {
        int i = start;
        while (i < part.length() && part.charAt(i) == ' ') {
            i++;
        }
        return i;
    }

    /**
     * The path of a {@code $batch} operation's request target, without its query, percent-decoded once with path
     * semantics ({@code +} stays a plus), as the routing filter decodes a standalone request's path. SDKs encode the
     * keys in the target (a space as {@code %20}, a percent sign as {@code %25}), so the operation, its access check
     * and its rollback snapshot read the keys the entity was stored under. A target with a malformed escape is kept
     * as sent.
     */
    static String batchTargetPath(String target) {
        int query = target.indexOf('?');
        String path = query < 0 ? target : target.substring(0, query);
        try {
            return URLDecoder.decode(path.replace("+", "%2B"), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            LOGGER.debugv("Keeping the $batch target {0} undecoded: {1}", path, e.getMessage());
            return path;
        }
    }

    private static String nsKey(String accountName, String tableName) {
        return NS_PREFIX + accountName + "/" + TableEntityKeys.tableSegment(tableName);
    }

    private static String objKey(String accountName, String tableName, String key) {
        return accountName + "/" + TableEntityKeys.tableSegment(tableName) + "/" + key;
    }
}
