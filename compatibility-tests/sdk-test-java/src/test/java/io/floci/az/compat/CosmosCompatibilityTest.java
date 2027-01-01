package io.floci.az.compat;

import com.azure.cosmos.CosmosClient;
import com.azure.cosmos.CosmosContainer;
import com.azure.cosmos.CosmosDatabase;
import com.azure.cosmos.CosmosException;
import com.azure.cosmos.CosmosScripts;
import com.azure.cosmos.CosmosStoredProcedure;
import com.azure.cosmos.models.CompositePath;
import com.azure.cosmos.models.CompositePathSortOrder;
import com.azure.cosmos.models.CosmosBatch;
import com.azure.cosmos.models.CosmosBatchResponse;
import com.azure.cosmos.models.CosmosBulkOperationResponse;
import com.azure.cosmos.models.CosmosBulkOperations;
import com.azure.cosmos.models.CosmosContainerProperties;
import com.azure.cosmos.models.CosmosDatabaseProperties;
import com.azure.cosmos.models.CosmosItemOperation;
import com.azure.cosmos.models.CosmosItemRequestOptions;
import com.azure.cosmos.models.CosmosItemResponse;
import com.azure.cosmos.models.CosmosPatchOperations;
import com.azure.cosmos.models.CosmosQueryRequestOptions;
import com.azure.cosmos.models.CosmosStoredProcedureProperties;
import com.azure.cosmos.models.CosmosStoredProcedureRequestOptions;
import com.azure.cosmos.models.CosmosStoredProcedureResponse;
import com.azure.cosmos.models.CosmosTriggerProperties;
import com.azure.cosmos.models.CosmosUserDefinedFunctionProperties;
import com.azure.cosmos.models.ExcludedPath;
import com.azure.cosmos.models.IncludedPath;
import com.azure.cosmos.models.IndexingPolicy;
import com.azure.cosmos.models.PartitionKey;
import com.azure.cosmos.models.PartitionKeyBuilder;
import com.azure.cosmos.models.PartitionKeyDefinition;
import com.azure.cosmos.models.PartitionKeyDefinitionVersion;
import com.azure.cosmos.models.PartitionKind;
import com.azure.cosmos.models.TriggerOperation;
import com.azure.cosmos.models.TriggerType;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Cosmos DB SDK compatibility tests — in-memory {@code cosmos} endpoint.
 *
 * <p>Covers: database / container / document lifecycle, upsert, PATCH, transactional batch,
 * and error-case assertions (404).  These tests run against the always-on in-memory handler
 * and require no Docker.</p>
 *
 * <p><b>SQL queries are not covered here.</b>  They require the VNext emulator engine
 * ({@code FLOCI_AZ_SERVICES_COSMOS_ENGINES_NOSQL_ENABLED=true}) and are tested in
 * {@link CosmosNoSqlEngineCompatibilityTest}.</p>
 *
 * <p>The azure-cosmos Java SDK enforces TLS in gateway mode regardless of the endpoint URL
 * scheme.  floci-az exposes HTTPS on port 4578 (with a self-signed certificate); certificate
 * validation is disabled via the SDK system property
 * {@code COSMOS.EMULATOR_SERVER_CERTIFICATE_VALIDATION_DISABLED=true}.</p>
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DisplayName("Cosmos DB Compatibility")
class CosmosCompatibilityTest {

    private CosmosClient client;

    @BeforeAll
    void setup() {
        EmulatorConfig.assumeEmulatorRunning();
        client = EmulatorConfig.buildCosmosClient();
    }

    @AfterAll
    void teardown() {
        if (client != null) client.close();
    }

    private String dbId() {
        return "testdb-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }

    private Map<String, Object> doc(String id, String category, Object... extras) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", id);
        map.put("category", category);
        for (int i = 0; i < extras.length - 1; i += 2) {
            map.put(extras[i].toString(), extras[i + 1]);
        }
        return map;
    }

    // --- Golden path ---

    @Test
    @DisplayName("database lifecycle: create → list → delete")
    void databaseLifecycle() {
        String id = dbId();

        client.createDatabase(id);

        List<String> ids = client.readAllDatabases().stream()
            .map(CosmosDatabaseProperties::getId).toList();
        assertTrue(ids.contains(id));

        client.getDatabase(id).delete();

        List<String> after = client.readAllDatabases().stream()
            .map(CosmosDatabaseProperties::getId).toList();
        assertFalse(after.contains(id));
    }

    @Test
    @DisplayName("container lifecycle: create → list → delete")
    void containerLifecycle() {
        String id = dbId();
        client.createDatabase(id);
        CosmosDatabase db = client.getDatabase(id);

        db.createContainerIfNotExists("items", "/category");

        List<String> cids = db.readAllContainers().stream()
            .map(CosmosContainerProperties::getId).toList();
        assertTrue(cids.contains("items"));

        db.getContainer("items").delete();

        List<String> after = db.readAllContainers().stream()
            .map(CosmosContainerProperties::getId).toList();
        assertFalse(after.contains("items"));

        db.delete();
    }

    @Test
    @DisplayName("document lifecycle: create → read → replace → delete")
    @SuppressWarnings("unchecked")
    void documentCrud() {
        String id = dbId();
        client.createDatabase(id);
        CosmosDatabase db = client.getDatabase(id);
        db.createContainerIfNotExists("items", "/category");
        CosmosContainer container = db.getContainer("items");

        // Create
        Map<String, Object> item = doc("laptop-1", "electronics", "name", "Laptop Pro", "price", 1299);
        CosmosItemResponse<Map> created = container.createItem(item, new PartitionKey("electronics"),
                new CosmosItemRequestOptions());
        assertEquals(201, created.getStatusCode());
        assertNotNull(created.getItem().get("_etag"));
        assertNotNull(created.getItem().get("_ts"));

        // Read
        Map<String, Object> read = container
            .readItem("laptop-1", new PartitionKey("electronics"), Map.class).getItem();
        assertEquals("Laptop Pro", read.get("name"));
        assertEquals(1299, ((Number) read.get("price")).intValue());

        // Replace
        read.put("price", 999);
        container.replaceItem(read, "laptop-1", new PartitionKey("electronics"),
                new CosmosItemRequestOptions());

        Map<String, Object> refreshed = container
            .readItem("laptop-1", new PartitionKey("electronics"), Map.class).getItem();
        assertEquals(999, ((Number) refreshed.get("price")).intValue());

        // Delete
        container.deleteItem("laptop-1", new PartitionKey("electronics"),
                new CosmosItemRequestOptions());

        CosmosException ex = assertThrows(CosmosException.class,
            () -> container.readItem("laptop-1", new PartitionKey("electronics"), Map.class));
        assertEquals(404, ex.getStatusCode());

        db.delete();
    }

    @Test
    @DisplayName("document upsert: create then overwrite")
    @SuppressWarnings("unchecked")
    void documentUpsert() {
        String id = dbId();
        client.createDatabase(id);
        CosmosDatabase db = client.getDatabase(id);
        db.createContainerIfNotExists("items", "/category");
        CosmosContainer container = db.getContainer("items");

        assertEquals(201, container.upsertItem(doc("item-1", "tools", "stock", 10)).getStatusCode());
        Map<String, Object> v1 = container
            .readItem("item-1", new PartitionKey("tools"), Map.class).getItem();
        assertEquals(10, ((Number) v1.get("stock")).intValue());

        assertEquals(200, container.upsertItem(doc("item-1", "tools", "stock", 5)).getStatusCode());
        Map<String, Object> v2 = container
            .readItem("item-1", new PartitionKey("tools"), Map.class).getItem();
        assertEquals(5, ((Number) v2.get("stock")).intValue());
        assertEquals(v1.get("_rid"), v2.get("_rid"), "an upsert that replaces the item keeps its _rid");

        db.delete();
    }

    @Test
    @DisplayName("document replace: stale If-Match returns 412 and preserves item")
    @SuppressWarnings("unchecked")
    void documentReplaceHonorsIfMatch() {
        String id = dbId();
        client.createDatabase(id);
        CosmosDatabase db = client.getDatabase(id);
        db.createContainerIfNotExists("items", "/category");
        CosmosContainer container = db.getContainer("items");
        container.createItem(doc("conditional-1", "tools", "stock", 10));

        CosmosException exception = assertThrows(CosmosException.class,
            () -> container.replaceItem(
                doc("conditional-1", "tools", "stock", 5),
                "conditional-1",
                new PartitionKey("tools"),
                new CosmosItemRequestOptions().setIfMatchETag("\"stale\"")));

        assertEquals(412, exception.getStatusCode());
        Map<String, Object> unchanged = container
            .readItem("conditional-1", new PartitionKey("tools"), Map.class)
            .getItem();
        assertEquals(10, ((Number) unchanged.get("stock")).intValue());

        db.delete();
    }

    @Test
    @DisplayName("database delete cascades to containers and documents")
    void cascadeDelete() {
        String id = dbId();
        client.createDatabase(id);
        CosmosDatabase db = client.getDatabase(id);
        db.createContainerIfNotExists("items", "/category");
        db.getContainer("items").createItem(doc("orphan", "misc"));

        db.delete();

        List<String> after = client.readAllDatabases().stream()
            .map(CosmosDatabaseProperties::getId).toList();
        assertFalse(after.contains(id));
    }

    @Test
    @DisplayName("JOIN gives one row per array element, across pages")
    void joinOverItemArrays() {
        String id = dbId();
        client.createDatabase(id);
        CosmosDatabase db = client.getDatabase(id);
        db.createContainerIfNotExists("items", "/category");
        CosmosContainer container = db.getContainer("items");
        container.createItem(doc("jacket", "clothes", "sizes", List.of(
                Map.of("key", "s", "order", 1), Map.of("key", "l", "order", 3), Map.of("key", "xl", "order", 4))));
        container.createItem(doc("fins", "clothes", "sizes", List.of(Map.of("key", "m", "order", 2))));
        container.createItem(doc("pack", "clothes"));

        List<String> keys = new ArrayList<>();
        container.queryItems("SELECT VALUE s.key FROM p JOIN s IN p.sizes WHERE s[\"order\"] > 1",
                        new CosmosQueryRequestOptions(), String.class)
                .iterableByPage(1).forEach(page -> keys.addAll(page.getResults()));
        assertEquals(List.of("l", "m", "xl"), keys.stream().sorted().toList());

        List<Map> counted = container.queryItems(
                "SELECT p.id, large FROM p "
                        + "JOIN (SELECT VALUE COUNT(1) FROM s IN p.sizes WHERE s[\"order\"] > 2) AS large WHERE large > 0",
                new CosmosQueryRequestOptions(), Map.class).stream().toList();
        assertEquals(List.of(Map.of("id", "jacket", "large", 2)), counted);

        CosmosException refused = assertThrows(CosmosException.class, () -> container.queryItems(
                "SELECT * FROM p JOIN s IN p.sizes", new CosmosQueryRequestOptions(), Map.class).stream().toList());
        assertEquals(400, refused.getStatusCode());

        db.delete();
    }

    @Test
    @DisplayName("Subqueries give values in SELECT and WHERE, across pages")
    void subqueriesAsValues() {
        String id = dbId();
        client.createDatabase(id);
        CosmosDatabase db = client.getDatabase(id);
        db.createContainerIfNotExists("items", "/category");
        CosmosContainer container = db.getContainer("items");
        container.createItem(doc("fins", "clothes", "colors", List.of("blue")));
        container.createItem(doc("jacket", "clothes", "colors", List.of("blue", "indigo")));
        container.createItem(doc("pack", "clothes"));

        List<Map> rows = new ArrayList<>();
        container.queryItems("SELECT p.id, (SELECT VALUE COUNT(1) FROM c IN p.colors) AS n, "
                                + "ARRAY(SELECT VALUE c FROM c IN p.colors WHERE c != 'blue') AS others "
                                + "FROM p WHERE EXISTS(SELECT 1 FROM c IN p.colors WHERE c = 'blue') ORDER BY p.id",
                        new CosmosQueryRequestOptions(), Map.class)
                .iterableByPage(1).forEach(page -> rows.addAll(page.getResults()));
        assertEquals(List.of(Map.of("id", "fins", "n", 1, "others", List.of()),
                Map.of("id", "jacket", "n", 2, "others", List.of("indigo"))), rows);

        CosmosException refused = assertThrows(CosmosException.class, () -> container.queryItems(
                "SELECT VALUE (SELECT VALUE c FROM c IN p.colors) FROM p",
                new CosmosQueryRequestOptions(), String.class).stream().toList());
        assertEquals(400, refused.getStatusCode());

        db.delete();
    }

    @Test
    @DisplayName("PATCH applies partial updates (add, set, replace, remove, incr)")
    @SuppressWarnings("unchecked")
    void patchDocument() {
        String id = dbId();
        client.createDatabase(id);
        CosmosDatabase db = client.getDatabase(id);
        db.createContainerIfNotExists("items", "/category");
        CosmosContainer container = db.getContainer("items");

        container.createItem(doc("patch-1", "misc",
                "name", "Original", "counter", 10, "status", "draft", "removable", true));

        CosmosPatchOperations ops = CosmosPatchOperations.create()
                .add("/newField", "added")
                .set("/name", "Patched")
                .replace("/status", "active")
                .remove("/removable")
                .increment("/counter", 5L);

        Map<String, Object> patched = container
                .patchItem("patch-1", new PartitionKey("misc"), ops, Map.class)
                .getItem();

        assertEquals("added",   patched.get("newField"));
        assertEquals("Patched", patched.get("name"));
        assertEquals("active",  patched.get("status"));
        assertFalse(patched.containsKey("removable"));
        assertEquals(15, ((Number) patched.get("counter")).intValue());

        db.delete();
    }

    @Test
    @DisplayName("transactional batch: CRUD, Patch, and rollback")
    @SuppressWarnings("unchecked")
    void transactionalBatch() {
        String id = dbId();
        client.createDatabase(id);
        CosmosDatabase db = client.getDatabase(id);
        db.createContainerIfNotExists("items", "/category");
        CosmosContainer container = db.getContainer("items");

        // Batch 1: Create × 2 + Upsert
        CosmosBatch batch1 = CosmosBatch.createCosmosBatch(new PartitionKey("test"));
        batch1.createItemOperation(doc("b1", "test", "v", 1));
        batch1.createItemOperation(doc("b2", "test", "v", 2));
        batch1.upsertItemOperation(doc("b3", "test", "v", 3));

        CosmosBatchResponse r1 = container.executeCosmosBatch(batch1);
        assertEquals(200, r1.getStatusCode());
        assertEquals(201, r1.getResults().get(0).getStatusCode());
        assertEquals(201, r1.getResults().get(1).getStatusCode());
        assertTrue(r1.getResults().get(2).getStatusCode() >= 200);

        assertEquals(1, ((Number) container
                .readItem("b1", new PartitionKey("test"), Map.class)
                .getItem().get("v")).intValue());

        // Batch 2: Read + Replace + Delete
        CosmosBatch batch2 = CosmosBatch.createCosmosBatch(new PartitionKey("test"));
        batch2.readItemOperation("b1");
        batch2.replaceItemOperation("b2", doc("b2", "test", "v", 99));
        batch2.deleteItemOperation("b3");

        CosmosBatchResponse r2 = container.executeCosmosBatch(batch2);
        assertEquals(200, r2.getStatusCode());
        assertEquals(200, r2.getResults().get(0).getStatusCode());  // read
        assertEquals(200, r2.getResults().get(1).getStatusCode());  // replace
        assertEquals(204, r2.getResults().get(2).getStatusCode());  // delete

        assertEquals(99, ((Number) container
                .readItem("b2", new PartitionKey("test"), Map.class)
                .getItem().get("v")).intValue());
        assertThrows(CosmosException.class,
                () -> container.readItem("b3", new PartitionKey("test"), Map.class));

        // Batch 3: Patch is visible to a later operation in the same batch.
        CosmosBatch batch3 = CosmosBatch.createCosmosBatch(new PartitionKey("test"));
        batch3.patchItemOperation("b1", CosmosPatchOperations.create()
                .set("/v", 7)
                .increment("/counter", 2));
        batch3.readItemOperation("b1");

        CosmosBatchResponse r3 = container.executeCosmosBatch(batch3);
        assertEquals(200, r3.getResults().get(0).getStatusCode());
        assertEquals(200, r3.getResults().get(1).getStatusCode());
        assertEquals(7, ((Number) container
                .readItem("b1", new PartitionKey("test"), Map.class)
                .getItem().get("v")).intValue());

        // Batch 4: a failure rolls back an earlier successful mutation.
        CosmosBatch batch4 = CosmosBatch.createCosmosBatch(new PartitionKey("test"));
        batch4.replaceItemOperation("b1", doc("b1", "test", "v", 999));
        batch4.deleteItemOperation("missing");

        CosmosBatchResponse r4 = container.executeCosmosBatch(batch4);
        assertEquals(424, r4.getResults().get(0).getStatusCode());
        assertEquals(404, r4.getResults().get(1).getStatusCode());
        assertEquals(7, ((Number) container
                .readItem("b1", new PartitionKey("test"), Map.class)
                .getItem().get("v")).intValue());

        db.delete();
    }

    @Test
    @DisplayName("hierarchical partition key: one id in two partitions, and a batch in a third finds neither")
    void hierarchicalPartitionKey() {
        String id = dbId();
        client.createDatabase(id);
        CosmosDatabase db = client.getDatabase(id);
        PartitionKeyDefinition definition = new PartitionKeyDefinition();
        definition.setKind(PartitionKind.MULTI_HASH);
        definition.setVersion(PartitionKeyDefinitionVersion.V2);
        definition.setPaths(List.of("/tenant", "/device"));
        db.createContainer(new CosmosContainerProperties("tree", definition));
        CosmosContainer container = db.getContainer("tree");
        PartitionKey d1 = new PartitionKeyBuilder().add("t").add("d1").build();
        PartitionKey d2 = new PartitionKeyBuilder().add("t").add("d2").build();
        PartitionKey d3 = new PartitionKeyBuilder().add("t").add("d3").build();

        container.createItem(Map.of("id", "m", "tenant", "t", "device", "d1", "v", 1), d1,
                new CosmosItemRequestOptions());
        container.createItem(Map.of("id", "m", "tenant", "t", "device", "d2", "v", 2), d2,
                new CosmosItemRequestOptions());

        assertEquals(1, ((Number) container.readItem("m", d1, Map.class).getItem().get("v")).intValue());
        assertEquals(2, ((Number) container.readItem("m", d2, Map.class).getItem().get("v")).intValue());
        assertEquals(404, assertThrows(CosmosException.class,
                () -> container.readItem("m", d3, Map.class)).getStatusCode());

        CosmosBatch read = CosmosBatch.createCosmosBatch(d3);
        read.readItemOperation("m");
        assertEquals(404, container.executeCosmosBatch(read).getResults().get(0).getStatusCode());
        CosmosBatch delete = CosmosBatch.createCosmosBatch(d3);
        delete.deleteItemOperation("m");
        assertEquals(404, container.executeCosmosBatch(delete).getResults().get(0).getStatusCode());

        CosmosBatch replace = CosmosBatch.createCosmosBatch(d1);
        replace.replaceItemOperation("m", Map.of("id", "m", "tenant", "t", "device", "d1", "v", 10));
        assertEquals(200, container.executeCosmosBatch(replace).getResults().get(0).getStatusCode());
        container.deleteItem("m", d1, new CosmosItemRequestOptions());
        assertEquals(2, ((Number) container.readItem("m", d2, Map.class).getItem().get("v")).intValue());

        db.delete();
    }

    @Test
    @DisplayName("bulk: executeBulkOperations writes each item to its own partition, and a conflict fails alone")
    void bulkOperations() {
        String id = dbId();
        client.createDatabase(id);
        CosmosDatabase db = client.getDatabase(id);
        PartitionKeyDefinition definition = new PartitionKeyDefinition();
        definition.setKind(PartitionKind.MULTI_HASH);
        definition.setVersion(PartitionKeyDefinitionVersion.V2);
        definition.setPaths(List.of("/tenant", "/device"));
        db.createContainer(new CosmosContainerProperties("tree", definition));
        CosmosContainer container = db.getContainer("tree");
        PartitionKey d1 = new PartitionKeyBuilder().add("t").add("d1").build();
        PartitionKey d2 = new PartitionKeyBuilder().add("t").add("d2").build();

        Map<String, Integer> first = bulkStatuses(container, List.of(
                CosmosBulkOperations.getCreateItemOperation(
                        Map.of("id", "m", "tenant", "t", "device", "d1", "v", 1), d1),
                CosmosBulkOperations.getUpsertItemOperation(
                        Map.of("id", "n", "tenant", "t", "device", "d2", "v", 2), d2)));
        assertEquals(Map.of("m", 201, "n", 201), first);
        assertEquals(1, ((Number) container.readItem("m", d1, Map.class).getItem().get("v")).intValue());
        assertEquals(2, ((Number) container.readItem("n", d2, Map.class).getItem().get("v")).intValue());

        Map<String, Integer> second = bulkStatuses(container, List.of(
                CosmosBulkOperations.getCreateItemOperation(
                        Map.of("id", "m", "tenant", "t", "device", "d1", "v", 9), d1),
                CosmosBulkOperations.getCreateItemOperation(
                        Map.of("id", "o", "tenant", "t", "device", "d2", "v", 3), d2)));
        assertEquals(Map.of("m", 409, "o", 201), second);
        assertEquals(1, ((Number) container.readItem("m", d1, Map.class).getItem().get("v")).intValue());
        assertEquals(3, ((Number) container.readItem("o", d2, Map.class).getItem().get("v")).intValue());

        db.delete();
    }

    /** The status of each operation of a bulk run, by the id of its item. */
    private static Map<String, Integer> bulkStatuses(CosmosContainer container, List<CosmosItemOperation> operations) {
        Map<String, Integer> statuses = new HashMap<>();
        for (CosmosBulkOperationResponse<Object> response : container.executeBulkOperations(operations)) {
            String itemId = String.valueOf(((Map<?, ?>) response.getOperation().getItem()).get("id"));
            assertNull(response.getException(), "operation on " + itemId);
            statuses.put(itemId, response.getResponse().getStatusCode());
        }
        return statuses;
    }

    @Test
    @DisplayName("numeric partition key: 1 and 1.0 name one partition, \"1\" another")
    void numericPartitionKey() {
        String id = dbId();
        client.createDatabase(id);
        CosmosDatabase db = client.getDatabase(id);
        db.createContainerIfNotExists("numbers", "/n");
        CosmosContainer container = db.getContainer("numbers");

        container.createItem(Map.of("id", "x", "n", 1), new PartitionKey(1), new CosmosItemRequestOptions());

        assertEquals(200, container.readItem("x", new PartitionKey(1), Map.class).getStatusCode());
        assertEquals(200, container.readItem("x", new PartitionKey(1.0), Map.class).getStatusCode());
        assertEquals(404, assertThrows(CosmosException.class,
                () -> container.readItem("x", new PartitionKey("1"), Map.class)).getStatusCode());
        container.upsertItem(Map.of("id", "x", "n", 1.0, "v", 2), new PartitionKey(1.0),
                new CosmosItemRequestOptions());
        assertEquals(2, ((Number) container.readItem("x", new PartitionKey(1), Map.class).getItem().get("v"))
                .intValue());
        assertEquals(409, assertThrows(CosmosException.class, () -> container.createItem(Map.of("id", "x", "n", 1),
                new PartitionKey(1), new CosmosItemRequestOptions())).getStatusCode());

        db.delete();
    }

    // --- Error cases ---

    @Test
    @DisplayName("read missing document → CosmosException (404)")
    void documentNotFound() {
        String id = dbId();
        client.createDatabase(id);
        CosmosDatabase db = client.getDatabase(id);
        db.createContainerIfNotExists("items", "/category");
        CosmosContainer container = db.getContainer("items");

        CosmosException ex = assertThrows(CosmosException.class,
            () -> container.readItem("no-such-doc", new PartitionKey("misc"), Map.class));
        assertEquals(404, ex.getStatusCode());

        db.delete();
    }

    @Test
    @DisplayName("read missing database → CosmosException (404)")
    void databaseNotFound() {
        CosmosException ex = assertThrows(CosmosException.class,
            () -> client.getDatabase("no-such-db-xyz").read());
        assertEquals(404, ex.getStatusCode());
    }

    // --- Indexing policy & composite indexes (#127) ---
    //
    // These queries run against the in-memory handler (unlike the general SQL
    // coverage in CosmosNoSqlEngineCompatibilityTest) because the composite-index
    // ORDER BY validation is implemented handler-side.

    private CosmosContainerProperties chatContainerProperties(boolean withCompositeIndex) {
        CosmosContainerProperties props = new CosmosContainerProperties("chat", "/conversationId");
        if (withCompositeIndex) {
            props.setIndexingPolicy(compositeIndexPolicy());
        }
        return props;
    }

    private IndexingPolicy compositeIndexPolicy() {
        IndexingPolicy policy = new IndexingPolicy();
        policy.setIncludedPaths(List.of(new IncludedPath("/*")));
        policy.setExcludedPaths(List.of(new ExcludedPath("/\"_etag\"/?")));
        CompositePath conversationId = new CompositePath()
            .setPath("/conversationId").setOrder(CompositePathSortOrder.ASCENDING);
        CompositePath sequence = new CompositePath()
            .setPath("/sequence").setOrder(CompositePathSortOrder.ASCENDING);
        policy.setCompositeIndexes(List.of(List.of(conversationId, sequence)));
        return policy;
    }

    private void insertMessage(CosmosContainer container, String id, String conversationId, int sequence) {
        container.createItem(
            doc(id, "chat", "conversationId", conversationId, "sequence", sequence),
            new PartitionKey(conversationId), null);
    }

    @Test
    @DisplayName("container create: custom indexing policy with composite indexes round-trips")
    void containerIndexingPolicyRoundTrip() {
        String id = dbId();
        client.createDatabase(id);
        CosmosDatabase db = client.getDatabase(id);

        db.createContainer(chatContainerProperties(true));

        CosmosContainerProperties read = db.getContainer("chat").read().getProperties();
        List<List<CompositePath>> composites = read.getIndexingPolicy().getCompositeIndexes();
        assertEquals(1, composites.size());
        assertEquals("/conversationId", composites.get(0).get(0).getPath());
        assertEquals("/sequence", composites.get(0).get(1).getPath());
        assertEquals(CompositePathSortOrder.ASCENDING, composites.get(0).get(0).getOrder());

        db.delete();
    }

    @Test
    @DisplayName("container replace: adding a composite index persists")
    void replaceContainerIndexingPolicy() {
        String id = dbId();
        client.createDatabase(id);
        CosmosDatabase db = client.getDatabase(id);
        db.createContainer(chatContainerProperties(false));
        CosmosContainer container = db.getContainer("chat");

        CosmosContainerProperties props = container.read().getProperties();
        props.setIndexingPolicy(compositeIndexPolicy());
        container.replace(props);

        List<List<CompositePath>> composites =
            container.read().getProperties().getIndexingPolicy().getCompositeIndexes();
        assertEquals(1, composites.size());
        assertEquals("/conversationId", composites.get(0).get(0).getPath());

        db.delete();
    }

    @Test
    @DisplayName("multi-property ORDER BY without composite index → CosmosException (400)")
    void multiPropertyOrderByWithoutCompositeIndexFails() {
        String id = dbId();
        client.createDatabase(id);
        CosmosDatabase db = client.getDatabase(id);
        db.createContainer(chatContainerProperties(false));
        CosmosContainer container = db.getContainer("chat");
        insertMessage(container, "m1", "conv1", 2);
        insertMessage(container, "m2", "conv1", 1);

        CosmosException ex = assertThrows(CosmosException.class, () ->
            container.queryItems(
                "SELECT * FROM c ORDER BY c.conversationId, c.sequence",
                new CosmosQueryRequestOptions(), Map.class)
                .stream().toList());
        assertEquals(400, ex.getStatusCode());
        assertTrue(ex.getMessage().contains("composite index"),
            "expected composite-index error, got: " + ex.getMessage());

        db.delete();
    }

    @Test
    @DisplayName("container create with single-path composite index → CosmosException (400)")
    void singlePathCompositeIndexRejected() {
        String id = dbId();
        client.createDatabase(id);
        CosmosDatabase db = client.getDatabase(id);

        CosmosContainerProperties props = new CosmosContainerProperties("bad", "/conversationId");
        IndexingPolicy policy = new IndexingPolicy();
        policy.setCompositeIndexes(List.of(List.of(
            new CompositePath().setPath("/a").setOrder(CompositePathSortOrder.ASCENDING))));
        props.setIndexingPolicy(policy);

        CosmosException ex = assertThrows(CosmosException.class, () -> db.createContainer(props));
        assertEquals(400, ex.getStatusCode());

        db.delete();
    }

    @Test
    @DisplayName("multi-property ORDER BY with matching composite index succeeds")
    void multiPropertyOrderByWithCompositeIndexSucceeds() {
        String id = dbId();
        client.createDatabase(id);
        CosmosDatabase db = client.getDatabase(id);
        db.createContainer(chatContainerProperties(true));
        CosmosContainer container = db.getContainer("chat");
        insertMessage(container, "m1", "conv1", 2);
        insertMessage(container, "m2", "conv1", 1);
        insertMessage(container, "m3", "conv0", 5);

        List<String> ids = container.queryItems(
                "SELECT * FROM c ORDER BY c.conversationId, c.sequence",
                new CosmosQueryRequestOptions(), Map.class)
            .stream().map(m -> String.valueOf(m.get("id"))).toList();

        assertEquals(List.of("m3", "m2", "m1"), ids);

        db.delete();
    }

    // --- Time to live ---

    @Test
    @DisplayName("container TTL: defaultTtl round-trips, expired items disappear, ttl=-1 opts out")
    void containerTtl() throws InterruptedException {
        String id = dbId();
        client.createDatabase(id);
        CosmosDatabase db = client.getDatabase(id);

        CosmosContainerProperties props = new CosmosContainerProperties("events", "/category");
        props.setDefaultTimeToLiveInSeconds(2);
        db.createContainer(props);
        CosmosContainer container = db.getContainer("events");

        assertEquals(Integer.valueOf(2),
            container.read().getProperties().getDefaultTimeToLiveInSeconds());

        container.createItem(doc("short-lived", "logs"), new PartitionKey("logs"),
                new CosmosItemRequestOptions());
        container.createItem(doc("keeper", "logs", "ttl", -1), new PartitionKey("logs"),
                new CosmosItemRequestOptions());

        // the item using the container default expires within the TTL window
        long deadline = System.currentTimeMillis() + 10_000;
        while (true) {
            try {
                container.readItem("short-lived", new PartitionKey("logs"), Map.class);
                if (System.currentTimeMillis() > deadline) fail("item did not expire within 10s");
                Thread.sleep(250);
            } catch (CosmosException e) {
                assertEquals(404, e.getStatusCode());
                break;
            }
        }

        // the ttl=-1 item outlives the container default
        assertEquals("keeper",
            container.readItem("keeper", new PartitionKey("logs"), Map.class).getItem().get("id"));

        // replacing the container without a TTL switches it off
        CosmosContainerProperties replace = container.read().getProperties();
        replace.setDefaultTimeToLiveInSeconds(null);
        container.replace(replace);
        assertNull(container.read().getProperties().getDefaultTimeToLiveInSeconds());

        db.delete();
    }

    // --- Server-side scripts ---

    @Test
    @DisplayName("scripts: stored procedure, trigger and UDF create, read, list, replace, delete")
    void scriptsLifecycle() {
        String id = dbId();
        client.createDatabase(id);
        CosmosDatabase db = client.getDatabase(id);
        db.createContainerIfNotExists("items", "/category");
        CosmosScripts scripts = db.getContainer("items").getScripts();

        CosmosStoredProcedureResponse sproc = scripts.createStoredProcedure(
            new CosmosStoredProcedureProperties("hello", "function () { getContext().getResponse().setBody('hi'); }"));
        assertEquals(201, sproc.getStatusCode());
        assertEquals("hello", sproc.getProperties().getId());
        assertNotNull(sproc.getProperties().getETag());

        CosmosTriggerProperties triggerProps = new CosmosTriggerProperties("stamp", "function () {}");
        triggerProps.setTriggerType(TriggerType.PRE);
        triggerProps.setTriggerOperation(TriggerOperation.CREATE);
        scripts.createTrigger(triggerProps);

        scripts.createUserDefinedFunction(
            new CosmosUserDefinedFunctionProperties("tax", "function (x) { return x * 0.1; }"));

        assertEquals(List.of("hello"), scripts.readAllStoredProcedures().stream()
            .map(CosmosStoredProcedureProperties::getId).toList());
        assertEquals(List.of("tax"), scripts.readAllUserDefinedFunctions().stream()
            .map(CosmosUserDefinedFunctionProperties::getId).toList());

        CosmosTriggerProperties trigger = scripts.getTrigger("stamp").read().getProperties();
        assertEquals(TriggerType.PRE, trigger.getTriggerType());
        assertEquals(TriggerOperation.CREATE, trigger.getTriggerOperation());

        CosmosStoredProcedure handle = scripts.getStoredProcedure("hello");
        CosmosStoredProcedureProperties replacement = handle.read().getProperties();
        replacement.setBody("function () { return 2; }");
        assertEquals("function () { return 2; }", handle.replace(replacement).getProperties().getBody());

        handle.delete();
        CosmosException gone = assertThrows(CosmosException.class, handle::read);
        assertEquals(404, gone.getStatusCode());

        db.delete();
    }

    @Test
    @DisplayName("stored procedure execution is unsupported: CosmosException carrying the emulator message")
    void storedProcedureExecutionUnsupported() {
        String id = dbId();
        client.createDatabase(id);
        CosmosDatabase db = client.getDatabase(id);
        db.createContainerIfNotExists("items", "/category");
        CosmosScripts scripts = db.getContainer("items").getScripts();
        scripts.createStoredProcedure(new CosmosStoredProcedureProperties("hello", "function () {}"));

        CosmosStoredProcedureRequestOptions options = new CosmosStoredProcedureRequestOptions();
        options.setPartitionKey(new PartitionKey("a"));
        CosmosException ex = assertThrows(CosmosException.class,
            () -> scripts.getStoredProcedure("hello").execute(List.of(), options));
        assertEquals(501, ex.getStatusCode());
        assertTrue(ex.getMessage().contains("not supported"), ex.getMessage());

        db.delete();
    }
}
