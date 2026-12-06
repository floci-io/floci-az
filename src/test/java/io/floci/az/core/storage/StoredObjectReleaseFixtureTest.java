package io.floci.az.core.storage;

import io.floci.az.core.StoredObject;
import io.floci.core.storage.HybridStorage;
import io.floci.core.storage.PersistentStorage;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.WalDialect;
import io.floci.core.storage.WalFormat;
import io.floci.core.storage.WalStorage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.core.type.TypeReference;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * Loads {@link StoredObject} files written by the floci-az 0.18.0 release, which wrote them with Jackson 2, into
 * floci-core's backends, which read them with Jackson 3, and checks every field: binary data, metadata,
 * nanosecond timestamps and nulls.
 *
 * <p>0.18.0's own {@code PersistentStorage} wrote {@code storage/stored-objects-0.18.0.json} (its
 * {@code HybridStorage} writes the same bytes) holding {@link #binary()}, {@link #text()}, {@link #empty()} and
 * {@link #nulls()}. Its {@code WalStorage} wrote {@code storage/stored-objects-0.18.0.wal} (CBOR values) with:
 * put binary, put text, put {@code acct/container/doomed}, delete it, then one batch putting
 * {@link #replaced()}, empty and nulls and deleting {@code acct/container/never-written}.
 *
 * <p>The fixtures must stay byte for byte. If a change makes these tests fail, it changes how files existing
 * users have on disk load; never regenerate the fixtures to make it pass.
 */
class StoredObjectReleaseFixtureTest {

    private static final String SNAPSHOT_FIXTURE = "/storage/stored-objects-0.18.0.json";
    private static final String SNAPSHOT_SHA256 = "9a5a9b60a49f6dcb181edc99b27d07d74382c1ba9656d0120e262b49e7c88ed0";
    private static final String WAL_FIXTURE = "/storage/stored-objects-0.18.0.wal";
    private static final String WAL_SHA256 = "fb7b197eaa29ef1def8dd433a541588fe086756c3086303414ef0a2100224364";
    private static final TypeReference<Map<String, StoredObject>> TYPE = new TypeReference<>() {};

    @TempDir
    Path tempDir;

    @Test
    void fixturesAreUnchanged() throws Exception {
        assertEquals(SNAPSHOT_SHA256, sha256(fixture(SNAPSHOT_FIXTURE)));
        assertEquals(WAL_SHA256, sha256(fixture(WAL_FIXTURE)));
    }

    @Test
    void persistentStorageLoadsTheReleaseSnapshotAndKeepsItAfterARewrite() throws IOException {
        Path file = tempDir.resolve("store.json");
        Files.write(file, fixture(SNAPSHOT_FIXTURE));
        assertLoadedThenRewritten(() -> new PersistentStorage<>(file, TYPE), snapshotState());
    }

    @Test
    void hybridStorageLoadsTheReleaseSnapshotAndKeepsItAfterARewrite() throws IOException {
        Path file = tempDir.resolve("store.json");
        Files.write(file, fixture(SNAPSHOT_FIXTURE));
        assertLoadedThenRewritten(() -> new HybridStorage<>(file, TYPE, 3_600_000), snapshotState());
    }

    @Test
    void walStorageReplaysTheReleaseLogAndKeepsItAfterTheRewrite() throws IOException {
        Path wal = tempDir.resolve("store.wal");
        Path snapshot = tempDir.resolve("store-snapshot.json");
        Files.write(wal, fixture(WAL_FIXTURE));

        WalStorage<String, StoredObject> loaded = wal(snapshot, wal);
        try {
            assertState(walState(), loaded);
            // Loading rewrote the log in floci-core's format: its entries are in the snapshot now.
            assertArrayEquals(WalFormat.header(), Files.readAllBytes(wal));
        } finally {
            loaded.shutdown();
        }

        WalStorage<String, StoredObject> reopened = wal(snapshot, wal);
        try {
            assertState(walState(), reopened);
        } finally {
            reopened.shutdown();
        }
    }

    /** Loads, checks, writes the store back with floci-core (a put), then reopens and checks again. */
    private static void assertLoadedThenRewritten(StoreOpener opener, Map<String, StoredObject> expected) {
        StorageBackend<String, StoredObject> first = opener.open();
        first.load();
        assertState(expected, first);
        StoredObject added = new StoredObject("acct/container/added", new byte[] {1, 2, 3}, Map.of(),
                Instant.parse("2026-12-05T00:00:00Z"), "etag-added");
        first.put(added.key(), added);
        close(first);

        Map<String, StoredObject> afterWrite = new TreeMap<>(expected);
        afterWrite.put(added.key(), added);
        StorageBackend<String, StoredObject> reopened = opener.open();
        reopened.load();
        try {
            assertState(afterWrite, reopened);
        } finally {
            close(reopened);
        }
    }

    /** Writes the store out and, for a hybrid store, stops its flush thread, as a shutdown does. */
    private static void close(StorageBackend<String, StoredObject> store) {
        store.flush();
        if (store instanceof HybridStorage<String, StoredObject> hybrid) {
            hybrid.shutdown();
        }
    }

    private static void assertState(Map<String, StoredObject> expected, StorageBackend<String, StoredObject> store) {
        Map<String, StoredObject> actual = new TreeMap<>();
        store.scan(key -> true).forEach(object -> actual.put(object.key(), object));
        assertEquals(expected.keySet(), actual.keySet());
        expected.forEach((key, want) -> {
            StoredObject got = store.get(key).orElseThrow();
            assertEquals(want.key(), got.key(), key);
            assertArrayEquals(want.data(), got.data(), key + " data");
            assertEquals(want.metadata(), got.metadata(), key + " metadata");
            assertEquals(want.lastModified(), got.lastModified(), key + " lastModified");
            assertEquals(want.etag(), got.etag(), key + " etag");
        });
    }

    private static Map<String, StoredObject> snapshotState() {
        return byKey(binary(), text(), empty(), nulls());
    }

    private static Map<String, StoredObject> walState() {
        return byKey(binary(), replaced(), empty(), nulls());
    }

    private static Map<String, StoredObject> byKey(StoredObject... objects) {
        Map<String, StoredObject> map = new TreeMap<>();
        for (StoredObject object : objects) {
            map.put(object.key(), object);
        }
        return map;
    }

    static StoredObject binary() {
        byte[] data = new byte[256];
        for (int i = 0; i < data.length; i++) {
            data[i] = (byte) i;
        }
        Map<String, String> metadata = new LinkedHashMap<>();
        metadata.put("Content-Type", "application/octet-stream");
        metadata.put("x-ms-meta-owner", "ünïcødé ✓");
        return new StoredObject("acct/container/binary.bin", data, metadata,
                Instant.parse("2026-11-30T12:34:56.123456789Z"), "\"0x8DD1A2B3C4D5E6F\"");
    }

    static StoredObject text() {
        return new StoredObject("acct/container/text.txt", "hello, floci\n".getBytes(StandardCharsets.UTF_8),
                Map.of(), Instant.parse("2026-01-02T03:04:05Z"), "etag-text");
    }

    static StoredObject empty() {
        return new StoredObject("acct/container/empty", new byte[0], Map.of("k", ""), Instant.EPOCH, null);
    }

    static StoredObject nulls() {
        return new StoredObject("acct/container/nulls", null, null, null, null);
    }

    static StoredObject replaced() {
        return new StoredObject("acct/container/text.txt", "replaced".getBytes(StandardCharsets.UTF_8),
                Map.of("v", "2"), Instant.parse("2026-12-01T00:00:00.5Z"), "etag-text-2");
    }

    private static WalStorage<String, StoredObject> wal(Path snapshot, Path wal) {
        WalStorage<String, StoredObject> storage =
                new WalStorage<>(snapshot, wal, TYPE, 3_600_000, WalDialect.AZURE_BINARY);
        storage.load();
        return storage;
    }

    private static byte[] fixture(String name) throws IOException {
        try (InputStream in = StoredObjectReleaseFixtureTest.class.getResourceAsStream(name)) {
            assertNotNull(in, name);
            return in.readAllBytes();
        }
    }

    private static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    @FunctionalInterface
    private interface StoreOpener {
        StorageBackend<String, StoredObject> open();
    }
}
