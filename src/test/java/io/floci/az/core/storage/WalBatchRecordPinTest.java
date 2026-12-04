package io.floci.az.core.storage;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.core.type.TypeReference;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * Pins the complete bytes (op byte, payload length and payload) of the {@code 0x03} batch records
 * {@link WalStorage} writes. The expected bytes are either the batch records of the 0.18.0 release
 * log {@code storage/wal-0.18.0.wal} or hex captured from the code that wrote that log. Every case
 * runs through {@link StorageBackend#apply} and through the {@code applyBatch} name, which must
 * write the same record. A failure here means the WAL format changed for existing users.
 */
class WalBatchRecordPinTest {

    /** The two ways a caller can write a batch today. */
    enum Writer {
        APPLY {
            @Override
            <K, V> void write(StorageBackend<K, V> storage, Map<K, V> puts, Set<K> deletes) {
                storage.apply(StorageBatch.of(puts, deletes));
            }
        },
        APPLY_BATCH {
            @Override
            <K, V> void write(StorageBackend<K, V> storage, Map<K, V> puts, Set<K> deletes) {
                storage.applyBatch(puts, deletes);
            }
        };

        abstract <K, V> void write(StorageBackend<K, V> storage, Map<K, V> puts, Set<K> deletes);
    }

    private static final TypeReference<Map<String, Map<String, Object>>> BLOB_MAP =
            new TypeReference<>() {};
    private static final TypeReference<Map<String, String>> STRING_MAP = new TypeReference<>() {};

    /** Batch with no puts and no deletes: two zero counts. */
    private static final String EMPTY_BATCH = "03" + "00000008" + "00000000" + "00000000";
    /** Delete {@code k}: one delete (CBOR {@code "k"}), zero puts. */
    private static final String DELETE_ONLY = "03" + "0000000e" + "00000001" + "00000002" + "616b" + "00000000";
    /** Put {@code k -> v}: zero deletes, one put. */
    private static final String PUT_ONLY =
            "03" + "00000014" + "00000000" + "00000001" + "00000002" + "616b" + "00000002" + "6176";

    @TempDir
    Path tempDir;

    @ParameterizedTest
    @EnumSource(Writer.class)
    void releaseBatchRecordsAreWrittenByteForByte(Writer writer) throws IOException {
        byte[] expected = releaseBatchRecords();

        Path wal = tempDir.resolve("release.wal");
        WalStorage<String, Map<String, Object>> storage =
                new WalStorage<>(tempDir.resolve("release.json"), wal, BLOB_MAP, 3_600_000);
        byte[] actual;
        try {
            storage.load();
            Map<String, Map<String, Object>> puts = new LinkedHashMap<>();
            puts.put("acct/blob-c", blob("blob-c", 4444, true));
            puts.put("acct/blob-d", blob("blob-d", 55555, false));
            writer.write(storage, puts, new LinkedHashSet<>(List.of("acct/blob-b", "acct/never-written")));

            Map<String, Map<String, Object>> puts2 = new LinkedHashMap<>();
            puts2.put("acct/blob-f", blob("blob-f", 6, true));
            writer.write(storage, puts2, new LinkedHashSet<>());

            // Read before shutdown(), which compacts and truncates the WAL.
            actual = Files.readAllBytes(wal);
        } finally {
            storage.shutdown();
        }
        assertEquals(hex(expected), hex(actual));
    }

    @ParameterizedTest
    @EnumSource(Writer.class)
    void emptyBatchRecord(Writer writer) throws IOException {
        assertEquals(EMPTY_BATCH, writeStringBatch(writer, Map.of(), Set.of()));
    }

    @ParameterizedTest
    @EnumSource(Writer.class)
    void deleteOnlyBatchRecord(Writer writer) throws IOException {
        assertEquals(DELETE_ONLY, writeStringBatch(writer, Map.of(), Set.of("k")));
    }

    @ParameterizedTest
    @EnumSource(Writer.class)
    void putOnlyBatchRecord(Writer writer) throws IOException {
        assertEquals(PUT_ONLY, writeStringBatch(writer, Map.of("k", "v"), Set.of()));
    }

    private String writeStringBatch(Writer writer, Map<String, String> puts, Set<String> deletes) throws IOException {
        Path wal = tempDir.resolve("strings.wal");
        WalStorage<String, String> storage =
                new WalStorage<>(tempDir.resolve("strings.json"), wal, STRING_MAP, 3_600_000);
        try {
            storage.load();
            writer.write(storage, puts, deletes);
            return hex(Files.readAllBytes(wal));
        } finally {
            storage.shutdown();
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

    /** The raw bytes of every batch record in the release log, concatenated in log order. */
    private static byte[] releaseBatchRecords() throws IOException {
        byte[] log;
        try (InputStream in = WalBatchRecordPinTest.class.getResourceAsStream("/storage/wal-0.18.0.wal")) {
            assertNotNull(in, "missing test resource /storage/wal-0.18.0.wal");
            log = in.readAllBytes();
        }
        ByteArrayOutputStream batches = new ByteArrayOutputStream();
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(log))) {
            int offset = 0;
            while (in.available() > 0) {
                int start = offset;
                byte op = in.readByte();
                int length = 1;
                int frames = op == WalStorage.OP_PUT ? 2 : 1;
                for (int i = 0; i < frames; i++) {
                    int frame = in.readInt();
                    in.skipNBytes(frame);
                    length += 4 + frame;
                }
                offset += length;
                if (op == WalStorage.OP_BATCH) {
                    batches.write(log, start, length);
                }
            }
        }
        return batches.toByteArray();
    }

    private static String hex(byte[] bytes) {
        return HexFormat.of().formatHex(bytes);
    }
}
