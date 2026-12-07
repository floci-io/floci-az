package io.floci.az.core.storage;

import io.floci.core.storage.StorageBatch;
import io.floci.core.storage.WalDialect;
import io.floci.core.storage.WalFormat;
import io.floci.core.storage.WalStorage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.core.type.TypeReference;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins the on-disk WAL format with a log written by the floci-az 0.18.0 release.
 *
 * <p>{@code storage/wal-0.18.0.wal} was produced by 0.18.0's own {@code WalStorage} with this sequence
 * (keys are {@code String}, values {@code Map<String, Object>}):
 * <ol>
 *   <li>put {@code acct/blob-a}, {@code acct/blob-b}, {@code acct/blob-c}</li>
 *   <li>delete {@code acct/blob-a}</li>
 *   <li>batch: delete {@code acct/blob-b}, {@code acct/never-written}; put {@code acct/blob-c}
 *       (updated), {@code acct/blob-d}</li>
 *   <li>put {@code acct/blob-e}</li>
 *   <li>delete {@code acct/never-written}</li>
 *   <li>batch: no deletes; put {@code acct/blob-f}</li>
 * </ol>
 *
 * <p>floci-core's {@link WalStorage} reads it in {@link WalDialect#AZURE_BINARY}, then rewrites it as a version 1
 * log, its entries folded into the snapshot.
 *
 * <p>The fixture must stay byte for byte. If a change makes these tests fail, it changes the
 * storage format that existing users have on disk; never regenerate the fixture to make it pass.
 */
class WalGoldenLogTest {

    private static final String FIXTURE = "/storage/wal-0.18.0.wal";
    private static final String FIXTURE_SHA256 =
            "818f44f60c8c3a80c7fa0dd4355f8ca1c1528a0a214ce3310c7d265c65fd17a3";
    private static final TypeReference<Map<String, Map<String, Object>>> BLOB_MAP =
            new TypeReference<>() {};
    /** The 0.18.0 record op bytes; its {@code 0x03} is a binary batch frame, not version 1's {@code 0x03}. */
    private static final byte LEGACY_PUT = 0x01;
    private static final byte LEGACY_DELETE = 0x02;
    private static final byte LEGACY_BATCH = 0x03;

    @TempDir
    Path tempDir;

    @Test
    void fixtureIsUnchanged() throws Exception {
        byte[] fixture = fixtureBytes();
        assertEquals(557, fixture.length);
        assertEquals(FIXTURE_SHA256, sha256(fixture));
    }

    @Test
    void fixtureHasTheExpectedRecordSequence() throws IOException {
        List<Byte> ops = parse(fixtureBytes()).stream().map(WalRecord::op).toList();
        assertEquals(List.of(
                LEGACY_PUT, LEGACY_PUT, LEGACY_PUT,
                LEGACY_DELETE,
                LEGACY_BATCH,
                LEGACY_PUT,
                LEGACY_DELETE,
                LEGACY_BATCH), ops);
    }

    @Test
    void replayingTheReleaseLogRebuildsTheMap() throws IOException {
        Path wal = tempDir.resolve("storage.wal");
        Path snapshot = tempDir.resolve("snapshot.json");
        Files.write(wal, fixtureBytes());
        WalStorage<String, Map<String, Object>> storage = open(snapshot, wal);
        try {
            assertEquals(expectedState(), contents(storage));
        } finally {
            storage.shutdown();
        }
    }

    @Test
    void theReleaseLogIsRewrittenInTheCurrentFormatOnLoad() throws IOException {
        Path wal = tempDir.resolve("storage.wal");
        Path snapshot = tempDir.resolve("snapshot.json");
        Files.write(wal, fixtureBytes());
        WalStorage<String, Map<String, Object>> storage = open(snapshot, wal);
        try {
            // Rewritten before any write: the snapshot holds the replayed entries, the log is a bare header.
            assertArrayEquals(WalFormat.header(), Files.readAllBytes(wal));
            assertTrue(Files.exists(snapshot));
        } finally {
            storage.shutdown();
        }

        WalStorage<String, Map<String, Object>> reopened = open(snapshot, wal);
        try {
            assertEquals(expectedState(), contents(reopened));
        } finally {
            reopened.shutdown();
        }
    }

    @Test
    void theSameCallsWrittenTodayReplayToTheReleaseState() throws IOException {
        Path wal = tempDir.resolve("fresh.wal");
        Path snapshot = tempDir.resolve("fresh-snapshot.json");
        WalStorage<String, Map<String, Object>> storage = open(snapshot, wal);
        try {
            storage.put("acct/blob-a", blob("blob-a", 1, false));
            storage.put("acct/blob-b", blob("blob-b", 22, false));
            storage.put("acct/blob-c", blob("blob-c", 333, false));
            storage.delete("acct/blob-a");
            Map<String, Map<String, Object>> puts = new LinkedHashMap<>();
            puts.put("acct/blob-c", blob("blob-c", 4444, true));
            puts.put("acct/blob-d", blob("blob-d", 55555, false));
            storage.apply(StorageBatch.of(puts, new LinkedHashSet<>(List.of("acct/blob-b", "acct/never-written"))));
            storage.put("acct/blob-e", blob("blob-e", 0, false));
            storage.delete("acct/never-written");
            Map<String, Map<String, Object>> puts2 = new LinkedHashMap<>();
            puts2.put("acct/blob-f", blob("blob-f", 6, true));
            storage.apply(StorageBatch.of(puts2, new LinkedHashSet<>()));
        } finally {
            // Copy the log aside before shutdown(), which compacts and truncates it.
            Files.copy(wal, tempDir.resolve("replay.wal"));
            storage.shutdown();
        }

        byte[] log = Files.readAllBytes(tempDir.resolve("replay.wal"));
        assertArrayEquals(WalFormat.header(), Arrays.copyOf(log, WalFormat.HEADER_LENGTH));
        WalStorage<String, Map<String, Object>> replayed =
                open(tempDir.resolve("replay-snapshot.json"), tempDir.resolve("replay.wal"));
        try {
            assertEquals(expectedState(), contents(replayed));
        } finally {
            replayed.shutdown();
        }
    }

    private static WalStorage<String, Map<String, Object>> open(Path snapshot, Path wal) {
        WalStorage<String, Map<String, Object>> storage =
                new WalStorage<>(snapshot, wal, BLOB_MAP, 3_600_000, WalDialect.AZURE_BINARY);
        storage.load();
        return storage;
    }

    /** The map 0.18.0 rebuilt from the fixture. */
    private static Map<String, Map<String, Object>> expectedState() {
        Map<String, Map<String, Object>> expected = new TreeMap<>();
        expected.put("acct/blob-c", blob("blob-c", 4444, true));
        expected.put("acct/blob-d", blob("blob-d", 55555, false));
        expected.put("acct/blob-e", blob("blob-e", 0, false));
        expected.put("acct/blob-f", blob("blob-f", 6, true));
        return expected;
    }

    private static Map<String, Map<String, Object>> contents(WalStorage<String, Map<String, Object>> storage) {
        Map<String, Map<String, Object>> actual = new TreeMap<>();
        for (String key : storage.keys()) {
            actual.put(key, storage.get(key).orElseThrow());
        }
        return actual;
    }

    private static Map<String, Object> blob(String name, int size, boolean sealed) {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("name", name);
        value.put("size", size);
        value.put("sealed", sealed);
        value.put("tags", List.of("t-" + name));
        return value;
    }

    /** One WAL record; for a batch, {@code payload} is the bytes after the payload length. */
    private record WalRecord(byte op, byte[] payload) {}

    private static List<WalRecord> parse(byte[] log) throws IOException {
        List<WalRecord> records = new ArrayList<>();
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(log))) {
            while (in.available() > 0) {
                byte op = in.readByte();
                if (op == LEGACY_BATCH) {
                    records.add(new WalRecord(op, readFrame(in)));
                } else if (op == LEGACY_PUT) {
                    byte[] key = readFrame(in);
                    byte[] value = readFrame(in);
                    byte[] both = new byte[key.length + value.length];
                    System.arraycopy(key, 0, both, 0, key.length);
                    System.arraycopy(value, 0, both, key.length, value.length);
                    records.add(new WalRecord(op, both));
                } else if (op == LEGACY_DELETE) {
                    records.add(new WalRecord(op, readFrame(in)));
                } else {
                    throw new IOException("Unknown WAL op byte " + op);
                }
            }
        }
        return records;
    }

    private static byte[] readFrame(DataInputStream in) throws IOException {
        int length = in.readInt();
        byte[] bytes = in.readNBytes(length);
        if (bytes.length < length) {
            throw new EOFException("Truncated WAL record");
        }
        return bytes;
    }

    private static byte[] fixtureBytes() throws IOException {
        try (InputStream in = WalGoldenLogTest.class.getResourceAsStream(FIXTURE)) {
            assertNotNull(in, "missing test resource " + FIXTURE);
            return in.readAllBytes();
        }
    }

    private static String sha256(byte[] bytes) throws NoSuchAlgorithmException {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }
}
