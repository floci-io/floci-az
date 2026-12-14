package io.floci.az.services.cosmos;

import io.floci.az.config.EmulatorConfig;
import io.floci.az.core.AzureRequest;
import io.floci.az.core.JacksonConfig;
import io.floci.az.core.StoredObject;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageFactory;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

/**
 * Items kept across an upgrade (persistent, hybrid and wal storage) may sit under the storage key floci-az built
 * before it kept the whole partition key: one made of the partition key's first value alone, as a string. A write
 * that finds such an item for its id and whole partition key replaces it and moves it to its key; an item of another
 * partition that shared the old key is left alone.
 */
class CosmosLegacyPartitionKeyTest {
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String FLAT = "dbs/db/colls/flat/docs";
    private static final String TREE = "dbs/db/colls/tree/docs";

    private final InMemoryStorage<String, StoredObject> store = spy(new InMemoryStorage<>());
    private CosmosHandler handler;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setup() {
        // Scans in key order, so a lookup that takes the first match is repeatable: an old key (base64url) sorts
        // before the new key of the same item ('~').
        doAnswer(invocation -> ((List<StoredObject>) invocation.callRealMethod()).stream()
                .sorted(Comparator.comparing(StoredObject::key)).toList()).when(store).scan(any());
        StorageFactory factory = mock(StorageFactory.class);
        when(factory.<StoredObject>create("cosmos")).thenReturn(store);
        handler = new CosmosHandler(factory, mock(EmulatorConfig.class));
        assertEquals(201, call("POST", "dbs", Map.of(), "{\"id\":\"db\"}").getStatus());
        assertEquals(201, call("POST", "dbs/db/colls", Map.of(),
                "{\"id\":\"flat\",\"partitionKey\":{\"paths\":[\"/pk\"],\"kind\":\"Hash\"}}").getStatus());
        assertEquals(201, call("POST", "dbs/db/colls", Map.of(), "{\"id\":\"tree\",\"partitionKey\":"
                + "{\"paths\":[\"/tenant\",\"/device\"],\"kind\":\"MultiHash\",\"version\":2}}").getStatus());
        assertEquals(201, call("POST", "dbs/db/colls", Map.of(),
                "{\"id\":\"nested\",\"partitionKey\":{\"paths\":[\"/a/b\"],\"kind\":\"Hash\"}}").getStatus());
        // TTL on, with no default expiry, so an item's own ttl applies.
        assertEquals(201, call("POST", "dbs/db/colls", Map.of(), "{\"id\":\"ttl\",\"partitionKey\":"
                + "{\"paths\":[\"/pk\"],\"kind\":\"Hash\"},\"defaultTtl\":-1}").getStatus());
    }

    @Test
    void anUpsertReplacesTheItemAndMovesIt() {
        String legacy = legacyItem("flat", "{\"id\":\"m\",\"pk\":\"p\",\"v\":1}", "p");

        assertEquals(201, write("POST", FLAT, "[\"p\"]", true, "{\"id\":\"m\",\"pk\":\"p\",\"v\":2}").getStatus());

        assertMoved(legacy, "flat", 2);
    }

    @Test
    void aCreateFindsTheItem() {
        String legacy = legacyItem("flat", "{\"id\":\"m\",\"pk\":\"p\",\"v\":1}", "p");

        assertEquals(409, write("POST", FLAT, "[\"p\"]", false, "{\"id\":\"m\",\"pk\":\"p\",\"v\":2}").getStatus());

        assertTrue(store.get(legacy).isPresent());
        assertEquals(List.of(1), values("flat"));
    }

    @Test
    void aReplaceFindsTheItemAndMovesIt() {
        String legacy = legacyItem("flat", "{\"id\":\"m\",\"pk\":\"p\",\"v\":1}", "p");

        assertEquals(200, write("PUT", FLAT + "/m", "[\"p\"]", false, "{\"id\":\"m\",\"pk\":\"p\",\"v\":2}")
                .getStatus());

        assertMoved(legacy, "flat", 2);
    }

    @Test
    void aPatchMovesTheItem() {
        String legacy = legacyItem("flat", "{\"id\":\"m\",\"pk\":\"p\",\"v\":1}", "p");

        assertEquals(200, write("PATCH", FLAT + "/m", "[\"p\"]", false,
                "{\"operations\":[{\"op\":\"set\",\"path\":\"/v\",\"value\":2}]}").getStatus());

        assertMoved(legacy, "flat", 2);
    }

    @Test
    void aReadAndADeleteFindTheItem() {
        String legacy = legacyItem("flat", "{\"id\":\"m\",\"pk\":\"p\",\"v\":1}", "p");

        assertEquals(200, call("GET", FLAT + "/m", Map.of("x-ms-documentdb-partitionkey", "[\"p\"]"), "")
                .getStatus());
        assertEquals(204, call("DELETE", FLAT + "/m", Map.of("x-ms-documentdb-partitionkey", "[\"p\"]"), "")
                .getStatus());

        assertFalse(store.get(legacy).isPresent());
        assertEquals(List.of(), values("flat"));
    }

    @Test
    void anItemOfAnotherPartitionThatSharedTheOldKeyIsLeftAlone() {
        String legacy = legacyItem("tree", "{\"id\":\"m\",\"tenant\":\"t\",\"device\":\"d1\",\"v\":1}", "t");

        assertEquals(201, write("POST", TREE, "[\"t\",\"d2\"]", true,
                "{\"id\":\"m\",\"tenant\":\"t\",\"device\":\"d2\",\"v\":2}").getStatus());
        assertEquals(404, write("PUT", TREE + "/m", "[\"t\",\"d3\"]", false,
                "{\"id\":\"m\",\"tenant\":\"t\",\"device\":\"d3\",\"v\":3}").getStatus());

        assertTrue(store.get(legacy).isPresent());
        assertEquals(List.of(1, 2), values("tree").stream().sorted().toList());
    }

    @Test
    void aBatchInAnotherPartitionLeavesAnItemThatSharedTheOldKeyAlone() {
        String legacy = legacyItem("tree", "{\"id\":\"m\",\"tenant\":\"t\",\"device\":\"d1\",\"v\":1}", "t");

        assertEquals(207, batch(TREE, "[\"t\",\"d2\"]", "[{\"operationType\":\"Read\",\"id\":\"m\"}]").getStatus());
        assertEquals(200, batch(TREE, "[\"t\",\"d2\"]", "[{\"operationType\":\"Upsert\",\"resourceBody\":"
                + "{\"id\":\"m\",\"tenant\":\"t\",\"device\":\"d2\",\"v\":2}}]").getStatus());

        assertTrue(store.get(legacy).isPresent());
        assertEquals(List.of(1, 2), values("tree"));
    }

    /** A transactional batch sent without a partition key header stored every item under the empty value. */
    @Test
    void anItemAHeaderlessBatchStoredIsMovedByAWrite() {
        String legacy = legacyItem("flat", "{\"id\":\"m\",\"pk\":\"p\",\"v\":1}", "");

        assertEquals(200, write("PUT", FLAT + "/m", "[\"p\"]", false, "{\"id\":\"m\",\"pk\":\"p\",\"v\":2}")
                .getStatus());

        assertMoved(legacy, "flat", 2);
    }

    @Test
    void anItemAHeaderlessBatchStoredIsMovedByABatch() {
        String legacy = legacyItem("flat", "{\"id\":\"m\",\"pk\":\"p\",\"v\":1}", "");

        assertEquals(200, batch(FLAT, "[\"p\"]",
                "[{\"operationType\":\"Replace\",\"id\":\"m\",\"resourceBody\":{\"id\":\"m\",\"pk\":\"p\",\"v\":2}}]")
                .getStatus());

        assertMoved(legacy, "flat", 2);
    }

    /** An expired row at the item's new key does not hide the live item under its old key from a batch. */
    @Test
    void aBatchFindsALiveItemUnderItsOldKeyPastAnExpiredOneAtItsNewKey() {
        String fresh = plantedKey("ttl", "{\"id\":\"m\",\"pk\":1,\"v\":1}");
        String legacy = moveTo(fresh, "1", true);
        plant(fresh, Map.of("id", "m", "pk", 1, "v", 2, "ttl", 1, "_ts", 1000));

        assertEquals(200, batch("dbs/db/colls/ttl/docs", "[1]", "[{\"operationType\":\"Read\",\"id\":\"m\"}]")
                .getStatus());
        assertEquals(409, batchStatus(batch("dbs/db/colls/ttl/docs", "[1]",
                "[{\"operationType\":\"Create\",\"resourceBody\":{\"id\":\"m\",\"pk\":1,\"v\":3}}]")));
        assertEquals(200, batch("dbs/db/colls/ttl/docs", "[1]",
                "[{\"operationType\":\"Replace\",\"id\":\"m\",\"resourceBody\":{\"id\":\"m\",\"pk\":1,\"v\":4}}]")
                .getStatus());

        assertMoved(legacy, "ttl", 4);
    }

    /** An expired row under one old spelling does not hide the live item under another. */
    @Test
    void aBatchFindsALiveItemPastAnExpiredOneUnderAnotherOldSpelling() {
        String fresh = plantedKey("ttl", "{\"id\":\"m\",\"pk\":1,\"v\":1}");
        String live = moveTo(fresh, "1.0", false);
        String expired = "acct|doc|db|ttl|" + encode("1") + "|m";
        plant(expired, Map.of("id", "m", "pk", 1, "v", 2, "ttl", 1, "_ts", 1000));

        assertEquals(409, batchStatus(batch("dbs/db/colls/ttl/docs", "[1]",
                "[{\"operationType\":\"Create\",\"resourceBody\":{\"id\":\"m\",\"pk\":1,\"v\":3}}]")));
        assertEquals(200, batch("dbs/db/colls/ttl/docs", "[1]",
                "[{\"operationType\":\"Replace\",\"id\":\"m\",\"resourceBody\":{\"id\":\"m\",\"pk\":1,\"v\":4}}]")
                .getStatus());

        assertFalse(store.get(live).isPresent(), "the live item moved");
        assertEquals(4, documentKeys("ttl").stream().map(key -> parse(store.get(key).orElseThrow()))
                .filter(document -> !Integer.valueOf(1000).equals(document.get("_ts"))).findFirst()
                .orElseThrow().get("v"));
    }

    /** A nested first path was read from the document as a property named "a/b", so the old key held "". */
    @Test
    void anItemUnderANestedPathIsFoundUnderItsOldSpelling() {
        String legacy = legacyItem("nested", "{\"id\":\"m\",\"a\":{\"b\":\"x\"},\"v\":1}", "");

        write("POST", "dbs/db/colls/nested/docs", "[\"x\"]", true, "{\"id\":\"m\",\"a\":{\"b\":\"x\"},\"v\":2}");

        assertMoved(legacy, "nested", 2);
    }

    /**
     * A patch that finds an item under its old key moves it, unless the old keys let a duplicate be written at its
     * new key: then it patches the item where it is, and both are kept.
     */
    @Test
    void aPatchLeavesAnItemWhereItIsWhenADuplicateHoldsItsNewKey() {
        String legacy = duplicatedItem();

        assertEquals(200, call("PATCH", FLAT + "/m", Map.of(),
                "{\"operations\":[{\"op\":\"set\",\"path\":\"/v\",\"value\":9}]}").getStatus());

        assertEquals(9, parse(store.get(legacy).orElseThrow()).get("v"));
        assertEquals(List.of(9, 2), values("flat"));
    }

    @Test
    void aBatchUsesTheItemAtItsNewKeyOverADuplicateUnderItsOldKey() {
        String legacy = duplicatedItem();

        assertEquals(200, batch(FLAT, "[1]",
                "[{\"operationType\":\"Patch\",\"id\":\"m\",\"resourceBody\":{\"operations\":"
                + "[{\"op\":\"set\",\"path\":\"/w\",\"value\":true}]}}]").getStatus());

        Map<String, Object> duplicate = parse(store.get(legacy).orElseThrow());
        assertFalse(duplicate.containsKey("w"), "the duplicate is not patched");
        assertEquals(List.of(1, 2), values("flat"));
    }

    /** The old key held the number as Jackson read it: an integer, or a double when it was sent as one. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "1   | [1]",
        "1.0 | [1]",
        "1   | [1.0]",
        "1.0 | [1.0]",
        "100.0 | [1e2]",
        "-0.0 | [0]",
        "-0.0 | [-0.0]",
    })
    void aNumberIsFoundUnderEitherOfItsOldSpellings(String spelling, String partition) {
        String number = partition.substring(1, partition.length() - 1);
        String legacy = legacyItem("flat", "{\"id\":\"m\",\"pk\":" + number + ",\"v\":1}", spelling);

        write("POST", FLAT, partition, true, "{\"id\":\"m\",\"pk\":" + number + ",\"v\":2}");

        assertMoved(legacy, "flat", 2);
    }

    /** Undefined was stored as "" when the request sent no header, and as "{}" when it sent [{}]. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {"''", "{}"})
    void anUndefinedPartitionIsFoundUnderEitherOfItsOldSpellings(String spelling) {
        String legacy = legacyItem("flat", "{\"id\":\"m\",\"v\":1}", spelling);

        write("POST", FLAT, "[{}]", true, "{\"id\":\"m\",\"v\":2}");

        assertMoved(legacy, "flat", 2);
    }

    @Test
    void aNullPartitionIsFoundUnderItsOldSpelling() {
        String legacy = legacyItem("flat", "{\"id\":\"m\",\"pk\":null,\"v\":1}", "");

        write("POST", FLAT, "[null]", true, "{\"id\":\"m\",\"pk\":null,\"v\":2}");

        assertMoved(legacy, "flat", 2);
    }

    @Test
    void aBatchThatWritesTheItemMovesIt() {
        String legacy = legacyItem("flat", "{\"id\":\"m\",\"pk\":\"p\",\"v\":1}", "p");

        assertEquals(200, batch(FLAT, "[\"p\"]",
                "[{\"operationType\":\"Replace\",\"id\":\"m\",\"resourceBody\":{\"id\":\"m\",\"pk\":\"p\",\"v\":2}}]")
                .getStatus());

        assertMoved(legacy, "flat", 2);
    }

    @Test
    void aBatchThatOnlyReadsTheItemLeavesItWhereItIs() {
        String legacy = legacyItem("flat", "{\"id\":\"m\",\"pk\":\"p\",\"v\":1}", "p");

        assertEquals(200, batch(FLAT, "[\"p\"]", "[{\"operationType\":\"Read\",\"id\":\"m\"}]").getStatus());

        assertTrue(store.get(legacy).isPresent());
        assertEquals(1, documentKeys("flat").size());
    }

    @Test
    void aBatchThatDeletesTheItemRemovesItsOldKey() {
        String legacy = legacyItem("flat", "{\"id\":\"m\",\"pk\":\"p\",\"v\":1}", "p");

        assertEquals(200, batch(FLAT, "[\"p\"]", "[{\"operationType\":\"Delete\",\"id\":\"m\"}]").getStatus());

        assertFalse(store.get(legacy).isPresent());
        assertEquals(List.of(), documentKeys("flat"));
    }

    @Test
    void aBatchCreateFindsTheItem() {
        String legacy = legacyItem("flat", "{\"id\":\"m\",\"pk\":\"p\",\"v\":1}", "p");

        assertEquals(207, batch(FLAT, "[\"p\"]",
                "[{\"operationType\":\"Create\",\"resourceBody\":{\"id\":\"m\",\"pk\":\"p\",\"v\":2}}]").getStatus());

        assertTrue(store.get(legacy).isPresent());
        assertEquals(List.of(1), values("flat"));
    }

    @Test
    void anInProcessUpsertMovesTheItem() {
        String legacy = legacyItem("flat", "{\"id\":\"m\",\"pk\":\"p\",\"v\":1}", "p");

        assertFalse(handler.upsertDocument("acct", "db", "flat", Map.of("id", "m", "pk", "p", "v", 2)).created());

        assertMoved(legacy, "flat", 2);
    }

    // -----------------------------------------------------------------------

    /**
     * An item {"id":"m","pk":1} at its key ({@code v} 2), and a duplicate the old keys allowed under the key "1.0"
     * ({@code v} 1), as an upsert sent with the partition key [1.0] made before.
     *
     * @return the duplicate's old key
     */
    private String duplicatedItem() {
        assertEquals(201, call("POST", FLAT, Map.of(), "{\"id\":\"m\",\"pk\":1,\"v\":2}").getStatus());
        StoredObject current = store.get(documentKeys("flat").get(0)).orElseThrow();
        Map<String, Object> duplicate = parse(current);
        duplicate.put("v", 1);
        String legacy = "acct|doc|db|flat|" + Base64.getUrlEncoder().withoutPadding()
                .encodeToString("1.0".getBytes(StandardCharsets.UTF_8)) + "|m";
        store.put(legacy, new StoredObject(legacy, MAPPER.writeValueAsBytes(duplicate), current.metadata(),
                current.lastModified(), current.etag()));
        return legacy;
    }

    /**
     * Writes {@code document} through the handler, then moves it to the key the old code gave it: the container's
     * document prefix, the base64url of {@code firstValue} ({@code "_"} for an empty one), and the id.
     *
     * @return the old key
     */
    private String legacyItem(String container, String document, String firstValue) {
        assertEquals(201, call("POST", "dbs/db/colls/" + container + "/docs", Map.of(), document).getStatus());
        List<String> keys = documentKeys(container);
        assertEquals(1, keys.size());
        StoredObject stored = store.get(keys.get(0)).orElseThrow();
        String id = String.valueOf(parse(stored).get("id"));
        String segment = firstValue.isEmpty() ? "_"
                : Base64.getUrlEncoder().withoutPadding().encodeToString(firstValue.getBytes(StandardCharsets.UTF_8));
        String legacy = "acct|doc|db|" + container + "|" + segment + "|" + id;
        store.delete(stored.key());
        store.put(legacy, new StoredObject(legacy, stored.data(), stored.metadata(), stored.lastModified(),
                stored.etag()));
        return legacy;
    }

    /** Writes {@code document} through the handler, the only item in {@code container}, and returns its key. */
    private String plantedKey(String container, String document) {
        assertEquals(201, call("POST", "dbs/db/colls/" + container + "/docs", Map.of(), document).getStatus());
        List<String> keys = documentKeys(container);
        assertEquals(1, keys.size());
        return keys.get(0);
    }

    /** Moves the item at {@code key} to its old key under {@code firstValue}; {@code keep} leaves a copy behind. */
    private String moveTo(String key, String firstValue, boolean keep) {
        StoredObject stored = store.get(key).orElseThrow();
        String id = String.valueOf(parse(stored).get("id"));
        String container = key.split("\\|")[3];
        String legacy = "acct|doc|db|" + container + "|" + encode(firstValue) + "|" + id;
        if (!keep) {
            store.delete(key);
        }
        store.put(legacy, new StoredObject(legacy, stored.data(), stored.metadata(), stored.lastModified(),
                stored.etag()));
        return legacy;
    }

    private void plant(String key, Map<String, Object> document) {
        StoredObject template = store.scan(k -> k.startsWith("acct|doc|")).stream().findFirst().orElseThrow();
        store.put(key, new StoredObject(key, MAPPER.writeValueAsBytes(document), template.metadata(),
                template.lastModified(), template.etag()));
    }

    private static String encode(String value) {
        return value.isEmpty() ? "_"
                : Base64.getUrlEncoder().withoutPadding().encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }

    @SuppressWarnings("unchecked")
    private static int batchStatus(Response response) {
        List<Map<String, Object>> results = MAPPER.readValue(String.valueOf(response.getEntity()),
                new TypeReference<List<Map<String, Object>>>() {});
        return ((Number) results.get(results.size() - 1).get("statusCode")).intValue();
    }

    private void assertMoved(String legacy, String container, int value) {
        assertFalse(store.get(legacy).isPresent(), "the old key is gone");
        List<String> keys = documentKeys(container);
        assertEquals(1, keys.size(), "one item: " + keys);
        assertEquals(value, parse(store.get(keys.get(0)).orElseThrow()).get("v"));
    }

    private List<String> documentKeys(String container) {
        String prefix = "acct|doc|db|" + container + "|";
        return store.scan(key -> key.startsWith(prefix)).stream().map(StoredObject::key).toList();
    }

    private List<Object> values(String container) {
        return documentKeys(container).stream()
                .map(key -> parse(store.get(key).orElseThrow()).get("v")).toList();
    }

    private static Map<String, Object> parse(StoredObject stored) {
        return MAPPER.readValue(stored.data(), new TypeReference<>() {});
    }

    private Response write(String method, String path, String partition, boolean upsert, String body) {
        Map<String, String> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        headers.put("x-ms-documentdb-partitionkey", partition);
        if (upsert) {
            headers.put("x-ms-documentdb-is-upsert", "True");
        }
        return call(method, path, headers, body);
    }

    private Response batch(String path, String partition, String operations) {
        return call("POST", path, Map.of("x-ms-documentdb-partitionkey", partition,
                "x-ms-cosmos-is-batch-request", "true"), operations);
    }

    private Response call(String method, String path, Map<String, String> values, String body) {
        Map<String, String> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        headers.putAll(values);
        HttpHeaders httpHeaders = mock(HttpHeaders.class);
        when(httpHeaders.getHeaderString(anyString())).thenAnswer(invocation -> headers.get(
                invocation.<String>getArgument(0)));
        return handler.handle(new AzureRequest(method, "acct", "cosmos", path, httpHeaders,
                new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)), Map.of(), null, false));
    }
}
