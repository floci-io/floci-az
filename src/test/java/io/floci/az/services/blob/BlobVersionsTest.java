package io.floci.az.services.blob;

import io.floci.az.core.StoredObject;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBatch;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BlobVersionsTest {

    private static final String ACCOUNT = "versionsa";
    private static final String CONTAINER = ACCOUNT + "/docs/";

    /** Runs {@code afterNextGet} between a read and whatever follows it. */
    private static final class InterleavedStorage extends InMemoryStorage<String, StoredObject> {
        private Runnable afterNextGet;

        @Override
        public Optional<StoredObject> get(String key) {
            Optional<StoredObject> stored = super.get(key);
            Runnable write = afterNextGet;
            afterNextGet = null;
            if (write != null) {
                write.run();
            }
            return stored;
        }
    }

    private final InterleavedStorage store = new InterleavedStorage();
    private final BlobVersions versions = new BlobVersions(store,
            new BlobSoftDelete(store, account -> false, Clock.systemUTC()));

    private StoredObject write(String name, String content) {
        String key = CONTAINER + name;
        StoredObject blob = new StoredObject(name, content.getBytes(), new HashMap<>(Map.of("Name", name)),
                Instant.now(), content);
        return versions.write(ACCOUNT, key, store.get(key), blob, Set.of());
    }

    @Test
    void aVersionIdNeverReachesABlobWithAColonInItsName() {
        versions.setEnabled(ACCOUNT, true);
        String id = BlobVersions.idOf(write("a:b", "secret"));
        write("a:b", "newer");

        assertEquals("secret", versions.find(CONTAINER + "a:b", id).orElseThrow().etag());
        assertTrue(versions.find(CONTAINER + "a", "b:" + id).isEmpty());
        assertTrue(store.get(versions.key(CONTAINER + "a", "b:" + id)).isEmpty());
    }

    @Test
    void aPrefixMatchesTheNameAndNotTheVersionId() {
        versions.setEnabled(ACCOUNT, true);
        write("a", "one");
        write("a", "two");

        assertEquals(1, versions.previous(CONTAINER + "a").size());
        assertEquals(List.of(), versions.previous(CONTAINER + "a:"));
        assertEquals(List.of(), versions.previous(CONTAINER + "a:2"));
    }

    @Test
    void aVersionReplacedWhileItIsReadIsStillTheOneRead() {
        versions.setEnabled(ACCOUNT, true);
        String current = BlobVersions.idOf(write("a", "one"));
        store.afterNextGet = () -> write("a", "two");
        assertEquals("one", versions.find(CONTAINER + "a", current).orElseThrow().etag());

        String previous = BlobVersions.idOf(store.get(CONTAINER + "a").orElseThrow());
        write("a", "three");
        store.afterNextGet = () -> store.apply(StorageBatch.of(Map.of(), Set.of(CONTAINER + "a")));
        assertEquals("two", versions.find(CONTAINER + "a", previous).orElseThrow().etag());
    }

    @Test
    void aSnapshotAndAVersionOfOneInstantAreNotTheSameEntry() {
        String snapshot = "2026-12-30T10:00:00.123456Z";
        String version = "2026-12-30T10:00:00.1234560Z";

        assertTrue(BlobServiceHandler.comparePositions(snapshot, version) != 0);
        assertEquals(0, BlobServiceHandler.comparePositions(version, version));
    }
}
