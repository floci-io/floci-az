package io.floci.az.core.storage;

import com.fasterxml.jackson.core.type.TypeReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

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
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * Pins the on-disk WAL format with a log written by the floci-az 0.18.0 release.
 *
 * <p>{@code storage/wal-0.18.0.wal} was produced by 0.18.0's {@link WalStorage} with this sequence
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
 * <p>The fixture must stay byte for byte. If a change makes these tests fail, it changes the
 * storage format that existing users have on disk; never regenerate the fixture to make it pass.
 */
class WalGoldenLogTest {

    private static final String FIXTURE = "/storage/wal-0.18.0.wal";
    private static final String FIXTURE_SHA256 =
            "818f44f60c8c3a80c7fa0dd4355f8ca1c1528a0a214ce3310c7d265c65fd17a3";
    private static final TypeReference<Map<String, Map<String, Object>>> BLOB_MAP =
            new TypeReference<>() {};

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
                WalStorage.OP_PUT, WalStorage.OP_PUT, WalStorage.OP_PUT,
                WalStorage.OP_DELETE,
                WalStorage.OP_BATCH,
                WalStorage.OP_PUT,
                WalStorage.OP_DELETE,
                WalStorage.OP_BATCH), ops);
    }

    @Test
    void replayingTheReleaseLogRebuildsTheMap() throws IOException {
        Path wal = tempDir.resolve("storage.wal");
        Files.write(wal, fixtureBytes());
        WalStorage<String, Map<String, Object>> storage =
                new WalStorage<>(tempDir.resolve("snapshot.json"), wal, BLOB_MAP, 3_600_000);
        try {
            storage.load();

            Map<String, Map<String, Object>> actual = new TreeMap<>();
            for (String key : storage.keys()) {
                actual.put(key, storage.get(key).orElseThrow());
            }
            Map<String, Map<String, Object>> expected = new TreeMap<>();
            expected.put("acct/blob-c", blob("blob-c", 4444, true));
            expected.put("acct/blob-d", blob("blob-d", 55555, false));
            expected.put("acct/blob-e", blob("blob-e", 0, false));
            expected.put("acct/blob-f", blob("blob-f", 6, true));
            assertEquals(expected, actual);
        } finally {
            storage.shutdown();
        }
    }

    @Test
    void freshBatchRecordsMatchTheReleaseBytes() throws IOException {
        List<WalRecord> golden = parse(fixtureBytes()).stream()
                .filter(r -> r.op() == WalStorage.OP_BATCH)
                .toList();
        assertEquals(2, golden.size());

        Path wal = tempDir.resolve("fresh.wal");
        WalStorage<String, Map<String, Object>> storage =
                new WalStorage<>(tempDir.resolve("fresh-snapshot.json"), wal, BLOB_MAP, 3_600_000);
        List<WalRecord> fresh;
        try {
            storage.load();
            Map<String, Map<String, Object>> puts = new LinkedHashMap<>();
            puts.put("acct/blob-c", blob("blob-c", 4444, true));
            puts.put("acct/blob-d", blob("blob-d", 55555, false));
            storage.applyBatch(puts, new LinkedHashSet<>(List.of("acct/blob-b", "acct/never-written")));

            Map<String, Map<String, Object>> puts2 = new LinkedHashMap<>();
            puts2.put("acct/blob-f", blob("blob-f", 6, true));
            storage.applyBatch(puts2, new LinkedHashSet<>());

            // Read before shutdown(), which compacts and truncates the WAL.
            fresh = parse(Files.readAllBytes(wal));
        } finally {
            storage.shutdown();
        }

        assertEquals(2, fresh.size());
        for (int i = 0; i < golden.size(); i++) {
            assertEquals(WalStorage.OP_BATCH, fresh.get(i).op());
            assertArrayEquals(golden.get(i).payload(), fresh.get(i).payload(),
                    "batch record " + i + " payload differs from the 0.18.0 bytes");
        }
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
                if (op == WalStorage.OP_BATCH) {
                    records.add(new WalRecord(op, readFrame(in)));
                } else if (op == WalStorage.OP_PUT) {
                    byte[] key = readFrame(in);
                    byte[] value = readFrame(in);
                    byte[] both = new byte[key.length + value.length];
                    System.arraycopy(key, 0, both, 0, key.length);
                    System.arraycopy(value, 0, both, key.length, value.length);
                    records.add(new WalRecord(op, both));
                } else if (op == WalStorage.OP_DELETE) {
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
