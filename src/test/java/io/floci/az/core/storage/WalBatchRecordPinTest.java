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
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Pins the complete bytes of the log {@link WalStorage} writes for a batch: floci-core's version 1 format, a
 * {@link WalFormat#header() header} followed by one record per batch ({@code 0x03} puts only, {@code 0x04} deletes
 * only, {@code 0x05} both). floci-az 0.18.0 wrote headerless logs with its own {@code 0x03} binary frame;
 * {@link WalGoldenLogTest} covers reading those. A failure here means the WAL format changed for existing users.
 */
class WalBatchRecordPinTest {

    private static final TypeReference<Map<String, Map<String, Object>>> BLOB_MAP =
            new TypeReference<>() {};
    private static final TypeReference<Map<String, String>> STRING_MAP = new TypeReference<>() {};

    /** The version 1 header, {@code FLWL} and version 1. */
    private static final String HEADER = "464c574c01";
    /** Delete {@code k}: a CBOR array of one key. */
    private static final String DELETE_ONLY = "04" + "00000003" + "81" + "616b";
    /** Put {@code k -> v}: a CBOR map of one entry, written with indefinite length ({@code bf} ... {@code ff}). */
    private static final String PUT_ONLY = "03" + "00000006" + "bf" + "616b" + "6176" + "ff";

    @TempDir
    Path tempDir;

    @Test
    void releaseBatchesAreOneRecordEach() throws IOException {
        Path wal = tempDir.resolve("release.wal");
        WalStorage<String, Map<String, Object>> storage = new WalStorage<>(tempDir.resolve("release.json"), wal,
                BLOB_MAP, 3_600_000, WalDialect.AZURE_BINARY);
        byte[] log;
        try {
            storage.load();
            Map<String, Map<String, Object>> puts = new LinkedHashMap<>();
            puts.put("acct/blob-c", blob("blob-c", 4444, true));
            puts.put("acct/blob-d", blob("blob-d", 55555, false));
            storage.apply(StorageBatch.of(puts, new LinkedHashSet<>(List.of("acct/blob-b", "acct/never-written"))));

            Map<String, Map<String, Object>> puts2 = new LinkedHashMap<>();
            puts2.put("acct/blob-f", blob("blob-f", 6, true));
            storage.apply(StorageBatch.of(puts2, new LinkedHashSet<>()));

            // Read before shutdown(), which compacts and truncates the WAL.
            log = Files.readAllBytes(wal);
        } finally {
            storage.shutdown();
        }
        assertEquals(HEADER, hex(Arrays.copyOf(log, WalFormat.HEADER_LENGTH)));
        assertEquals(List.of(WalFormat.OP_MIXED_BATCH, WalFormat.OP_BATCH), ops(log));
    }

    @Test
    void emptyBatchWritesNoRecord() throws IOException {
        assertEquals(HEADER, writeStringBatch(Map.of(), Set.of()));
    }

    @Test
    void deleteOnlyBatchRecord() throws IOException {
        assertEquals(HEADER + DELETE_ONLY, writeStringBatch(Map.of(), Set.of("k")));
    }

    @Test
    void putOnlyBatchRecord() throws IOException {
        assertEquals(HEADER + PUT_ONLY, writeStringBatch(Map.of("k", "v"), Set.of()));
    }

    private String writeStringBatch(Map<String, String> puts, Set<String> deletes) throws IOException {
        Path wal = tempDir.resolve("strings.wal");
        WalStorage<String, String> storage = new WalStorage<>(tempDir.resolve("strings.json"), wal, STRING_MAP,
                3_600_000, WalDialect.AZURE_BINARY);
        try {
            storage.load();
            storage.apply(StorageBatch.of(puts, deletes));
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

    /** The op byte of every record after the header; every record here is one length-prefixed frame. */
    private static List<Byte> ops(byte[] log) throws IOException {
        List<Byte> ops = new ArrayList<>();
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(log))) {
            in.skipNBytes(WalFormat.HEADER_LENGTH);
            while (in.available() > 0) {
                ops.add(in.readByte());
                in.skipNBytes(in.readInt());
            }
        }
        return ops;
    }

    private static String hex(byte[] bytes) {
        return HexFormat.of().formatHex(bytes);
    }
}
