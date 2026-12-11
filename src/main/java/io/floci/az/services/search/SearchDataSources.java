package io.floci.az.services.search;

import io.floci.az.core.AzureRequest;
import io.floci.az.services.search.SearchDocuments.Refused;
import io.floci.az.services.search.SearchResourceCrud.Entry;
import io.floci.az.services.search.SearchResourceCrud.Scope;
import io.floci.core.storage.StorageFactory;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The data sources of the search services: the {@code /datasources} operations of the data-plane spec. A data
 * source names where an indexer reads from: its {@code type}, a connection string and a {@code container}.
 *
 * <ul>
 *   <li>The connection string is kept and never answered: a read shows {@code "credentials": {"connectionString":
 *       null}}, as the SDK test recordings show. An update that sends {@code <unchanged>} keeps the stored one, and
 *       {@code <redacted>} clears it, as the spec describes.</li>
 *   <li>Every {@code type} the {@code 2026-04-01} spec lists is stored. floci-az's indexers read {@code azureblob},
 *       {@code adlsgen2}, {@code azuretable} and {@code cosmosdb} only; see {@link SearchIndexerSources}.</li>
 *   <li>A missing data source and an unknown type are answered in the recorded words.</li>
 * </ul>
 */
@ApplicationScoped
public class SearchDataSources {

    static final String AZURE_BLOB = "azureblob";
    static final String ADLS_GEN2 = "adlsgen2";
    static final String AZURE_TABLE = "azuretable";
    static final String COSMOS_DB = "cosmosdb";
    /** The {@code SearchIndexerDataSourceType} values of api-version {@code 2026-04-01}. */
    static final Set<String> TYPES = Set.of("azuresql", COSMOS_DB, AZURE_BLOB, AZURE_TABLE, "mysql", ADLS_GEN2,
            "onelake", "sharepoint");
    /** Sent in place of a stored connection string: keep it. */
    static final String UNCHANGED = "<unchanged>";
    /** Sent in place of a stored connection string: clear it. */
    static final String REDACTED = "<redacted>";

    static final String HIGH_WATER_MARK_POLICY = "#Microsoft.Azure.Search.HighWaterMarkChangeDetectionPolicy";
    static final String SQL_CHANGE_TRACKING_POLICY = "#Microsoft.Azure.Search.SqlIntegratedChangeTrackingPolicy";
    static final String SOFT_DELETE_POLICY = "#Microsoft.Azure.Search.SoftDeleteColumnDeletionDetectionPolicy";
    static final String NATIVE_BLOB_SOFT_DELETE_POLICY =
            "#Microsoft.Azure.Search.NativeBlobSoftDeleteDeletionDetectionPolicy";
    private static final Set<String> CHANGE_POLICIES = Set.of(HIGH_WATER_MARK_POLICY, SQL_CHANGE_TRACKING_POLICY);
    private static final Set<String> DELETION_POLICIES = Set.of(SOFT_DELETE_POLICY, NATIVE_BLOB_SOFT_DELETE_POLICY);
    private static final String ODATA_TYPE = "@odata.type";

    /**
     * A data source as an indexer reads it.
     *
     * @param connectionString the stored connection string, or null
     * @param query            the {@code container.query}: a folder, a filter or a query, by type
     * @param changePolicy     the {@code dataChangeDetectionPolicy}, or an empty map
     * @param deletionPolicy   the {@code dataDeletionDetectionPolicy}, or an empty map
     */
    record DataSource(String name, String type, String connectionString, String container, String query,
                      Map<String, Object> changePolicy, Map<String, Object> deletionPolicy) {
    }

    private final SearchResourceCrud crud;

    @Inject
    public SearchDataSources(StorageFactory storageFactory) {
        this.crud = new SearchResourceCrud(storageFactory.create(SearchIndexes.STORE), new SearchResourceCrud.Kind(
                "ds", "datasources", "data source", SearchDataSources::normalise, SearchDataSources::answer,
                "No data source with the name '%1$s' was found in service '%2$s'.",
                "No datasource with the name '%1$s' was found in a service named '%2$s'.",
                (scope, written, name) -> { }));
    }

    /** Serves a request under {@code /datasources}. */
    public Response handle(AzureRequest req, String cloud, String service, Optional<String> name, List<String> rest,
                           String serviceUrl) {
        if (!rest.isEmpty()) {
            return SearchErrors.notFound("This data source operation is not served: " + String.join("/", rest));
        }
        return crud.handle(req, new Scope(cloud, service, req.queryParams().get("api-version")), name, serviceUrl);
    }

    /** The data source {@code name} of a service, or empty. */
    Optional<DataSource> find(String cloud, String service, String name) {
        return crud.find(cloud, service, name).map(Entry::resource).map(SearchDataSources::dataSource);
    }

    int count(String cloud, String service) {
        return crud.count(cloud, service);
    }

    void deleteAll(String cloud, String service) {
        crud.deleteAll(cloud, service);
    }

    void clear() {
        crud.clear();
    }

    private static DataSource dataSource(Map<String, Object> stored) {
        Map<String, Object> container = map(stored.get("container"));
        return new DataSource((String) stored.get("name"), (String) stored.get("type"),
                (String) map(stored.get("credentials")).get("connectionString"),
                (String) container.get("name"), (String) container.get("query"),
                map(stored.get("dataChangeDetectionPolicy")),
                map(stored.get("dataDeletionDetectionPolicy")));
    }

    // ── Checking and answering ───────────────────────────────────────────────

    private static Map<String, Object> normalise(Scope scope, Map<String, Object> sent,
                                                 Optional<Map<String, Object>> existing) {
        if (sent.get("type") == null) {
            throw refuse("The data source needs a 'type'.");
        }
        if (!(sent.get("type") instanceof String sentType)) {
            throw new Refused(SearchErrors.cannotConvert(sent.get("type"), "Edm.String"));
        }
        String type = sentType.toLowerCase(Locale.ROOT);
        if (!TYPES.contains(type)) {
            throw new Refused(SearchErrors.error(400, SearchErrors.NO_CODE, "Data source type '" + sentType
                    + "' is not supported"));
        }
        Map<String, Object> resource = new LinkedHashMap<>();
        resource.put("name", sent.get("name"));
        resource.put("description", string(sent, "description"));
        resource.put("type", type);
        resource.put("credentials", credentials(sent.get("credentials"), existing));
        resource.put("container", container(sent.get("container")));
        resource.put("dataChangeDetectionPolicy", policy(sent, "dataChangeDetectionPolicy", CHANGE_POLICIES));
        resource.put("dataDeletionDetectionPolicy", policy(sent, "dataDeletionDetectionPolicy", DELETION_POLICIES));
        resource.put("encryptionKey", object(sent, "encryptionKey"));
        resource.put("identity", object(sent, "identity"));
        if (sent.get("indexerPermissionOptions") instanceof List<?> options) {
            resource.put("indexerPermissionOptions", new ArrayList<>(options));
        }
        return resource;
    }

    /** The stored credentials: what was sent, the stored ones for {@code <unchanged>}, none for {@code <redacted>}. */
    private static Map<String, Object> credentials(Object sent, Optional<Map<String, Object>> existing) {
        if (sent != null && !(sent instanceof Map<?, ?>)) {
            throw new Refused(SearchErrors.invalid("'credentials' must be an object."));
        }
        Object connection = map(sent).get("connectionString");
        if (connection != null && !(connection instanceof String)) {
            throw new Refused(SearchErrors.cannotConvert(connection, "Edm.String"));
        }
        Map<String, Object> credentials = new LinkedHashMap<>();
        if (UNCHANGED.equals(connection)) {
            connection = existing.map(stored -> map(stored.get("credentials")).get("connectionString"))
                    .orElse(null);
        } else if (REDACTED.equals(connection)) {
            connection = null;
        }
        credentials.put("connectionString", connection);
        return credentials;
    }

    private static Map<String, Object> container(Object sent) {
        if (sent == null) {
            throw refuse("The data source needs a 'container'.");
        }
        if (!(sent instanceof Map<?, ?>)) {
            throw new Refused(SearchErrors.invalid("'container' must be an object."));
        }
        Map<String, Object> map = map(sent);
        if (!(map.get("name") instanceof String name) || name.isBlank()) {
            throw refuse("The data source's 'container' needs a 'name'.");
        }
        Map<String, Object> container = new LinkedHashMap<>();
        container.put("name", name);
        container.put("query", string(map, "query"));
        return container;
    }

    private static Map<String, Object> policy(Map<String, Object> sent, String property, Set<String> kinds) {
        Map<String, Object> policy = object(sent, property);
        if (policy != null && !kinds.contains(String.valueOf(policy.get(ODATA_TYPE)))) {
            throw new Refused(SearchErrors.invalid("The '" + property + "' has an unknown '@odata.type': '"
                    + policy.get(ODATA_TYPE) + "'."));
        }
        if (policy != null && HIGH_WATER_MARK_POLICY.equals(policy.get(ODATA_TYPE))
                && !(policy.get("highWaterMarkColumnName") instanceof String)) {
            throw refuse("A high water mark change detection policy needs a 'highWaterMarkColumnName'.");
        }
        if (policy != null && SOFT_DELETE_POLICY.equals(policy.get(ODATA_TYPE))
                && !(policy.get("softDeleteColumnName") instanceof String)) {
            throw refuse("A soft delete column deletion detection policy needs a 'softDeleteColumnName'.");
        }
        return policy;
    }

    /**
     * A stored data source as the api-version answers it: the connection string hidden, {@code subtype} null
     * (recorded), and {@code indexerPermissionOptions} on the versions that have it (recorded on
     * {@code 2026-10-01}, and in the spec from {@code 2025-05-01-preview}).
     */
    private static Map<String, Object> answer(Map<String, Object> stored, String apiVersion) {
        Map<String, Object> answer = new LinkedHashMap<>();
        answer.put("name", stored.get("name"));
        answer.put("description", stored.get("description"));
        answer.put("type", stored.get("type"));
        answer.put("subtype", null);
        if (SearchDataPlane.ApiVersion.since(apiVersion, "2026-10-01", "2025-05-01")) {
            answer.put("indexerPermissionOptions", stored.getOrDefault("indexerPermissionOptions", List.of()));
        }
        Map<String, Object> credentials = new LinkedHashMap<>();
        credentials.put("connectionString", null);
        answer.put("credentials", credentials);
        answer.put("container", stored.get("container"));
        answer.put("dataChangeDetectionPolicy", stored.get("dataChangeDetectionPolicy"));
        answer.put("dataDeletionDetectionPolicy", stored.get("dataDeletionDetectionPolicy"));
        answer.put("encryptionKey", stored.get("encryptionKey"));
        answer.put("identity", stored.get("identity"));
        return answer;
    }

    // ── Small helpers ────────────────────────────────────────────────────────

    static String string(Map<String, Object> sent, String property) {
        Object value = sent.get(property);
        if (value != null && !(value instanceof String)) {
            throw new Refused(SearchErrors.cannotConvert(value, "Edm.String"));
        }
        return (String) value;
    }

    static Map<String, Object> object(Map<String, Object> sent, String property) {
        Object value = sent.get(property);
        if (value == null) {
            return null;
        }
        if (!(value instanceof Map<?, ?>)) {
            throw new Refused(SearchErrors.invalid("'" + property + "' must be an object."));
        }
        return new LinkedHashMap<>(map(value));
    }

    /** A JSON object as a map, or an empty map for anything else. */
    static Map<String, Object> map(Object value) {
        return value instanceof Map<?, ?> map ? SearchVectors.cast(map) : Map.of();
    }

    static Refused refuse(String detail) {
        return new Refused(SearchErrors.notAllowed(detail));
    }
}
