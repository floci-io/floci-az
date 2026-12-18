package io.floci.az.services.cosmos;

import io.floci.az.config.EmulatorConfig;
import io.floci.az.core.AzureRequest;
import io.floci.az.core.StoredObject;
import io.floci.az.core.storage.EmulatorStorageSettings;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageFactory;
import jakarta.ws.rs.core.HttpHeaders;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Items an older floci-az stored under keys that held only the partition key's first value move to their keys the
 * first time a persistent store loads ({@link CosmosHandler#rekeyLegacyDocuments}), and stay moved across the next
 * restart, with their change feed positions: for each storage mode that keeps data across a restart.
 */
@DisplayName("Cosmos DB items under old storage keys are rekeyed at load, and the rekey survives a restart")
class CosmosPartitionKeyRekeyPersistenceTest {

    private static final String PREFIX = "acct|doc|db|tree|";

    @TempDir
    Path tempDir;

    /** The factory that holds the data directory now. */
    private StorageFactory running;

    @ParameterizedTest
    @ValueSource(strings = {"persistent", "hybrid", "wal"})
    void itemsUnderOldKeysAreRekeyedAtLoad(String mode) {
        // Before the upgrade: two items of one tenant under the old key "t", and one item twice, as 1 and as 1.0.
        StorageFactory first = factory(mode);
        CosmosHandler before = new CosmosHandler(first, mock(EmulatorConfig.class));
        assertEquals(201, call(before, "POST", "dbs", Map.of(), "{\"id\":\"db\"}"));
        assertEquals(201, call(before, "POST", "dbs/db/colls", Map.of(), "{\"id\":\"tree\",\"partitionKey\":"
                + "{\"paths\":[\"/tenant\",\"/device\"],\"kind\":\"MultiHash\",\"version\":2}}"));
        assertEquals(201, call(before, "POST", "dbs/db/colls/tree/docs", Map.of(),
                "{\"id\":\"m1\",\"tenant\":\"t\",\"device\":\"d1\"}"));
        assertEquals(201, call(before, "POST", "dbs/db/colls/tree/docs", Map.of(),
                "{\"id\":\"m2\",\"tenant\":\"t\",\"device\":\"d2\"}"));
        assertEquals(201, call(before, "POST", "dbs/db/colls/tree/docs", Map.of(),
                "{\"id\":\"n\",\"tenant\":1,\"device\":\"d\",\"v\":1}"));
        assertEquals(200, call(before, "POST", "dbs/db/colls/tree/docs", Map.of(),
                "{\"id\":\"n\",\"tenant\":1,\"device\":\"d\",\"v\":2}"), "the replace");
        StorageBackend<String, StoredObject> store = first.create("cosmos");
        Map<String, StoredObject> items = new HashMap<>();
        store.scan(key -> key.startsWith(PREFIX)).forEach(item -> items.put(item.key(), item));
        assertEquals(3, items.size());
        // An older copy of n, from its first write at position 3, under the spelling 1.0.
        StoredObject n = items.values().stream().filter(item -> item.key().endsWith("|n")).findFirst().orElseThrow();
        assertEquals("4", n.metadata().get(CosmosChangeFeed.META_LSN));
        items.forEach((key, item) -> {
            store.delete(key);
            String id = key.substring(key.lastIndexOf('|') + 1);
            moveTo(store, item, id.equals("n") ? "1" : "t");
        });
        Map<String, String> older = new HashMap<>(n.metadata());
        older.put(CosmosChangeFeed.META_LSN, "3");
        String olderKey = legacyKey("1.0", "n");
        store.put(olderKey, new StoredObject(olderKey,
                "{\"id\":\"n\",\"tenant\":1,\"device\":\"d\",\"v\":1}".getBytes(StandardCharsets.UTF_8), older,
                n.lastModified(), n.etag()));
        List<String> legacy = List.of(legacyKey("t", "m1"), legacyKey("t", "m2"), legacyKey("1", "n"), olderKey);
        legacy.forEach(key -> assertTrue(store.get(key).isPresent(), key));

        // The upgrade: the store loads, and the handler rekeys it.
        StorageFactory second = factory(mode);
        CosmosHandler after = new CosmosHandler(second, mock(EmulatorConfig.class));
        assertEquals(200, read(after, "m1", "[\"t\",\"d1\"]"));
        assertEquals(404, read(after, "m1", "[\"t\",\"d2\"]"));
        assertEquals(200, read(after, "m2", "[\"t\",\"d2\"]"));
        assertEquals(200, read(after, "n", "[1.0,\"d\"]"));

        // The next restart loads the rekeyed items from disk.
        StorageBackend<String, StoredObject> reloaded = factory(mode).create("cosmos");
        List<StoredObject> stored = reloaded.scan(key -> key.startsWith(PREFIX));
        assertEquals(3, stored.size(), stored.stream().map(StoredObject::key).toList().toString());
        legacy.forEach(key -> assertFalse(reloaded.get(key).isPresent(), key));
        assertTrue(stored.stream().allMatch(item -> item.key().substring(PREFIX.length())
                .startsWith(CosmosQueryPartition.SEGMENT_MARKER)));
        StoredObject kept = stored.stream().filter(item -> item.key().endsWith("|n")).findFirst().orElseThrow();
        assertEquals(n.metadata(), kept.metadata(), "the later write, with its change feed position");
        assertTrue(new String(kept.data(), StandardCharsets.UTF_8).contains("\"v\":2"));
        assertEquals("4", new String(reloaded.get("acct|lsn|db|tree").orElseThrow().data(), StandardCharsets.UTF_8));
    }

    private static void moveTo(StorageBackend<String, StoredObject> store, StoredObject item, String firstValue) {
        String key = legacyKey(firstValue, item.key().substring(item.key().lastIndexOf('|') + 1));
        store.put(key, new StoredObject(key, item.data(), item.metadata(), item.lastModified(), item.etag()));
    }

    private static String legacyKey(String firstValue, String id) {
        return PREFIX + Base64.getUrlEncoder().withoutPadding()
                .encodeToString(firstValue.getBytes(StandardCharsets.UTF_8)) + "|" + id;
    }

    /** A factory whose {@code cosmos} store uses {@code mode} under the temp dir; the previous one stops first. */
    private StorageFactory factory(String mode) {
        if (running != null) {
            running.shutdownAll();
        }
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.storage().persistentPath()).thenReturn(tempDir.toString());
        when(config.storage().mode()).thenReturn("memory");
        when(config.storage().hybrid().flushInterval()).thenReturn(Duration.ofMillis(60_000L));
        when(config.storage().wal().compactionIntervalMs()).thenReturn(60_000L);
        when(config.storage().services().cosmos().mode()).thenReturn(Optional.of(mode));
        when(config.storage().services().cosmos().flushInterval()).thenReturn(Duration.ofMillis(60_000L));
        running = new StorageFactory(new EmulatorStorageSettings(config));
        return running;
    }

    @AfterEach
    void stopFactory() {
        if (running != null) {
            running.shutdownAll();
            running = null;
        }
    }

    private static int read(CosmosHandler handler, String id, String partition) {
        return call(handler, "GET", "dbs/db/colls/tree/docs/" + id, Map.of("x-ms-documentdb-partitionkey", partition),
                "");
    }

    private static int call(CosmosHandler handler, String method, String path, Map<String, String> values,
                            String body) {
        Map<String, String> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        headers.putAll(values);
        if (method.equals("POST") && path.endsWith("/docs")) {
            headers.put("x-ms-documentdb-is-upsert", "True");
        }
        HttpHeaders httpHeaders = mock(HttpHeaders.class);
        when(httpHeaders.getHeaderString(anyString())).thenAnswer(invocation -> headers.get(
                invocation.<String>getArgument(0)));
        return handler.handle(new AzureRequest(method, "acct", "cosmos", path, httpHeaders,
                new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)), Map.of(), null, false)).getStatus();
    }
}
