package io.floci.az.core.storage;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import tools.jackson.core.type.TypeReference;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The {@link StorageBackend#apply} contract, run against every backend: puts and deletes land
 * together, deletes run before puts, an empty batch changes nothing, a reload sees the batch, and the
 * {@code applyBatch} name reaches {@code apply}.
 */
class StorageBackendContractTest {

    private static final TypeReference<Map<String, String>> STRING_MAP = new TypeReference<>() {};

    enum Kind {
        MEMORY,
        HYBRID,
        PERSISTENT,
        WAL;

        StorageBackend<String, String> open(Path dir) {
            StorageBackend<String, String> storage = switch (this) {
                case MEMORY -> new InMemoryStorage<>();
                case HYBRID -> new HybridStorage<>(dir.resolve("hybrid.json"), STRING_MAP, 3_600_000);
                case PERSISTENT -> new PersistentStorage<>(dir.resolve("persistent.json"), STRING_MAP);
                case WAL -> new WalStorage<>(dir.resolve("wal.json"), dir.resolve("wal.wal"), STRING_MAP, 3_600_000);
            };
            storage.load();
            return storage;
        }
    }

    @TempDir
    Path tempDir;

    private final List<StorageBackend<String, String>> opened = new ArrayList<>();

    @AfterEach
    void closeAll() {
        for (StorageBackend<String, String> storage : opened) {
            if (storage instanceof HybridStorage<String, String> hybrid) {
                hybrid.shutdown();
            } else if (storage instanceof WalStorage<String, String> wal) {
                wal.shutdown();
            }
        }
    }

    private StorageBackend<String, String> open(Kind kind) {
        StorageBackend<String, String> storage = kind.open(tempDir);
        opened.add(storage);
        return storage;
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void putsAndDeletesLandTogether(Kind kind) {
        StorageBackend<String, String> storage = open(kind);
        storage.put("a", "1");
        storage.put("b", "2");

        storage.apply(StorageBatch.of(Map.of("c", "3", "b", "22"), Set.of("a")));

        assertEquals(Map.of("b", "22", "c", "3"), contents(storage));
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void deletesRunBeforePuts(Kind kind) {
        StorageBackend<String, String> storage = open(kind);
        storage.put("both", "old");

        storage.apply(StorageBatch.of(Map.of("both", "new"), Set.of("both", "missing")));

        assertEquals(Map.of("both", "new"), contents(storage));
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void emptyBatchChangesNothing(Kind kind) {
        StorageBackend<String, String> storage = open(kind);
        storage.put("a", "1");

        storage.apply(StorageBatch.of(Map.of(), Set.of()));

        assertEquals(Map.of("a", "1"), contents(storage));
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void putOnlyAndDeleteOnlyBatches(Kind kind) {
        StorageBackend<String, String> storage = open(kind);
        storage.apply(StorageBatch.puts(Map.of("a", "1", "b", "2")));
        storage.apply(StorageBatch.deletes(List.of("a")));

        assertEquals(Map.of("b", "2"), contents(storage));
        assertFalse(storage.isEmpty());
        storage.apply(StorageBatch.deletes(List.of("b")));
        assertTrue(storage.isEmpty());
    }

    @ParameterizedTest
    @EnumSource(value = Kind.class, names = {"HYBRID", "PERSISTENT", "WAL"})
    void reloadSeesTheBatch(Kind kind) {
        StorageBackend<String, String> storage = open(kind);
        storage.put("a", "1");
        storage.put("b", "2");
        storage.apply(StorageBatch.of(Map.of("b", "22", "c", "3"), Set.of("a")));
        if (kind == Kind.HYBRID) {
            // Hybrid writes on a timer; the checkpoint is the durable boundary. Persistent writes
            // through and WAL appends a batch record, so those reload without one.
            storage.checkpoint();
        }

        StorageBackend<String, String> reloaded = open(kind);

        assertEquals(Map.of("b", "22", "c", "3"), contents(reloaded));
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void applyBatchMatchesApply(Kind kind) {
        StorageBackend<String, String> storage = open(kind);
        storage.put("a", "1");
        storage.put("both", "old");

        storage.applyBatch(Map.of("both", "new", "c", "3"), Set.of("a", "both"));

        assertEquals(Map.of("both", "new", "c", "3"), contents(storage));
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void batchIsCopiedWhenBuilt(Kind kind) {
        StorageBackend<String, String> storage = open(kind);
        Map<String, String> puts = new HashMap<>(Map.of("a", "1"));
        StorageBatch<String, String> batch = StorageBatch.puts(puts);
        puts.put("b", "2");

        storage.apply(batch);

        assertEquals(Map.of("a", "1"), contents(storage));
    }

    @Test
    void applyBatchReachesApply() {
        AtomicReference<StorageBatch<String, String>> seen = new AtomicReference<>();
        StorageBackend<String, String> recording = new InMemoryStorage<>() {
            @Override
            public synchronized void apply(StorageBatch<String, String> batch) {
                seen.set(batch);
                super.apply(batch);
            }
        };

        recording.applyBatch(Map.of("p", "1"), Set.of("d"));

        assertEquals(new StorageBatch<>(Map.of("p", "1"), Set.of("d")), seen.get());
        assertEquals(Optional.of("1"), recording.get("p"));
    }

    @Test
    void defaultsOfABackendWithoutBatches() {
        BareStorage bare = new BareStorage();

        assertThrows(UnsupportedOperationException.class,
                () -> bare.apply(StorageBatch.puts(Map.of("a", "1"))));
        assertThrows(UnsupportedOperationException.class,
                () -> bare.applyBatch(Map.of("a", "1"), Set.of()));
        assertTrue(bare.isEmpty());
        bare.checkpoint();
        assertEquals(1, bare.flushes);
    }

    @Test
    void batchKeepsIterationOrder() {
        Map<String, String> puts = new LinkedHashMap<>();
        for (String key : List.of("z", "a", "m", "b")) {
            puts.put(key, key);
        }
        Set<String> deletes = new LinkedHashSet<>(List.of("y", "c", "x"));

        StorageBatch<String, String> batch = StorageBatch.of(puts, deletes);

        assertEquals(List.of("z", "a", "m", "b"), List.copyOf(batch.puts().keySet()));
        assertEquals(List.of("y", "c", "x"), List.copyOf(batch.deletes()));
    }

    @Test
    void batchRejectsNullsAndIsUnmodifiable() {
        Map<String, String> nullValue = new HashMap<>();
        nullValue.put("a", null);
        List<String> nullKey = new ArrayList<>();
        nullKey.add(null);

        assertThrows(NullPointerException.class, () -> StorageBatch.puts(null));
        assertThrows(NullPointerException.class, () -> StorageBatch.deletes(null));
        assertThrows(NullPointerException.class, () -> StorageBatch.puts(nullValue));
        assertThrows(NullPointerException.class, () -> StorageBatch.deletes(nullKey));

        StorageBatch<String, String> batch = StorageBatch.of(Map.of("a", "1"), List.of("d", "d"));
        assertEquals(Set.of("d"), batch.deletes());
        assertThrows(UnsupportedOperationException.class, () -> batch.puts().put("b", "2"));
        assertThrows(UnsupportedOperationException.class, () -> batch.deletes().add("e"));
        assertFalse(batch.isEmpty());
        assertTrue(StorageBatch.<String, String>of(Map.of(), List.of()).isEmpty());
    }

    private static Map<String, String> contents(StorageBackend<String, String> storage) {
        Map<String, String> contents = new TreeMap<>();
        for (String key : storage.keys()) {
            contents.put(key, storage.get(key).orElseThrow());
        }
        return contents;
    }

    /** A backend that implements only the abstract methods. */
    private static final class BareStorage implements StorageBackend<String, String> {
        int flushes;

        @Override public void put(String key, String value) {}
        @Override public Optional<String> get(String key) { return Optional.empty(); }
        @Override public void delete(String key) {}
        @Override public List<String> scan(Predicate<String> keyFilter) { return new ArrayList<>(); }
        @Override public Set<String> keys() { return Set.of(); }
        @Override public void flush() { flushes++; }
        @Override public void load() {}
        @Override public void clear() {}
        @Override public Optional<String> remove(String key) { return Optional.empty(); }
    }
}
