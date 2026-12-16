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
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Items kept across an upgrade (persistent, hybrid and wal storage) may sit under the storage key floci-az built
 * before it kept the whole partition key: one made of the partition key's first value alone, as a string. They move
 * to their keys once, as the store loads, so requests find them at their keys and need no fallback.
 */
class CosmosLegacyPartitionKeyTest {
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String FLAT = "dbs/db/colls/flat/docs";
    private static final String TREE = "dbs/db/colls/tree/docs";

    private final InMemoryStorage<String, StoredObject> store = spy(new InMemoryStorage<>());
    private final StorageFactory factory = mock(StorageFactory.class);
    private CosmosHandler handler;

    @BeforeEach
    void setup() {
        when(factory.<StoredObject>create("cosmos")).thenReturn(store);
        // As floci-core's factory does: the hook runs at once, over the data already loaded.
        doAnswer(invocation -> {
            invocation.<Runnable>getArgument(0).run();
            return null;
        }).when(factory).afterLoad(any());
        handler = new CosmosHandler(factory, mock(EmulatorConfig.class));
        assertEquals(201, call("POST", "dbs", Map.of(), "{\"id\":\"db\"}").getStatus());
        assertEquals(201, call("POST", "dbs/db/colls", Map.of(),
                "{\"id\":\"flat\",\"partitionKey\":{\"paths\":[\"/pk\"],\"kind\":\"Hash\"}}").getStatus());
        assertEquals(201, call("POST", "dbs/db/colls", Map.of(), "{\"id\":\"tree\",\"partitionKey\":"
                + "{\"paths\":[\"/tenant\",\"/device\"],\"kind\":\"MultiHash\",\"version\":2}}").getStatus());
        assertEquals(201, call("POST", "dbs/db/colls", Map.of(),
                "{\"id\":\"nested\",\"partitionKey\":{\"paths\":[\"/a/b\"],\"kind\":\"Hash\"}}").getStatus());
        assertEquals(201, call("POST", "dbs/db/colls", Map.of(),
                "{\"id\":\"plain\",\"partitionKey\":{\"kind\":\"Hash\"}}").getStatus());
    }

    @Test
    void anItemMovesToItsKeyAtLoadWithItsChangeFeedPosition() {
        String legacy = legacyItem("flat", "{\"id\":\"m\",\"pk\":\"p\",\"v\":1}", "p");
        StoredObject before = store.get(legacy).orElseThrow();

        restart();

        StoredObject after = assertMoved(legacy, "flat", 1);
        assertArrayEquals(before.data(), after.data());
        assertEquals(before.metadata(), after.metadata());
        assertEquals("1", after.metadata().get(CosmosChangeFeed.META_LSN));
        assertEquals(before.lastModified(), after.lastModified());
        assertEquals(before.etag(), after.etag());
        // Found at its key: a create conflicts, a replace keeps one item.
        assertEquals(200, read(FLAT + "/m", "[\"p\"]"));
        assertEquals(409, write("POST", FLAT, "[\"p\"]", false, "{\"id\":\"m\",\"pk\":\"p\",\"v\":2}").getStatus());
        assertEquals(200, write("PUT", FLAT + "/m", "[\"p\"]", false, "{\"id\":\"m\",\"pk\":\"p\",\"v\":2}")
                .getStatus());
        assertEquals(List.of(2), values("flat"));
    }

    @Test
    void itemsOfTwoPartitionsThatSharedAnOldKeyMoveApart() {
        String first = legacyItem("tree", "{\"id\":\"m1\",\"tenant\":\"t\",\"device\":\"d1\"}", "t");
        String second = legacyItem("tree", "{\"id\":\"m2\",\"tenant\":\"t\",\"device\":\"d2\"}", "t");

        restart();

        assertFalse(store.get(first).isPresent());
        assertFalse(store.get(second).isPresent());
        assertEquals(200, read(TREE + "/m1", "[\"t\",\"d1\"]"));
        assertEquals(404, read(TREE + "/m1", "[\"t\",\"d2\"]"));
        assertEquals(200, read(TREE + "/m2", "[\"t\",\"d2\"]"));
        assertEquals(404, read(TREE + "/m2", "[\"t\",\"d1\"]"));
    }

    /** A transactional batch sent without a partition key header stored every item under the empty value. */
    @Test
    void anItemAHeaderlessBatchStoredMoves() {
        String legacy = legacyItem("flat", "{\"id\":\"m\",\"pk\":\"p\",\"v\":1}", "");

        restart();

        assertMoved(legacy, "flat", 1);
        assertEquals(200, read(FLAT + "/m", "[\"p\"]"));
    }

    /** A nested first path was read from the document as a property named "a/b", so the old key held "". */
    @Test
    void anItemUnderANestedPathMoves() {
        String legacy = legacyItem("nested", "{\"id\":\"m\",\"a\":{\"b\":\"x\"},\"v\":1}", "");

        restart();

        assertMoved(legacy, "nested", 1);
        assertEquals(200, read("dbs/db/colls/nested/docs/m", "[\"x\"]"));
    }

    /**
     * The old key held the number as Jackson read it: an integer, or a double when it was sent as one. Either way
     * the item is found after the move by both spellings (Python sends {@code [1]}, Java {@code [1.0]}).
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "1     | 1    | [1.0]",
        "1.0   | 1    | [1]",
        "100.0 | 1e2  | [100]",
        "-0.0  | -0.0 | [0]",
        "-0.0  | 0    | [-0.0]",
    })
    void aNumberMovesFromEitherOfItsOldSpellings(String spelling, String number, String otherSpelling) {
        String legacy = legacyItem("flat", "{\"id\":\"m\",\"pk\":" + number + ",\"v\":1}", spelling);

        restart();

        assertMoved(legacy, "flat", 1);
        assertEquals(200, read(FLAT + "/m", "[" + number + "]"));
        assertEquals(200, read(FLAT + "/m", otherSpelling));
    }

    /** Undefined was stored as "" when the request sent no header, and as "{}" when it sent [{}]. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {"''", "{}"})
    void anUndefinedPartitionMovesFromEitherOfItsOldSpellings(String spelling) {
        String legacy = legacyItem("flat", "{\"id\":\"m\",\"v\":1}", spelling);

        restart();

        assertMoved(legacy, "flat", 1);
        assertEquals(200, read(FLAT + "/m", "[{}]"));
        assertEquals(404, read(FLAT + "/m", "[null]"));
    }

    @Test
    void aNullPartitionMoves() {
        String legacy = legacyItem("flat", "{\"id\":\"m\",\"pk\":null,\"v\":1}", "");

        restart();

        assertMoved(legacy, "flat", 1);
        assertEquals(200, read(FLAT + "/m", "[null]"));
        assertEquals(404, read(FLAT + "/m", "[{}]"));
    }

    /**
     * The old keys let one item be stored twice, as {@code 1} and as {@code 1.0}: the copy written later (the higher
     * change feed position, or for items stored before positions existed, the later {@code _ts}) is kept, whichever
     * key it was under.
     */
    @ParameterizedTest
    @CsvSource({
        "7,  5,  1, 1, 1",
        "5,  7,  1, 1, 2",
        "'', '', 3, 4, 2",
        "'', '', 4, 3, 1",
        "1,  '', 1, 9, 1",
        "'', 1,  9, 1, 2",
    })
    void ofTwoCopiesOfAnItemTheLaterWriteIsKept(String firstLsn, String secondLsn, int firstTs, int secondTs,
                                                int kept) {
        plantLegacy("flat", "1", Map.of("id", "m", "pk", 1, "v", 1, "_ts", firstTs), firstLsn);
        plantLegacy("flat", "1.0", Map.of("id", "m", "pk", 1, "v", 2, "_ts", secondTs), secondLsn);

        restart();

        assertEquals(List.of(kept), values("flat"));
        assertEquals(200, read(FLAT + "/m", "[1]"));
    }

    /** Copies with no position and the same {@code _ts} (whole seconds) are told apart by their stored time. */
    @ParameterizedTest
    @CsvSource({"100, 200, 2", "200, 100, 1"})
    void ofTwoCopiesWrittenInOneSecondTheLaterIsKept(long firstMillis, long secondMillis, int kept) {
        plantLegacy("acct", "flat", "1", Map.of("id", "m", "pk", 1, "v", 1, "_ts", 5), "",
                Instant.ofEpochMilli(firstMillis));
        plantLegacy("acct", "flat", "1.0", Map.of("id", "m", "pk", 1, "v", 2, "_ts", 5), "",
                Instant.ofEpochMilli(secondMillis));

        restart();

        assertEquals(List.of(kept), values("flat"));
    }

    /**
     * Containers {@code c} and {@code c|child} share a key prefix: each one's items move by its own partition key
     * paths, and an item of the child already at its key stays there.
     */
    @Test
    void aContainerWhoseIdExtendsAnotherKeepsItsItems() {
        assertEquals(201, call("POST", "dbs/db/colls", Map.of(),
                "{\"id\":\"c\",\"partitionKey\":{\"paths\":[\"/pk\"],\"kind\":\"Hash\"}}").getStatus());
        assertEquals(201, call("POST", "dbs/db/colls", Map.of(),
                "{\"id\":\"c|child\",\"partitionKey\":{\"paths\":[\"/other\"],\"kind\":\"Hash\"}}")
                .getStatus());
        assertEquals(201, call("POST", "dbs/db/colls/c|child/docs", Map.of(), "{\"id\":\"new\",\"other\":\"o\"}")
                .getStatus());
        String parent = plantLegacy("c", "p", Map.of("id", "m", "pk", "p"), "1");
        String child = plantLegacy("c|child", "o", Map.of("id", "old", "other", "o"), "2");

        restart();

        assertFalse(store.get(parent).isPresent());
        assertFalse(store.get(child).isPresent());
        assertEquals(200, read("dbs/db/colls/c/docs/m", "[\"p\"]"));
        assertEquals(200, read("dbs/db/colls/c|child/docs/old", "[\"o\"]"));
        assertEquals(200, read("dbs/db/colls/c|child/docs/new", "[\"o\"]"));
    }

    /** An item already at its key, written after the copy under the old key, is kept; one written before is not. */
    @ParameterizedTest
    @CsvSource({"3, 1", "12, 2"})
    void anOldCopyReplacesAnItemAtItsKeyOnlyWhenWrittenLater(String legacyLsn, int kept) {
        assertEquals(201, call("POST", FLAT, Map.of(), "{\"id\":\"m\",\"pk\":1,\"v\":1}").getStatus());
        StoredObject current = store.get(documentKeys("flat").getFirst()).orElseThrow();
        store.put(current.key(), withLsn(current, "9"));
        String legacy = plantLegacy("flat", "1", Map.of("id", "m", "pk", 1, "v", 2, "_ts", 1), legacyLsn);

        restart();

        assertFalse(store.get(legacy).isPresent());
        assertEquals(List.of(kept), values("flat"));
    }

    @Test
    void eachContainerMovesInOneBatch() {
        legacyItem("flat", "{\"id\":\"a\",\"pk\":\"p\"}", "p");
        legacyItem("flat", "{\"id\":\"b\",\"pk\":\"q\"}", "q");
        legacyItem("tree", "{\"id\":\"c\",\"tenant\":\"t\",\"device\":\"d\"}", "t");
        clearInvocations(store);

        restart();

        verify(store, times(2)).apply(any());
        assertTrue(documentKeys("flat").stream().allMatch(CosmosLegacyPartitionKeyTest::isNewKey));
        assertTrue(documentKeys("tree").stream().allMatch(CosmosLegacyPartitionKeyTest::isNewKey));
    }

    @Test
    void itemsOfEveryAccountMove() {
        assertEquals(201, call("other", "POST", "dbs", Map.of(), "{\"id\":\"db\"}").getStatus());
        assertEquals(201, call("other", "POST", "dbs/db/colls", Map.of(),
                "{\"id\":\"flat\",\"partitionKey\":{\"paths\":[\"/pk\"],\"kind\":\"Hash\"}}").getStatus());
        String mine = legacyItem("flat", "{\"id\":\"m\",\"pk\":\"p\"}", "p");
        String theirs = plantLegacy("other", "flat", "p", Map.of("id", "m", "pk", "p"), "1");

        restart();

        assertFalse(store.get(mine).isPresent());
        assertFalse(store.get(theirs).isPresent());
        assertEquals(1, store.scan(key -> key.startsWith("other|doc|db|flat|~")).size());
    }

    @Test
    void runningAgainMovesNothing() {
        legacyItem("flat", "{\"id\":\"m\",\"pk\":\"p\",\"v\":1}", "p");
        restart();
        clearInvocations(store);

        handler.rekeyLegacyDocuments();

        verify(store, never()).apply(any());
        assertEquals(List.of(1), values("flat"));
    }

    @Test
    void itemsAtTheirKeysAndContainersWithoutPartitionKeyPathsAreLeftAlone() {
        assertEquals(201, call("POST", FLAT, Map.of(), "{\"id\":\"m\",\"pk\":\"p\"}").getStatus());
        assertEquals(201, call("POST", "dbs/db/colls/plain/docs", Map.of(), "{\"id\":\"m\"}").getStatus());
        List<String> flat = documentKeys("flat");
        List<String> plain = documentKeys("plain");
        clearInvocations(store);

        restart();

        verify(store, never()).apply(any());
        assertEquals(flat, documentKeys("flat"));
        assertEquals(List.of("acct|doc|db|plain|_|m"), plain);
        assertEquals(plain, documentKeys("plain"));
    }

    /** No key holds a partition key path's object value, so that item stays; the container's others still move. */
    @Test
    void anItemWhosePartitionNoKeyCanHoldStaysWhereItIs() {
        String stuck = plantLegacy("flat", "{}", Map.of("id", "o", "pk", Map.of("x", 1)), "1");
        String legacy = legacyItem("flat", "{\"id\":\"m\",\"pk\":\"p\"}", "p");

        restart();

        assertTrue(store.get(stuck).isPresent());
        assertFalse(store.get(legacy).isPresent());
        assertEquals(200, read(FLAT + "/m", "[\"p\"]"));
    }

    // -----------------------------------------------------------------------

    /** A new handler over the same store, as at a restart: its store has loaded, so the rekey runs. */
    private void restart() {
        handler = new CosmosHandler(factory, mock(EmulatorConfig.class));
    }

    private static boolean isNewKey(String key) {
        return key.split("\\|")[4].startsWith(CosmosQueryPartition.SEGMENT_MARKER);
    }

    /**
     * Writes {@code document} through the handler, then moves it to the key the old code gave it: the container's
     * document prefix, the base64url of {@code firstValue} ({@code "_"} for an empty one), and the id.
     *
     * @return the old key
     */
    private String legacyItem(String container, String document, String firstValue) {
        List<String> before = documentKeys(container);
        assertEquals(201, call("POST", "dbs/db/colls/" + container + "/docs", Map.of(), document).getStatus());
        String key = documentKeys(container).stream().filter(k -> !before.contains(k)).findFirst().orElseThrow();
        StoredObject stored = store.get(key).orElseThrow();
        String legacy = "acct|doc|db|" + container + "|" + encode(firstValue) + "|" + parse(stored).get("id");
        store.delete(key);
        store.put(legacy, new StoredObject(legacy, stored.data(), stored.metadata(), stored.lastModified(),
                stored.etag()));
        return legacy;
    }

    private String plantLegacy(String container, String firstValue, Map<String, Object> document, String lsn) {
        return plantLegacy("acct", container, firstValue, document, lsn);
    }

    /** Stores {@code document} under its old key, at change feed position {@code lsn} (none when empty). */
    private String plantLegacy(String account, String container, String firstValue, Map<String, Object> document,
                               String lsn) {
        return plantLegacy(account, container, firstValue, document, lsn, Instant.EPOCH);
    }

    private String plantLegacy(String account, String container, String firstValue, Map<String, Object> document,
                               String lsn, Instant lastModified) {
        String key = account + "|doc|db|" + container + "|" + encode(firstValue) + "|" + document.get("id");
        StoredObject stored = new StoredObject(key, MAPPER.writeValueAsBytes(document), Map.of(), lastModified,
                "etag");
        store.put(key, lsn.isEmpty() ? stored : withLsn(stored, lsn));
        return key;
    }

    private static StoredObject withLsn(StoredObject stored, String lsn) {
        Map<String, String> metadata = new HashMap<>(stored.metadata() == null ? Map.of() : stored.metadata());
        metadata.put(CosmosChangeFeed.META_LSN, lsn);
        return new StoredObject(stored.key(), stored.data(), metadata, stored.lastModified(), stored.etag());
    }

    private static String encode(String value) {
        return value.isEmpty() ? "_"
                : Base64.getUrlEncoder().withoutPadding().encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }

    /** Asserts the item left its old key for its new one, the container's only item, and returns it. */
    private StoredObject assertMoved(String legacy, String container, int value) {
        assertFalse(store.get(legacy).isPresent(), "the old key is gone");
        List<String> keys = documentKeys(container);
        assertEquals(1, keys.size(), "one item: " + keys);
        assertTrue(isNewKey(keys.getFirst()), keys.getFirst());
        StoredObject moved = store.get(keys.getFirst()).orElseThrow();
        assertEquals(value, parse(moved).get("v"));
        return moved;
    }

    private List<String> documentKeys(String container) {
        String prefix = "acct|doc|db|" + container + "|";
        return store.scan(key -> key.startsWith(prefix)).stream().map(StoredObject::key).sorted().toList();
    }

    private List<Object> values(String container) {
        return documentKeys(container).stream()
                .map(key -> parse(store.get(key).orElseThrow()).get("v")).toList();
    }

    private static Map<String, Object> parse(StoredObject stored) {
        return MAPPER.readValue(stored.data(), new TypeReference<>() {});
    }

    private int read(String path, String partition) {
        return call("GET", path, Map.of("x-ms-documentdb-partitionkey", partition), "").getStatus();
    }

    private Response write(String method, String path, String partition, boolean upsert, String body) {
        Map<String, String> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        headers.put("x-ms-documentdb-partitionkey", partition);
        if (upsert) {
            headers.put("x-ms-documentdb-is-upsert", "True");
        }
        return call(method, path, headers, body);
    }

    private Response call(String method, String path, Map<String, String> values, String body) {
        return call("acct", method, path, values, body);
    }

    private Response call(String account, String method, String path, Map<String, String> values, String body) {
        Map<String, String> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        headers.putAll(values);
        HttpHeaders httpHeaders = mock(HttpHeaders.class);
        when(httpHeaders.getHeaderString(anyString())).thenAnswer(invocation -> headers.get(
                invocation.<String>getArgument(0)));
        return handler.handle(new AzureRequest(method, account, "cosmos", path, httpHeaders,
                new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)), Map.of(), null, false));
    }
}
