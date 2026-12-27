package io.floci.az.services.blob;

import io.floci.az.config.EmulatorConfig;
import io.floci.az.core.AzureRequest;
import io.floci.az.core.StoredObject;
import io.floci.az.core.auth.AuthPipeline;
import io.floci.az.core.auth.StorageAccountGates;
import io.floci.az.core.auth.StorageSasAuthorization;
import io.floci.az.core.storage.EmulatorStorageSettings;
import io.floci.core.storage.HybridStorage;
import io.floci.core.storage.PersistentStorage;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageFactory;
import io.floci.core.storage.WalDialect;
import io.floci.core.storage.WalStorage;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Container user metadata and the public access level sit in the container record's metadata map, so they live
 * exactly as long as that record. A handler over a durable backend writes them, the backend is shut down and opened
 * again from its files, and a second handler over the reopened backend reads them back, as a restarted emulator
 * would.
 */
@DisplayName("Blob: container user metadata and public access survive a restart of a durable backend")
class BlobContainerMetadataRestartTest {

    private static final String ACCOUNT = "devstoreaccount1";

    @ParameterizedTest
    @ValueSource(strings = {"persistent", "hybrid", "wal"})
    void metadataFromCreateAndSetContainerMetadataComesBackAfterARestart(String mode, @TempDir Path dir) {
        StorageBackend<String, StoredObject> before = open(mode, dir);
        writeContainers(handler(before));
        close(before);

        StorageBackend<String, StoredObject> after = open(mode, dir);
        assertContainersReadBack(handler(after));
        close(after);
    }

    /**
     * A clean shutdown compacts the WAL into its snapshot, so the restart above reads the snapshot. This one replays
     * the log alone, as after a crash: the log is copied aside before the shutdown, the way {@code WalGoldenLogTest}
     * does, and opened with no snapshot next to it.
     */
    @Test
    void metadataComesBackFromAReplayOfTheWalAlone(@TempDir Path dir) throws IOException {
        WalStorage<String, StoredObject> before = wal(dir.resolve("blob-snapshot.json"), dir.resolve("blob.wal"));
        writeContainers(handler(before));
        Files.copy(dir.resolve("blob.wal"), dir.resolve("replay.wal"));
        before.shutdown();

        WalStorage<String, StoredObject> replayed = wal(dir.resolve("replay-snapshot.json"), dir.resolve("replay.wal"));
        assertContainersReadBack(handler(replayed));
        replayed.shutdown();
    }

    private static void writeContainers(BlobServiceHandler first) {
        assertEquals(201, first.handle(request("PUT", "created", Map.of("restype", "container"), Map.of(
                "x-ms-meta-Category", "Images",
                "x-ms-meta-owner", "team",
                "x-ms-blob-public-access", "blob"))).getStatus());
        assertEquals(201, first.handle(request("PUT", "updated", Map.of("restype", "container"),
                Map.of("x-ms-meta-gone", "1"))).getStatus());
        assertEquals(200, first.handle(request("PUT", "updated", Map.of("restype", "container", "comp", "metadata"),
                Map.of("x-ms-meta-third", "3"))).getStatus());
    }

    private static void assertContainersReadBack(BlobServiceHandler restarted) {
        Response created = restarted.handle(request("GET", "created", Map.of("restype", "container"), Map.of()));
        assertEquals(200, created.getStatus());
        assertEquals("Images", created.getHeaderString("x-ms-meta-Category"));
        assertEquals("team", created.getHeaderString("x-ms-meta-owner"));
        assertEquals("blob", created.getHeaderString("x-ms-blob-public-access"));

        Response updated = restarted.handle(request("GET", "updated",
                Map.of("restype", "container", "comp", "metadata"), Map.of()));
        assertEquals(200, updated.getStatus());
        assertEquals("3", updated.getHeaderString("x-ms-meta-third"));
        assertNull(updated.getHeaderString("x-ms-meta-gone"));
    }

    private static BlobServiceHandler handler(StorageBackend<String, StoredObject> backend) {
        StorageFactory factory = mock(StorageFactory.class);
        when(factory.<StoredObject>create("blob")).thenReturn(backend);
        return new BlobServiceHandler(factory, mock(EmulatorConfig.class), mock(UserDelegationKeyService.class),
                mock(StorageSasAuthorization.class), new BlobLeaseService(), mock(BlobAccessGate.class),
                mock(AuthPipeline.class), StorageAccountGates.open());
    }

    private static AzureRequest request(String method, String container, Map<String, String> query,
                                        Map<String, String> headerValues) {
        MultivaluedMap<String, String> values = new MultivaluedHashMap<>();
        headerValues.forEach(values::add);
        HttpHeaders headers = mock(HttpHeaders.class);
        when(headers.getRequestHeaders()).thenReturn(values);
        when(headers.getHeaderString(anyString())).thenAnswer(call -> headerValues.entrySet().stream()
                .filter(entry -> entry.getKey().equalsIgnoreCase(call.getArgument(0)))
                .map(Map.Entry::getValue)
                .findFirst()
                .orElse(null));
        return new AzureRequest(method, ACCOUNT, "blob", container, headers, null, query,
                Map.<String, List<String>>of(), null, false);
    }

    private static StorageBackend<String, StoredObject> open(String mode, Path dir) {
        StorageBackend<String, StoredObject> backend = switch (mode) {
            case "persistent" -> new PersistentStorage<>(dir.resolve("blob.json"),
                    EmulatorStorageSettings.STORED_OBJECTS);
            case "hybrid" -> new HybridStorage<>(dir.resolve("blob.json"), EmulatorStorageSettings.STORED_OBJECTS,
                    60_000);
            case "wal" -> new WalStorage<>(dir.resolve("blob-snapshot.json"), dir.resolve("blob.wal"),
                    EmulatorStorageSettings.STORED_OBJECTS, 60_000, WalDialect.AZURE_BINARY);
            default -> throw new IllegalArgumentException(mode);
        };
        backend.load();
        return backend;
    }

    private static WalStorage<String, StoredObject> wal(Path snapshot, Path log) {
        WalStorage<String, StoredObject> backend = new WalStorage<>(snapshot, log,
                EmulatorStorageSettings.STORED_OBJECTS, 3_600_000, WalDialect.AZURE_BINARY);
        backend.load();
        return backend;
    }

    private static void close(StorageBackend<String, StoredObject> backend) {
        switch (backend) {
            case HybridStorage<String, StoredObject> hybrid -> hybrid.shutdown();
            case WalStorage<String, StoredObject> wal -> wal.shutdown();
            default -> backend.flush();
        }
    }
}
