package io.floci.az.services.cosmos;

import io.floci.az.core.StoredObject;
import io.floci.core.storage.HybridStorage;
import io.floci.core.storage.PersistentStorage;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageBatch;
import io.floci.core.storage.WalDialect;
import io.floci.core.storage.WalStorage;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.core.type.TypeReference;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * What keeps a change feed continuation valid across a restart: each item's position lives in its stored
 * metadata and the container's position under its own key, written in one batch, so both must come back from every
 * persistent backend exactly as written. Then a continuation saved before the restart resumes after it.
 */
@DisplayName("Cosmos DB change feed positions survive a restart")
class CosmosChangeFeedPersistenceTest {

    private static final TypeReference<Map<String, StoredObject>> TYPE = new TypeReference<>() {};
    private static final String DOC = "acct|doc|shop|orders|k|o-1";
    private static final String LSN = "acct|lsn|shop|orders";

    @TempDir
    Path tempDir;

    @Test
    void persistentStorageKeepsPositions() {
        PersistentStorage<String, StoredObject> before = new PersistentStorage<>(tempDir.resolve("p.json"), TYPE);
        write(before);
        PersistentStorage<String, StoredObject> after = new PersistentStorage<>(tempDir.resolve("p.json"), TYPE);
        after.load();
        assertPositions(after);
    }

    @Test
    void hybridStorageKeepsPositions() {
        HybridStorage<String, StoredObject> before = new HybridStorage<>(tempDir.resolve("h.json"), TYPE, 60_000);
        try {
            write(before);
            before.flush();
        } finally {
            before.shutdown();
        }
        HybridStorage<String, StoredObject> after = new HybridStorage<>(tempDir.resolve("h.json"), TYPE, 60_000);
        try {
            after.load();
            assertPositions(after);
        } finally {
            after.shutdown();
        }
    }

    @Test
    void walStorageKeepsPositions() {
        WalStorage<String, StoredObject> before = new WalStorage<>(tempDir.resolve("w.json"), tempDir.resolve("w.wal"),
            TYPE, 60_000, WalDialect.AZURE_BINARY);
        before.load();
        try {
            write(before);
        } finally {
            before.shutdown();
        }
        WalStorage<String, StoredObject> after = new WalStorage<>(tempDir.resolve("w.json"), tempDir.resolve("w.wal"),
            TYPE, 60_000, WalDialect.AZURE_BINARY);
        try {
            after.load();
            assertPositions(after);
        } finally {
            after.shutdown();
        }
    }

    @Test
    void aContinuationSavedBeforeARestartResumesAfterIt() {
        // Written before the restart at positions 1 and 2; the reader saved "2". After it, one more write at 3.
        List<CosmosChangeFeed.Change> changes = List.of(
            new CosmosChangeFeed.Change(Map.of("id", "o-1", "_ts", 1L), 1, CosmosChangeFeed.OPERATION_CREATE),
            new CosmosChangeFeed.Change(Map.of("id", "o-2", "_ts", 1L), 2, CosmosChangeFeed.OPERATION_CREATE),
            new CosmosChangeFeed.Change(Map.of("id", "o-3", "_ts", 1L), 3, CosmosChangeFeed.OPERATION_CREATE));
        Predicate<Map<String, Object>> any = doc -> true;

        CosmosChangeFeed.Page page = CosmosChangeFeed.select(changes, 3, "\"2\"", null, any, 0, false);

        assertEquals(1, page.items().size());
        assertEquals("o-3", ((Map<?, ?>) page.items().getFirst()).get("id"));
        assertEquals(3, page.continuationLsn());
    }

    @Test
    void itemsStoredBeforePositionsExistedAreReadFromTheBeginningOnly() {
        List<CosmosChangeFeed.Change> changes = List.of(
            new CosmosChangeFeed.Change(Map.of("id", "legacy", "_ts", 1L), 0, CosmosChangeFeed.OPERATION_CREATE),
            new CosmosChangeFeed.Change(Map.of("id", "new", "_ts", 1L), 1, CosmosChangeFeed.OPERATION_CREATE));
        Predicate<Map<String, Object>> any = doc -> true;

        CosmosChangeFeed.Page fromBeginning = CosmosChangeFeed.select(changes, 1, null, null, any, 0, false);
        assertEquals(List.of("legacy", "new"),
            fromBeginning.items().stream().map(item -> ((Map<?, ?>) item).get("id")).toList());

        CosmosChangeFeed.Page legacyOnly = CosmosChangeFeed.select(changes.subList(0, 1), 0, null, null, any, 0, false);
        assertEquals(0, legacyOnly.continuationLsn());
        CosmosChangeFeed.Page resumed = CosmosChangeFeed.select(changes.subList(0, 1), 0, "\"0\"", null, any, 0, false);
        assertEquals(0, resumed.items().size(), "a reader past position 0 must not see the legacy item again");
    }

    private static void write(StorageBackend<String, StoredObject> storage) {
        Map<String, StoredObject> puts = new LinkedHashMap<>();
        puts.put(DOC, new StoredObject(DOC, "{\"id\":\"o-1\"}".getBytes(StandardCharsets.UTF_8),
            Map.of(CosmosChangeFeed.META_LSN, "7", CosmosChangeFeed.META_OPERATION, CosmosChangeFeed.OPERATION_REPLACE),
            Instant.now(), "etag-1"));
        puts.put(LSN, new StoredObject(LSN, "7".getBytes(StandardCharsets.UTF_8), Map.of(), Instant.now(), "7"));
        storage.apply(StorageBatch.of(puts, Set.of()));
    }

    private static void assertPositions(StorageBackend<String, StoredObject> storage) {
        StoredObject doc = storage.get(DOC).orElseThrow();
        assertEquals("7", doc.metadata().get(CosmosChangeFeed.META_LSN));
        assertEquals(CosmosChangeFeed.OPERATION_REPLACE, doc.metadata().get(CosmosChangeFeed.META_OPERATION));
        assertEquals("7", new String(storage.get(LSN).orElseThrow().data(), StandardCharsets.UTF_8));
    }
}
